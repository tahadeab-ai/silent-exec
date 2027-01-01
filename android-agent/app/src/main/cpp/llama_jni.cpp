#include <jni.h>
#include <string>
#include <vector>
#include <cstring>
#include <cerrno>
#include <cstdio>
#include <algorithm>
#include <array>
#include <thread>
#include <mutex>
#include <atomic>
#include <cstdint>
#include <chrono>
#include <exception>
#include <memory>
#include <utility>
#include <stdexcept>
#include <android/log.h>
#include "llama.h"

#define TAG "SilentExecLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static std::mutex g_llama_mutex;
// Monotonic process-wide cancellation generation. A new call samples this before admission.
static std::atomic<uint64_t> g_cancel_epoch{1};
// A context's CPU abort callback may run on a backend worker. Only atomics are
// read here; the process-wide llama mutex still owns model/KV lifetime. The
// scoped epoch is published for one locked generation, never for model load.
class GenerationAbortState {
    std::atomic<uint64_t> epoch_{0};
    std::atomic<bool> active_{false};

public:
    class Scope {
        GenerationAbortState& state_;

    public:
        Scope(GenerationAbortState& state, uint64_t epoch) noexcept : state_(state) {
            state_.epoch_.store(epoch, std::memory_order_relaxed);
            state_.active_.store(true, std::memory_order_release);
        }
        ~Scope() { state_.active_.store(false, std::memory_order_release); }
        Scope(const Scope&) = delete;
        Scope& operator=(const Scope&) = delete;
    };

    bool active() const noexcept { return active_.load(std::memory_order_acquire); }

    bool should_abort(const std::atomic<uint64_t>& cancellation_epoch) const noexcept {
        if (!active()) return false;
        return epoch_.load(std::memory_order_relaxed) != cancellation_epoch.load(std::memory_order_acquire);
    }
};
static_assert(std::atomic<uint64_t>::is_always_lock_free && std::atomic<bool>::is_always_lock_free,
              "Generation abort callback requires lock-free atomics");
static GenerationAbortState g_generation_abort;

#ifndef NDEBUG
// Test-only synchronization inside a real CPU prefill callback. The callback
// normally does only atomic loads; the explicitly armed debug fixture waits
// briefly for Stop, with a hard timeout, no locks or JNI callbacks.
enum DebugAbortProbeState { ProbeIdle, ProbeArmed, ProbeEntered, ProbeReturnedAbort, ProbeDecodeAborted, ProbeTimedOut };
static std::atomic<int> g_abort_probe_state{ProbeIdle};
static std::atomic<bool> g_abort_probe_prefill{false};
class DebugPrefillProbeScope {
public:
    DebugPrefillProbeScope() { g_abort_probe_prefill.store(true); }
    ~DebugPrefillProbeScope() { g_abort_probe_prefill.store(false); }
};
#endif

