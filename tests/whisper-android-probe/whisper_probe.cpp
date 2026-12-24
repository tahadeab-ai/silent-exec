// Test-only compatibility probe: no decoder invocation, microphone, or product route.
#include <jni.h>
#include <android/log.h>
#include <whisper.h>
#include <cmath>
#include <memory>
#include <string>
#include <vector>

namespace {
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
void stage(const char *marker) {
    __android_log_print(ANDROID_LOG_INFO, "WhisperLifecycleQA", "%s", marker);
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_silentexec_android_voice_WhisperLifecycleProbe_nativeContextLifecycle(
    JNIEnv *env, jclass, jstring vad_path, jstring model_path, jfloatArray audio) {
    try {
        if (!audio) return JNI_FALSE;
        const auto count = env->GetArrayLength(audio);
        if (count != 168960) return JNI_FALSE; // exact pinned 10.56s, 16 kHz fixture
        const auto vad = java_string(env, vad_path);
        const auto model = java_string(env, model_path);
        if (env->ExceptionCheck() || vad.empty() || model.empty()) return JNI_FALSE;
        std::vector<float> pcm(static_cast<size_t>(count));
        env->GetFloatArrayRegion(audio, 0, count, pcm.data());
        if (env->ExceptionCheck()) return JNI_FALSE;
        for (float sample : pcm) if (!std::isfinite(sample) || sample < -1 || sample > 1) return JNI_FALSE;

        auto vad_params = whisper_vad_default_context_params();
        vad_params.use_gpu = false;
        vad_params.n_threads = 1;
        std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)> vctx(
            whisper_vad_init_from_file_with_params(vad.c_str(), vad_params), &whisper_vad_free);
        if (!vctx) return JNI_FALSE;
        std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)> segments(
            whisper_vad_segments_from_samples(vctx.get(), whisper_vad_default_params(), pcm.data(), count),
            &whisper_vad_free_segments);
        if (!segments || whisper_vad_segments_n_segments(segments.get()) <= 0) return JNI_FALSE;
        stage("vad_positive");
        segments.reset();
        vctx.reset();
        stage("vad_released");

        auto ctx_params = whisper_context_default_params();
        ctx_params.use_gpu = false;
        std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
            whisper_init_from_file_with_params(model.c_str(), ctx_params), &whisper_free);
        if (!context) return JNI_FALSE;
        stage("whisper_context_initialized");
        context.reset();
        stage("whisper_context_released");
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE; // RAII frees every context on all failure paths.
    }
}
