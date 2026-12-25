package com.tuusuario.traductorlive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Cliente del Space Gradio gratis de Carlos (Whisper + traducción en el Space).
 *
 * Ya NO usa Inference Providers de pago (devolvió HTTP 402 sin créditos).
 * Flujo Gradio 4/5:
 *  1) GET  /config -> dependencies[].id donde api_name == "traducir" (fn_index)
 *  2) POST /gradio_api/upload (multipart, campo "files") -> ["/tmp/gradio/.../audio.wav"]
 *  3) POST /gradio_api/queue/join {data:[{path, meta:{_type:"gradio.FileData"}}, idioma],
 *                                   fn_index, session_hash}
 *  4) GET  /gradio_api/queue/data?session_hash=... (SSE) hasta
 *     msg == "process_completed"; el texto va en output.data[0].
 * El token es opcional: solo se manda si el Space dejara de ser público.
 */
class HfClient(private val baseUrl: String, private val token: String = "") {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS) // 2.5: antes 120 s colgaba la carrera
        .build()

    @Volatile
    private var fnIndexCache: Int = -1

    private fun builder(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        if (token.isNotBlank()) b.addHeader("Authorization", "Bearer $token")
        return b
    }

    private fun fnIndex(): Int {
        if (fnIndexCache >= 0) return fnIndexCache
        var idx = 0
        try {
            client.newCall(builder("$baseUrl/config").build()).execute().use { r ->
                if (r.isSuccessful) {
                    val deps = JSONObject(r.body?.string() ?: "{}").optJSONArray("dependencies")
                    if (deps != null) {
                        for (i in 0 until deps.length()) {
                            val d = deps.optJSONObject(i) ?: continue
                            if (d.optString("api_name") == "traducir") {
                                idx = d.optInt("id", i)
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Sin config se prueba fn_index 0 (única función del Space).
        }
        fnIndexCache = idx
        return idx
    }

    private fun subirWav(wav: ByteArray): String {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "files", "audio.wav",
                wav.toRequestBody("audio/wav".toMediaType())
            )
            .build()
        client.newCall(
            builder("$baseUrl/gradio_api/upload").post(body).build()
        ).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (!r.isSuccessful) throw RuntimeException("Space no aceptó el audio (HTTP ${r.code})")
            val arr = JSONArray(text)
            if (arr.length() == 0) throw RuntimeException("Space no devolvió ruta de audio")
            return arr.optString(0)
        }
    }

    /** Manda el WAV al Space y devuelve el subtítulo en español (o ""). */
    fun traducirAudio(wav: ByteArray, idioma: String): String {
        val path = subirWav(wav)
        val session = UUID.randomUUID().toString().replace("-", "")
        val payload = JSONObject().apply {
            put("data", JSONArray().apply {
                put(JSONObject().apply {
                    put("path", path)
                    put("meta", JSONObject().put("_type", "gradio.FileData"))
                })
                put(idioma)
            })
            put("fn_index", fnIndex())
            put("session_hash", session)
        }
        client.newCall(
            builder("$baseUrl/gradio_api/queue/join")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { r ->
            if (!r.isSuccessful) {
                throw RuntimeException("Space ocupado o dormido (HTTP ${r.code})")
            }
        }
        // SSE: líneas "data: {json}" hasta process_completed / process_failed.
        client.newCall(
            builder("$baseUrl/gradio_api/queue/data?session_hash=$session").build()
        ).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("Sin respuesta del Space (HTTP ${r.code})")
            val source = r.body?.source() ?: throw RuntimeException("Sin respuesta del Space")
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val json = try {
                    JSONObject(line.removePrefix("data:").trim())
                } catch (e: Exception) {
                    continue
                }
                when (json.optString("msg")) {
                    "process_completed" -> {
                        val data = json.optJSONObject("output")?.optJSONArray("data")
                        return data?.optString(0)?.trim() ?: ""
                    }
                    "process_failed", "queue_full" ->
                        throw RuntimeException("El Space falló traduciendo, reintenta")
                }
            }
        }
        throw RuntimeException("El Space tardó demasiado")
    }
}
