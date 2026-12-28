package com.tuusuario.traductorlive

import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Inglés -> español EN EL CELULAR con ML Kit Translate (gratis, offline
 * después de bajar el modelo de idioma una vez, ~30 MB). Sin cuentas ni
 * cuotas. Si ML Kit falla por lo que sea, se muestra el inglés de Whisper
 * tal cual: nunca truena ni deja sin subtítulo (en la 2.0 un NPE interno
 * de ML Kit se mostró crudo en pantalla; por eso todo va con try/catch).
 */
object TraductorEs {

    private val traductores = mutableMapOf<String, Translator>()
    private val modelosListos = mutableSetOf<String>()

    @Synchronized
    private fun cliente(origen: String): Translator {
        return traductores.getOrPut(origen) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(origen)
                    .setTargetLanguage(TranslateLanguage.SPANISH)
                    .build()
            )
        }
    }

    /**
     * Origen para ML Kit. Manda el idioma que detectó Whisper (o el que
     * Carlos fijó en la UI); sin pista: chino si hay CJK, vietnamita si
     * hay letras propias del vietnamita (ă â đ ê ô ơ ư y tonos), si no
     * inglés. Sin esto el vietnamita caía como inglés y ML Kit lo
     * traducía mal (2.6).
     */
    fun detectarOrigen(texto: String, pista: String = ""): String = when {
        pista == "vi" -> TranslateLanguage.VIETNAMESE
        pista == "zh" -> TranslateLanguage.CHINESE
        pista == "en" -> TranslateLanguage.ENGLISH
        texto.any { it in '\u4e00'..'\u9fff' } -> TranslateLanguage.CHINESE
        texto.any { it.lowercaseChar() in "ăâđêôơưạảấầẩẫậắằẳẵặẹẻẽếềểễệịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ" } ->
            TranslateLanguage.VIETNAMESE
        else -> TranslateLanguage.ENGLISH
    }

    /**
     * Baja el modelo inglés-español si falta. Bloqueante con espera máxima;
     * devuelve true si ya se puede traducir offline.
     */
    fun asegurarModelo(origen: String = TranslateLanguage.ENGLISH): Boolean {
        if (origen in modelosListos) return true
        return try {
        val espera = CountDownLatch(1)
        var ok = false
        // Sin exigir Wi-Fi: Carlos decide; son ~30 MB una sola vez.
        cliente(origen).downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { ok = true; espera.countDown() }
            .addOnFailureListener { e ->
                Log.w("TraductorWhisper", "ML Kit no bajó el modelo", e)
                espera.countDown()
            }
        espera.await(180, TimeUnit.SECONDS)
        if (ok) modelosListos.add(origen)
        ok
        } catch (e: Exception) {
            Log.w("TraductorWhisper", "ML Kit tronó bajando el modelo", e)
            false
        }
    }

    /**
     * Traduce directo al español desde el idioma original (chino,
     * inglés o vietnamita), sin pasar por inglés como puente: un solo
     * paso pierde
     * menos sentido. Si ML Kit no puede, devuelve el texto original.
     */
    fun aEspanol(texto: String, pistaIdioma: String = ""): String {
        if (texto.isBlank()) return texto
        val origen = detectarOrigen(texto, pistaIdioma)
        return try {
        if (!asegurarModelo(origen)) return texto
        val espera = CountDownLatch(1)
        var salida: String? = null
        cliente(origen).translate(texto)
            .addOnSuccessListener { salida = it; espera.countDown() }
            .addOnFailureListener { e ->
                Log.w("TraductorWhisper", "ML Kit falló traduciendo", e)
                espera.countDown()
            }
        espera.await(20, TimeUnit.SECONDS)
        salida?.takeIf { it.isNotBlank() } ?: texto
        } catch (e: Exception) {
            Log.w("TraductorWhisper", "ML Kit tronó traduciendo", e)
            texto
        }
    }
}
