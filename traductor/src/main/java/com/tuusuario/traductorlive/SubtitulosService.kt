package com.tuusuario.traductorlive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.view.WindowManager
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

class SubtitulosService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SECONDS = 6
    }

    private val main = Handler(Looper.getMainLooper())
    private val corriendo = AtomicBoolean(false)
    private val ocupado = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var overlay: TextView? = null
    private var windowManager: WindowManager? = null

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
            .setContentText("Escuchando y traduciendo a español…")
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

        mostrarOverlay("Escuchando… abre el LIVE en TikTok")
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

    private fun mostrarOverlay(texto: String) {
        main.post {
            if (overlay == null) {
                val tv = TextView(this).apply {
                    setTextColor(Color.WHITE)
                    textSize = 20f
                    setBackgroundColor(Color.argb(170, 0, 0, 0))
                    setPadding(32, 20, 32, 20)
                    gravity = Gravity.CENTER
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM
                    y = 160
                }
                windowManager = getSystemService(WindowManager::class.java)
                windowManager?.addView(tv, params)
                overlay = tv
            }
            overlay?.text = texto
        }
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
        val buffer = ByteArray(4096)
        var acumulado = ByteArrayOutputStream()

        while (corriendo.get()) {
            val leidos = rec.read(buffer, 0, buffer.size)
            if (leidos > 0) {
                acumulado.write(buffer, 0, leidos)
                if (acumulado.size() >= bytesPorChunk) {
                    val chunk = acumulado.toByteArray()
                    acumulado = ByteArrayOutputStream()
                    // Si la petición anterior sigue en curso, se salta este
                    // pedazo para no acumular retraso.
                    if (ocupado.compareAndSet(false, true)) {
                        thread(name = "traducir") {
                            try {
                                procesar(chunk)
                            } finally {
                                ocupado.set(false)
                            }
                        }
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
        // Silencio: no gastar peticiones.
        if (rms(pcm) < 300.0) return
        try {
            val hf = HfClient(Prefs.token(this))
            val texto = hf.transcribir(wav(pcm))
            if (texto.isBlank()) return
            val idioma = when (val elegido = Prefs.idioma(this)) {
                "zh", "en" -> elegido
                else -> if (texto.any { it in '一'..'鿿' }) "zh" else "en"
            }
            val traduccion = hf.traducir(texto, idioma)
            if (traduccion.isNotBlank()) mostrarOverlay(traduccion)
        } catch (e: Exception) {
            mostrarOverlay("Error: ${e.message?.take(120)}")
        }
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

    /** WAV PCM16 mono 16 kHz en memoria. */
    private fun wav(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)                 // tamaño subchunk fmt
        header.putShort(1)                // PCM
        header.putShort(1)                // canales
        header.putInt(SAMPLE_RATE)
        header.putInt(SAMPLE_RATE * 2)    // byte rate
        header.putShort(2)                // block align
        header.putShort(16)               // bits por muestra
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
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
        projection?.stop()
        super.onDestroy()
    }
}