static bool generation_abort_callback(void*) noexcept {
#ifndef NDEBUG
    int armed = ProbeArmed;
    if (g_abort_probe_prefill.load() &&
        g_abort_probe_state.compare_exchange_strong(armed, ProbeEntered)) {
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(8);
        while (!g_generation_abort.should_abort(g_cancel_epoch)) {
            if (std::chrono::steady_clock::now() >= deadline) {
                g_abort_probe_state.store(ProbeTimedOut);
                return g_generation_abort.should_abort(g_cancel_epoch);
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        g_abort_probe_state.store(ProbeReturnedAbort);
        return true;
    }
#endif
    return g_generation_abort.should_abort(g_cancel_epoch);
}

static std::atomic<bool> g_is_loaded{false};
static std::atomic<int> g_active_ctx{0};
static std::atomic<int> g_active_kv_mode{-1};
static llama_model* g_model = nullptr;
static llama_context* g_ctx = nullptr;
static const llama_vocab* g_vocab = nullptr;
static std::vector<llama_token> g_cached_tokens;
static std::string g_last_error;
// Protected by g_llama_mutex, like the loaded model itself.
static bool g_loaded_ara_reason = false;
static std::string g_loaded_model_path;
static jlong g_loaded_model_generation = 0;

static void clear_context_cache_locked(llama_context* ctx, std::vector<llama_token>& cached_tokens) {
    cached_tokens.clear();
    if (ctx != nullptr) {
        llama_memory_t mem = llama_get_memory(ctx);
        if (mem != nullptr) {
            llama_memory_clear(mem, true);
        }
    }
}
static void clear_kv_cache_locked() {
    clear_context_cache_locked(g_ctx, g_cached_tokens);
}
static bool proposal_abort_callback(void* data) noexcept {
    const auto* state = static_cast<const GenerationAbortState*>(data);
    return state != nullptr && state->should_abort(g_cancel_epoch);
}

static void release_llama_state_locked() {
    g_is_loaded.store(false);
    g_loaded_ara_reason = false;
    g_loaded_model_path.clear();
    g_active_ctx.store(0);
    g_active_kv_mode.store(-1);
    if (g_ctx != nullptr) {
        clear_kv_cache_locked();
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_vocab = nullptr;
}

// The Kotlin memory admission explicitly authorizes a maximum FP16 retry
// context. Native must never manufacture an FP16 allocation without it.
struct ContextAttempt { uint32_t context; int kv_mode; };
constexpr std::array<ContextAttempt, 3> context_attempts(
    int requested_ctx, int kv_quant_mode, int fp16_fallback_cap
) noexcept {
    // Kotlin aligns the estimate to llama.cpp's pinned 256-token padding.
    // Reject malformed JNI inputs rather than round an admitted size up.
    if (requested_ctx < 512 || requested_ctx > 262144 || requested_ctx % 256 != 0 ||
        kv_quant_mode < 0 || kv_quant_mode > 2) return {};
    const auto safe_ctx = static_cast<uint32_t>(requested_ctx);
    const auto cap = fp16_fallback_cap >= 512 && fp16_fallback_cap % 256 == 0 &&
        static_cast<uint32_t>(fp16_fallback_cap) <= safe_ctx
        ? static_cast<uint32_t>(fp16_fallback_cap) : 0u;
    std::array<ContextAttempt, 3> attempts{ ContextAttempt{safe_ctx, kv_quant_mode}, {}, {} };
    size_t next = 1;
    if (kv_quant_mode != 0 && cap > 0) attempts[next++] = {cap, 0};
    if (cap >= 2048 && ((kv_quant_mode == 0 && safe_ctx > 2048) ||
                        (kv_quant_mode != 0 && cap > 2048))) {
        attempts[next] = {2048, 0};
    }
    return attempts;
}
static_assert(context_attempts(4096, 2, 0)[1].context == 0);
static_assert(context_attempts(4096, 1, 1024)[1].context == 1024);
static_assert(context_attempts(4096, 1, 1024)[2].context == 0);
static_assert(context_attempts(4096, 2, 4096)[1].context == 4096);
static_assert(context_attempts(4096, 2, 4096)[2].context == 2048);
static_assert(context_attempts(4096, 0, 4096)[1].context == 2048);
static_assert(context_attempts(4096, 0, 0)[1].context == 0);
static_assert(context_attempts(1024, 1, 2048)[1].context == 0);
static_assert(context_attempts(4096, 1, 1500)[1].context == 0);
static_assert(context_attempts(1500, 1, 1024)[0].context == 0);
static_assert(context_attempts(4096, 3, 4096)[0].context == 0);

static bool init_context_with_config_locked(
    int safe_threads,
    int requested_ctx,
    int kv_quant_mode,
    int fp16_fallback_cap
) {

    auto build_params = [&](uint32_t ctx_len, int q_mode) -> llama_context_params {
        llama_context_params p = llama_context_default_params();
        p.n_ctx = ctx_len;
        p.n_batch = 256;
        p.n_ubatch = 256;
        p.n_threads = safe_threads;
        p.n_threads_batch = safe_threads;
        // Pinned llama.cpp supports abort callbacks for CPU decode (including prefill).
        p.abort_callback = generation_abort_callback;
        p.abort_callback_data = nullptr;
        if (q_mode == 2) {
            p.type_k = GGML_TYPE_Q4_0;
            p.type_v = GGML_TYPE_Q4_0;
            p.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
        } else if (q_mode == 1) {
            p.type_k = GGML_TYPE_Q8_0;
            p.type_v = GGML_TYPE_Q8_0;
            p.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
        } else {
            p.type_k = GGML_TYPE_F16;
            p.type_v = GGML_TYPE_F16;
            p.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        }
        return p;
    };

    auto attempts = context_attempts(requested_ctx, kv_quant_mode, fp16_fallback_cap);
    for (const auto& attempt : attempts) {
        if (attempt.context == 0) continue;
        llama_context_params params = build_params(attempt.context, attempt.kv_mode);
        g_ctx = llama_init_from_model(g_model, params);
        if (g_ctx != nullptr &&
            (llama_n_ctx(g_ctx) == 0 || llama_n_ctx(g_ctx) > attempt.context)) {
            LOGE("GGUF context exceeded admitted size (requested_ctx=%u)", attempt.context);
            llama_free(g_ctx);
            g_ctx = nullptr;
        }
        if (g_ctx != nullptr) {
            g_active_kv_mode.store(attempt.kv_mode);
            LOGI("GGUF context initialized (n_ctx=%u, effective_kv_mode=%d)",
                 llama_n_ctx(g_ctx), attempt.kv_mode);
            return true;
        }
        LOGE("GGUF context attempt failed (requested_ctx=%u, kv_mode=%d)",
             attempt.context, attempt.kv_mode);
    }
    return false;
}

static jboolean load_model_internal(
    JNIEnv* env,
    jstring model_path,
    jint threads,
    jint n_ctx,
    jint kv_quant_mode,
    jint fp16_fallback_cap,
    jboolean ara_reason
) {
    if (env == nullptr || model_path == nullptr) {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        g_last_error = "Invalid JNI environment or null model path";
        return JNI_FALSE;
    }

    const char* path_chars = env->GetStringUTFChars(model_path, nullptr);
    if (!path_chars) {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        g_last_error = "Failed to decode UTF-8 model path";
        return JNI_FALSE;
    }
    std::string path_str(path_chars);
    env->ReleaseStringUTFChars(model_path, path_chars);

    if (path_str.empty()) {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        g_last_error = "Model path is empty";
        LOGE("Model path is empty");
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(g_llama_mutex);
    g_last_error.clear();

    if (g_model != nullptr || g_ctx != nullptr) {
        LOGI("Releasing stale llama context/model before loading new model");
        release_llama_state_locked();
    }

    FILE* fp = std::fopen(path_str.c_str(), "rb");
    if (fp == nullptr) {
        g_last_error = "Cannot open model file '" + path_str + "': " + std::strerror(errno);
        LOGE("%s", g_last_error.c_str());
        return JNI_FALSE;
    }
    std::fclose(fp);

    llama_backend_init();

    llama_model_params model_params = llama_model_default_params();
    g_model = llama_model_load_from_file(path_str.c_str(), model_params);

    if (g_model == nullptr) {
        g_last_error = "llama_model_load_from_file failed for '" + path_str + "' (corrupt GGUF or unsupported quant/architecture)";
        LOGE("%s", g_last_error.c_str());
        g_vocab = nullptr;
        return JNI_FALSE;
    }
    g_vocab = llama_model_get_vocab(g_model);
    if (g_vocab == nullptr) {
        g_last_error = "llama_model_get_vocab returned null for '" + path_str + "'";
        LOGE("%s", g_last_error.c_str());
        release_llama_state_locked();
        return JNI_FALSE;
    }

    int hw_threads = static_cast<int>(std::thread::hardware_concurrency());
    if (hw_threads <= 0) {
        hw_threads = 4;
    }
    int max_threads = std::max(1, std::min(6, hw_threads - 2));
    int req_threads = threads > 0 ? threads : max_threads;
    int safe_threads = std::clamp(req_threads, 1, max_threads);

    if (!init_context_with_config_locked(safe_threads, n_ctx, kv_quant_mode, fp16_fallback_cap)) {
        g_last_error = "llama_init_from_model failed (n_ctx=" + std::to_string(n_ctx) + ", n_batch=256, n_threads=" + std::to_string(safe_threads) + ", insufficient RAM)";
        LOGE("%s", g_last_error.c_str());
        release_llama_state_locked();
        return JNI_FALSE;
    }

    const uint32_t loaded_ctx = llama_n_ctx(g_ctx);
    g_active_ctx.store(static_cast<int>(loaded_ctx));
    g_loaded_ara_reason = ara_reason == JNI_TRUE;
    g_loaded_model_path = path_str;
    ++g_loaded_model_generation;
    g_is_loaded.store(true);
    LOGI("Model loaded successfully (n_ctx=%u, n_batch=256, n_threads=%d, requested_kv_mode=%d, effective_kv_mode=%d)",
         loaded_ctx, safe_threads, kv_quant_mode, g_active_kv_mode.load());
    return JNI_TRUE;
}


#ifndef NDEBUG
// Disposable synthetic instrumentation only. No state bytes leave native
// memory or survive explicit fixture retirement; no legacy debug-probe
// state is changed by this observer. Not part of release JNI.
struct ProposalFixtureSnapshot {
    llama_context* ctx = nullptr;
    llama_model* model = nullptr;
    const llama_vocab* vocab = nullptr;
    jlong generation = 0;
    int context = 0;
    int kv_mode = -1;
    int probe = ProbeIdle;
    bool probe_prefill = false;
    llama_pos min_pos = -1;
    llama_pos max_pos = -1;
    std::string path;
    std::string error;
    std::vector<llama_token> tokens;
    std::vector<uint8_t> memory;
};
static constexpr size_t PROPOSAL_FIXTURE_MAX_STATE = 128ULL * 1024ULL * 1024ULL;
static std::unique_ptr<ProposalFixtureSnapshot> g_proposal_fixture_snapshot;
static std::atomic<uint64_t> g_proposal_fixture_active_epoch{0};
static std::atomic<uint64_t> g_proposal_fixture_stop_overlap_epoch{0};

static bool proposal_fixture_memory_locked(std::vector<uint8_t>& bytes) {
    if (g_ctx == nullptr || llama_get_memory(g_ctx) == nullptr) return false;
    const size_t size = llama_state_get_size(g_ctx);
    if (size == 0 || size > PROPOSAL_FIXTURE_MAX_STATE) return false;
    bytes.resize(size);
    return llama_state_get_data(g_ctx, bytes.data(), bytes.size()) == bytes.size();
}

static bool proposal_fixture_identity_locked(const ProposalFixtureSnapshot& snap) {
    return g_is_loaded.load() && !g_loaded_ara_reason && g_ctx != nullptr &&
        g_model != nullptr && g_vocab != nullptr && g_ctx == snap.ctx &&
        g_model == snap.model && g_vocab == snap.vocab && g_loaded_model_path == snap.path &&
        g_loaded_model_generation == snap.generation && g_active_ctx.load() == snap.context &&
        llama_n_ctx(g_ctx) == static_cast<uint32_t>(snap.context) &&
        g_active_kv_mode.load() == snap.kv_mode;
}

class ProposalFixtureActiveScope {
    bool armed_;
public:
    explicit ProposalFixtureActiveScope(jlong epoch) :
        armed_(g_proposal_fixture_snapshot != nullptr &&
            proposal_fixture_identity_locked(*g_proposal_fixture_snapshot)) {
        if (armed_) g_proposal_fixture_active_epoch.store(static_cast<uint64_t>(epoch));
    }
    ~ProposalFixtureActiveScope() {
        if (armed_) g_proposal_fixture_active_epoch.store(0);
    }
    ProposalFixtureActiveScope(const ProposalFixtureActiveScope&) = delete;
    ProposalFixtureActiveScope& operator=(const ProposalFixtureActiveScope&) = delete;
};
#endif

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeLoadClassifiedModel(
    JNIEnv* env,
    jobject /* this */,
    jstring model_path,
    jint threads,
    jint n_ctx,
    jint kv_quant_mode,
    jint fp16_fallback_cap,
    jboolean ara_reason
) {
    return load_model_internal(env, model_path, threads, n_ctx, kv_quant_mode, fp16_fallback_cap, ara_reason);
}

JNIEXPORT jint JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetModelTrainCtx(
    JNIEnv* /* env */,
    jobject /* this */
) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_model == nullptr) return 0;
    return static_cast<jint>(llama_model_n_ctx_train(g_model));
}

JNIEXPORT jint JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetActiveCtx(
    JNIEnv* /* env */,
    jobject /* this */
) {
    return static_cast<jint>(g_active_ctx.load());
}

JNIEXPORT jint JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetActiveKvMode(
    JNIEnv* /* env */,
    jobject /* this */
) {
    return static_cast<jint>(g_active_kv_mode.load());
}

JNIEXPORT jstring JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetLastError(
    JNIEnv* env,
    jobject /* this */
) {
    if (env == nullptr) return nullptr;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetChatTemplate(
    JNIEnv* env,
    jobject /* this */
) {
    if (env == nullptr) return nullptr;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_model == nullptr) return env->NewStringUTF("");
    const char* tmpl = llama_model_chat_template(g_model, nullptr);
    return env->NewStringUTF(tmpl != nullptr ? tmpl : "");
}

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeIsLoaded(
    JNIEnv* /* env */,
    jobject /* this */
) {
    return g_is_loaded.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetCancellationEpoch(
    JNIEnv* /* env */,
    jobject /* this */
) {
    return static_cast<jlong>(g_cancel_epoch.load());
}

JNIEXPORT void JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeCancelGeneration(
    JNIEnv* /* env */,
    jobject /* this */
) {
#ifndef NDEBUG
    // A conservative fixture-only receipt: the same private invocation
    // epoch was observed active on both sides of the actual cancellation
    // increment, and that increment invalidated exactly its epoch.
    // This does not claim that a backend abort callback ran.
    const uint64_t active_before = g_proposal_fixture_active_epoch.load();
    const uint64_t previous_epoch = g_cancel_epoch.fetch_add(1);
    const uint64_t active_after = g_proposal_fixture_active_epoch.load();
    if (active_before != 0 && active_before == active_after && active_before == previous_epoch) {
        uint64_t unset = 0;
        g_proposal_fixture_stop_overlap_epoch.compare_exchange_strong(unset, previous_epoch);
    }
#else
    g_cancel_epoch.fetch_add(1);
#endif
    LOGI("nativeCancelGeneration requested");
}

#ifndef NDEBUG
JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeVerifyAbortStateForTest(
    JNIEnv*, jobject
) {
    GenerationAbortState state;
    std::atomic<uint64_t> epoch{7};
    if (state.active() || state.should_abort(epoch)) return JNI_FALSE;
    {
        GenerationAbortState::Scope scope(state, 7);
        if (!state.active() || state.should_abort(epoch)) return JNI_FALSE;
        epoch.fetch_add(1);
        if (!state.should_abort(epoch)) return JNI_FALSE;
    }
    if (state.active() || state.should_abort(epoch)) return JNI_FALSE;
    {
        GenerationAbortState::Scope fresh(state, epoch.load());
        if (state.should_abort(epoch)) return JNI_FALSE;
    }
    {
        // Stop before scope activation must not be missed.
        GenerationAbortState::Scope stale(state, 7);
        if (!state.should_abort(epoch)) return JNI_FALSE;
    }
    try {
        GenerationAbortState::Scope unwind(state, epoch.load());
        throw 1; // Verify retirement on exceptional return, independently of JNI.
    } catch (int) {
        if (state.active() || state.should_abort(epoch)) return JNI_FALSE;
    }
    return !state.active() && !state.should_abort(epoch) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeArmPrefillAbortProbeForTest(
    JNIEnv*, jobject
) {
    int idle = ProbeIdle;
    return !g_generation_abort.active() && g_is_loaded.load() &&
        g_abort_probe_state.compare_exchange_strong(idle, ProbeArmed) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativePrefillAbortProbeStateForTest(
    JNIEnv*, jobject
) {
    return static_cast<jint>(g_abort_probe_state.load());
}

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeResetPrefillAbortProbeForTest(
    JNIEnv*, jobject
) {
    if (g_generation_abort.active()) return JNI_FALSE;
    g_abort_probe_state.store(ProbeIdle);
    return JNI_TRUE;
}
#endif

JNIEXPORT void JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeUnload(
    JNIEnv* /* env */,
    jobject /* this */
) {
    g_cancel_epoch.fetch_add(1);
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    release_llama_state_locked();
    llama_backend_free();
    LOGI("Model unloaded successfully");
}

static jbyteArray to_jbyte_array(JNIEnv* env, const std::string& str) {
    if (env == nullptr) return nullptr;
    const jsize len = static_cast<jsize>(str.size());
    jbyteArray arr = env->NewByteArray(len);
    if (arr != nullptr && len > 0) {
        env->SetByteArrayRegion(arr, 0, len, reinterpret_cast<const jbyte*>(str.data()));
    }
    return arr;
}

static std::string extract_complete_utf8_prefix(std::string& pending) {
    size_t i = 0;
    size_t valid_end = 0;
    const size_t n = pending.size();
    while (i < n) {
        const unsigned char b = static_cast<unsigned char>(pending[i]);
        size_t seq_len = 1;
        if ((b & 0x80) == 0x00) {
            seq_len = 1;
        } else if ((b & 0xE0) == 0xC0) {
            seq_len = 2;
        } else if ((b & 0xF0) == 0xE0) {
            seq_len = 3;
        } else if ((b & 0xF8) == 0xF0) {
            seq_len = 4;
        } else {
            // Invalid leading or orphan continuation byte: advance past it safely
            i += 1;
            valid_end = i;
            continue;
        }

        if (i + seq_len > n) {
            // Incomplete multi-byte UTF-8 sequence at end of buffer; keep in pending
            break;
        }

        bool valid_cont = true;
        for (size_t j = 1; j < seq_len; ++j) {
            if ((static_cast<unsigned char>(pending[i + j]) & 0xC0) != 0x80) {
                valid_cont = false;
                break;
            }
        }

        if (valid_cont) {
            i += seq_len;
            valid_end = i;
        } else {
            i += 1;
            valid_end = i;
        }
    }

    if (valid_end == 0) {
        return "";
    }
    std::string ready = pending.substr(0, valid_end);
    pending.erase(0, valid_end);
    return ready;
}

enum class PromptOverflowPolicy { LEGACY_MIDDLE_SPLICE, REJECT_CHAT_OVERFLOW };

static std::string run_generation_with_context_locked(
    JNIEnv* env,
    const std::string& prompt_text,
    const std::string& grammar_str,
    int max_tokens,
    jlong expected_cancel_epoch,
    bool stop_on_json,
    jobject callback,
    float temperature,
    PromptOverflowPolicy overflow_policy,
    llama_context* context,
    std::vector<llama_token>& cached_tokens,
    std::string& last_error,
    GenerationAbortState& abort_state,
    bool strict_proposal
) {
    try {
        const auto cancelled = [expected_cancel_epoch]() {
            return g_cancel_epoch.load() != static_cast<uint64_t>(expected_cancel_epoch);
        };
        // Stop may win before JNI entry or while waiting for the native model lock.
        // Do not touch the previous valid KV state on a rejected admission.
        if (cancelled()) {
#ifndef NDEBUG
            LOGI("Generation rejected before entry: cancellation epoch changed");
#endif
            return "{\"error\":\"Generation cancelled\"}";
        }
#ifndef NDEBUG
        const auto json_trace_start = std::chrono::steady_clock::now();
        const auto trace_json_stage = [&](const char* stage) {
            if (!stop_on_json) return;
            const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - json_trace_start).count();
            // Diagnostic metadata only: never emit prompt, tokens, or generated content.
            LOGI("JSON timing: %s elapsed_ms=%lld", stage, static_cast<long long>(elapsed));
        };
#else
        const auto trace_json_stage = [](const char*) {};
#endif
        // Both JSON and streaming callers hold g_llama_mutex for this scope.
        // A Stop racing admission is observed by the first CPU callback or the
        // existing before/after-decode epoch checks. No model-load cancellation.
        GenerationAbortState::Scope abort_scope(abort_state, static_cast<uint64_t>(expected_cancel_epoch));
        trace_json_stage("entered");

        if (g_model == nullptr || context == nullptr || g_vocab == nullptr) {
            return "{\"error\":\"Model not loaded\"}";
        }

        if (prompt_text.empty()) {
            return "{\"error\":\"Empty prompt\"}";
        }

        const uint32_t n_ctx = llama_n_ctx(context);
        if (n_ctx < 128) {
            return "{\"error\":\"Invalid context window size\"}";
        }

        int n_tokens = -llama_tokenize(
            g_vocab,
            prompt_text.c_str(),
            static_cast<int32_t>(prompt_text.length()),
            nullptr,
            0,
            true,
            true
        );
        if (n_tokens <= 0) {
            return "{\"error\":\"Failed to calculate prompt token count\"}";
        }

        // Chat serializes role and attachment boundaries; never splice middle
        // tokens or silently lose those boundaries. Reject before allocating
        // token storage or changing the previous KV prefix. The existing
        // Agent JSON and legacy stream paths retain their prior behavior.
        const int max_prompt_tokens = static_cast<int>(n_ctx) - 64;
        if (overflow_policy == PromptOverflowPolicy::REJECT_CHAT_OVERFLOW &&
            n_tokens > max_prompt_tokens) {
            if (cancelled()) return "{\"error\":\"Generation cancelled\"}";
            return "{\"error\":\"CHAT_CONTEXT_OVERFLOW\"}";
        }

        std::vector<llama_token> prompt_tokens(static_cast<size_t>(n_tokens));
        if (llama_tokenize(
                g_vocab,
                prompt_text.c_str(),
                static_cast<int32_t>(prompt_text.length()),
                prompt_tokens.data(),
                static_cast<int32_t>(prompt_tokens.size()),
                true,
                true) < 0) {
            return "{\"error\":\"Prompt tokenization failed\"}";
        }

        // Preserve legacy truncation only for existing non-Chat callers.
        if (overflow_policy == PromptOverflowPolicy::LEGACY_MIDDLE_SPLICE &&
            static_cast<int>(prompt_tokens.size()) >= max_prompt_tokens) {
            const int target_tokens = std::max(64, max_prompt_tokens - 1);
            const int head_keep = std::min(192, target_tokens / 3);
            const int tail_keep = target_tokens - head_keep;
            std::vector<llama_token> truncated;
            truncated.reserve(static_cast<size_t>(target_tokens));
            truncated.insert(truncated.end(), prompt_tokens.begin(), prompt_tokens.begin() + head_keep);
            truncated.insert(truncated.end(), prompt_tokens.end() - tail_keep, prompt_tokens.end());
            LOGI("Truncated prompt from %zu to %zu tokens (n_ctx=%u)", prompt_tokens.size(), truncated.size(), n_ctx);
            prompt_tokens.swap(truncated);
            n_tokens = static_cast<int>(prompt_tokens.size());
        }

        if (cancelled()) return "{\"error\":\"Generation cancelled\"}";

        // Prompt prefix / KV cache reuse: preserve longest common token prefix across turns
        size_t common_prefix = 0;
        const size_t max_match = std::min(cached_tokens.size(), prompt_tokens.size());
        while (common_prefix < max_match && cached_tokens[common_prefix] == prompt_tokens[common_prefix]) {
            ++common_prefix;
        }
        // Keep at least 1 token to decode so logits are computed for the final prompt position
        if (common_prefix == prompt_tokens.size() && common_prefix > 0) {
            --common_prefix;
        }
        if (common_prefix == 0) {
            clear_context_cache_locked(context, cached_tokens);
        } else if (common_prefix < cached_tokens.size()) {
            llama_memory_t mem = llama_get_memory(context);
            if (mem == nullptr || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_prefix), -1)) {
                clear_context_cache_locked(context, cached_tokens);
                common_prefix = 0;
            }
        }
        if (common_prefix > 0) {
            LOGI("KV prefix reuse: %zu/%d tokens cached", common_prefix, n_tokens);
        }

        const int requested_limit = max_tokens > 0 ? max_tokens : 384;
        const int remainincontext = static_cast<int>(n_ctx) - n_tokens;
        const int limit = std::min(requested_limit, std::max(1, remainincontext));

        trace_json_stage("prefill_started");
        // Prefill only the uncached suffix in chunks <= n_batch
        const uint32_t ctx_batch = llama_n_batch(context);
        const int chunk_size = static_cast<int>(std::min<uint32_t>(ctx_batch > 0 ? ctx_batch : 256, 256));
        for (int offset = static_cast<int>(common_prefix); offset < n_tokens; offset += chunk_size) {
            if (cancelled()) {
                clear_context_cache_locked(context, cached_tokens);
                return "{\"error\":\"Generation cancelled\"}";
            }
            const int cur_eval = std::min(chunk_size, n_tokens - offset);
            llama_batch batch = llama_batch_init(cur_eval, 0, 1);
            if (batch.token == nullptr || batch.pos == nullptr || batch.n_seq_id == nullptr ||
                batch.seq_id == nullptr || batch.logits == nullptr) {
                llama_batch_free(batch);
                clear_context_cache_locked(context, cached_tokens);
                return "{\"error\":\"Failed to allocate prompt batch\"}";
            }

            for (int i = 0; i < cur_eval; ++i) {
                const int tok_idx = offset + i;
                batch.token[i] = prompt_tokens[static_cast<size_t>(tok_idx)];
                batch.pos[i] = static_cast<llama_pos>(tok_idx);
                batch.n_seq_id[i] = 1;
                if (batch.seq_id[i] != nullptr) {
                    batch.seq_id[i][0] = 0;
                }
                batch.logits[i] = (tok_idx == n_tokens - 1) ? 1 : 0;
            }
            batch.n_tokens = static_cast<int32_t>(cur_eval);

            int decode_res;
            {
#ifndef NDEBUG
                if (!strict_proposal) {
                    DebugPrefillProbeScope probe_scope;
                    decode_res = llama_decode(context, batch);
                } else {
                    decode_res = llama_decode(context, batch);
                }
#else
                decode_res = llama_decode(context, batch);
#endif
            }
#ifndef NDEBUG
            // The pinned API returns 2 on an aborted CPU graph. Require this
            // direct result in the opt-in fixture, not merely callback entry.
            if (!strict_proposal && decode_res == 2) {
                int returned = ProbeReturnedAbort;
                g_abort_probe_state.compare_exchange_strong(returned, ProbeDecodeAborted);
            }
#endif
            llama_batch_free(batch);
            if (decode_res != 0) {
                // Abort/fatal decode may leave partially processed ubatches.
                clear_context_cache_locked(context, cached_tokens);
                if (cancelled()) {
                    trace_json_stage("cancelled");
                    return "{\"error\":\"Generation cancelled\"}";
                }
                return "{\"error\":\"Prompt decode failed\"}";
            }
            if (cancelled()) {
                clear_context_cache_locked(context, cached_tokens);
                return "{\"error\":\"Generation cancelled\"}";
            }
        }

        trace_json_stage("prefill_finished");
        cached_tokens = prompt_tokens;
        auto sparams = llama_sampler_chain_default_params();
        // llama_sampler_sample() accepts its selected token internally.
        // Own the chain across every return and exception (including grammar).
        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler_owner(
            llama_sampler_chain_init(sparams), &llama_sampler_free);
        llama_sampler* smpl = sampler_owner.get();
        if (smpl == nullptr) {
            clear_context_cache_locked(context, cached_tokens);
            return "{\"error\":\"Failed to initialize sampler chain\"}";
        }

        llama_sampler* penalty_smpl = llama_sampler_init_penalties(
            llama_vocab_n_tokens(g_vocab),
            64,
            1.12f,
            0.0f,
            0.0f
        );
        if (penalty_smpl != nullptr) {
            llama_sampler_chain_add(smpl, penalty_smpl);
        }

        // Mask invalid grammar candidates before destructive top-k/top-p
        // filtering; otherwise a valid token can be removed before masking.
        if (!grammar_str.empty() && grammar_str != "NO_THINK") {
            llama_sampler* grammar_smpl = llama_sampler_init_grammar(g_vocab, grammar_str.c_str(), "root");
            if (grammar_smpl == nullptr) {
                clear_context_cache_locked(context, cached_tokens);
                return "{\"error\":\"Grammar initialization failed\"}";
            }
            llama_sampler_chain_add(smpl, grammar_smpl);
        }

        llama_sampler* top_k_smpl = llama_sampler_init_top_k(40);
        if (top_k_smpl != nullptr) {
            llama_sampler_chain_add(smpl, top_k_smpl);
        }

        llama_sampler* top_p_smpl = llama_sampler_init_top_p(0.90f, 1);
        if (top_p_smpl != nullptr) {
            llama_sampler_chain_add(smpl, top_p_smpl);
        }

        const float effective_temp = (temperature >= 0.0f)
            ? std::clamp(temperature, 0.0f, 2.0f)
            : (stop_on_json ? 0.15f : 0.70f);
        llama_sampler* temp_smpl = llama_sampler_init_temp(effective_temp);
        if (temp_smpl != nullptr) {
            llama_sampler_chain_add(smpl, temp_smpl);
        }

        llama_sampler* dist_smpl = llama_sampler_init_dist(LLAMA_DEFAULT_SEED);
        if (dist_smpl != nullptr) {
            llama_sampler_chain_add(smpl, dist_smpl);
        } else {
            clear_context_cache_locked(context, cached_tokens);
            return "{\"error\":\"Failed to initialize dist sampler\"}";
        }

        jmethodID on_token_bytes_mid = nullptr;
        if (callback != nullptr && env != nullptr) {
            jclass cb_cls = env->GetObjectClass(callback);
            if (cb_cls != nullptr) {
                on_token_bytes_mid = env->GetMethodID(cb_cls, "onTokenBytes", "([B)V");
                env->DeleteLocalRef(cb_cls);
            }
        }

        auto emit_token_bytes = [&](const std::string& bytes) {
            if (on_token_bytes_mid == nullptr || bytes.empty() || env == nullptr || callback == nullptr) {
                return;
            }
            if (env->PushLocalFrame(8) == 0) {
                jbyteArray arr = to_jbyte_array(env, bytes);
                if (arr != nullptr) {
                    env->CallVoidMethod(callback, on_token_bytes_mid, arr);
                }
                env->PopLocalFrame(nullptr);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
            }
        };

        std::string output_str;
        std::string utf8_pending;
        bool saw_open_brace = false;
        bool in_string = false;
        bool escape_next = false;
        int brace_depth = 0;
        const size_t prompt_last_non_ws = prompt_text.find_last_not_of(" \t\r\n");
        const bool prefill_open_brace =
            (prompt_last_non_ws != std::string::npos && prompt_text[prompt_last_non_ws] == '{');
        if (stop_on_json && prefill_open_brace) {
            saw_open_brace = true;
            brace_depth = 1;
        }
        size_t scan_idx = 0;
        bool passed_think = false;
        bool was_cancelled = false;
        bool proposal_eog = false;

        for (int i = 0; i < limit; ++i) {
            if (cancelled()) {
                was_cancelled = true;
                break;
            }
            const llama_pos next_pos = static_cast<llama_pos>(n_tokens + i);
            if (static_cast<uint32_t>(next_pos) >= n_ctx) {
                break;
            }

            // v1.1.1 sample-and-accept already advances all chain samplers.
            // A second accept can advance grammar state past the sampled token.
            llama_token new_token = llama_sampler_sample(smpl, context, -1);
            if (i == 0) trace_json_stage("first_token_sampled");

            if (llama_vocab_is_eog(g_vocab, new_token)) {
                proposal_eog = true;
                break;
            }

            char piece_buf[256];
            int n_piece = llama_token_to_piece(g_vocab, new_token, piece_buf, sizeof(piece_buf), 0, true);
            std::string piece;
            if (strict_proposal &&
                (n_piece <= 0 || n_piece > static_cast<int>(sizeof(piece_buf)) ||
                 output_str.size() + static_cast<size_t>(n_piece) > 128 ||
                 std::any_of(piece_buf, piece_buf + n_piece, [](unsigned char ch) {
                     return ch < 32 || ch > 126;
                 }))) {
                clear_context_cache_locked(context, cached_tokens);
                return "{\"error\":\"Proposal output invalid\"}";
            }
            if (n_piece > 0 && n_piece <= static_cast<int>(sizeof(piece_buf))) {
                piece.assign(piece_buf, static_cast<size_t>(n_piece));
                output_str.append(piece);
            }

            const size_t im_end_pos = output_str.find("<|im_end|>");
            if (im_end_pos != std::string::npos) {
                if (strict_proposal) return "{\"error\":\"Proposal output invalid\"}";
                output_str.resize(im_end_pos);
                break;
            }
            const size_t eot_pos = output_str.find("<|endoftext|>");
            if (eot_pos != std::string::npos) {
                if (strict_proposal) return "{\"error\":\"Proposal output invalid\"}";
                output_str.resize(eot_pos);
                break;
            }

            if (on_token_bytes_mid != nullptr && !piece.empty()) {
                utf8_pending.append(piece);
                std::string ready = extract_complete_utf8_prefix(utf8_pending);
                if (!ready.empty()) {
                    emit_token_bytes(ready);
                }
            }

            if (stop_on_json) {
                const size_t first_non_ws = output_str.find_first_not_of(" \t\r\n");
                const bool starts_with_think =
                    (first_non_ws != std::string::npos && output_str.compare(first_non_ws, 7, "<think>") == 0);
                const size_t think_end_pos =
                    starts_with_think ? output_str.find("</think>", first_non_ws + 7) : std::string::npos;

                if (starts_with_think && think_end_pos == std::string::npos && (i + 1) > 96) {
                    LOGI("Hard <think> budget guard triggered at token %d", i + 1);
                    break;
                }

                if (starts_with_think && think_end_pos != std::string::npos && !passed_think) {
                    passed_think = true;
                    scan_idx = think_end_pos + 8;
                    saw_open_brace = false;
                    in_string = false;
                    escape_next = false;
                    brace_depth = 0;
                }

                bool json_complete = false;
                if (!starts_with_think || passed_think) {
                    while (scan_idx < output_str.size()) {
                        const char ch = output_str[scan_idx];
                        if (escape_next) {
                            escape_next = false;
                        } else if (in_string) {
                            if (ch == '\\') {
                                escape_next = true;
                            } else if (ch == '"') {
                                in_string = false;
                            }
                        } else {
                            if (ch == '"') {
                                in_string = true;
                            } else if (ch == '{') {
                                saw_open_brace = true;
                                ++brace_depth;
                            } else if (ch == '}') {
                                if (saw_open_brace) {
                                    --brace_depth;
                                    if (brace_depth <= 0) {
                                        output_str.resize(scan_idx + 1);
                                        json_complete = true;
                                        break;
                                    }
                                }
                            }
                        }
                        ++scan_idx;
                    }
                }
                if (json_complete) {
                    trace_json_stage("json_closed");
                    break;
                }
            }

            llama_batch gen_batch = llama_batch_init(1, 0, 1);
            if (gen_batch.token == nullptr || gen_batch.pos == nullptr || gen_batch.n_seq_id == nullptr ||
                gen_batch.seq_id == nullptr || gen_batch.seq_id[0] == nullptr || gen_batch.logits == nullptr) {
                llama_batch_free(gen_batch);
                clear_context_cache_locked(context, cached_tokens);
                if (cancelled()) {
                    trace_json_stage("cancelled");
                    return "{\"error\":\"Generation cancelled\"}";
                }
                return "{\"error\":\"Failed to allocate token batch\"}";
            }
            gen_batch.token[0] = new_token;
            gen_batch.pos[0] = next_pos;
            gen_batch.n_seq_id[0] = 1;
            gen_batch.seq_id[0][0] = 0;
            gen_batch.logits[0] = 1;
            gen_batch.n_tokens = 1;

            if (cancelled()) {
                llama_batch_free(gen_batch);
                was_cancelled = true;
                break;
            }

            int decode_res = llama_decode(context, gen_batch);
            llama_batch_free(gen_batch);
            if (decode_res != 0) {
                LOGE("llama_decode failed during token generation (code=%d)", decode_res);
                clear_context_cache_locked(context, cached_tokens);
                // Never return partially decoded content as a successful action or
                // completed stream. Stop retains precedence when its epoch changed.
                if (cancelled()) {
                    trace_json_stage("cancelled");
                    return "{\"error\":\"Generation cancelled\"}";
                }
                return "{\"error\":\"Token decode failed\"}";
            }
            cached_tokens.push_back(new_token);
        }

        // Cancellation can race the final JSON closure, token or decode.
        // Never publish a successful terminal result for a cancelled epoch.
        was_cancelled = was_cancelled || cancelled();
        if (!was_cancelled && !utf8_pending.empty()) {
            emit_token_bytes(utf8_pending);
            utf8_pending.clear();
        }

        trace_json_stage(was_cancelled ? "cancelled" : "loop_finished");
        if (was_cancelled || cancelled()) {
            clear_context_cache_locked(context, cached_tokens);
            return "{\"error\":\"Generation cancelled\"}";
        }
        if (strict_proposal && (!proposal_eog || output_str.empty())) {
            clear_context_cache_locked(context, cached_tokens);
            return "{\"error\":\"Proposal output incomplete\"}";
        }
        return output_str;
    } catch (const std::exception&) {
        // Exceptions from grammars/samplers may contain generated text or token
        // pieces. Keep errors valid JSON and metadata-only.
        last_error = "Native generation exception";
        LOGE("%s", last_error.c_str());
        clear_context_cache_locked(context, cached_tokens);
        return "{\"error\":\"Native generation exception\"}";
    } catch (...) {
        last_error = "Unknown native C++ exception";
        LOGE("%s", last_error.c_str());
        clear_context_cache_locked(context, cached_tokens);
        return "{\"error\":\"Unknown native C++ exception\"}";
    }
}

// Existing callers use the same context/cache/error and abort state as before.
static std::string run_generation_locked(
    JNIEnv* env, const std::string& prompt_text, const std::string& grammar_str,
    int max_tokens, jlong expected_cancel_epoch, bool stop_on_json, jobject callback,
    float temperature = -1.0f,
    PromptOverflowPolicy overflow_policy = PromptOverflowPolicy::LEGACY_MIDDLE_SPLICE
) {
    return run_generation_with_context_locked(env, prompt_text, grammar_str, max_tokens,
        expected_cancel_epoch, stop_on_json, callback, temperature, overflow_policy,
        g_ctx, g_cached_tokens, g_last_error, g_generation_abort, false);
}

JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateJsonAtEpoch(
    JNIEnv* env,
    jobject /* this */,
    jstring prompt,
    jstring grammar_text,
    jint max_tokens,
    jlong expected_cancel_epoch
) {
    if (env == nullptr) {
        return nullptr;
    }
    if (prompt == nullptr) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }

    const char* prompt_str = env->GetStringUTFChars(prompt, nullptr);
    if (!prompt_str) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }
    std::string prompt_text(prompt_str);
    env->ReleaseStringUTFChars(prompt, prompt_str);

    std::string grammar_str;
    if (grammar_text != nullptr) {
        const char* g_chars = env->GetStringUTFChars(grammar_text, nullptr);
        if (g_chars != nullptr) {
            grammar_str.assign(g_chars);
            env->ReleaseStringUTFChars(grammar_text, g_chars);
        }
    }

    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_loaded_ara_reason) {
        return to_jbyte_array(env, "{\"error\":\"Ara-Reason is Chat only. Select another model for Agent.\"}");
    }
    std::string result = run_generation_locked(env, prompt_text, grammar_str, max_tokens, expected_cancel_epoch, true, nullptr);
    return to_jbyte_array(env, result);
}

JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateStreamAtEpoch(
    JNIEnv* env,
    jobject /* this */,
    jstring prompt,
    jstring grammar_text,
    jint max_tokens,
    jobject callback,
    jlong expected_cancel_epoch
) {
    if (env == nullptr) {
        return nullptr;
    }
    if (prompt == nullptr) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }

    const char* prompt_str = env->GetStringUTFChars(prompt, nullptr);
    if (!prompt_str) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }
    std::string prompt_text(prompt_str);
    env->ReleaseStringUTFChars(prompt, prompt_str);

    std::string grammar_str;
    if (grammar_text != nullptr) {
        const char* g_chars = env->GetStringUTFChars(grammar_text, nullptr);
        if (g_chars != nullptr) {
            grammar_str.assign(g_chars);
            env->ReleaseStringUTFChars(grammar_text, g_chars);
        }
    }

    std::lock_guard<std::mutex> lock(g_llama_mutex);
    std::string result = run_generation_locked(env, prompt_text, grammar_str, max_tokens, expected_cancel_epoch, false, callback, -1.0f);
    return to_jbyte_array(env, result);
}

JNIEXPORT jlong JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGetLoadedModelGeneration(
    JNIEnv* env, jobject /* this */, jstring expected_model_path
) {
    if (env == nullptr || expected_model_path == nullptr) return 0;
    const char* path = env->GetStringUTFChars(expected_model_path, nullptr);
    if (path == nullptr) return 0;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    const bool matches = g_model != nullptr && g_loaded_model_path == path;
    env->ReleaseStringUTFChars(expected_model_path, path);
    return matches ? g_loaded_model_generation : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateStreamWithTempAtEpoch(
    JNIEnv* env,
    jobject /* this */,
    jstring prompt,
    jstring grammar_text,
    jint max_tokens,
    jfloat temperature,
    jint ara_reason_mode,
    jstring expected_model_path,
    jlong expected_model_generation,
    jobject callback,
    jlong expected_cancel_epoch
) {
    if (env == nullptr) {
        return nullptr;
    }
    if (prompt == nullptr) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }

    const char* prompt_str = env->GetStringUTFChars(prompt, nullptr);
    if (!prompt_str) {
        return to_jbyte_array(env, "{\"error\":\"Invalid prompt\"}");
    }
    std::string prompt_text(prompt_str);
    env->ReleaseStringUTFChars(prompt, prompt_str);

    std::string grammar_str;
    if (grammar_text != nullptr) {
        const char* g_chars = env->GetStringUTFChars(grammar_text, nullptr);
        if (g_chars != nullptr) {
            grammar_str.assign(g_chars);
            env->ReleaseStringUTFChars(grammar_text, g_chars);
        }
    }

    std::lock_guard<std::mutex> lock(g_llama_mutex);
    // Bind the prompt to the exact native load observed before formatting.
    if (expected_model_path != nullptr) {
        const char* path = env->GetStringUTFChars(expected_model_path, nullptr);
        if (path == nullptr) return nullptr;
        const bool matches = g_model != nullptr && g_loaded_model_path == path &&
                             expected_model_generation > 0 && g_loaded_model_generation == expected_model_generation;
        env->ReleaseStringUTFChars(expected_model_path, path);
        if (!matches) {
            return to_jbyte_array(env, "{\"error\":\"The local chat model changed. Retry the message.\"}");
        }
    }
    // -1: caller has no model-specific formatting; otherwise require the expected profile.
    if (g_model != nullptr && ara_reason_mode >= 0 && g_loaded_ara_reason != (ara_reason_mode == 1)) {
        return to_jbyte_array(env, "{\"error\":\"The local chat model changed. Retry the message.\"}");
    }
    std::string result = run_generation_locked(env, prompt_text, grammar_str, max_tokens, expected_cancel_epoch, false, callback, temperature,
                                               PromptOverflowPolicy::REJECT_CHAT_OVERFLOW);
    return to_jbyte_array(env, result);
}


