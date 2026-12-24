/* Puente JNI a whisper.cpp (MIT, ggml-org). Adaptado del ejemplo oficial
 * examples/whisper.android, con tres cambios para Traductor LIVE:
 *  - fullTranscribe recibe idioma y translate (salida en ingles),
 *  - devuelve el codigo de whisper_full (0 = ok),
 *  - expone no_speech_prob por segmento para descartar musica/ruido.
 * Los nombres JNI deben coincidir con WhisperLib.kt (objeto, metodos
 * @JvmStatic: la firma es Java_..._WhisperLib_<metodo>, sin $Companion). */
#include <jni.h>
#include <android/log.h>
#include <math.h>
#include <string.h>
#include "whisper.h"

#define UNUSED(x) (void)(x)
#define TAG "TraductorWhisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

JNIEXPORT jlong JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_initContext(
        JNIEnv *env, jobject thiz, jstring model_path_str) {
    UNUSED(thiz);
    const char *model_path = (*env)->GetStringUTFChars(env, model_path_str, NULL);
    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.flash_attn = true; /* mas rapido en CPU moderno */
    struct whisper_context *context =
        whisper_init_from_file_with_params(model_path, cparams);
    (*env)->ReleaseStringUTFChars(env, model_path_str, model_path);
    return (jlong) context;
}

JNIEXPORT void JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_freeContext(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    whisper_free((struct whisper_context *) context_ptr);
}

/* idioma: "auto", "zh", "en", ... translate=1 -> texto en ingles. */
JNIEXPORT jint JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_fullTranscribe(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint num_threads,
        jfloatArray audio_data, jstring idioma_str, jboolean translate) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    jfloat *audio = (*env)->GetFloatArrayElements(env, audio_data, NULL);
    const jsize n = (*env)->GetArrayLength(env, audio_data);
    const char *idioma = idioma_str
        ? (*env)->GetStringUTFChars(env, idioma_str, NULL) : "auto";

    struct whisper_full_params params =
        whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.translate = translate == JNI_TRUE;
    params.language = idioma; /* "auto" = detectar solo */
    params.n_threads = num_threads;
    params.offset_ms = 0;
    params.no_context = true;
    params.no_timestamps = true;
    params.single_segment = false;
    params.suppress_blank = true;
    params.suppress_nst = true;      /* fuera tokens que no son voz */
    params.temperature = 0.0f;
    params.temperature_inc = 0.0f;   /* sin reintentos: con musica inventa */
    params.entropy_thold = 1.8f;     /* estricto: texto repetido = basura */
    params.logprob_thold = -0.8f;
    params.no_speech_thold = 0.5f;
    params.greedy.best_of = 1;

    whisper_reset_timings(context);
    int rc = whisper_full(context, params, audio, n);
    if (rc != 0) {
        LOGI("whisper_full fallo: %d", rc);
    }

    if (idioma_str) {
        (*env)->ReleaseStringUTFChars(env, idioma_str, idioma);
    }
    (*env)->ReleaseFloatArrayElements(env, audio_data, audio, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getTextSegmentCount(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    return whisper_full_n_segments((struct whisper_context *) context_ptr);
}

JNIEXPORT jstring JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getTextSegment(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(thiz);
    const char *text = whisper_full_get_segment_text(
        (struct whisper_context *) context_ptr, index);
    return (*env)->NewStringUTF(env, text ? text : "");
}

JNIEXPORT jfloat JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getSegmentNoSpeechProb(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(env);
    UNUSED(thiz);
    return whisper_full_get_segment_no_speech_prob(
        (struct whisper_context *) context_ptr, index);
}

/* Logprob promedio de los tokens de texto del segmento: el segmento
 * inventado sobre musica suele venir con confianza baja aunque su
 * no_speech_prob no pase el umbral. Se calcula de p por token para no
 * depender de campos nuevos de whisper_token_data. */
JNIEXPORT jfloat JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getSegmentAvgLogprob(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint index) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    const int n_tokens = whisper_full_n_tokens(context, index);
    const whisper_token eot = whisper_token_eot(context);
    double suma = 0.0;
    int cuenta = 0;
    for (int i = 0; i < n_tokens; i++) {
        if (whisper_full_get_token_id(context, index, i) >= eot) continue;
        float p = whisper_full_get_token_p(context, index, i);
        if (p < 1e-6f) p = 1e-6f;
        suma += log((double) p);
        cuenta++;
    }
    return cuenta == 0 ? 0.0f : (jfloat) (suma / cuenta);
}

/* Idioma detectado: con musica Whisper «detecta» idiomas raros; eso
 * delata la alucinacion antes de mostrarla. */
JNIEXPORT jstring JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getDetectedLanguage(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    const int lang_id = whisper_full_lang_id(context);
    const char *lang = lang_id >= 0 ? whisper_lang_str(lang_id) : NULL;
    return (*env)->NewStringUTF(env, lang ? lang : "");
}

JNIEXPORT jstring JNICALL
Java_com_tuusuario_traductorlive_WhisperLib_getSystemInfo(
        JNIEnv *env, jobject thiz) {
    UNUSED(thiz);
    return (*env)->NewStringUTF(env, whisper_print_system_info());
}
