// Puente JNI mínimo para whisper.cpp. Devuelve bytes UTF-8 (no NewStringUTF)
// porque Whisper puede emitir secuencias UTF-8 parciales que rompen el "modified UTF-8" de JNI.
#include <jni.h>
#include <string>
#include <android/log.h>
#include "whisper.h"

#define TAG "WhisperJni"

extern "C" JNIEXPORT jlong JNICALL
Java_com_memoriaos_stt_WhisperNative_nativeInit(JNIEnv *env, jclass, jstring modelPath) {
    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);
    if (ctx == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "No se pudo cargar el modelo");
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_memoriaos_stt_WhisperNative_nativeTranscribe(JNIEnv *env, jclass, jlong handle,
                                                      jfloatArray samples, jstring language,
                                                      jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr) return env->NewByteArray(0);

    const char *lang = env->GetStringUTFChars(language, nullptr);
    std::string langStr(lang);
    env->ReleaseStringUTFChars(language, lang);

    // Charlas (en segundo plano): calidad antes que velocidad. 5 alternativas y reintento si sale trabado.
    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    p.print_realtime = false;
    p.print_progress = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.translate = false;
    p.language = langStr.c_str();
    p.n_threads = threads;
    p.no_context = true;       // cada segmento VAD es independiente: evita "arrastre" de alucinaciones
    p.suppress_blank = true;
    p.beam_search.beam_size = 5;
    p.greedy.best_of = 5;
    p.temperature_inc = 0.2f;
    p.entropy_thold = 2.4f;
    p.logprob_thold = -1.0f;

    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    int rc = whisper_full(ctx, p, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "whisper_full rc=%d", rc);
        return env->NewByteArray(0);
    }

    std::string out;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        if (text) out += text;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(out.size()),
                            reinterpret_cast<const jbyte *>(out.data()));
    return result;
}

// Igual que nativeTranscribe pero devuelve cada segmento con su tiempo: "t0\tt1\ttexto\n" (t en centésimas de segundo).
// audio_ctx > 0 achica la ventana del encoder para audio corto (mucho más rápido que procesar siempre 30 s).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_memoriaos_stt_WhisperNative_nativeTranscribeTimed(JNIEnv *env, jclass, jlong handle,
                                                           jfloatArray samples, jstring language,
                                                           jint threads, jint audioCtx, jstring prompt) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr) return env->NewByteArray(0);
    const char *lang = env->GetStringUTFChars(language, nullptr);
    std::string langStr(lang);
    env->ReleaseStringUTFChars(language, lang);

    // audioCtx == -1 → MODO CALIDAD (charlas, en segundo plano): ventana completa, búsqueda con 5 alternativas
    // y reintento con temperatura si sale trabado/repetido. Más lento, pero transcribe mucho mejor.
    const bool quality = audioCtx == -1;
    whisper_full_params p = whisper_full_default_params(quality ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    p.print_realtime = false;
    p.print_progress = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.translate = false;
    p.language = langStr.c_str();
    p.n_threads = threads;
    p.no_context = true;
    p.no_timestamps = false;
    p.suppress_blank = true;
    if (quality) {
        p.beam_search.beam_size = 5;
        p.greedy.best_of = 5;
        p.temperature_inc = 0.2f;
        p.entropy_thold = 2.4f;
        p.logprob_thold = -1.0f;
    } else {
        p.temperature_inc = 0.0f;
        if (audioCtx > 0) p.audio_ctx = audioCtx;
    }
    std::string promptStr;
    if (prompt != nullptr) {
        const char *pr = env->GetStringUTFChars(prompt, nullptr);
        promptStr = pr;
        env->ReleaseStringUTFChars(prompt, pr);
    }
    // Pista de vocabulario (p. ej. voseo "recordame"): mejora mucho el reconocimiento de comandos cortos.
    if (!promptStr.empty()) p.initial_prompt = promptStr.c_str();

    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    int rc = whisper_full(ctx, p, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0) return env->NewByteArray(0);

    std::string out;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        out += std::to_string(whisper_full_get_segment_t0(ctx, i));
        out += "\t";
        out += std::to_string(whisper_full_get_segment_t1(ctx, i));
        out += "\t";
        if (text) out += text;
        out += "\n";
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_memoriaos_stt_WhisperNative_nativeFree(JNIEnv *, jclass, jlong handle) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx != nullptr) whisper_free(ctx);
}