#ifndef NDEBUG
JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeProposalFixtureCaptureChatStateForTest(
    JNIEnv* env, jobject /* this */, jstring model_path, jlong generation, jint expected_context
) {
    if (env == nullptr || model_path == nullptr || generation <= 0 || expected_context != 1024 ||
        env->GetStringUTFLength(model_path) <= 0 || env->GetStringUTFLength(model_path) > 4096)
        return JNI_FALSE;
    try {
        const char* path_chars = env->GetStringUTFChars(model_path, nullptr);
        if (path_chars == nullptr) return JNI_FALSE;
        std::string path;
        try { path.assign(path_chars); }
        catch (...) { env->ReleaseStringUTFChars(model_path, path_chars); throw; }
        env->ReleaseStringUTFChars(model_path, path_chars);
        const std::string suffix = "/files/ci-native-proposal-fixture.gguf";
        if (path.size() < suffix.size() || path.compare(path.size() - suffix.size(), suffix.size(), suffix) != 0)
            return JNI_FALSE;
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        if (g_proposal_fixture_snapshot != nullptr || g_proposal_fixture_active_epoch.load() != 0 ||
            g_proposal_fixture_stop_overlap_epoch.load() != 0 || !g_is_loaded.load() || g_loaded_ara_reason || g_ctx == nullptr || g_model == nullptr ||
            g_vocab == nullptr || g_loaded_model_generation != generation || g_loaded_model_path != path ||
            g_active_ctx.load() != expected_context || llama_n_ctx(g_ctx) != static_cast<uint32_t>(expected_context) ||
            g_active_kv_mode.load() != 2 || g_cached_tokens.empty() ||
            g_cached_tokens.size() > static_cast<size_t>(expected_context) ||
            g_generation_abort.active() || g_abort_probe_prefill.load() ||
            g_abort_probe_state.load() != ProbeIdle) return JNI_FALSE;
        llama_memory_t memory = llama_get_memory(g_ctx);
        if (memory == nullptr) return JNI_FALSE;
        auto snapshot = std::make_unique<ProposalFixtureSnapshot>();
        snapshot->ctx = g_ctx;
        snapshot->model = g_model;
        snapshot->vocab = g_vocab;
        snapshot->generation = generation;
        snapshot->context = expected_context;
        snapshot->kv_mode = g_active_kv_mode.load();
        snapshot->probe = g_abort_probe_state.load();
        snapshot->probe_prefill = g_abort_probe_prefill.load();
        snapshot->min_pos = llama_memory_seq_pos_min(memory, 0);
        snapshot->max_pos = llama_memory_seq_pos_max(memory, 0);
        if (snapshot->min_pos < 0 || snapshot->max_pos <= snapshot->min_pos) return JNI_FALSE;
        snapshot->path = path;
        snapshot->error = g_last_error;
        snapshot->tokens = g_cached_tokens;
        if (!proposal_fixture_memory_locked(snapshot->memory)) return JNI_FALSE;
        g_proposal_fixture_snapshot = std::move(snapshot);
        return JNI_TRUE;
    } catch (...) { return JNI_FALSE; }
}

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeProposalFixtureVerifyChatStateForTest(
    JNIEnv* /* env */, jobject /* this */
) {
    try {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        if (g_proposal_fixture_snapshot == nullptr || g_proposal_fixture_active_epoch.load() != 0 ||
            g_generation_abort.active()) return JNI_FALSE;
        const auto& snap = *g_proposal_fixture_snapshot;
        if (!proposal_fixture_identity_locked(snap) || g_cached_tokens != snap.tokens ||
            g_last_error != snap.error || g_abort_probe_state.load() != snap.probe ||
            g_abort_probe_prefill.load() != snap.probe_prefill) return JNI_FALSE;
        llama_memory_t memory = llama_get_memory(g_ctx);
        if (memory == nullptr || llama_memory_seq_pos_min(memory, 0) != snap.min_pos ||
            llama_memory_seq_pos_max(memory, 0) != snap.max_pos) return JNI_FALSE;
        std::vector<uint8_t> current;
        return proposal_fixture_memory_locked(current) && current == snap.memory ? JNI_TRUE : JNI_FALSE;
    } catch (...) { return JNI_FALSE; }
}

