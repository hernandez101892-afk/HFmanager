package com.tuusuario.traductorlive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sqrt

class SubtitulosService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val SAMPLE_RATE = 16000
        // 2.5: pedazos de 3 s (antes 4): menos espera por pedazo.
        private const val CHUNK_SECONDS = 3
    }

    private val main = Handler(Looper.getMainLooper())
    private val corriendo = AtomicBoolean(false)
    private val ocupado = AtomicBoolean(false)
    private val pausado = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var overlay: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var subtituloView: TextView? = null
    private var estadoView: TextView? = null
    private var opcionesView: LinearLayout? = null
    private var botonPausa: Button? = null
    private var windowManager: WindowManager? = null
    @Volatile private var ultimoSubtitulo: String = "…"
    @Volatile private var ultimoSubtituloMs: Long = 0L
    private var chunksEnSilencio = 0
    // Pedazo mas nuevo esperando mientras se traduce el anterior. Antes
    // se SALTABA si habia uno en curso y se perdia medio LIVE.
    @Volatile private var pendiente: ByteArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode == 0 || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        crearCanal()
        val notif = Notification.Builder(this, "traductor")
            .setContentTitle("Traductor LIVE")
            .setContentText("Whisper en tu celular, sin cuotas")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                detener()
            }
        }, main)

        mostrarOverlay("Escuchando… abre el LIVE en TikTok", "Whisper en tu celular")
        if (corriendo.compareAndSet(false, true)) {
            thread(name = "captura-audio") { capturar() }
        }
        return START_NOT_STICKY
    }

    private fun crearCanal() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("traductor", "Traductor LIVE", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * Burbuja flotante tipo Messenger: mascota circular arrastrable con
     * anillo neón y, junto a ella, la burbuja del subtítulo con su estado.
     * Toque corto en la mascota alterna opciones (Pausar/Reanudar, Cerrar);
     * arrastrar más allá del umbral mueve la burbuja y no dispara el toque.
     */
    private fun mostrarOverlay(texto: String, estado: String = "Escuchando…") {
        main.post {
            if (overlay == null) {
                val morado = Color.parseColor("#7C3AED")
                val cian = Color.parseColor("#22D3EE")

                val mascota = TextView(this).apply {
                    text = "🤖"
                    textSize = 30f
                    gravity = Gravity.CENTER
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR, intArrayOf(morado, cian)
                    ).apply {
                        shape = GradientDrawable.OVAL
                        setStroke(dp(3), cian)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
                }

                subtituloView = TextView(this).apply {
                    setTextColor(Color.WHITE)
                    textSize = 17f
                    maxWidth = dp(240)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(190, 7, 8, 24))
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(1), morado)
                    }
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                }
                estadoView = TextView(this).apply {
                    setTextColor(cian)
                    textSize = 12f
                    setPadding(dp(14), dp(4), 0, 0)
                }

                botonPausa = Button(this).apply {
                    text = "Pausar"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(morado)
                        cornerRadius = dp(14).toFloat()
                    }
                    setOnClickListener {
                        val ahora = !pausado.get()
                        pausado.set(ahora)
                        text = if (ahora) "Reanudar" else "Pausar"
                        estadoView?.text = if (ahora) "Pausado" else "Escuchando…"
                    }
                }
                val botonCerrar = Button(this).apply {
                    text = "Cerrar"
                    textSize = 13f
                    setTextColor(cian)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(190, 7, 8, 24))
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), cian)
                    }
                    setOnClickListener { detener() }
                }
                opcionesView = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    visibility = View.GONE
                    addView(botonPausa)
                    addView(botonCerrar)
                }

                val columna = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), 0, 0, 0)
                    addView(subtituloView)
                    addView(estadoView)
                    addView(opcionesView)
                }

                val contenedor = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(mascota)
                    addView(columna)
                }

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = dp(16)
                    y = dp(320)
                }
                overlayParams = params
                windowManager = getSystemService(WindowManager::class.java)
                windowManager?.addView(contenedor, params)
                overlay = contenedor

                // Arrastrar mueve; toque corto (sin pasar el umbral) abre opciones.
                var inicioX = 0
                var inicioY = 0
                var toqueX = 0f
                var toqueY = 0f
                var arrastro = false
                mascota.setOnTouchListener { _, ev ->
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            inicioX = params.x
                            inicioY = params.y
                            toqueX = ev.rawX
                            toqueY = ev.rawY
                            arrastro = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - toqueX
                            val dy = ev.rawY - toqueY
                            if (kotlin.math.abs(dx) > dp(8) || kotlin.math.abs(dy) > dp(8)) {
                                arrastro = true
                            }
                            if (arrastro) {
                                params.x = inicioX + dx.toInt()
                                params.y = inicioY + dy.toInt()
                                try {
                                    windowManager?.updateViewLayout(contenedor, params)
                                } catch (e: Exception) {
                                    // vista ya retirada
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!arrastro) {
                                opcionesView?.visibility =
                                    if (opcionesView?.visibility == View.VISIBLE) View.GONE
                                    else View.VISIBLE
                            }
                            true
                        }
                        else -> false
                    }
                }
            }
            ultimoSubtitulo = texto
            ultimoSubtituloMs = System.currentTimeMillis()
            subtituloView?.text = texto
            if (!pausado.get()) estadoView?.text = estado
        }
    }

    /** Solo cambia la línea de estado; NO revive el subtítulo viejo. */
    private fun mostrarEstado(estado: String) {
        main.post {
            subtituloView?.text = ultimoSubtitulo
            if (!pausado.get()) estadoView?.text = estado
        }
    }

    /**
     * El subtítulo caduca: sin voz nueva en 8 s se borra. Antes el último
     * subtítulo se quedaba pegado junto al aviso «No se escucha audio» y
     * parecía que Whisper seguía inventando en silencio.
     */
    private fun caducarSiViejo() {
        if (ultimoSubtitulo != "…" &&
            System.currentTimeMillis() - ultimoSubtituloMs > 8_000
        ) {
            ultimoSubtitulo = "…"
        }
    }

    /**
     * Última capa antes de la burbuja, igual en ambos modos: filtro de
     * alucinación sobre el texto final, fuera el solape con el subtítulo
     * anterior y fuera el mismo subtítulo repetido (eco/replay).
     * Devuelve "" si no hay nada nuevo que mostrar.
     */
    /** Texto limpio + motivo si se descartó (diagnóstico en la burbuja). */
    private fun filtrarFinal(texto: String): Pair<String, String> {
        if (texto.isBlank()) return "" to "vacío"
        FiltroAlucinacion.motivo(texto)?.let { return "" to "filtro texto ($it)" }
        val sinSolape = FiltroAlucinacion.quitarSolape(ultimoSubtitulo, texto)
        if (sinSolape.isBlank()) return "" to "solape con el anterior"
        FiltroAlucinacion.motivo(sinSolape)?.let { return "" to "filtro texto ($it)" }
        if (FiltroAlucinacion.esRepetido(ultimoSubtitulo, sinSolape)) {
            return "" to "repetido"
        }
        return sinSolape to "ok"
    }

    private fun capturar() {
        val proj = projection ?: return
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val formato = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord.Builder()
            .setAudioFormat(formato)
            .setBufferSizeInBytes(maxOf(minBuffer, SAMPLE_RATE * 2))
            .setAudioPlaybackCaptureConfig(config)
            .build()
        record = rec
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            mostrarOverlay("No se pudo capturar el audio de esta app")
            detener()
            return
        }
        rec.startRecording()

        val bytesPorChunk = SAMPLE_RATE * 2 * CHUNK_SECONDS
        // Solape de 0.75 s con el pedazo anterior: cortar justo a mitad de
        // palabra hace que Whisper complete inventando. El texto repetido
        // por el solape se quita en filtrarFinal().
        val bytesSolape = SAMPLE_RATE * 2 * 3 / 4
        var colaAnterior = ByteArray(0)
        val buffer = ByteArray(4096)
        var acumulado = ByteArrayOutputStream()

        while (corriendo.get()) {
            val leidos = rec.read(buffer, 0, buffer.size)
            if (leidos > 0) {
                acumulado.write(buffer, 0, leidos)
                if (acumulado.size() >= bytesPorChunk) {
                    val crudo = acumulado.toByteArray()
                    acumulado = ByteArrayOutputStream()
                    val chunk = colaAnterior + crudo
                    colaAnterior = crudo.copyOfRange(
                        maxOf(0, crudo.size - bytesSolape), crudo.size
                    )
                    if (ocupado.compareAndSet(false, true)) {
                        thread(name = "traducir") {
                            try {
                                var actual: ByteArray? = chunk
                                while (actual != null) {
                                    procesar(actual)
                                    actual = pendiente
                                    pendiente = null
                                }
                            } finally {
                                ocupado.set(false)
                            }
                        }
                    } else {
                        pendiente = chunk
                    }
                }
            } else if (leidos < 0) {
                break
            }
        }
        try {
            rec.stop()
        } catch (e: Exception) {
            // ya detenido
        }
        rec.release()
    }

    private fun procesar(pcm: ByteArray) {
        if (pausado.get()) return
        caducarSiViejo()
        // Diagnóstico de silencio: si TikTok bloquea la captura o el volumen
        // está en cero, la burbuja lo dice en vez de quedarse muda. El
        // subtítulo viejo ya caducó arriba: no se muestra como si fuera nuevo.
        if (rms(pcm) < 300.0) {
            chunksEnSilencio++
            if (chunksEnSilencio >= 3) {
                mostrarEstado(
                    "No se escucha audio: sube el volumen o TikTok bloquea la captura"
                )
            }
            return
        }
        chunksEnSilencio = 0
        try {
            // PCM16 -> float y puerta anti-música (igual en ambos modos).
            val audio = FloatArray(pcm.size / 2)
            var i = 0
            while (i + 1 < pcm.size) {
                val muestra = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
                val firmado = if (muestra > 32767) muestra - 65536 else muestra
                audio[i / 2] = firmado / 32768f
                i += 2
            }
            val voz = PuertaEspectral.quitarMusica(audio)
            // VAD tras la puerta: si solo quedó residuo de música/ruido, ni
            // se llama a Whisper. Esa llamada sobre nada es la que inventa.
            val nivel = PuertaEspectral.analizarVoz(voz)
            if (!nivel.hayVoz) {
                mostrarEstado(
                    "Diag: VAD app (act=${nivel.activas} pico=%.3f), sigo…"
                        .format(nivel.picoVentana)
                )
                return
            }
            // 2.5 CARRERA en paralelo (antes serie): Space y celular a la
            // vez, gana el primero con subtitulo valido. En serie el
            // Space vacio/tardado + celular duplicaba la espera y se
            // perdian pedazos (3 subtitulos en 54 s).
            val inicio = System.currentTimeMillis()
            val resuelto = AtomicBoolean(false)
            val diagSpace = AtomicReference("")
            val diagCelular = AtomicReference("")
            val latch = CountDownLatch(if (Prefs.modo(this) == "online") 2 else 1)
            fun entregar(textoEs: String, fuente: String): Boolean {
                if (textoEs.isBlank()) return false
                synchronized(this) {
                    if (resuelto.get()) return false
                    val (limpio, motivo) = filtrarFinal(textoEs)
                    if (limpio.isBlank()) {
                        if (fuente == "Space") diagSpace.set("Space: $motivo")
                        else diagCelular.set(motivo)
                        return false
                    }
                    resuelto.set(true)
                    val ms = System.currentTimeMillis() - inicio
                    mostrarOverlay(limpio, "Escuchando\u2026 ($fuente ${ms}ms)")
                    return true
                }
            }
            if (Prefs.modo(this) == "online") {
                thread(name = "space") {
                    try {
                        val es = HfClient(Prefs.SPACE_URL).traducirAudio(
                            wavDesdeFloat(voz), Prefs.idioma(this)
                        )
                        if (es.isBlank()) diagSpace.set("Space vacío")
                        else entregar(es, "Space")
                    } catch (e: Exception) {
                        diagSpace.set("Space falló")
                    } finally { latch.countDown() }
                }
            }
            thread(name = "celular") {
                try {
                    WhisperEngine.cargar(this) { porcentaje ->
                        mostrarEstado("Descargando Whisper a tu celular\u2026 $porcentaje%")
                    }
                    val resultado = WhisperEngine.transcribir(this, voz, Prefs.idioma(this))
                    if (resultado.texto.isBlank()) diagCelular.set(resultado.diag)
                    else if (!entregar(
                            TraductorEs.aEspanol(
                                resultado.texto,
                                Prefs.idioma(this).takeIf { it != "auto" }
                                    ?: resultado.idioma
                            ), "celular"
                        )) {
                        if (diagCelular.get().isEmpty()) diagCelular.set("filtro texto")
                    }
                } catch (e: Exception) {
                    diagCelular.set("celular falló")
                } finally { latch.countDown() }
            }
            mostrarEstado("Traduciendo\u2026")
            latch.await(25, TimeUnit.SECONDS)
            if (!resuelto.get()) {
                val partes = listOf(diagSpace.get(), diagCelular.get()).filter { it.isNotEmpty() }
                mostrarEstado("Diag: ${partes.joinToString(" \u00b7 ").ifEmpty { "sin voz" }}, sigo\u2026")
            }
        } catch (e: Exception) {
            mostrarOverlay("⚠ ${e.message?.take(100)}", "Escuchando…")
        }
    }

    /** Float 16 kHz mono -> WAV PCM16 para mandar al Space. */
    private fun wavDesdeFloat(audio: FloatArray): ByteArray {
        val datos = ByteArray(audio.size * 2)
        for (i in audio.indices) {
            val v = (audio[i].coerceIn(-1f, 1f) * 32767).toInt()
            datos[i * 2] = (v and 0xFF).toByte()
            datos[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val cab = ByteArray(44)
        fun txt(pos: Int, s: String) { s.forEachIndexed { j, ch -> cab[pos + j] = ch.code.toByte() } }
        fun u32(pos: Int, v: Int) { for (j in 0..3) cab[pos + j] = ((v shr (8 * j)) and 0xFF).toByte() }
        fun u16(pos: Int, v: Int) { for (j in 0..1) cab[pos + j] = ((v shr (8 * j)) and 0xFF).toByte() }
        txt(0, "RIFF"); u32(4, 36 + datos.size); txt(8, "WAVE"); txt(12, "fmt ")
        u32(16, 16); u16(20, 1); u16(22, 1); u32(24, SAMPLE_RATE)
        u32(28, SAMPLE_RATE * 2); u16(32, 2); u16(34, 16)
        txt(36, "data"); u32(40, datos.size)
        return cab + datos
    }

    private fun rms(pcm: ByteArray): Double {
        var suma = 0.0
        var n = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val muestra = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            val firmado = if (muestra > 32767) muestra - 65536 else muestra
            suma += firmado.toDouble() * firmado
            n++
            i += 2
        }
        return if (n == 0) 0.0 else sqrt(suma / n)
    }

    private fun detener() {
        corriendo.set(false)
        main.post {
            overlay?.let {
                try {
                    windowManager?.removeView(it)
                } catch (e: Exception) {
                    // ya quitado
                }
            }
            overlay = null
            subtituloView = null
            estadoView = null
            opcionesView = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        corriendo.set(false)
        overlay?.let {
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                // ya quitado
            }
        }
        overlay = null
        subtituloView = null
        estadoView = null
        opcionesView = null
        projection?.stop()
        super.onDestroy()
    }
}
