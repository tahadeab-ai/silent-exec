// Disposable test JNI: real VAD and reduced-context Small inference.
// No product call site, user recording, transcript logs or cloud fallback.
#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <cstring>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace {
std::atomic<bool> busy{false};
std::atomic<bool> model_active{false};
struct BusyGuard {
    ~BusyGuard() { busy.store(false); }
};
struct ModelGuard {
    ModelGuard() { model_active.store(true); }
    ~ModelGuard() { model_active.store(false); }
};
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
bool enter() {
    bool expected = false;
    return busy.compare_exchange_strong(expected, true);
}
bool read_pcm(JNIEnv *env, jshortArray audio, Wiped<float> &pcm) {
    Wiped<jshort> shorts(pcm.data.size());
    env->GetShortArrayRegion(audio, 0, static_cast<jsize>(shorts.data.size()), shorts.data.data());
    if (env->ExceptionCheck()) return false;
    for (size_t i = 0; i < shorts.data.size(); ++i) pcm.data[i] = shorts.data[i] / 32768.0f;
    return true;
}
jmethodID method(JNIEnv *env, jobject value, const char *name, const char *signature) {
    if (!value) return nullptr;
    jclass klass = env->GetObjectClass(value);
    if (!klass) return nullptr;
    jmethodID id = env->GetMethodID(klass, name, signature);
    env->DeleteLocalRef(klass);
    return id;
}
// Pinned Whisper invokes these callbacks directly on the whisper_full caller,
// after its encoder/decoder graph. Do not use a JNIEnv on any other thread.
struct Cancellation {
    JNIEnv *env;
    jobject token;
    jmethodID cancelled_method;
    jobject signal;
    jmethodID signal_method;
    std::thread::id owner = std::this_thread::get_id();
    std::atomic<bool> callback_error{false};
    std::atomic<bool> observed_post_compute_cancel{false};
    bool signal_called = false;
    bool read() {
        if (std::this_thread::get_id() != owner) {
            callback_error = true;
            return true;
        }
        const jboolean cancelled = env->CallBooleanMethod(token, cancelled_method);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            callback_error = true;
            return true;
        }
        return cancelled == JNI_TRUE;
    }
};
bool encoder_begin(whisper_context *, whisper_state *, void *opaque) {
    auto *state = static_cast<Cancellation *>(opaque);
    if (state->read()) return false;
    // Optional deterministic fixture handshake only; absent in normal decode.
    // Signal before the graph begins; a separate Kotlin test thread cancels
    // the actual bridge ticket before permitting this callback to return.
    if (state->signal && !state->signal_called) {
        state->signal_called = true;
        const auto proceed = state->env->CallBooleanMethod(state->signal, state->signal_method);
        if (state->env->ExceptionCheck()) {
            state->env->ExceptionClear();
            state->callback_error = true;
            return false;
        }
        if (proceed != JNI_TRUE) {
            state->callback_error = true;
            return false;
        }
    }
    // The pinned engine checks abort after the graph, not preemptively.
    return true;
}
bool abort_after_compute(void *opaque) {
    auto *state = static_cast<Cancellation *>(opaque);
    const bool cancelled = state->read();
    if (cancelled && !state->callback_error) state->observed_post_compute_cancel = true;
    return cancelled;
}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_voice_WhisperSmallBridgeProbe_nativeIsIdle(JNIEnv *, jclass) {
    return !busy.load() && !model_active.load() ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_silentexec_android_voice_WhisperSmallBridgeProbe_nativeVAD(
    JNIEnv *env, jclass, jstring vad_path, jshortArray audio) {
    if (!enter()) return -1;
    BusyGuard guard;
    try {
        if (!audio) return -1;
        const auto count = env->GetArrayLength(audio);
        if (count < 1600 || count > 160000) return -1;
        const auto vad = java_string(env, vad_path);
        if (env->ExceptionCheck() || vad.empty()) return -1;
        whisper_log_set(quiet, nullptr);
        Wiped<float> pcm(static_cast<size_t>(count));
        if (!read_pcm(env, audio, pcm)) return -1;
        auto vp = whisper_vad_default_context_params();
        vp.use_gpu = false;
        vp.n_threads = 1;
        std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)> vctx(
            whisper_vad_init_from_file_with_params(vad.c_str(), vp), &whisper_vad_free);
        if (!vctx) return -1;
        std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)> segments(
            whisper_vad_segments_from_samples(vctx.get(), whisper_vad_default_params(), pcm.data.data(), count),
            &whisper_vad_free_segments);
        if (!segments) return -1;
        const int nseg = whisper_vad_segments_n_segments(segments.get());
        return nseg > 0 ? 1 : (nseg == 0 ? 0 : -1);
    } catch (...) {
        return -1;
    }
}
extern "C" JNIEXPORT jint JNICALL
Java_com_silentexec_android_voice_WhisperSmallBridgeProbe_nativeDecode(
    JNIEnv *env, jclass, jstring model_path, jstring language, jshortArray audio,
    jobject token, jobject signal, jbyteArray output) {
    if (!enter()) return -1;
    BusyGuard guard;
    try {
        // Positive return: UTF-8 byte length; 0: no text; -1: failure;
        // -2: cancellation before/after compute; -3: verified post-encoder abort.
        if (!audio || !token || !output) return -1;
        const auto count = env->GetArrayLength(audio);
        constexpr int out_cap = 16384;
        if (count < 1600 || count > 40960 || env->GetArrayLength(output) != out_cap) return -1;
        const auto model = java_string(env, model_path);
        const auto lang = java_string(env, language);
        if (env->ExceptionCheck() || model.empty() || (lang != "en" && lang != "ar")) return -1;
        const auto cancel_method = method(env, token, "isCancelled", "()Z");
        if (env->ExceptionCheck() || !cancel_method) return -1;
        const auto signal_method = signal ? method(env, signal, "onEncoderStarted", "()Z") : nullptr;
        if (env->ExceptionCheck() || (signal && !signal_method)) return -1;
        Cancellation cancellation{env, token, cancel_method, signal, signal_method};
        if (cancellation.read()) return cancellation.callback_error ? -1 : -2;
        whisper_log_set(quiet, nullptr);
        Wiped<float> pcm(static_cast<size_t>(count));
        if (!read_pcm(env, audio, pcm)) return -1;
        auto cp = whisper_context_default_params();
        cp.use_gpu = false;
        // Declared before the context, hence cleared only after actual free.
        ModelGuard model_guard;
        std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
            whisper_init_from_file_with_params(model.c_str(), cp), &whisper_free);
        if (!context || whisper_n_audio_ctx(context.get()) < 128) return -1;
        if (cancellation.read()) return cancellation.callback_error ? -1 : -2;
        auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.n_threads = 2;
        params.audio_ctx = 128; // reduced test context only; not an accuracy benchmark.
        params.language = lang.c_str();
        params.detect_language = false;
        params.translate = false;
        params.no_context = true;
        params.no_timestamps = true;
        params.single_segment = true;
        params.print_special = false;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_timestamps = false;
        params.max_tokens = 16;
        params.temperature_inc = 0.0f;
        params.encoder_begin_callback = encoder_begin;
        params.encoder_begin_callback_user_data = &cancellation;
        params.abort_callback = abort_after_compute;
        params.abort_callback_user_data = &cancellation;
        const int status = whisper_full(context.get(), params, pcm.data.data(), count);
        if (cancellation.callback_error) return -1;
        if (cancellation.observed_post_compute_cancel) {
            // Pinned whisper_full returns -6 for a post-encoder abort.
            return status == -6 ? -3 : -1;
        }
        if (cancellation.read()) return cancellation.callback_error ? -1 : -2;
        if (status != 0 || signal) return -1; // cancelled fixture must prove -3.
        Wiped<jbyte> bytes(out_cap);
        size_t written = 0;
        const int segments = whisper_full_n_segments(context.get());
        if (segments < 0 || segments > 16) return -1;
        for (int i = 0; i < segments; ++i) {
            const char *text = whisper_full_get_segment_text(context.get(), i);
            if (!text) return -1;
            const size_t remaining = out_cap - written;
            const size_t n = strnlen(text, remaining + 1);
            if (n > remaining) return -1;
            std::memcpy(bytes.data.data() + written, text, n);
            written += n;
        }
        if (cancellation.read()) return cancellation.callback_error ? -1 : -2;
        if (written > 0) {
            env->SetByteArrayRegion(output, 0, static_cast<jsize>(written), bytes.data.data());
            if (env->ExceptionCheck()) return -1;
        }
        return static_cast<jint>(written);
    } catch (...) {
        return -1;
    }
}
