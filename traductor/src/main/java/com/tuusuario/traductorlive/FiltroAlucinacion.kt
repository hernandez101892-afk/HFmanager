package com.tuusuario.traductorlive

import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.zip.Deflater

/**
 * Blindaje de texto contra alucinaciones de Whisper, común a los dos modos
 * (celular y Space en línea). Whisper entrenó con subtítulos de video: con
 * silencio, música o ruido «completa» con frases típicas de cierre de video
 * («gracias por ver», «suscríbete»…), rellenos («no sé cómo decirlo») o
 * bucles de repetición. Nada de eso es lo que dijo la persona del LIVE.
 *
 * Se aplica sobre el texto original Y sobre el ya traducido, porque la
 * traducción también puede repetir. La misma lógica vive en el Space
 * (space/app-v2.py): si cambias una, cambia la otra.
 */
object FiltroAlucinacion {

    /** Frases de relleno típicas (es/en/zh/vi), ya normalizadas sin acentos. */
    private val RELLENOS = listOf(
        // Español
        "gracias por ver", "gracias por ver el video", "gracias por su atencion",
        "suscribete", "suscribanse", "dale like", "deja tu like",
        "subtitulos realizados por", "subtitulado por", "amara org",
        "no se como decirlo", "no se que decir", "no se que decirte",
        "hasta la proxima", "nos vemos en el proximo video",
        "gracias", "muchas gracias", "adios", "chao",
        // Inglés
        "thanks for watching", "thank you for watching", "thank you",
        "thanks for listening", "please subscribe", "like and subscribe",
        "subscribe to my channel", "see you next time", "see you in the next video",
        "i dont know what to say", "i dont know how to say it",
        "subtitles by", "transcribed by", "amara org",
        "you", "bye", "okay", "ok", "hmm", "uh", "um", "ah", "oh", "yeah",
        // Chino (mandarín de los LIVE)
        "谢谢观看", "感谢观看", "请订阅", "订阅我的频道", "点赞关注",
        "字幕", "中文字幕", "谢谢大家", "再见", "我不知道怎么说", "不知道说什么",
        // Vietnamita (2.6): cierres típicos de video, ya sin tonos
        "cam on cac ban da xem", "cam on da xem", "dang ky kenh",
        "hen gap lai cac ban", "phu de tieng viet"
    )

    /** Minúsculas, sin acentos ni puntuación, espacios colapsados. */
    fun normalizar(texto: String): String {
        val sinAcentos = Normalizer.normalize(texto.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return sinAcentos
            .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Tokens: palabras; el chino va carácter por carácter (no usa espacios). */
    private fun tokens(norm: String): List<String> {
        val salida = mutableListOf<String>()
        for (palabra in norm.split(" ")) {
            if (palabra.isEmpty()) continue
            if (palabra.any { it in '\u4e00'..'\u9fff' }) {
                palabra.forEach { salida.add(it.toString()) }
            } else {
                salida.add(palabra)
            }
        }
        return salida
    }

    /**
     * Razón de compresión tipo Whisper: texto repetido comprime muchísimo.
     * Solo tiene sentido en textos con algo de longitud.
     */
    private fun razonCompresion(texto: String): Double {
        val bytes = texto.toByteArray(Charsets.UTF_8)
        if (bytes.size < 80) return 1.0
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(bytes)
        deflater.finish()
        val salida = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n <= 0) break
            salida.write(buf, 0, n)
        }
        deflater.end()
        val comprimido = salida.size()
        return if (comprimido == 0) 1.0 else bytes.size.toDouble() / comprimido
    }

    fun esAlucinacion(texto: String): Boolean = motivo(texto) != null

