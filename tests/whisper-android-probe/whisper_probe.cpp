// Test-only JNI runtime surface. No microphone, App Service, or action execution.
// Input is a bounded PCM 16 kHz mono float fixture and verified app-owned paths.
#include <jni.h>
#include <whisper.h>

#include <cmath>
#include <memory>
#include <string>
#include <vector>
#include <utility>

namespace {
std::string java_string(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result;
    try {
        result.assign(chars);
    } catch (...) {
        env->ReleaseStringUTFChars(value, chars);
        throw;
    }
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
struct ProbeResult {
    jint status;
    std::string text;
};

ProbeResult transcribe(JNIEnv *env, jstring vad_path, jstring model_path, jstring language, jfloatArray audio) {
    try {
        if (!audio) return {-1, {}};
        const auto count = env->GetArrayLength(audio);
        if (count <= 0 || count > 30 * 16000) return {-1, {}};
        const auto vad = java_string(env, vad_path);
        const auto model = java_string(env, model_path);
        const auto lang = java_string(env, language);
        if (env->ExceptionCheck() || vad.empty() || model.empty() || (lang != "ar" && lang != "en")) return {-1, {}};
        std::vector<float> pcm(static_cast<size_t>(count));
        env->GetFloatArrayRegion(audio, 0, count, pcm.data());
        if (env->ExceptionCheck()) return {-1, {}};
        for (float sample : pcm) if (!std::isfinite(sample) || sample < -1 || sample > 1) return {-1, {}};

        auto vad_params = whisper_vad_default_context_params();
        vad_params.use_gpu = false;
        vad_params.n_threads = 4;
        std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)> vctx(
            whisper_vad_init_from_file_with_params(vad.c_str(), vad_params), &whisper_vad_free);
        if (!vctx) return {-2, {}};
        std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)> segments(
            whisper_vad_segments_from_samples(vctx.get(), whisper_vad_default_params(), pcm.data(), count),
            &whisper_vad_free_segments);
        if (!segments) return {-2, {}};
        const int speech = whisper_vad_segments_n_segments(segments.get());
        if (speech <= 0) return {speech == 0 ? 0 : -2, {}};

        auto ctx_params = whisper_context_default_params();
        ctx_params.use_gpu = false;
        std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
            whisper_init_from_file_with_params(model.c_str(), ctx_params), &whisper_free);
        if (!context) return {-3, {}};
        auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.language = lang.c_str();
        params.translate = false;
        params.n_threads = 4;
        params.temperature = 0;
        params.temperature_inc = 0;
        params.greedy.best_of = 1;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_timestamps = false;
        params.no_timestamps = true;
        if (whisper_full(context.get(), params, pcm.data(), count) != 0) return {-3, {}};
        const int total = whisper_full_n_segments(context.get());
        std::string text;
        for (int i = 0; i < total; ++i) {
            const char *segment = whisper_full_get_segment_text(context.get(), i);
            if (!segment) return {-3, {}};
            text += segment;
            if (text.size() > 65536) return {-3, {}};
        }
        return {total, std::move(text)};
    } catch (...) {
        return {-4, {}};
    }
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_silentexec_android_voice_WhisperAbiProbe_nativeProbe(
    JNIEnv *env, jclass, jstring vad_path, jstring model_path, jstring language, jfloatArray audio) {
    return transcribe(env, vad_path, model_path, language, audio).status;
}

// Raw UTF-8 bytes preserve Arabic and supplementary Unicode, unlike NewStringUTF.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_silentexec_android_voice_WhisperAbiProbe_nativeTranscribe(
    JNIEnv *env, jclass, jstring vad_path, jstring model_path, jstring language, jfloatArray audio) {
    const auto result = transcribe(env, vad_path, model_path, language, audio);
    if (result.status < 0 || env->ExceptionCheck()) return nullptr;
    auto bytes = env->NewByteArray(static_cast<jsize>(result.text.size()));
    if (!bytes) return nullptr;
    if (!result.text.empty()) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(result.text.size()),
                                reinterpret_cast<const jbyte *>(result.text.data()));
    }
    return env->ExceptionCheck() ? nullptr : bytes;
}
