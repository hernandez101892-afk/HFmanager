package com.tuusuario.traductorlive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Cliente de Hugging Face Inference.
 *
 * OJO: el host viejo api-inference.huggingface.co fue retirado; hoy es
 * https://router.huggingface.co/hf-inference/models/<modelo>
 * (verificado en docs de Inference Providers, dic 2026).
 * El token necesita permiso "Make calls to Inference Providers".
 */
class HfClient(private val token: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun post(model: String, body: ByteArray, contentType: String): String {
        var lastError = ""
        repeat(2) { intento ->
            val request = Request.Builder()
                .url("https://router.huggingface.co/hf-inference/models/$model")
                .addHeader("Authorization", "Bearer $token")
                .post(body.toRequestBody(contentType.toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string() ?: ""
                if (response.isSuccessful) return text
                lastError = "HTTP ${response.code}: ${text.take(200)}"
                // 503 = modelo cargando: esperar y reintentar una vez.
                if (response.code == 503 && intento == 0) {
                    val espera = try {
                        JSONObject(text).optDouble("estimated_time", 10.0)
                    } catch (e: Exception) {
                        10.0
                    }
                    Thread.sleep((espera.coerceIn(2.0, 30.0) * 1000).toLong())
                } else {
                    throw RuntimeException(lastError)
                }
            }
        }
        throw RuntimeException(lastError)
    }

    /** Whisper: WAV en el cuerpo, respuesta {"text": "..."}. */
    fun transcribir(wav: ByteArray): String {
        val json = post("openai/whisper-large-v3-turbo", wav, "audio/wav")
        return JSONObject(json).optString("text").trim()
    }

    /**
     * Traduce a español. Principal: NLLB-200 con src_lang/tgt_lang
     * (códigos Flores-200: zho_Hans, eng_Latn, spa_Latn).
     * Respaldo: Helsinki-NLP opus-mt (un modelo por par de idiomas).
     * Respuesta de ambos: [{"translation_text": "..."}]
     */
    fun traducir(texto: String, idiomaOrigen: String): String {
        val src = if (idiomaOrigen == "zh") "zho_Hans" else "eng_Latn"
        try {
            val payload = JSONObject().apply {
                put("inputs", texto)
                put("parameters", JSONObject().apply {
                    put("src_lang", src)
                    put("tgt_lang", "spa_Latn")
                })
            }
            return parseTraduccion(
                post("facebook/nllb-200-distilled-600M", payload.toString().toByteArray(), "application/json")
            )
        } catch (e: Exception) {
            val modelo = if (idiomaOrigen == "zh") "Helsinki-NLP/opus-mt-zh-es" else "Helsinki-NLP/opus-mt-en-es"
            val payload = JSONObject().put("inputs", texto)
            return parseTraduccion(
                post(modelo, payload.toString().toByteArray(), "application/json")
            )
        }
    }

    private fun parseTraduccion(json: String): String {
        val trimmed = json.trim()
        return if (trimmed.startsWith("[")) {
            JSONArray(trimmed).optJSONObject(0)?.optString("translation_text")?.trim() ?: ""
        } else {
            JSONObject(trimmed).optString("translation_text").trim()
        }
    }
}
