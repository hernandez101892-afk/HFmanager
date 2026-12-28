package com.tuusuario.traductorlive

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Whisper base multilingüe corriendo EN EL CELULAR (whisper.cpp).
 * Gratis y sin cuotas: el modelo se descarga una sola vez (~57 MB) y
 * después todo trabaja sin internet, sin cuentas y sin servidor.
 */
object WhisperEngine {

    const val MODELO_NOMBRE = "ggml-base-q5_1.bin"
    const val MODELO_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"
    const val MODELO_BYTES = 59_707_625L // 56.9 MiB, verificado 2026-12-20
    const val MODELO_SHA256 =
        "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"

    private var contextPtr: Long = 0L

    fun archivoModelo(c: Context): File =
        File(File(c.filesDir, "modelos"), MODELO_NOMBRE)

    /** Listo para usar sin descargar (tamaño exacto; el hash se verifica al cargar). */
    fun modeloDescargado(c: Context): Boolean {
        val f = archivoModelo(c)
        return f.isFile && f.length() == MODELO_BYTES
    }

    /**
     * Descarga el modelo si falta (reanudable con Range, 3 intentos) y
     * verifica tamaño + SHA-256. [progreso] recibe 0..100. Bloqueante:
     * llamar desde un hilo de fondo.
     */
    @Synchronized
    fun asegurarModelo(c: Context, progreso: (Int) -> Unit = {}) {
        val destino = archivoModelo(c)
        if (modeloDescargado(c) && sha256(destino) == MODELO_SHA256) {
            progreso(100)
            return
        }
        destino.parentFile?.mkdirs()
        val parcial = File(destino.parentFile, "$MODELO_NOMBRE.part")
        var ultimoError: Exception? = null
        repeat(3) { intento ->
            try {
                descargar(parcial, progreso)
                if (parcial.length() != MODELO_BYTES) {
                    throw IllegalStateException(
                        "Descarga incompleta: ${parcial.length()} de $MODELO_BYTES bytes"
                    )
                }
                if (sha256(parcial) != MODELO_SHA256) {
                    parcial.delete()
                    throw IllegalStateException("El modelo descargado no coincide (SHA-256)")
                }
                if (destino.exists()) destino.delete()
                if (!parcial.renameTo(destino)) {
                    parcial.copyTo(destino, overwrite = true)
                    parcial.delete()
                }
                progreso(100)
                return
            } catch (e: Exception) {
                ultimoError = e
                Log.w("TraductorWhisper", "Descarga intento ${intento + 1} falló", e)
                Thread.sleep(1500)
            }
        }
        throw IllegalStateException(
            "No se pudo descargar Whisper (57 MB). Revisa tu internet y reintenta. " +
                (ultimoError?.message ?: "")
        )
    }

