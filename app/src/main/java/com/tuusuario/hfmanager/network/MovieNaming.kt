package com.tuusuario.hfmanager.network

object MovieNaming {
    fun fileName(tmdbId: String, sha256: String, extension: String, title: String = ""): String {
        val cleanExtension = if (extension.startsWith(".")) extension else ".$extension"
        if (tmdbId.isEmpty() || tmdbId == "0") {
            val cleanTitle = title.substringBeforeLast(".")
                .replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').take(60).ifEmpty { "sin-titulo" }
            return "sin_tmdb_${sha256.take(8)}_$cleanTitle$cleanExtension"
        }
        return "tmdb_${tmdbId}_${sha256.take(8)}$cleanExtension"
    }
    fun hfPath(tmdbId: String, sha256: String, extension: String, title: String = ""): String =
        "videos/${fileName(tmdbId, sha256, extension, title)}"
}