    /**
     * Como [esAlucinacion] pero dice QUÉ capa descartó el texto, para el
     * diagnóstico en la burbuja («Diag: filtro texto (relleno)»). En 2.3
     * todo descarte se veía igual («sin voz») y no se sabía qué capa era.
     */
    fun motivo(texto: String): String? {
        val norm = normalizar(texto)
        if (norm.isEmpty()) return "vacío"
        val sinEspacios = norm.replace(" ", "")

        // Solo música/notas/puntuación: ♪♫, [music], (aplausos)…
        if (sinEspacios.all { !it.isLetterOrDigit() }) return "sin letras"
        val minusculas = texto.lowercase()
        if (minusculas.contains("♪") || minusculas.contains("♫") ||
            minusculas.contains("[music") || minusculas.contains("(music") ||
            minusculas.contains("[musica") || minusculas.contains("(musica") ||
            minusculas.contains("[aplausos") || minusculas.contains("[risas")
        ) return "marca de música"

        // Un solo carácter dominando: Ooooo…, aaaaa, 哈哈哈哈哈哈
        val masComun = sinEspacios.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        if (sinEspacios.length >= 6 && masComun.toFloat() / sinEspacios.length > 0.5f) return "carácter dominante"
        if (sinEspacios.length >= 16 && sinEspacios.toSet().size <= 3) return "poca variedad"

        // Relleno típico: exacto, o dominando el pedazo (≥60% del texto).
        for (relleno in RELLENOS) {
            val r = normalizar(relleno)
            if (norm == r) return "relleno"
            if (r.length >= 8 && norm.contains(r) &&
                r.length.toFloat() / norm.length >= 0.6f
            ) return "relleno dominante"
        }

        val toks = tokens(norm)
        if (toks.size >= 3) {
            // Una sola palabra/caracter repetido: la la la, 谢谢谢谢
            if (toks.toSet().size == 1) return "palabra repetida"
            // Poca variedad para lo largo que es (2.4: frases cortas reales
            // en chino/español caían aquí; ahora solo textos largos)
            if (toks.size >= 8 && toks.toSet().size.toFloat() / toks.size < 0.30f) return "poca variedad"
            // Frase repetida: cualquier n-grama (2..6) que cubra ≥50% del texto,
            // p. ej. «no se como decirlo no se como decirlo» (mitades iguales).
            for (n in 2..6) {
                if (toks.size < n * 2) continue
                val conteo = HashMap<List<String>, Int>()
                for (i in 0..toks.size - n) {
                    val grama = toks.subList(i, i + n)
                    conteo[grama] = (conteo[grama] ?: 0) + 1
                }
                val maxRep = conteo.values.maxOrNull() ?: 0
                if (maxRep >= 2 && maxRep * n.toFloat() / toks.size > 0.5f) return "frase repetida"
            }
        }

        // Bucle largo que las reglas de arriba no vieron: comprime demasiado.
        // 2.4: 2.2 descartaba frases normales con palabras comunes; el bucle
        // real comprime mucho más. Umbral 2.6 y solo textos de 80+ bytes.
        if (norm.toByteArray(Charsets.UTF_8).size >= 80 && razonCompresion(norm) > 2.6) {
            return "compresión"
        }

        return null
    }

    /**
     * Quita del inicio de [nuevo] las palabras que ya cerraban [anterior]:
     * los pedazos se solapan 0.75 s para no cortar palabras, y sin esto la
     * cola del pedazo anterior se repetiría en el subtítulo siguiente.
     */
    fun quitarSolape(anterior: String, nuevo: String): String {
        val a = anterior.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val b = nuevo.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (a.isEmpty() || b.isEmpty()) return nuevo.trim()
        val maxK = minOf(8, a.size, b.size)
        for (k in maxK downTo 2) {
            val cola = a.takeLast(k).map { normalizar(it) }
            val cabeza = b.take(k).map { normalizar(it) }
            if (cola == cabeza) return b.drop(k).joinToString(" ")
        }
        return nuevo.trim()
    }

    /** ¿Es el mismo subtítulo que el anterior? (eco/replay del LIVE). */
    fun esRepetido(anterior: String, nuevo: String): Boolean {
        val a = normalizar(anterior)
        val b = normalizar(nuevo)
        return a.isNotEmpty() && a == b
    }
}