    private fun descargar(parcial: File, progreso: (Int) -> Unit) {
        var yaTengo = if (parcial.isFile) parcial.length() else 0L
        if (yaTengo > MODELO_BYTES) {
            parcial.delete()
            yaTengo = 0L
        }
        val conn = (URL(MODELO_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            if (yaTengo > 0) setRequestProperty("Range", "bytes=$yaTengo-")
        }
        try {
            val codigo = conn.responseCode
            // 206 = reanuda donde iba; 200 = el servidor manda todo de nuevo.
            val reanuda = codigo == HttpURLConnection.HTTP_PARTIAL && yaTengo > 0
            if (codigo != HttpURLConnection.HTTP_OK && !reanuda) {
                throw IllegalStateException("Descarga HTTP $codigo")
            }
            var bajado = if (reanuda) yaTengo else 0L
            conn.inputStream.use { entrada ->
                FileOutputStream(parcial, reanuda).use { salida ->
                    val buffer = ByteArray(64 * 1024)
                    var ultimoPorcentaje = -1
                    while (true) {
                        val leidos = entrada.read(buffer)
                        if (leidos < 0) break
                        salida.write(buffer, 0, leidos)
                        bajado += leidos
                        val porcentaje =
                            (bajado * 100 / MODELO_BYTES).toInt().coerceIn(0, 100)
                        if (porcentaje != ultimoPorcentaje) {
                            ultimoPorcentaje = porcentaje
                            progreso(porcentaje)
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { entrada ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val leidos = entrada.read(buffer)
                if (leidos < 0) break
                md.update(buffer, 0, leidos)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Carga el modelo en memoria (una vez). Bloqueante, hilo de fondo. */
    @Synchronized
    fun cargar(c: Context, progreso: (Int) -> Unit = {}) {
        if (contextPtr != 0L) return
        asegurarModelo(c, progreso)
        val ptr = WhisperLib.initContext(archivoModelo(c).absolutePath)
        if (ptr == 0L) {
            throw IllegalStateException("Whisper no pudo cargar el modelo en este celular")
        }
        contextPtr = ptr
        Log.i("TraductorWhisper", WhisperLib.getSystemInfo())
    }

    /** Texto + diagnóstico de qué capa descartó (para la burbuja). */
    data class Resultado(val texto: String, val diag: String, val idioma: String = "")

    /**
     * Transcribe un pedazo de audio (16 kHz mono float) en su idioma original.
     * Devuelve "" si no hay voz (música/silencio). Bloqueante, hilo de fondo,
     * y de a un pedazo a la vez (whisper.cpp no es para varios hilos a la vez).
     *
     * Calibración 2.5 con dato real (video de Carlos, 2026-12-25): voz
     * real en LIVE dio avg_logprob −1.74 y el umbral duro −1.6 la tiró
     * («Diag: Space vacío · celular logprob=-1.74», 3 subtítulos en 54 s).
     * El base q5 con puerta espectral vive en −1.5…−1.9 con voz real, así
     * que logprob ya NO es descarte duro: solo descarta combinado
     * (logprob < −1.6 Y no_speech > 0.6) o extremo (logprob < −2.2).
     * −1.74 con no_speech bajo pasa; una invención sobre música suele
     * traer no_speech alto además de logprob bajo. La alucinación la
     * siguen frenando el VAD previo y el filtro de texto.
     */
    @Synchronized
    fun transcribir(c: Context, audio: FloatArray, idioma: String): Resultado {
        cargar(c)
        val hilos = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
        val rc = WhisperLib.fullTranscribe(contextPtr, hilos, audio, idioma, false)
        if (rc != 0) throw IllegalStateException("Whisper falló en este pedazo (código $rc)")
        val detectado = WhisperLib.getDetectedLanguage(contextPtr)
        // Idioma imposible: en auto los LIVE de Carlos son mandarín,
        // inglés o vietnamita (2.6). ja/ko/yue cuentan como mandarín mal
        // detectado (el modelo
        // base confunde seguido con audio de LIVE); otro idioma sí delata
        // música/ruido disfrazado de frase.
        if (idioma == "auto" && detectado.isNotEmpty() &&
            detectado !in setOf("zh", "en", "vi", "es", "ja", "ko", "yue")
        ) {
            Log.i("TraductorWhisper", "Pedazo descartado: idioma detectado $detectado")
            return Resultado("", "idioma=$detectado")
        }
        val partes = mutableListOf<String>()
        var diag = "sin segmentos"
        for (i in 0 until WhisperLib.getTextSegmentCount(contextPtr)) {
            val noSpeech = WhisperLib.getSegmentNoSpeechProb(contextPtr, i)
            if (noSpeech > 0.75f) {
                diag = "no_speech=%.2f".format(noSpeech)
                continue
            }
            val avgLogprob = WhisperLib.getSegmentAvgLogprob(contextPtr, i)
            if (avgLogprob != 0f &&
                (avgLogprob < -2.2f || (avgLogprob < -1.6f && noSpeech > 0.6f))
            ) {
                diag = "logprob=%.2f ns=%.2f".format(avgLogprob, noSpeech)
                continue
            }
            val texto = WhisperLib.getTextSegment(contextPtr, i).trim()
            val motivo = FiltroAlucinacion.motivo(texto)
            if (texto.isEmpty() || motivo != null) {
                diag = "filtro texto (${motivo ?: "vacío"})"
                continue
            }
            if (partes.isEmpty() || !partes.last().equals(texto, ignoreCase = true)) {
                partes.add(texto)
            }
        }
        val resultado = partes.joinToString(" ").trim()
        val motivoFinal = FiltroAlucinacion.motivo(resultado)
        return if (resultado.isEmpty() || motivoFinal != null) {
            Resultado("", if (resultado.isEmpty()) diag else "filtro texto ($motivoFinal)")
        } else {
            Resultado(resultado, "ok idioma=$detectado", detectado)
        }
    }
}
