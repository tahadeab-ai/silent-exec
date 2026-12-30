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

#ifndef NDEBUG
// Isolated exact Agent fixture only: bytes admitted to this load+epoch and
// the exact sampled/decoded token history. The final JSON closure token was
// sampled but not decoded by the existing stop-on-JSON loop.
struct ExactAgentFixtureSession {
    bool ready = false;
    jlong generation = 0;
    uint64_t epoch = 0;
    std::string prefix;
    std::string grammar;
    std::vector<llama_token> decoded;
    llama_token pending_closure = LLAMA_TOKEN_NULL;
};
static ExactAgentFixtureSession g_exact_agent_fixture;
#endif

static void clear_kv_cache_locked() {
#ifndef NDEBUG
    g_exact_agent_fixture = ExactAgentFixtureSession{};
#endif
    g_cached_tokens.clear();
    if (g_ctx != nullptr) {
        llama_memory_t mem = llama_get_memory(g_ctx);
        if (mem != nullptr) {
            llama_memory_clear(mem, true);
        }
    }
}

static void release_llama_state_locked() {
#ifndef NDEBUG
    g_exact_agent_fixture = ExactAgentFixtureSession{};
#endif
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
    g_cancel_epoch.fetch_add(1);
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

enum class PromptOverflowPolicy {
    LEGACY_MIDDLE_SPLICE, REJECT_CHAT_OVERFLOW,
#ifndef NDEBUG
    REJECT_EXACT_AGENT_FIXTURE_OVERFLOW,
#endif
};

#ifndef NDEBUG
// This test-branch-only profile binds the actual tokenizer count to a fixed
// debug Agent context. It never changes production Agent/Chat policies.
static bool exact_agent_fixture_tokens_fit(uint32_t ctx, int max_tokens, int prompt_tokens) {
    return ctx == 4096 && max_tokens == 128 && prompt_tokens > 0 &&
           prompt_tokens <= static_cast<int>(ctx) - max_tokens - 64;
}

static const std::string k_exact_agent_suffix_start = "<|im_end|>\n<|im_start|>user\n";
static const std::string k_exact_agent_suffix_end = "<|im_end|>\n<|im_start|>assistant\n<think></think>\n";

// Require the literal admitted byte prefix and exactly one fresh user/assistant
// framing suffix. No old message rewriting or user-controlled role tokens.
static bool exact_agent_body_safe(const std::string& body) {
    if (body.empty()) return false;
    // Reject literal protocol/role/tool delimiters even if a tokenizer
    // classifies one as ordinary text rather than a control token.
    for (const char* marker : {"<|", "|>", "<think", "</think", "<tool_", "</tool_",
                               "<function", "</function", "<parameter", "</parameter"}) {
        if (body.find(marker) != std::string::npos) return false;
    }
    return true;
}

static bool exact_agent_suffix(const std::string& prior, const std::string& current, std::string& suffix) {
    if (prior.empty() || current.size() <= prior.size() ||
        current.compare(0, prior.size(), prior) != 0) return false;
    suffix = current.substr(prior.size());
    const size_t framing = k_exact_agent_suffix_start.size() + k_exact_agent_suffix_end.size();
    if (suffix.size() <= framing ||
        suffix.compare(0, k_exact_agent_suffix_start.size(), k_exact_agent_suffix_start) != 0 ||
        suffix.compare(suffix.size() - k_exact_agent_suffix_end.size(),
                       k_exact_agent_suffix_end.size(), k_exact_agent_suffix_end) != 0) return false;
    const std::string body = suffix.substr(k_exact_agent_suffix_start.size(), suffix.size() - framing);
    return exact_agent_body_safe(body);
}

// The final sampled token may be kept pending only when EVERY byte of its
// piece belongs to the returned complete JSON, not a truncated token piece.
static bool exact_agent_closure_piece(size_t previous, size_t piece, size_t full, size_t json_end) {
    return piece > 0 && previous <= full && full - previous == piece &&
           json_end == full && json_end > previous;
}

static bool exact_agent_token_piece(llama_token token, std::string& piece) {
    char buffer[256];
    const int size = llama_token_to_piece(g_vocab, token, buffer, sizeof(buffer), 0, true);
    if (size <= 0 || size > static_cast<int>(sizeof(buffer))) return false;
    piece.assign(buffer, static_cast<size_t>(size));
    return true;
}

struct ExactAgentMarker {
    size_t offset;
    llama_token token;
    std::string literal;
};

static bool exact_agent_special_token(llama_token token) {
    if (token == LLAMA_TOKEN_NULL) return true;
    const auto attr = llama_vocab_get_attr(g_vocab, token);
    return llama_vocab_is_control(g_vocab, token) || llama_vocab_is_eog(g_vocab, token) ||
           (attr & LLAMA_TOKEN_ATTR_USER_DEFINED) != 0 || (attr & LLAMA_TOKEN_ATTR_UNKNOWN) != 0;
}

// Exact byte offsets of the only admitted ChatML markers. The user/system
// bodies are nonempty and cannot contain role/tool/reasoning delimiters.
// Cold and suffix layouts are separate; no generic special-token scanning.
static bool exact_agent_frame_layout(const std::string& text, bool cold,
        std::vector<ExactAgentMarker>& markers) {
    const std::string im_start = "<|im_start|>";
    const std::string im_end = "<|im_end|>";
    const std::string system_start = im_start + "system\n";
    size_t body_start = k_exact_agent_suffix_start.size();
    markers.clear();
    auto add = [&](size_t offset, const std::string& literal) {
        markers.push_back({offset, LLAMA_TOKEN_NULL, literal});
    };
    if (cold) {
        if (text.compare(0, system_start.size(), system_start) != 0) return false;
        const size_t sep = text.find(k_exact_agent_suffix_start, system_start.size());
        if (sep == std::string::npos ||
            !exact_agent_body_safe(text.substr(system_start.size(), sep - system_start.size()))) return false;
        add(0, im_start);
        add(sep, im_end);
        add(sep + im_end.size() + 1, im_start);
        body_start = sep + k_exact_agent_suffix_start.size();
    } else {
        if (text.compare(0, k_exact_agent_suffix_start.size(), k_exact_agent_suffix_start) != 0) return false;
        add(0, im_end);
        add(im_end.size() + 1, im_start);
    }
    if (text.size() <= k_exact_agent_suffix_end.size() ||
        text.compare(text.size() - k_exact_agent_suffix_end.size(), k_exact_agent_suffix_end.size(),
            k_exact_agent_suffix_end) != 0) return false;
    const size_t tail = text.size() - k_exact_agent_suffix_end.size();
    if (tail <= body_start || !exact_agent_body_safe(text.substr(body_start, tail - body_start))) return false;
    const size_t assistant = tail + im_end.size() + 1;
    const size_t think = assistant + im_start.size() + std::string("assistant\n").size();
    add(tail, im_end);
    add(assistant, im_start);
    add(think, "<think>");
    add(think + std::string("<think>").size(), "</think>");
    return markers.size() == (cold ? 7u : 6u);
}

// Pure verifier used for actual vocabulary pieces and isolated negative
// checks. An unexpected special, intended marker ID at the wrong offset,
// wrong marker ID, or token crossing the next marker boundary is rejected.
static bool exact_agent_frame_piece(const std::string& text, const std::string& piece,
        llama_token token, bool special, const std::vector<ExactAgentMarker>& markers,
        size_t& offset, size_t& next) {
    if (piece.empty() || offset > text.size() || piece.size() > text.size() - offset ||
        text.compare(offset, piece.size(), piece) != 0) return false;
    if (next < markers.size() && markers[next].offset == offset) {
        if (token != markers[next].token || piece != markers[next].literal) return false;
        ++next;
    } else {
        if (special) return false;
        for (const auto& marker : markers) if (token == marker.token) return false;
        if (next < markers.size() && markers[next].offset < offset + piece.size()) return false;
    }
    offset += piece.size();
    return true;
}

static bool exact_agent_frame_tokens(const std::string& text, bool cold,
        const std::vector<llama_token>& tokens) {
    std::vector<ExactAgentMarker> markers;
    if (!exact_agent_frame_layout(text, cold, markers) || tokens.empty()) return false;
    const std::array<std::string, 4> literals = {"<|im_start|>", "<|im_end|>", "<think>", "</think>"};
    std::array<llama_token, 4> ids{};
    for (size_t i = 0; i < literals.size(); ++i) {
        const auto& literal = literals[i];
        if (llama_tokenize(g_vocab, literal.c_str(), static_cast<int32_t>(literal.size()),
            &ids[i], 1, false, true) != 1 || ids[i] == LLAMA_TOKEN_NULL) return false;
        std::string piece;
        if (!exact_agent_token_piece(ids[i], piece) || piece != literal) return false;
        // im_start must be control, im_end control/EOG. Think delimiters
        // may be ordinary added tokens, but their exact IDs are still fixed.
        if ((i == 0 && (!llama_vocab_is_control(g_vocab, ids[i]) || llama_vocab_is_eog(g_vocab, ids[i]))) ||
            (i == 1 && !llama_vocab_is_control(g_vocab, ids[i]) && !llama_vocab_is_eog(g_vocab, ids[i])) ||
            (i >= 2 && llama_vocab_is_eog(g_vocab, ids[i]))) return false;
        for (size_t j = 0; j < i; ++j) if (ids[j] == ids[i]) return false;
    }
    for (auto& marker : markers) {
        for (size_t i = 0; i < literals.size(); ++i)
            if (marker.literal == literals[i]) marker.token = ids[i];
        if (marker.token == LLAMA_TOKEN_NULL) return false;
    }

    // add_special=true was used only for the canonical cold input. Account
    // for exactly one configured auto-BOS (not part of text bytes), if
    // present; reject auto-EOS because the assistant prefill must be open.
    // All actual prompt text pieces are verified byte-exact below.
    size_t first = 0;
    if (cold) {
        if (llama_vocab_get_add_eos(g_vocab)) return false;
        if (llama_vocab_get_add_bos(g_vocab)) {
            if (tokens.front() != llama_vocab_bos(g_vocab) ||
                !exact_agent_special_token(tokens.front())) return false;
            first = 1;
        }
    }
    size_t offset = 0, next = 0;
    for (size_t i = first; i < tokens.size(); ++i) {
        std::string piece;
        if (!exact_agent_token_piece(tokens[i], piece) ||
            !exact_agent_frame_piece(text, piece, tokens[i], exact_agent_special_token(tokens[i]),
                markers, offset, next)) return false;
    }
    const bool verified = offset == text.size() && next == markers.size();
    if (verified) LOGI("Agent fixture framed tokens verified: cold=%d markers=%zu auto_bos=%zu auto_eos=0",
        cold ? 1 : 0, markers.size(), first);
    return verified;
}

// Pure read/validate under the model lock. For continuation the actual
// combined count is decoded tokens + pending closure + independently
// tokenized fresh role suffix (add_special=false). No partial rollback.
// On count-only/overflow never modify KV or session and do not materialize.
static bool exact_agent_fixture_prompt_tokens_locked(
    const std::string& prompt, uint64_t epoch, int& count, bool& continuation,
    std::vector<llama_token>* materialized
) {
    count = 0;
    continuation = g_exact_agent_fixture.ready;
    if (g_vocab == nullptr || g_ctx == nullptr || epoch != g_cancel_epoch.load()) return false;
    if (!continuation) {
        // A lost/invalidated session must not silently become a cold
        // continuation over a different model's or caller's cache.
        if (!g_cached_tokens.empty()) return false;
        llama_memory_t memory = llama_get_memory(g_ctx);
        if (memory == nullptr || llama_memory_seq_pos_max(memory, 0) >= 0) return false;
        std::vector<ExactAgentMarker> layout;
        if (!exact_agent_frame_layout(prompt, true, layout)) return false;
        const int n = -llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            nullptr, 0, true, true);
        if (n <= 0) return false;
        count = n;
        if (materialized != nullptr && exact_agent_fixture_tokens_fit(4096, 128, count)) {
            materialized->resize(static_cast<size_t>(n));
            if (llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                materialized->data(), n, true, true) != n ||
                !exact_agent_frame_tokens(prompt, true, *materialized)) return false;
        }
        return epoch == g_cancel_epoch.load();
    }
    const auto& session = g_exact_agent_fixture;
    if (session.generation != g_loaded_model_generation || session.epoch != epoch ||
        session.pending_closure == LLAMA_TOKEN_NULL || session.decoded.empty() ||
        session.decoded != g_cached_tokens) return false;
    llama_memory_t memory = llama_get_memory(g_ctx);
    if (memory == nullptr || llama_memory_seq_pos_max(memory, 0) !=
        static_cast<llama_pos>(session.decoded.size() - 1)) return false;
    std::string suffix;
    std::vector<ExactAgentMarker> layout;
    if (!exact_agent_suffix(session.prefix, prompt, suffix) ||
        !exact_agent_frame_layout(suffix, false, layout)) return false;
    const int suffix_count = -llama_tokenize(g_vocab, suffix.c_str(), static_cast<int32_t>(suffix.size()),
        nullptr, 0, false, true);
    if (suffix_count <= 0) return false;
    count = static_cast<int>(session.decoded.size()) + 1 + suffix_count;
    if (materialized == nullptr || !exact_agent_fixture_tokens_fit(4096, 128, count))
        return epoch == g_cancel_epoch.load();
    std::vector<llama_token> tail(static_cast<size_t>(suffix_count));
    if (llama_tokenize(g_vocab, suffix.c_str(), static_cast<int32_t>(suffix.size()),
        tail.data(), suffix_count, false, true) != suffix_count ||
        !exact_agent_frame_tokens(suffix, false, tail) || epoch != g_cancel_epoch.load()) return false;
    *materialized = session.decoded;
    materialized->push_back(session.pending_closure);
    materialized->insert(materialized->end(), tail.begin(), tail.end());
    return static_cast<int>(materialized->size()) == count;
}
#endif

