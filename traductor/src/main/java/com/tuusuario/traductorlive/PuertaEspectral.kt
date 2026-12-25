package com.tuusuario.traductorlive

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Quita la música de fondo y deja solo las palabras, antes de Whisper.
 *
 * Puerto a Kotlin de la puerta espectral probada en el Space
 * (space/app-v2.py): STFT 1024/256, por cada frecuencia se estima el piso
 * sostenido (percentil 20 en el tiempo: eso es la música continua) y lo que
 * no lo supera con claridad se atenúa fuerte. La voz entra y sale, así que
 * pasa. También recorta fuera de la banda de la voz (90-7500 Hz) y
 * normaliza el volumen, porque la captura de TikTok suele llegar baja.
 */
object PuertaEspectral {

    private const val SR = 16000
    private const val N_FFT = 1024
    private const val HOP = 256
    private const val BINS = N_FFT / 2 + 1

    fun quitarMusica(x: FloatArray): FloatArray {
        if (x.size < N_FFT * 2) return normalizar(x.copyOf())
        val inicios = ArrayList<Int>()
        var i = 0
        while (i + N_FFT <= x.size) {
            inicios.add(i)
            i += HOP
        }
        val ventana = FloatArray(N_FFT) { n ->
            (0.5 - 0.5 * cos(2.0 * PI * n / (N_FFT - 1))).toFloat()
        }
        val marcos = inicios.size
        // Espectro [bin][marco], parte real e imaginaria.
        val re = Array(BINS) { FloatArray(marcos) }
        val im = Array(BINS) { FloatArray(marcos) }
        val bufRe = DoubleArray(N_FFT)
        val bufIm = DoubleArray(N_FFT)
        for ((m, inicio) in inicios.withIndex()) {
            for (n in 0 until N_FFT) {
                bufRe[n] = (x[inicio + n] * ventana[n]).toDouble()
                bufIm[n] = 0.0
            }
            fft(bufRe, bufIm, inversa = false)
            for (b in 0 until BINS) {
                re[b][m] = bufRe[b].toFloat()
                im[b][m] = bufIm[b].toFloat()
            }
        }
        // Ganancia por bin y marco.
        val magnitudes = FloatArray(marcos)
        for (b in 0 until BINS) {
            for (m in 0 until marcos) {
                magnitudes[m] = sqrt(re[b][m] * re[b][m] + im[b][m] * im[b][m])
            }
            val ordenadas = magnitudes.sortedArray()
            val piso = ordenadas[((marcos - 1) * 0.20f).toInt()]
            val frecuencia = b.toFloat() * SR / N_FFT
            val bandaVoz = if (frecuencia in 90f..7500f) 1.0f else 0.15f
            for (m in 0 until marcos) {
                val razon = magnitudes[m] / (piso * 1.8f + 1e-6f)
                // Piso 0.02 (antes 0.05): lo sostenido se atenúa más fuerte,
                // que el residuo de música es lo que Whisper convierte en frase.
                var ganancia = (razon - 0.5f).coerceIn(0.02f, 1.0f).pow(1.5f)
                ganancia *= bandaVoz
                re[b][m] *= ganancia
                im[b][m] *= ganancia
            }
        }
        // Reconstrucción por solape-suma.
        val y = FloatArray(x.size + N_FFT)
        val norma = FloatArray(x.size + N_FFT)
        for ((m, inicio) in inicios.withIndex()) {
            for (n in 0 until N_FFT) {
                bufRe[n] = 0.0
                bufIm[n] = 0.0
            }
            for (b in 0 until BINS) {
                bufRe[b] = re[b][m].toDouble()
                bufIm[b] = im[b][m].toDouble()
                if (b in 1 until N_FFT / 2) {
                    bufRe[N_FFT - b] = re[b][m].toDouble()
                    bufIm[N_FFT - b] = -im[b][m].toDouble()
                }
            }
            fft(bufRe, bufIm, inversa = true)
            for (n in 0 until N_FFT) {
                y[inicio + n] += (bufRe[n] * ventana[n]).toFloat()
                norma[inicio + n] += ventana[n] * ventana[n]
            }
        }
        val salida = FloatArray(x.size)
        for (n in salida.indices) {
            salida[n] = y[n] / maxOf(norma[n], 1e-6f)
        }
        return normalizar(salida)
    }

    /**
     * Normaliza con TOPE de ganancia. En 2.3 el tope ×8 con corte en
     * pico 0.01 dejaba la captura baja de TikTok tan baja que el VAD de
     * abajo descartaba pedazos con voz real («ya no muestra
     * traducciones»). Ahora: tope ×16 y corte en 0.003 (sin el acantilado
     * de 0.01, donde un pico de 0.009 no se levantaba nada). El residuo
     * de música lo frenan el VAD y el filtro de texto, no el volumen.
     */
    private fun normalizar(x: FloatArray): FloatArray {
        var pico = 0f
        for (v in x) pico = maxOf(pico, kotlin.math.abs(v))
        if (pico > 0.003f) {
            val factor = minOf(0.9f / pico, 16f)
            for (n in x.indices) x[n] *= factor
        }
        return x
    }

    /** Nivel de voz tras la puerta, para decidir y para el diagnóstico. */
    data class NivelVoz(val activas: Int, val picoVentana: Double, val hayVoz: Boolean)

    /**
     * VAD de energía DESPUÉS de la puerta: ¿quedó voz o solo residuo?
     * Ventanas de 100 ms. Calibrado en 2.4 (en 2.3: RMS > 0.012 y ≥3
     * ventanas, demasiado estricto sobre audio ya atenuado por la puerta):
     * RMS > 0.006 y ≥2 ventanas (200 ms). El silencio/música sostenida
     * sigue fuera porque la puerta ya lo atenuó a casi nada; y si algo
     * pasa, Whisper + filtro de texto son la siguiente capa.
     */
    fun analizarVoz(x: FloatArray): NivelVoz {
        val ventana = SR / 10 // 100 ms
        if (x.size < ventana * 2) return NivelVoz(0, 0.0, false)
        var activas = 0
        var picoVentana = 0.0
        var i = 0
        while (i + ventana <= x.size) {
            var suma = 0.0
            for (n in i until i + ventana) suma += x[n].toDouble() * x[n]
            val rms = sqrt(suma / ventana)
            if (rms > 0.006) activas++
            picoVentana = maxOf(picoVentana, rms)
            i += ventana
        }
        return NivelVoz(activas, picoVentana, activas >= 2)
    }

    fun hayVoz(x: FloatArray): Boolean = analizarVoz(x).hayVoz

    /** FFT iterativa radix-2 (N_FFT es potencia de 2). Inversa divide entre N. */
    private fun fft(re: DoubleArray, im: DoubleArray, inversa: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = (if (inversa) 2.0 else -2.0) * PI / len
            val wRe = cos(ang)
            val wIm = sin(ang)
            var i = 0
            while (i < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = i + k + len / 2
                    val vRe = re[b] * curRe - im[b] * curIm
                    val vIm = re[b] * curIm + im[b] * curRe
                    re[b] = re[a] - vRe
                    im[b] = im[a] - vIm
                    re[a] += vRe
                    im[a] += vIm
                    val siguienteRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = siguienteRe
                }
                i += len
            }
            len = len shl 1
        }
        if (inversa) {
            for (i in 0 until n) {
                re[i] /= n
                im[i] /= n
            }
        }
    }
}
