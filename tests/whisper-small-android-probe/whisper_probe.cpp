// Test-only, private JNI bridge. No product call site or transcript output.
#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <memory>
#include <string>
#include <vector>
#include <cstdint>

namespace {
std::atomic_flag busy = ATOMIC_FLAG_INIT;
struct BusyGuard { ~BusyGuard() { busy.clear(); } };
template<class T> struct Wiped {
    explicit Wiped(size_t count) : data(count) {}
    ~Wiped() {
        volatile T *p = data.data();
        for (size_t i = 0; i < data.size(); ++i) p[i] = T{};
    }
    std::vector<T> data;
};
std::string java_string(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result;
    try { result.assign(chars); }
    catch (...) { env->ReleaseStringUTFChars(value, chars); throw; }
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
void quiet(enum ggml_log_level, const char *, void *) {}
struct AbortEvidence {
    std::atomic<unsigned> calls{0};
};
// CI injects Stop at the first genuine Whisper encoder abort callback, not before
// entering whisper_full. The pinned engine invokes this after its encoder graph.
// This proves reduced-context callback wiring and cleanup, not preemption.
// Product Stop must be an external, generation-owned atomic signal.
bool stop_at_compute(void *opaque) {
    auto *state = static_cast<AbortEvidence *>(opaque);
    state->calls.fetch_add(1, std::memory_order_relaxed);
    return true;
}
}
extern "C" JNIEXPORT jint JNICALL
Java_com_silentexec_android_voice_WhisperSmallProbe_nativeVADAndAbort(
    JNIEnv *env, jclass, jstring vad_path, jstring model_path, jshortArray audio) {
    if (busy.test_and_set()) return -1;
    BusyGuard guard;
    // Status only: 1 means no speech before model load; 2 means actual
    // whisper_full reached a Whisper post-encoder abort callback and returned nonzero.
    // Everything else is failure. No text retrieval, no output logs.
    try {
        if (!audio) return -2;
        const auto count = env->GetArrayLength(audio);
        if (count < 1600 || count > 160000) return -2;
        const auto vad = java_string(env, vad_path);
        const auto model = java_string(env, model_path);
        if (env->ExceptionCheck() || vad.empty() || model.empty()) return -2;
        whisper_log_set(quiet, nullptr);
        Wiped<jshort> shorts(static_cast<size_t>(count));
        Wiped<float> pcm(static_cast<size_t>(count));
        env->GetShortArrayRegion(audio, 0, count, shorts.data.data());
        if (env->ExceptionCheck()) return -2;
        for (int i = 0; i < count; ++i) pcm.data[i] = shorts.data[i] / 32768.0f;
        auto vp = whisper_vad_default_context_params();
        vp.use_gpu = false;
        vp.n_threads = 1;
        std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)> vctx(
            whisper_vad_init_from_file_with_params(vad.c_str(), vp), &whisper_vad_free);
        if (!vctx) return -3;
        std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)> segments(
            whisper_vad_segments_from_samples(vctx.get(), whisper_vad_default_params(), pcm.data.data(), count),
            &whisper_vad_free_segments);
        if (!segments) return -3;
        const int nseg = whisper_vad_segments_n_segments(segments.get());
        segments.reset();
        vctx.reset();
        if (nseg == 0) return 1;
        auto cp = whisper_context_default_params();
        cp.use_gpu = false;
        std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
            whisper_init_from_file_with_params(model.c_str(), cp), &whisper_free);
        if (!context) return -4;
        constexpr int test_audio_ctx = 128;
        if (whisper_n_audio_ctx(context.get()) < test_audio_ctx) return -4;
        auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        // Deliberately reduced context: do not repeat the prohibitively slow
        // default 30-second x86 encoder. Not an accuracy or latency benchmark.
        params.audio_ctx = test_audio_ctx;
        params.n_threads = 2;
        params.language = "en";
        params.detect_language = false;
        params.translate = false;
        params.no_context = true;
        params.no_timestamps = true;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_timestamps = false;
        params.print_special = false;
        params.max_tokens = 32;
        params.temperature_inc = 0.0f;
        AbortEvidence abort;
        params.abort_callback = stop_at_compute;
        params.abort_callback_user_data = &abort;
        const int status = whisper_full(context.get(), params, pcm.data.data(), count);
        context.reset();
        // Pinned whisper_full propagates post-encoder abort as -6.
        return status == -6 && abort.calls.load() > 0 ? 2 : -5;
    } catch (...) {
        return -6;
    }
}
