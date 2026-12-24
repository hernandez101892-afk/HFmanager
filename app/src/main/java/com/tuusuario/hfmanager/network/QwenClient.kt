package com.tuusuario.hfmanager.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Cliente del Space gratis "HFmanager Qwen" (Qwen3-1.7B Apache 2.0 en CPU).
 * Del nombre sucio de un archivo devuelve título limpio, año, tipo,
 * descripción en español y géneros. Si el Space no responde devuelve null
 * y la app sigue como antes, sin atorarse.
 */
object QwenClient {
    data class Analisis(
        val titulo: String,
        val anio: Int?,
        val tipo: String,
        val descripcion: String,
        val generos: List<String>
    )

    // Caché en memoria por nombre: el M3U se regenera seguido y el Space
    // gratis es lento; no preguntar dos veces por el mismo archivo.
    private val cache = mutableMapOf<String, Analisis?>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun analizar(baseUrl: String, nombreArchivo: String): Analisis? {
        val clave = nombreArchivo.lowercase()
        if (cache.containsKey(clave)) return cache[clave]
        val resultado = try {
            analizarSinCache(baseUrl.trim().trimEnd('/'), nombreArchivo)
        } catch (_: Exception) {
            null
        }
        cache[clave] = resultado
        return resultado
    }

    private fun analizarSinCache(base: String, nombreArchivo: String): Analisis? {
        if (base.isEmpty()) return null
        // API de cola de Gradio 5: join -> event_id, data -> SSE con el resultado.
        val cuerpo = JSONObject().put("data", JSONArray().put(nombreArchivo)).toString()
        val joinReq = Request.Builder()
            .url("$base/gradio_api/queue/join")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()
        val eventId = client.newCall(joinReq).execute().use { r ->
            if (!r.isSuccessful) return null
            JSONObject(r.body?.string() ?: return null).optString("event_id", "")
        }
        if (eventId.isEmpty()) return null

        val dataReq = Request.Builder()
            .url("$base/gradio_api/queue/data?event_id=$eventId")
            .build()
        val textoJson = client.newCall(dataReq).execute().use { r ->
            if (!r.isSuccessful) return null
            val fuente = r.body?.source() ?: return null
            var resultado: String? = null
            while (!fuente.exhausted()) {
                val linea = fuente.readUtf8Line() ?: break
                if (!linea.startsWith("data:")) continue
                val evento = try {
                    JSONObject(linea.removePrefix("data:").trim())
                } catch (_: Exception) {
                    continue
                }
                when (evento.optString("msg")) {
                    "process_completed" -> {
                        resultado = evento.optJSONObject("output")
                            ?.optJSONArray("data")?.optString(0, "")
                        break
                    }
                    "process_failed", "queue_full" -> return null
                }
            }
            resultado
        } ?: return null

        val datos = try {
            JSONObject(textoJson)
        } catch (_: Exception) {
            return null
        }
        val titulo = datos.optString("titulo", "").trim()
        if (titulo.isEmpty()) return null
        val anio = datos.optInt("anio", 0).takeIf { it in 1900..2100 }
        val generos = mutableListOf<String>()
        val arr = datos.optJSONArray("generos")
        if (arr != null) for (i in 0 until arr.length()) {
            arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { generos.add(it) }
        }
        return Analisis(
            titulo = titulo,
            anio = anio,
            tipo = datos.optString("tipo", "pelicula").lowercase(),
            descripcion = datos.optString("descripcion", "").trim(),
            generos = generos.take(3)
        )
    }
}
