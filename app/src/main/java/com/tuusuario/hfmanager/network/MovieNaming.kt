package com.tuusuario.hfmanager.network

/**
 * Nombre único de película para todos los destinos:
 * local, Internet Archive y Hugging Face usan el mismo nombre base.
 */
object MovieNaming {
    fun fileName(tmdbId: String, sha256: String, extension: String): String {
        val cleanExtension = if (extension.startsWith(".")) extension else ".$extension"
        return "tmdb_${tmdbId}_${sha256.take(8)}$cleanExtension"
    }

    fun hfPath(tmdbId: String, sha256: String, extension: String): String =
        "videos/${fileName(tmdbId, sha256, extension)}"
}