static std::string run_generation_locked(
    JNIEnv* env,
    const std::string& prompt_text,
    const std::string& grammar_str,
    int max_tokens,
    jlong expected_cancel_epoch,
    bool stop_on_json,
    jobject callback,
    float temperature = -1.0f,
    PromptOverflowPolicy overflow_policy = PromptOverflowPolicy::LEGACY_MIDDLE_SPLICE
) {
    try {
        const auto cancelled = [expected_cancel_epoch]() {
            return g_cancel_epoch.load() != static_cast<uint64_t>(expected_cancel_epoch);
        };
#ifndef NDEBUG
        const bool exact_fixture = overflow_policy == PromptOverflowPolicy::REJECT_EXACT_AGENT_FIXTURE_OVERFLOW;
        // Other generation paths never inherit the fixture's continuation.
        if (!exact_fixture) g_exact_agent_fixture = ExactAgentFixtureSession{};
#endif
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
        GenerationAbortState::Scope abort_scope(g_generation_abort, static_cast<uint64_t>(expected_cancel_epoch));
        trace_json_stage("entered");

        if (g_model == nullptr || g_ctx == nullptr || g_vocab == nullptr) {
            return "{\"error\":\"Model not loaded\"}";
        }

        if (prompt_text.empty()) {
            return "{\"error\":\"Empty prompt\"}";
        }

        const uint32_t n_ctx = llama_n_ctx(g_ctx);
        if (n_ctx < 128) {
            return "{\"error\":\"Invalid context window size\"}";
        }

        int n_tokens = 0;
        std::vector<llama_token> prompt_tokens;
        const int max_prompt_tokens = static_cast<int>(n_ctx) - 64;
#ifndef NDEBUG
        bool exact_continuation = false;
        if (exact_fixture) {
            if ((g_exact_agent_fixture.ready && g_exact_agent_fixture.grammar != grammar_str) ||
                !exact_agent_fixture_prompt_tokens_locked(prompt_text, static_cast<uint64_t>(expected_cancel_epoch),
                    n_tokens, exact_continuation, &prompt_tokens)) {
                g_exact_agent_fixture = ExactAgentFixtureSession{};
                return "{\"error\":\"AGENT_FIXTURE_CONTINUITY_REJECTED\"}";
            }
            if (cancelled()) return "{\"error\":\"Generation cancelled\"}";
            if (!exact_agent_fixture_tokens_fit(n_ctx, max_tokens, n_tokens)) {
                LOGI("Agent fixture tokens rejected: prompt_tokens=%d context=%u max_tokens=%d", n_tokens, n_ctx, max_tokens);
                return "{\"error\":\"AGENT_FIXTURE_CONTEXT_OVERFLOW\"}";
            }
            if (static_cast<int>(prompt_tokens.size()) != n_tokens)
                return "{\"error\":\"AGENT_FIXTURE_CONTINUITY_REJECTED\"}";
            LOGI("Agent fixture token admission: prompt_tokens=%d context=%u reserve=192 max_tokens=%d", n_tokens, n_ctx, max_tokens);
        } else
#endif
        {
            n_tokens = -llama_tokenize(
                g_vocab, prompt_text.c_str(), static_cast<int32_t>(prompt_text.length()),
                nullptr, 0, true, true);
            if (n_tokens <= 0) return "{\"error\":\"Failed to calculate prompt token count\"}";

            // Preserve original Chat overflow admission and legacy behavior.
            if (overflow_policy == PromptOverflowPolicy::REJECT_CHAT_OVERFLOW && n_tokens > max_prompt_tokens) {
                if (cancelled()) return "{\"error\":\"Generation cancelled\"}";
                return "{\"error\":\"CHAT_CONTEXT_OVERFLOW\"}";
            }
            prompt_tokens.resize(static_cast<size_t>(n_tokens));
            if (llama_tokenize(g_vocab, prompt_text.c_str(), static_cast<int32_t>(prompt_text.length()),
                    prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()), true, true) < 0)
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
        const size_t max_match = std::min(g_cached_tokens.size(), prompt_tokens.size());
        while (common_prefix < max_match && g_cached_tokens[common_prefix] == prompt_tokens[common_prefix]) {
            ++common_prefix;
        }
        // Keep at least 1 token to decode so logits are computed for the final prompt position
        if (common_prefix == prompt_tokens.size() && common_prefix > 0) {
            --common_prefix;
        }
#ifndef NDEBUG
        if (exact_fixture) {
            // A continuation must preserve the *entire* previous decoded
            // history. Never ask hybrid recurrent memory to trim any tail.
            // Cold fixture starts with an empty cache. No fallback/replay.
            const size_t cached_count = g_cached_tokens.size();
            const bool trim_required = common_prefix < cached_count;
            LOGI("Agent fixture cache admission: continuation=%d cached=%zu matched=%zu trim_required=%d",
                exact_continuation ? 1 : 0, cached_count, common_prefix, trim_required ? 1 : 0);
            if (exact_continuation) {
                // Read-only comparison with the old whole-text retokenization
                // path. Counts only; never mutate recurrent state or log tokens.
                const int canonical_count = -llama_tokenize(g_vocab, prompt_text.c_str(),
                    static_cast<int32_t>(prompt_text.size()), nullptr, 0, true, true);
                size_t canonical_common = 0;
                int canonical_valid = 0;
                if (canonical_count > 0 && canonical_count <= 22500) {
                    std::vector<llama_token> canonical(static_cast<size_t>(canonical_count));
                    if (llama_tokenize(g_vocab, prompt_text.c_str(), static_cast<int32_t>(prompt_text.size()),
                        canonical.data(), canonical_count, true, true) == canonical_count) {
                        canonical_valid = 1;
                        while (canonical_common < std::min(canonical.size(), cached_count) &&
                            canonical[canonical_common] == g_cached_tokens[canonical_common]) ++canonical_common;
                    }
                }
                LOGI("Agent fixture canonical comparison: valid=%d cached=%zu matched=%zu would_trim=%d",
                    canonical_valid, cached_count, canonical_common,
                    canonical_valid && canonical_common < cached_count ? 1 : 0);
            }
            if ((exact_continuation && (cached_count == 0 || common_prefix != cached_count)) ||
                (!exact_continuation && cached_count != 0) || trim_required) {
                g_exact_agent_fixture = ExactAgentFixtureSession{};
                return "{\"error\":\"AGENT_FIXTURE_CONTINUITY_REJECTED\"}";
            }
            // Consumed once after all admission checks; re-established only
            // by a successful exact sampled JSON closure below.
            g_exact_agent_fixture = ExactAgentFixtureSession{};
        } else
#endif
        if (common_prefix == 0) {
            clear_kv_cache_locked();
        } else if (common_prefix < g_cached_tokens.size()) {
            llama_memory_t mem = llama_get_memory(g_ctx);
            if (mem == nullptr || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_prefix), -1)) {
                clear_kv_cache_locked();
                common_prefix = 0;
            }
        }
        if (common_prefix > 0) {
            LOGI("KV prefix reuse: %zu/%d tokens cached", common_prefix, n_tokens);
        }

        const int requested_limit = max_tokens > 0 ? max_tokens : 384;
        const int remaining_ctx = static_cast<int>(n_ctx) - n_tokens;
        const int limit = std::min(requested_limit, std::max(1, remaining_ctx));

        trace_json_stage("prefill_started");
        // Prefill only the uncached suffix in chunks <= n_batch
        const uint32_t ctx_batch = llama_n_batch(g_ctx);
        const int chunk_size = static_cast<int>(std::min<uint32_t>(ctx_batch > 0 ? ctx_batch : 256, 256));
        for (int offset = static_cast<int>(common_prefix); offset < n_tokens; offset += chunk_size) {
            if (cancelled()) {
                clear_kv_cache_locked();
                return "{\"error\":\"Generation cancelled\"}";
            }
            const int cur_eval = std::min(chunk_size, n_tokens - offset);
            llama_batch batch = llama_batch_init(cur_eval, 0, 1);
            if (batch.token == nullptr || batch.pos == nullptr || batch.n_seq_id == nullptr ||
                batch.seq_id == nullptr || batch.logits == nullptr) {
                llama_batch_free(batch);
                clear_kv_cache_locked();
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
                DebugPrefillProbeScope probe_scope;
#endif
                decode_res = llama_decode(g_ctx, batch);
            }
#ifndef NDEBUG
            // The pinned API returns 2 on an aborted CPU graph. Require this
            // direct result in the opt-in fixture, not merely callback entry.
            if (decode_res == 2) {
                int returned = ProbeReturnedAbort;
                g_abort_probe_state.compare_exchange_strong(returned, ProbeDecodeAborted);
            }
#endif
            llama_batch_free(batch);
            if (decode_res != 0) {
                // Abort/fatal decode may leave partially processed ubatches.
                clear_kv_cache_locked();
                if (cancelled()) {
                    trace_json_stage("cancelled");
                    return "{\"error\":\"Generation cancelled\"}";
                }
                return "{\"error\":\"Prompt decode failed\"}";
            }
            if (cancelled()) {
                clear_kv_cache_locked();
                return "{\"error\":\"Generation cancelled\"}";
            }
        }

        trace_json_stage("prefill_finished");
        g_cached_tokens = prompt_tokens;
        auto sparams = llama_sampler_chain_default_params();
        // llama_sampler_sample() accepts its selected token internally.
        // Own the chain across every return and exception (including grammar).
        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler_owner(
            llama_sampler_chain_init(sparams), &llama_sampler_free);
        llama_sampler* smpl = sampler_owner.get();
        if (smpl == nullptr) {
            clear_kv_cache_locked();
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
                clear_kv_cache_locked();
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
            clear_kv_cache_locked();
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
#ifndef NDEBUG
        llama_token exact_pending_closure = LLAMA_TOKEN_NULL;
#endif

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
            llama_token new_token = llama_sampler_sample(smpl, g_ctx, -1);
            if (i == 0) trace_json_stage("first_token_sampled");

#ifndef NDEBUG
            if (exact_fixture && exact_agent_special_token(new_token)) {
                clear_kv_cache_locked();
                return "{\"error\":\"AGENT_FIXTURE_SPECIAL_TOKEN_REJECTED\"}";
            }
#endif
            if (llama_vocab_is_eog(g_vocab, new_token)) {
                break;
            }

            char piece_buf[256];
            int n_piece = llama_token_to_piece(g_vocab, new_token, piece_buf, sizeof(piece_buf), 0, true);
            std::string piece;
#ifndef NDEBUG
            const size_t exact_before_piece = output_str.size();
            if (exact_fixture && (n_piece <= 0 || n_piece > static_cast<int>(sizeof(piece_buf)))) {
                clear_kv_cache_locked();
                return "{\"error\":\"AGENT_FIXTURE_TOKEN_PIECE_REJECTED\"}";
            }
#endif
            if (n_piece > 0 && n_piece <= static_cast<int>(sizeof(piece_buf))) {
                piece.assign(piece_buf, static_cast<size_t>(n_piece));
#ifndef NDEBUG
                if (exact_fixture && (piece.find('<') != std::string::npos || piece.find('>') != std::string::npos)) {
                    // Compact JSON grammar forbids angle brackets in every
                    // generated string; even a normal-vocab role fragment
                    // cannot become part of the retained raw response.
                    clear_kv_cache_locked();
                    return "{\"error\":\"AGENT_FIXTURE_SPECIAL_TOKEN_REJECTED\"}";
                }
#endif
                output_str.append(piece);
            }

            const size_t im_end_pos = output_str.find("<|im_end|>");
            if (im_end_pos != std::string::npos) {
                output_str.resize(im_end_pos);
                break;
            }
            const size_t eot_pos = output_str.find("<|endoftext|>");
            if (eot_pos != std::string::npos) {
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
#ifndef NDEBUG
                                        if (exact_fixture) {
                                            if (!exact_agent_closure_piece(exact_before_piece, piece.size(),
                                                    output_str.size(), scan_idx + 1)) {
                                                clear_kv_cache_locked();
                                                return "{\"error\":\"AGENT_FIXTURE_TOKEN_PIECE_REJECTED\"}";
                                            }
                                            exact_pending_closure = new_token;
                                        }
#endif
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
                clear_kv_cache_locked();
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

            int decode_res = llama_decode(g_ctx, gen_batch);
            llama_batch_free(gen_batch);
            if (decode_res != 0) {
                LOGE("llama_decode failed during token generation (code=%d)", decode_res);
                clear_kv_cache_locked();
                // Never return partially decoded content as a successful action or
                // completed stream. Stop retains precedence when its epoch changed.
                if (cancelled()) {
                    trace_json_stage("cancelled");
                    return "{\"error\":\"Generation cancelled\"}";
                }
                return "{\"error\":\"Token decode failed\"}";
            }
            g_cached_tokens.push_back(new_token);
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
            clear_kv_cache_locked();
            return "{\"error\":\"Generation cancelled\"}";
        }
#ifndef NDEBUG
        if (exact_fixture) {
            llama_memory_t exact_memory = llama_get_memory(g_ctx);
            if (exact_pending_closure == LLAMA_TOKEN_NULL || output_str.empty() ||
                g_cached_tokens.empty() || exact_memory == nullptr ||
                llama_memory_seq_pos_max(exact_memory, 0) != static_cast<llama_pos>(g_cached_tokens.size() - 1) ||
                cancelled()) {
                clear_kv_cache_locked();
                return "{\"error\":\"AGENT_FIXTURE_INCOMPLETE_JSON\"}";
            }
            // The closure token's full piece is in output_str but not yet
            // decoded. Keep exact bytes and decoded history under this load
            // and epoch; it will be the first uncached token next turn.
            g_exact_agent_fixture.generation = g_loaded_model_generation;
            g_exact_agent_fixture.epoch = static_cast<uint64_t>(expected_cancel_epoch);
            g_exact_agent_fixture.prefix = prompt_text + output_str;
            g_exact_agent_fixture.grammar = grammar_str;
            g_exact_agent_fixture.decoded = g_cached_tokens;
            g_exact_agent_fixture.pending_closure = exact_pending_closure;
            g_exact_agent_fixture.ready = true;
        }
#endif
        return output_str;
    } catch (const std::exception&) {
        // Exceptions from grammars/samplers may contain generated text or token
        // pieces. Keep errors valid JSON and metadata-only.
        g_last_error = "Native generation exception";
        LOGE("%s", g_last_error.c_str());
        clear_kv_cache_locked();
        return "{\"error\":\"Native generation exception\"}";
    } catch (...) {
        g_last_error = "Unknown native C++ exception";
        LOGE("%s", g_last_error.c_str());
        clear_kv_cache_locked();
        return "{\"error\":\"Unknown native C++ exception\"}";
    }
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

