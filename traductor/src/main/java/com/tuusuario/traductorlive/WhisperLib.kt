package com.tuusuario.traductorlive

import android.os.Build
import android.util.Log
import java.io.File

/**
 * Puente JNI a whisper.cpp compilado dentro de la app (ver cpp/jni.c).
 * OJO: los nombres de esta clase y sus métodos son el contrato JNI y
 * proguard-rules.pro los protege de la ofuscación.
 */
object WhisperLib {
    init {
        var cargada = false
        // Variante rápida si el CPU la soporta (igual que el ejemplo oficial).
        try {
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
            val cpuInfo = try {
                File("/proc/cpuinfo").readText()
            } catch (e: Exception) {
                ""
            }
            when {
                abi == "arm64-v8a" && cpuInfo.contains("fphp") -> {
                    System.loadLibrary("whisper_v8fp16_va")
                    cargada = true
                }
                abi == "armeabi-v7a" && cpuInfo.contains("vfpv4") -> {
                    System.loadLibrary("whisper_vfpv4")
                    cargada = true
                }
            }
        } catch (e: Throwable) {
            Log.w("TraductorWhisper", "Variante rápida no cargó, uso la normal", e)
        }
        if (!cargada) System.loadLibrary("whisper")
    }

    @JvmStatic external fun initContext(modelPath: String): Long
    @JvmStatic external fun freeContext(contextPtr: Long)

    /** Devuelve 0 si salió bien. idioma: "auto"/"zh"/"en"/"vi"; translate = salida en inglés. */
    @JvmStatic external fun fullTranscribe(
        contextPtr: Long,
        numThreads: Int,
        audioData: FloatArray,
        idioma: String,
        translate: Boolean
    ): Int

    @JvmStatic external fun getTextSegmentCount(contextPtr: Long): Int
    @JvmStatic external fun getTextSegment(contextPtr: Long, index: Int): String
    @JvmStatic external fun getSegmentNoSpeechProb(contextPtr: Long, index: Int): Float

    /** Logprob promedio del segmento (0 si no hay tokens de texto). */
    @JvmStatic external fun getSegmentAvgLogprob(contextPtr: Long, index: Int): Float

    /** Idioma detectado en la última transcripción ("zh", "en", … o ""). */
    @JvmStatic external fun getDetectedLanguage(contextPtr: Long): String
    @JvmStatic external fun getSystemInfo(): String
}
