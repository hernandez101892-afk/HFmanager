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

    private var traductor: Translator? = null
    @Volatile private var modeloListo = false

    @Synchronized
    private fun cliente(): Translator {
        return traductor ?: Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.SPANISH)
                .build()
        ).also { traductor = it }
    }

    /**
     * Baja el modelo inglés-español si falta. Bloqueante con espera máxima;
     * devuelve true si ya se puede traducir offline.
     */
    fun asegurarModelo(): Boolean {
        if (modeloListo) return true
        return try {
        val espera = CountDownLatch(1)
        var ok = false
        // Sin exigir Wi-Fi: Carlos decide; son ~30 MB una sola vez.
        cliente().downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { ok = true; espera.countDown() }
            .addOnFailureListener { e ->
                Log.w("TraductorWhisper", "ML Kit no bajó el modelo", e)
                espera.countDown()
            }
        espera.await(180, TimeUnit.SECONDS)
        modeloListo = ok
        ok
        } catch (e: Exception) {
            Log.w("TraductorWhisper", "ML Kit tronó bajando el modelo", e)
            false
        }
    }

    /** Traduce o devuelve el texto en inglés si ML Kit no puede. Bloqueante. */
    fun aEspanol(textoEn: String): String {
        if (textoEn.isBlank()) return textoEn
        return try {
        if (!asegurarModelo()) return textoEn
        val espera = CountDownLatch(1)
        var salida: String? = null
        cliente().translate(textoEn)
            .addOnSuccessListener { salida = it; espera.countDown() }
            .addOnFailureListener { e ->
                Log.w("TraductorWhisper", "ML Kit falló traduciendo", e)
                espera.countDown()
            }
        espera.await(20, TimeUnit.SECONDS)
        salida?.takeIf { it.isNotBlank() } ?: textoEn
        } catch (e: Exception) {
            Log.w("TraductorWhisper", "ML Kit tronó traduciendo", e)
            textoEn
        }
    }
}
