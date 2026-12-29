package com.tuusuario.hfmanager.network

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import com.tuusuario.hfmanager.data.UploadTracker

class ArchiveUploader(
    private val context: Context,
    private val accessKey: String,
    private val secretKey: String,
    tmdbApiKey: String
) : BaseUploader(tmdbApiKey, createClient()) {

    companion object {
        private fun createClient(): OkHttpClient {
            // Archive puede tardar en confirmar un PUT grande ya recibido:
            // readTimeout amplio para no re-subir gigabytes por impaciencia.
            return SharedHttp.client.newBuilder()
                .readTimeout(10, TimeUnit.MINUTES)
                .addInterceptor(ArchiveRetryInterceptor(maxRetries = 5, baseDelayMillis = 2000))
                .build()
        }
    }

    class ArchiveRetryInterceptor(
        private val maxRetries: Int = 5,
        private val baseDelayMillis: Long = 2000
    ) : Interceptor {

        /**
         * Si el PUT ya llegó completo a Archive (mismo nombre y tamaño en
         * los metadatos), no se re-sube: se da por bueno. Esto pasaba con
         * películas de >1 GB: Archive recibía todo, la confirmación se
         * perdía o tardaba, y el reintento subía el archivo otra vez,
         * quedando en 100% sin pasar a la siguiente.
         */
        private fun yaEstaEnArchive(request: Request): Boolean {
            return try {
                if (request.method != "PUT") return false
                val esperado = request.body?.contentLength() ?: return false
                if (esperado <= 0) return false
                val segmentos = request.url.pathSegments
                if (segmentos.size < 2) return false
                val item = segmentos[0]
                val archivo = segmentos[1]
                val clienteSimple = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url("https://archive.org/metadata/$item")
                    .build()
                clienteSimple.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    val json = JSONObject(resp.body?.string() ?: return false)
                    val files = json.optJSONArray("files") ?: return false
                    for (i in 0 until files.length()) {
                        val f = files.getJSONObject(i)
                        if (f.optString("name") == archivo &&
                            f.optString("size").toLongOrNull() == esperado
                        ) return true
                    }
                    false
                }
            } catch (e: Exception) {
                false
            }
        }

        private fun respuestaVerificada(request: Request): Response {
            UploadTracker.addLog("ARCHIVE: el archivo ya estaba completo en Archive; no se re-sube y se sigue con la siguiente.")
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK (verificado en Archive)")
                .body("".toResponseBody(null))
                .build()
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            var lastException: IOException? = null
            var tryCount = 0

            while (tryCount < maxRetries) {
                try {
                    if (UploadTracker.isCancelled.value) throw IOException("Operation cancelled by user")
                    if (tryCount > 0) {
                        val sleepTime = baseDelayMillis * tryCount
                        UploadTracker.addLog("NETWORK [Reintento $tryCount/$maxRetries]: Reconectando con Archive S3 en ${sleepTime}ms...")
                        Thread.sleep(sleepTime)
                    }
                    val response = chain.proceed(request)
                    if (response.isSuccessful) return response
                    
                    val code = response.code
                    if (code == 502 || code == 503 || code == 504 || code == 408) {
                        response.close()
                        if (yaEstaEnArchive(request)) return respuestaVerificada(request)
                        tryCount++
                        continue
                    }
                    return response
                } catch (e: IOException) {
                    if (UploadTracker.isCancelled.value || e.message?.contains("cancelled") == true) {
                        throw IOException("Operation cancelled by user")
                    }
                    if (yaEstaEnArchive(request)) return respuestaVerificada(request)
                    lastException = e
                    tryCount++
                    UploadTracker.addLog("NETWORK_ALERT: Interrupción de señal detectada (${e.message}). Reintentando...")
                }
            }
            throw lastException ?: IOException("Error crítico de red en Archive S3 tras $maxRetries intentos.")
        }
    }

    data class FileMetadata(
        val originalName: String,
        val newName: String,
        val size: Long,
        val uploadUri: Uri? = null
    )

    interface ProgressListener {
        fun onProgress(bytesWritten: Long, totalBytes: Long)
    }

    suspend fun calculateMetadata(uri: Uri, tmdbId: String, extension: String, prefijoTitulo: String = "", tituloOverride: String = ""): FileMetadata = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var originalName = "unknown_file"
        var size: Long = 0

        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (nameIndex != -1) originalName = cursor.getString(nameIndex)
                if (sizeIndex != -1) size = cursor.getLong(sizeIndex)
            }
        }

        val uploadUri = Faststart.prepare(context, uri, originalName)
        formatWarning(uploadUri)?.let { UploadTracker.addLog("FORMATO $originalName: $it") }
        UploadTracker.updateState(UploadTracker.UploadState.Processing(originalName, "Calculando hash SHA-256 de forma asíncrona..."))

        // Mismo hash y mismo nombre que Hugging Face: tmdb_<id>_<hash8>.<ext>
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var bytesRead: Int
        var calculatedSize: Long = 0
        resolver.openInputStream(uploadUri)?.use { inputStream ->
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                if (UploadTracker.isCancelled.value) {
                    throw IOException("Operation cancelled by user")
                }
                digest.update(buffer, 0, bytesRead)
                calculatedSize += bytesRead
            }
        } ?: throw IOException("No se pudo abrir el flujo de entrada para el archivo local")
        if (size == 0L) size = calculatedSize
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val newName = MovieNaming.fileName(tmdbId, sha256, extension, tituloOverride.ifEmpty { prefijoTitulo + originalName })

        // Igual que en HF: uploadUri solo para el temporal de faststart.
        return@withContext FileMetadata(originalName, newName, calculatedSize, uploadUri.takeIf { it != uri })
    }

    suspend fun uploadFile(
        itemIdentifier: String,
        uri: Uri,
        metadata: FileMetadata,
        progressListener: ProgressListener? = null
    ): String = withContext(Dispatchers.IO) {
        val url = "https://s3.us.archive.org/$itemIdentifier/${Uri.encode(metadata.newName)}"

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = metadata.size

            override fun writeTo(sink: BufferedSink) {
                context.contentResolver.openInputStream(metadata.uploadUri ?: uri)?.use { inputStream ->
                    val buffer = ByteArray(128 * 1024)
                    var bytesWritten: Long = 0
                    var read: Int

                    while (inputStream.read(buffer).also { read = it } != -1) {
                        if (UploadTracker.isCancelled.value) throw IOException("Operation cancelled by user")
                        sink.write(buffer, 0, read)
                        bytesWritten += read
                        val pct = bytesWritten.toFloat() / metadata.size.toFloat()

                        UploadTracker.updateState(UploadTracker.UploadState.Uploading(
                            metadata.originalName, metadata.newName, bytesWritten, metadata.size, pct
                        ))
                        progressListener?.onProgress(bytesWritten, metadata.size)
                        if (bytesWritten >= metadata.size) {
                            UploadTracker.updateState(UploadTracker.UploadState.Processing(
                                metadata.originalName,
                                "Archivo enviado completo. Esperando confirmación de Archive…"
                            ))
                        }
                    }
                } ?: throw IOException("No se pudo abrir el archivo local")
            }
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "LOW $accessKey:$secretKey")
            .addHeader("x-archive-queue-derive", "1")
            .addHeader("x-archive-meta-mediatype", "movies")
            .addHeader("x-amz-auto-make-bucket", "1")
            .addHeader("x-archive-auto-make-bucket", "1")
            .addHeader("x-archive-size-hint", metadata.size.toString())
            .put(streamingBody)
            .build()

        UploadTracker.updateState(UploadTracker.UploadState.Processing(metadata.originalName, "Transmitiendo a Internet Archive S3..."))

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Error de subida (Código ${response.code}): ${response.body?.string()}")
            }
        }

        delay(1000)
        UploadTracker.updateState(UploadTracker.UploadState.Success(metadata.originalName, "https://archive.org/details/$itemIdentifier"))
        return@withContext "¡Publicado exitosamente! ✓"
    }

    suspend fun listArchiveItemFiles(itemIdentifier: String): List<String> = withContext(Dispatchers.IO) {
        val resultList = mutableListOf<String>()
        val url = "https://archive.org/metadata/$itemIdentifier"
        val request = Request.Builder().url(url).build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val bodyStr = response.body?.string() ?: ""
                    val json = JSONObject(bodyStr)
                    json.optJSONArray("files")?.let { filesArray ->
                        for (i in 0 until filesArray.length()) {
                            filesArray.getJSONObject(i).optString("name", "").takeIf { it.isNotEmpty() }?.let { resultList.add(it) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            UploadTracker.addLog("ARCHIVE_LIST_ERROR: ${e.message}")
        }
        return@withContext resultList
    }

    data class ArchiveFile(val name: String, val size: Long, val md5: String, val source: String)

    suspend fun listArchiveFilesDetailed(itemIdentifier: String): List<ArchiveFile> = withContext(Dispatchers.IO) {
        val result = mutableListOf<ArchiveFile>()
        val request = Request.Builder().url("https://archive.org/metadata/$itemIdentifier").build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "")
                json.optJSONArray("files")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val f = arr.getJSONObject(i)
                        result.add(ArchiveFile(f.optString("name"), f.optString("size").toLongOrNull() ?: 0L, f.optString("md5"), f.optString("source")))
                    }
                }
            }
        }
        result
    }

    suspend fun copyArchiveFile(itemIdentifier: String, from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://s3.us.archive.org/$itemIdentifier/${Uri.encode(to)}")
            .addHeader("Authorization", "LOW $accessKey:$secretKey")
            .addHeader("x-amz-copy-source", "/$itemIdentifier/${Uri.encode(from)}")
            .addHeader("x-archive-queue-derive", "1")
            .put(ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(request).execute().use { it.isSuccessful }
    }

    /**
     * Borra un archivo del ítem. Con cascade=true también caen sus
     * derivados (.ia.mp4, miniaturas), como pide el proveedor con
     * x-archive-cascade-delete:1; solo se usa al borrar la película
     * completa, nunca al limpiar duplicados o renombrar.
     */
    suspend fun deleteArchiveFile(itemIdentifier: String, fileName: String, cascade: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://s3.us.archive.org/$itemIdentifier/${Uri.encode(fileName)}")
            .addHeader("Authorization", "LOW $accessKey:$secretKey")
            .addHeader("x-archive-cascade-delete", if (cascade) "1" else "0")
            .delete()
            .build()
        client.newCall(request).execute().use { it.isSuccessful || it.code == 204 }
    }

    /** Avisa si el MP4 probablemente no reproducirá en navegador: HEVC o moov al final. */
    fun formatWarning(uri: Uri): String? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(8)
                var moovBeforeMdat = false
                var codec = ""
                var guard = 0
                while (guard++ < 64) {
                    if (input.read(header) < 8) break
                    var boxSize = java.nio.ByteBuffer.wrap(header, 0, 4).int.toLong() and 0xFFFFFFFFL
                    val type = String(header, 4, 4, Charsets.US_ASCII)
                    if (boxSize == 1L) {
                        val large = ByteArray(8); if (input.read(large) < 8) break
                        boxSize = java.nio.ByteBuffer.wrap(large).long
                        if (type == "moov") { moovBeforeMdat = true }
                        break
                    }
                    if (boxSize < 8) break
                    when (type) {
                        "moov" -> {
                            moovBeforeMdat = true
                            val toRead = minOf(boxSize - 8, 4_000_000L).toInt()
                            val data = ByteArray(toRead)
                            var off = 0
                            while (off < toRead) { val r = input.read(data, off, toRead - off); if (r < 0) break; off += r }
                            val text = String(data, 0, off, Charsets.ISO_8859_1)
                            codec = when {
                                text.contains("hvc1") || text.contains("hev1") -> "HEVC"
                                text.contains("av01") -> "AV1"
                                text.contains("avc1") -> "H.264"
                                else -> ""
                            }
                            break
                        }
                        "mdat" -> break
                        else -> {
                            var remaining = boxSize - 8
                            while (remaining > 0) { val skipped = input.skip(remaining); if (skipped <= 0) break; remaining -= skipped }
                        }
                    }
                }
                when {
                    codec == "HEVC" || codec == "AV1" -> "⚠️ Formato $codec: puede no reproducir en navegador hasta que Archive genere la copia .ia.mp4."
                    !moovBeforeMdat -> "⚠️ Sin faststart (moov al final): puede tardar o no arrancar en streaming hasta que Archive genere la copia .ia.mp4."
                    else -> null
                }
            }
        } catch (e: Exception) { null }
    }
}
