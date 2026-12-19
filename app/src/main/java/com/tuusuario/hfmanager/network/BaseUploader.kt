package com.tuusuario.hfmanager.network

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

object SharedHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(30, java.util.concurrent.TimeUnit.MINUTES)
        .retryOnConnectionFailure(true)
        .build()
}

abstract class BaseUploader(
    protected val tmdbApiKey: String,
    protected val client: OkHttpClient
) {
    /**
     * Limpia el nombre del archivo para extraer el título de la película.
     */
    fun cleanMovieName(fileName: String): String {
        var cleaned = fileName.substringBeforeLast(".")
        cleaned = cleaned.replace(RESOLUTION_REGEX, "")
        cleaned = cleaned.replace(P_REGEX, "")
        cleaned = cleaned.replace(K_REGEX, "")
        cleaned = cleaned.replace("-", " ").replace("_", " ")
        cleaned = cleaned.replace(YEAR_REGEX, "")
        cleaned = cleaned.replace(SPACE_REGEX, " ").trim()
        return cleaned
    }

    /**
     * Extrae el ID de TMDB del nombre del archivo si ya existe.
     */
    fun extractTmdbId(filename: String): String {
        val nameWithoutExt = filename.substringBeforeLast(".")
        
        // Patrón tmdb_123_
        val patternUnderscore = TMDB_UNDERSCORE
        val matcherUnderscore = patternUnderscore.matcher(nameWithoutExt)
        if (matcherUnderscore.find()) return matcherUnderscore.group(1) ?: ""

        // Patrón [tmdb-123]
        val patternBracket = TMDB_BRACKET
        val matcherBracket = patternBracket.matcher(nameWithoutExt)
        if (matcherBracket.find()) return matcherBracket.group(1) ?: ""

        // Patrón tmdb_123
        val patternSimple = TMDB_SIMPLE
        val matcherSimple = patternSimple.matcher(nameWithoutExt)
        if (matcherSimple.find()) return matcherSimple.group(1) ?: ""
        
        // Fallback: Cualquier secuencia de 5 a 8 dígitos (IDs típicos de TMDB)
        val patternFallback = TMDB_FALLBACK
        val matcherFallback = patternFallback.matcher(nameWithoutExt)
        if (matcherFallback.find()) return matcherFallback.group(1) ?: ""

        return ""
    }

    /**
     * Busca la película en TMDB usando el nombre limpio y retorna el ID.
     */
    suspend fun fetchMovieIdFromTmdb(movieName: String): String = withContext(Dispatchers.IO) {
        if (tmdbApiKey.isEmpty()) throw IllegalStateException("La API Key de TMDB no está configurada")
        val sinAcentos = java.text.Normalizer.normalize(movieName, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        val variantes = listOf(movieName, sinAcentos).distinct()
        for (variante in variantes) {
            for (idioma in listOf("es-MX", "es-ES", "en-US")) {
                val url = "https://api.themoviedb.org/3/search/movie?api_key=$tmdbApiKey&query=${Uri.encode(variante)}&language=$idioma&include_adult=true"
                val request = Request.Builder().url(url).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Error al conectar con TMDB (Código ${response.code})")
                    val bodyStr = response.body?.string() ?: throw IOException("Respuesta vacía de TMDB")
                    val results = JSONObject(bodyStr).getJSONArray("results")
                    if (results.length() > 0) return@withContext results.getJSONObject(0).getInt("id").toString()
                }
            }
        }
        throw IOException("No se encontró película para '$movieName'")
    }

    /**
     * Busca el título oficial de una película en TMDB por su ID.
     */
    suspend fun fetchMovieTitleFromTmdb(tmdbId: String): String = withContext(Dispatchers.IO) {
        if (tmdbApiKey.isEmpty()) throw IllegalStateException("La API Key de TMDB no está configurada")
        val url = "https://api.themoviedb.org/3/movie/$tmdbId?api_key=$tmdbApiKey&language=es-MX"
        val request = Request.Builder().url(url).build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Error al conectar con TMDB (Código ${response.code})")
            val bodyStr = response.body?.string() ?: throw IOException("Respuesta vacía de TMDB")
            val json = JSONObject(bodyStr)
            return@withContext json.getString("title")
        }
    }

    companion object {
        private val RESOLUTION_REGEX = Regex("(?i)\\b\\d+x\\d+\\b")
        private val P_REGEX = Regex("(?i)\\b\\d+p\\b")
        private val K_REGEX = Regex("(?i)\\b\\d+k\\b")
        private val YEAR_REGEX = Regex("\\b(19|20)\\d{2}\\b")
        private val SPACE_REGEX = Regex("\\s+")
        private val TMDB_UNDERSCORE = java.util.regex.Pattern.compile("tmdb_(\\d+)_", java.util.regex.Pattern.CASE_INSENSITIVE)
        private val TMDB_BRACKET = java.util.regex.Pattern.compile("\\[tmdb-(\\d+)]", java.util.regex.Pattern.CASE_INSENSITIVE)
        private val TMDB_SIMPLE = java.util.regex.Pattern.compile("tmdb_(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
        private val TMDB_FALLBACK = java.util.regex.Pattern.compile("(\\d{5,8})")
    }
}
