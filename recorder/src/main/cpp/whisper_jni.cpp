// JNI for tf.monochrome.recorder.editor.ai.WhisperNative. Every handle is a
// pointer the Kotlin side owns and frees; a zero handle is ignored, so a
// mistake there does nothing rather than crash.
#include <jni.h>

#include <memory>
#include <string>

#include "whisper.h"
#include "whisper_bridge.h"

namespace {

whisper_context* context(jlong handle) { return reinterpret_cast<whisper_context*>(handle); }
recorder::WhisperJob* job(jlong handle) { return reinterpret_cast<recorder::WhisperJob*>(handle); }

std::string utf(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_systemInfo(JNIEnv* env, jobject) {
    return env->NewStringUTF(whisper_print_system_info());
}

// The model file at `path`, on the CPU; 0 if it cannot be read as a model.
JNIEXPORT jlong JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_load(JNIEnv* env, jobject, jstring path) {
    whisper_context_params params = whisper_context_default_params();
    params.use_gpu = false;
    whisper_context* ctx = whisper_init_from_file_with_params(utf(env, path).c_str(), params);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_free(JNIEnv*, jobject, jlong ctx) {
    if (ctx) whisper_free(context(ctx));
}

JNIEXPORT jlong JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_newJob(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new recorder::WhisperJob());
}

JNIEXPORT void JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_freeJob(JNIEnv*, jobject, jlong handle) {
    delete job(handle);
}

JNIEXPORT void JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_cancel(JNIEnv*, jobject, jlong handle) {
    if (handle) job(handle)->cancel.store(true);
}

JNIEXPORT jint JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_progress(JNIEnv*, jobject, jlong handle) {
    return handle ? job(handle)->progress.load() : 0;
}

JNIEXPORT jint JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_status(JNIEnv*, jobject, jlong handle) {
    return handle ? job(handle)->status.load() : -1;
}

// Blocks until done or cancelled: call it off the main thread. Returns the
// transcript's bytes (see whisper_bridge.h), empty when cancelled or failed.
JNIEXPORT jbyteArray JNICALL
Java_tf_monochrome_recorder_editor_ai_WhisperNative_transcribe(
    JNIEnv* env, jobject, jlong ctx, jlong handle, jfloatArray pcm, jstring language, jint threads) {
    std::string out;
    if (ctx && handle && pcm) {
        const jsize count = env->GetArrayLength(pcm);
        jfloat* samples = env->GetFloatArrayElements(pcm, nullptr);
        if (samples) {
            const std::string lang = utf(env, language);
            out = recorder::transcribe(context(ctx), samples, count, lang.empty() ? "auto" : lang.c_str(), threads, *job(handle));
            env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        } else {
            job(handle)->status.store(-1);
        }
    } else if (handle) {
        job(handle)->status.store(-1);
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(out.size()));
    if (result && !out.empty()) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte*>(out.data()));
    }
    return result;
}

}  // extern "C"