JNIEXPORT jlong JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeProposalFixtureActiveEpochForTest(
    JNIEnv* /* env */, jobject /* this */
) {
    return static_cast<jlong>(g_proposal_fixture_active_epoch.load());
}

JNIEXPORT jlong JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeProposalFixtureStopOverlapEpochForTest(
    JNIEnv* /* env */, jobject /* this */
) {
    return static_cast<jlong>(g_proposal_fixture_stop_overlap_epoch.load());
}

JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeProposalFixtureDiscardChatStateForTest(
    JNIEnv* /* env */, jobject /* this */
) {
    try {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        if (g_proposal_fixture_snapshot == nullptr || g_proposal_fixture_active_epoch.load() != 0) return JNI_FALSE;
        g_proposal_fixture_snapshot.reset();
        g_proposal_fixture_stop_overlap_epoch.store(0);
        return JNI_TRUE;
    } catch (...) { return JNI_FALSE; }
}
#endif

/**
 * Dormant proposal-only entry. It owns a private context, cache and abort
 * state, using the exact already loaded model under the existing mutex.
 * No global context, KV, error, load generation or debug probe is changed.
 * The Kotlin owner must hold the actual worker lease and fresh consent.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateIsolatedProposalAtEpoch(
    JNIEnv* env, jobject /* this */, jstring prompt, jint stage, jint option_count,
    jstring expected_model_path, jlong expected_model_generation, jint expected_active_context,
    jlong observed_free_mib, jlong expected_cancel_epoch
) {
    if (env == nullptr) return nullptr;
    const auto denied = [&]() { return to_jbyte_array(env, "{\"error\":\"Proposal unavailable\"}"); };
    try {
        constexpr uint32_t proposal_context = 1024;
        constexpr int proposal_tokens = 64;
        constexpr uint64_t max_model_bytes = 1536ULL * 1024ULL * 1024ULL;
        constexpr uint64_t max_model_parameters = 3000000000ULL;
        // This is a deliberately conservative admission bound, not a
        // guarantee of total allocation or protection against OS memory races.
        if (prompt == nullptr || expected_model_path == nullptr ||
            stage < 0 || stage > 1 || option_count < 1 || option_count > 8 ||
            expected_model_generation <= 0 || expected_active_context < static_cast<int>(proposal_context) ||
            expected_active_context > 4096 || observed_free_mib < 1536 ||
            expected_cancel_epoch <= 0 ||
            env->GetStringUTFLength(prompt) <= 0 || env->GetStringUTFLength(prompt) > 2048 ||
            env->GetStringUTFLength(expected_model_path) <= 0 ||
            env->GetStringUTFLength(expected_model_path) > 4096) return denied();

        auto copy_string = [&](jstring value, std::string& destination) {
            const char* chars = env->GetStringUTFChars(value, nullptr);
            if (chars == nullptr) return false;
            try {
                destination.assign(chars);
            } catch (...) {
                env->ReleaseStringUTFChars(value, chars);
                throw;
            }
            env->ReleaseStringUTFChars(value, chars);
            return true;
        };
        std::string prompt_text, model_path;
        if (!copy_string(prompt, prompt_text) || !copy_string(expected_model_path, model_path)) return denied();

        std::lock_guard<std::mutex> lock(g_llama_mutex);
        const auto cancelled = [&]() {
            return g_cancel_epoch.load() != static_cast<uint64_t>(expected_cancel_epoch);
        };
        if (cancelled() || !g_is_loaded.load() || g_model == nullptr || g_ctx == nullptr ||
            g_vocab == nullptr || g_loaded_ara_reason ||
            g_loaded_model_path != model_path || g_loaded_model_generation != expected_model_generation ||
            g_active_ctx.load() != expected_active_context ||
            llama_n_ctx(g_ctx) != static_cast<uint32_t>(expected_active_context)) return denied();

        // Accept only the bounded small-model CPU lane and known quantized
        // cache modes. No alternate model, backend, context or FP16 fallback.
        const auto model_bytes = llama_model_size(g_model);
        const auto model_parameters = llama_model_n_params(g_model);
        const int kv_mode = g_active_kv_mode.load();
        const int threads = llama_n_threads(g_ctx);
        if (model_bytes == 0 || model_bytes > max_model_bytes ||
            model_parameters == 0 || model_parameters > max_model_parameters ||
            (kv_mode != 1 && kv_mode != 2) || threads <= 0) return denied();

        const int n_prompt_tokens = -llama_tokenize(
            g_vocab, prompt_text.c_str(), static_cast<int32_t>(prompt_text.size()),
            nullptr, 0, true, true);
        if (cancelled() || n_prompt_tokens <= 0 ||
            n_prompt_tokens > static_cast<int>(proposal_context) - proposal_tokens) return denied();

        // Native independently derives the exact finite grammar. The caller
        // supplies a stage and count from the frozen reviewed offer, never a
        // custom grammar, max token limit, callback or sampling settings.
        const std::string field = stage == 0 ? "app" : "control";
        std::string grammar = "root ::= \"{\\\"" + field + "\\\":\" id \"}\" | \"{\\\"abstain\\\":true}\"\nid ::= ";
        for (int i = 1; i <= option_count; ++i) {
            if (i > 1) grammar += " | ";
            grammar += "\"" + std::to_string(i) + "\"";
        }

        GenerationAbortState private_abort;
        llama_context_params params = llama_context_default_params();
        params.n_ctx = proposal_context;
        params.n_batch = 128;
        params.n_ubatch = 128;
        params.n_threads = std::min(threads, 4);
        params.n_threads_batch = params.n_threads;
        params.abort_callback = proposal_abort_callback;
        params.abort_callback_data = &private_abort;
        params.type_k = kv_mode == 2 ? GGML_TYPE_Q4_0 : GGML_TYPE_Q8_0;
        params.type_v = params.type_k;
        params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
        if (cancelled()) return denied();
        std::unique_ptr<llama_context, decltype(&llama_free)> private_context(
            llama_init_from_model(g_model, params), &llama_free);
        if (!private_context || cancelled() ||
            llama_n_ctx(private_context.get()) != proposal_context) return denied();

        std::vector<llama_token> private_cache;
        std::string private_error;
        std::string result;
        {
#ifndef NDEBUG
            ProposalFixtureActiveScope fixture_scope(expected_cancel_epoch);
#endif
            result = run_generation_with_context_locked(
                env, prompt_text, grammar, proposal_tokens, expected_cancel_epoch,
                false, nullptr, 0.0f, PromptOverflowPolicy::REJECT_CHAT_OVERFLOW,
                private_context.get(), private_cache, private_error, private_abort, true);
        }
        if (cancelled()) return denied();

        // Strict native whole-output check, independent of the JVM parser.
        // No repair, trimming, JSON-prefix completion or second generation.
        bool valid = result == "{\"abstain\":true}";
        for (int i = 1; !valid && i <= option_count; ++i)
            valid = result == "{\"" + field + "\":" + std::to_string(i) + "}";
        if (!valid) return denied();
        // Release private state before returning output. The model stays
        // loaded; no change to its generation or existing Chat KV context.
        private_context.reset();
        if (cancelled()) return denied();
        return to_jbyte_array(env, result);
    } catch (...) {
        return denied();
    }
}


} // extern "C"