#ifndef NDEBUG
JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeVerifyExactAgentFixtureTokenBudgetForTest(
    JNIEnv*, jobject
) {
    try {
        return exact_agent_fixture_tokens_fit(4096, 128, 3904) &&
           exact_agent_fixture_tokens_fit(4096, 128, 1) &&
           !exact_agent_fixture_tokens_fit(4096, 128, 3905) &&
           !exact_agent_fixture_tokens_fit(4096, 128, 0) &&
           !exact_agent_fixture_tokens_fit(4096, 127, 3904) &&
           !exact_agent_fixture_tokens_fit(8192, 128, 3904) &&
           exact_agent_closure_piece(10, 2, 12, 12) &&
           !exact_agent_closure_piece(10, 2, 12, 11) &&
           !exact_agent_closure_piece(10, 0, 10, 10) &&
           [] {
               std::string suffix;
               const std::string good = "prefix" + k_exact_agent_suffix_start + "fresh" + k_exact_agent_suffix_end;
               return exact_agent_suffix("prefix", good, suffix) &&
                   suffix == k_exact_agent_suffix_start + "fresh" + k_exact_agent_suffix_end &&
                   !exact_agent_suffix("wrong", good, suffix) &&
                   !exact_agent_suffix("prefix", "prefix" + k_exact_agent_suffix_start + "<|im_end|>" + k_exact_agent_suffix_end, suffix) &&
                   !exact_agent_suffix("prefix", "prefix" + k_exact_agent_suffix_start + "<tool_call>" + k_exact_agent_suffix_end, suffix);
           }() &&
           [] {
               const std::string text = "A<M>B";
               const std::vector<ExactAgentMarker> markers = {{1, 11, "<M>"}};
               size_t offset = 0, next = 0;
               if (!exact_agent_frame_piece(text, "A", 1, false, markers, offset, next) ||
                   !exact_agent_frame_piece(text, "<M>", 11, true, markers, offset, next) ||
                   !exact_agent_frame_piece(text, "B", 2, false, markers, offset, next) ||
                   offset != text.size() || next != markers.size()) return false;
               offset = 0; next = 0;
               if (exact_agent_frame_piece(text, "A", 9, true, markers, offset, next)) return false;
               if (exact_agent_frame_piece(text, "A", 11, false, markers, offset, next)) return false;
               offset = 1; next = 0;
               if (exact_agent_frame_piece(text, "<M>", 12, true, markers, offset, next)) return false;
               offset = 0; next = 0;
               if (exact_agent_frame_piece(text, "A<M>", 1, false, markers, offset, next)) return false;
               std::vector<ExactAgentMarker> layout;
               const std::string cold = "<|im_start|>system\nsafe" + k_exact_agent_suffix_start +
                   "fresh" + k_exact_agent_suffix_end;
               return exact_agent_frame_layout(cold, true, layout) && layout.size() == 7 &&
                   exact_agent_frame_layout(k_exact_agent_suffix_start + "fresh" + k_exact_agent_suffix_end,
                       false, layout) && layout.size() == 6 &&
                   !exact_agent_frame_layout(k_exact_agent_suffix_start + "<tool_response>" +
                       k_exact_agent_suffix_end, false, layout);
           }() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

// Read-only count solely for the synthetic overflow probe. The actual
// generation rechecks the tokenizer count under the same model lock.
JNIEXPORT jint JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeCountExactAgentFixtureTokensForTest(
    JNIEnv* env, jobject /* this */, jstring prompt, jstring expected_model_path,
    jlong expected_model_generation, jlong expected_cancel_epoch
) {
    if (env == nullptr || prompt == nullptr || expected_model_path == nullptr ||
        expected_model_generation <= 0 || env->GetStringLength(prompt) > 7500 ||
        env->GetStringUTFLength(prompt) > 22500) return 0;
    const char* chars = env->GetStringUTFChars(prompt, nullptr);
    if (chars == nullptr) return 0;
    std::string prompt_text;
    try {
        prompt_text.assign(chars);
    } catch (...) {
        env->ReleaseStringUTFChars(prompt, chars);
        return 0;
    }
    env->ReleaseStringUTFChars(prompt, chars);
    try {
        std::lock_guard<std::mutex> lock(g_llama_mutex);
        if (g_cancel_epoch.load() != static_cast<uint64_t>(expected_cancel_epoch)) return 0;
        const char* path = env->GetStringUTFChars(expected_model_path, nullptr);
        if (path == nullptr) return 0;
        const bool matches = g_model != nullptr && g_ctx != nullptr && g_vocab != nullptr &&
                             g_loaded_model_path == path && g_loaded_model_generation == expected_model_generation &&
                             !g_loaded_ara_reason && llama_n_ctx(g_ctx) == 4096;
        env->ReleaseStringUTFChars(expected_model_path, path);
        if (!matches) return 0;
        int count = 0;
        bool continuation = false;
        if (!exact_agent_fixture_prompt_tokens_locked(prompt_text, static_cast<uint64_t>(expected_cancel_epoch),
            count, continuation, nullptr)) return 0;
        return g_cancel_epoch.load() == static_cast<uint64_t>(expected_cancel_epoch) && count > 0 ? count : 0;
    } catch (...) {
        // A tokenizer or bounded temporary allocation failure is a denied
        // count, never a C++ exception crossing the JNI boundary.
        return 0;
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateExactAgentJsonForTest(
    JNIEnv* env, jobject /* this */, jstring prompt, jstring grammar_text, jint max_tokens,
    jstring expected_model_path, jlong expected_model_generation, jlong expected_cancel_epoch
) {
    if (env == nullptr) return nullptr;
    // Bounded UTF-16 and modified-UTF-8 transport, not a token-budget guess.
    // Kotlin also rejects NUL, surrogate pairs and delimiter injection.
    if (prompt == nullptr || grammar_text == nullptr || expected_model_path == nullptr ||
        max_tokens != 128 || expected_model_generation <= 0 ||
        env->GetStringLength(prompt) > 7500 || env->GetStringUTFLength(prompt) > 22500 ||
        env->GetStringLength(grammar_text) <= 0 || env->GetStringLength(grammar_text) > 4096 ||
        env->GetStringUTFLength(grammar_text) > 12288) {
        return to_jbyte_array(env, "{\"error\":\"AGENT_FIXTURE_TRANSPORT_REJECTED\"}");
    }
    const char* prompt_str = env->GetStringUTFChars(prompt, nullptr);
    if (prompt_str == nullptr) return nullptr;
    std::string prompt_text(prompt_str);
    env->ReleaseStringUTFChars(prompt, prompt_str);
    const char* grammar_chars = env->GetStringUTFChars(grammar_text, nullptr);
    if (grammar_chars == nullptr) return nullptr;
    std::string grammar_str(grammar_chars);
    env->ReleaseStringUTFChars(grammar_text, grammar_chars);

    // Same lock owns exact load identity, true tokenization and generation.
    // No gap between budget check and dispatch into native prefill.
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    const char* path = env->GetStringUTFChars(expected_model_path, nullptr);
    if (path == nullptr) return nullptr;
    const bool matches = g_model != nullptr && g_ctx != nullptr && g_vocab != nullptr &&
                         g_loaded_model_path == path && g_loaded_model_generation == expected_model_generation &&
                         !g_loaded_ara_reason && llama_n_ctx(g_ctx) == 4096;
    env->ReleaseStringUTFChars(expected_model_path, path);
    if (!matches) return to_jbyte_array(env, "{\"error\":\"AGENT_FIXTURE_OWNER_REJECTED\"}");
    std::string result = run_generation_locked(env, prompt_text, grammar_str, max_tokens,
        expected_cancel_epoch, true, nullptr, -1.0f,
        PromptOverflowPolicy::REJECT_EXACT_AGENT_FIXTURE_OVERFLOW);
    return to_jbyte_array(env, result);
}
#endif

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

} // extern "C"
