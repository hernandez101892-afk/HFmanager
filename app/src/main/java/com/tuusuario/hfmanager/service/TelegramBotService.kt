@file:Suppress("MissingPermission")
package com.tuusuario.hfmanager.service

import android.app.*
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.*
import java.util.concurrent.TimeUnit
import com.tuusuario.hfmanager.data.SettingsManager
import com.tuusuario.hfmanager.data.UploadTracker
import com.tuusuario.hfmanager.network.HfLfsUploader
import com.tuusuario.hfmanager.network.ArchiveUploader
import com.tuusuario.hfmanager.network.QwenClient
import com.tuusuario.hfmanager.network.renombrarSeguro
import com.tuusuario.hfmanager.network.MovieNaming
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer

private val TMDB_UNDERSCORE_PATTERN = java.util.regex.Pattern.compile("tmdb_(\\d+)_", java.util.regex.Pattern.CASE_INSENSITIVE)
private val TMDB_SIMPLE_PATTERN = java.util.regex.Pattern.compile("tmdb_(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
private val TMDB_FALLBACK_PATTERN = java.util.regex.Pattern.compile("(\\d{5,8})")

/**
 * Interceptor de red para reintentar de forma autónoma las consultas del Long Polling
 * de Telegram o el borrado de archivos en caso de micro-cortes o fallos de Wi-Fi.
 */
class BotRetryInterceptor(
    private val maxRetries: Int = 5,
    private val baseDelayMillis: Long = 1500
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        var response: Response? = null
        var lastException: IOException? = null
        var tryCount = 0

        while (tryCount < maxRetries) {
            try {
                if (tryCount > 0) {
                    val sleepTime = baseDelayMillis * tryCount
                    UploadTracker.addLog("BOT_NETWORK [Reintento $tryCount/$maxRetries]: Reintentando conexión con Telegram en ${sleepTime}ms...")
                    Thread.sleep(sleepTime)
                }
                response = chain.proceed(request)
                if (response.isSuccessful) {
                    return response
                } else {
                    val code = response.code
                    if (code == 502 || code == 503 || code == 504) {
                        tryCount++
                        response.close()
                        continue
                    }
                    return response
                }
            } catch (e: IOException) {
                lastException = e
                tryCount++
                UploadTracker.addLog("BOT_ALERT: Micro-corte Wi-Fi en Bot de Telegram (${e.message}). Reintentando...")
            }
        }

        if (response != null) return response
        throw lastException ?: IOException("Error de conexión con Telegram tras $maxRetries intentos.")
    }
}

@SuppressLint("MissingPermission", "NotificationPermission")
class TelegramBotService : Service() {

    // Carlos solo quiere subir películas: mínimo 200 MB en TODOS los
    // flujos (/upload, /sync y /repair). Lo demás se omite.
    private val minPeliculaBytes = 200L * 1024 * 1024
    private fun extractTmdbId(filename: String): String {
        val nameWithoutExt = filename.substringBeforeLast(".")
        val patternUnderscore = TMDB_UNDERSCORE_PATTERN
        val matcherUnderscore = patternUnderscore.matcher(nameWithoutExt)
        if (matcherUnderscore.find()) {
            return matcherUnderscore.group(1) ?: ""
        }
        val patternSimple = TMDB_SIMPLE_PATTERN
        val matcherSimple = patternSimple.matcher(nameWithoutExt)
        if (matcherSimple.find()) {
            return matcherSimple.group(1) ?: ""
        }
        var cleaned = nameWithoutExt.replace("_", "").replace("/", "")
        val prefixes = listOf("videostmdb", "tmdb")
        for (prefix in prefixes) {
            if (cleaned.startsWith(prefix, ignoreCase = true)) {
                cleaned = cleaned.substring(prefix.length)
                break
            }
        }
        if (cleaned.length >= 9) {
            val tmdbPart = cleaned.substring(0, cleaned.length - 8)
            if (tmdbPart.all { it.isDigit() }) {
                return tmdbPart
            }
        }
        val patternFallback = TMDB_FALLBACK_PATTERN
        val matcherFallback = patternFallback.matcher(nameWithoutExt)
        if (matcherFallback.find()) {
            return matcherFallback.group(1) ?: ""
        }
        return ""
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private lateinit var settings: SettingsManager
    private var uploader: HfLfsUploader? = null
    private var archiveUploader: ArchiveUploader? = null

    private var isBotRunning = false
    @Volatile private var emparejando = false
    @Volatile private var borrando = false
    private var lastUpdateId = -1L // se carga de Ajustes al arrancar el polling

    // ⚙️ OkHttpClient para Telegram con tiempos de espera ampliados (120s) y reintentos automatizados
    private val client = com.tuusuario.hfmanager.network.SharedHttp.client.newBuilder()
        .addInterceptor(BotRetryInterceptor(maxRetries = 5, baseDelayMillis = 1500))
        .build()

    companion object {
        private const val NOTIFICATION_ID = 8812
        private const val CHANNEL_ID = "telegram_bot_service_channel"
        private const val ACTION_STOP_SERVICE = "ACTION_STOP_TELEGRAM_BOT"
        const val ACTION_EXECUTE_COMMAND = "com.tuusuario.hfmanager.ACTION_EXECUTE_COMMAND"
        const val EXTRA_COMMAND = "EXTRA_COMMAND"
    }

    override fun onCreate() {
        super.onCreate()
        settings = SettingsManager(applicationContext)
        uploader = null
    }

    @SuppressLint("MissingPermission", "NotificationPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            UploadTracker.addLog("SYSTEM: Solicitud de apagado del servicio recibida.")
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Bot activo. Puedes usar tu celular para otra cosa."))
        acquireWakeLock()
        observeUploadProgress()

        if (intent?.action == ACTION_EXECUTE_COMMAND) {
            val commandText = intent.getStringExtra(EXTRA_COMMAND)
            if (commandText != null) {
                val defaultChatId = settings.getTelegramChatId()
                serviceScope.launch {
                    handleTelegramCommand(defaultChatId, commandText)
                }
            }
            return START_STICKY
        }

        if (!isBotRunning) {
            isBotRunning = true
            serviceScope.launch {
                startTelegramPolling()
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
        isBotRunning = false
        serviceJob.cancel()
        UploadTracker.addLog("SYSTEM: Servicio detenido por el usuario o sistema.")
    }


    private var wakeLock: PowerManager.WakeLock? = null
    private var progressJob: Job? = null
    private var lastNotifiedPercent = -1

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HFManager:UploadWakeLock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    private fun observeUploadProgress() {
        if (progressJob?.isActive == true) return
        progressJob = serviceScope.launch {
            UploadTracker.currentState.collect { state ->
                when (state) {
                    is UploadTracker.UploadState.Uploading -> {
                        val pct = (state.progress * 100).toInt()
                        if (pct != lastNotifiedPercent) {
                            lastNotifiedPercent = pct
                            updateNotification("Subiendo ${state.newName.substringAfterLast("/")} — $pct%")
                        }
                    }
                    is UploadTracker.UploadState.Processing -> updateNotification(state.step)
                    is UploadTracker.UploadState.Success -> { lastNotifiedPercent = -1; updateNotification("Listo: ${state.fileName}") }
                    is UploadTracker.UploadState.Error -> { lastNotifiedPercent = -1; updateNotification("Falló: ${state.errorMessage}") }
                    is UploadTracker.UploadState.Idle -> { lastNotifiedPercent = -1; updateNotification("Bot activo. Puedes usar tu celular para otra cosa.") }
                }
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "HF Manager Bot Control",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Mantiene el bot de Telegram activo en segundo plano para procesar tus subidas"
        }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, TelegramBotService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("HF Android Manager Bot")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener Bot", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    @SuppressLint("MissingPermission", "NotificationPermission")
    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    /**
     * Loop principal del Long Polling de Telegram Bot
     */

    private fun getUploader(): HfLfsUploader {
        return uploader ?: HfLfsUploader(applicationContext, settings.getHfBackupToken(), settings.getTmdbKey()).also {
            uploader = it
        }
    }

    private fun getArchiveUploader(): ArchiveUploader {
        return archiveUploader ?: ArchiveUploader(applicationContext, settings.getToken(), settings.getTargetRepoType(), settings.getTmdbKey()).also {
            archiveUploader = it
        }
    }

    private suspend fun startTelegramPolling() {
        val botToken = settings.getTelegramToken()
        if (botToken.isEmpty()) {
            updateNotification("Error: Token de Telegram no configurado en los ajustes")
            UploadTracker.addLog("SYSTEM: Error - Token de Telegram vacío en los ajustes")
            isBotRunning = false
            return
        }

        updateNotification("Bot escuchando comandos en Telegram...")
        UploadTracker.addLog("SYSTEM: Conexión establecida. Escuchando comandos en Telegram...")

        val pendingPrefs = getSharedPreferences("hfmanager_pending", MODE_PRIVATE)
        val pending = pendingPrefs.getString("pending_command", null)
        if (pending != null) {
            sendTelegramMessage(settings.getTelegramChatId(), "🤖 Bot encendido. Quedó pendiente: `$pending`\nToca Sincronizar/Reparar para reanudar (lo ya subido se omite solo).", withMenu = true)
            // Avisado una vez: limpiar para que no salga el pendiente
            // fantasma en cada arranque.
            pendingPrefs.edit().remove("pending_command").apply()
        } else {
            sendTelegramMessage(settings.getTelegramChatId(), "🤖 Bot encendido en tu celular.\nToca un botón:", withMenu = true)
        }

        // Offset persistido: seguir donde quedó, sin reprocesar comandos
        // ya atendidos antes de un reinicio.
        lastUpdateId = settings.getTelegramLastUpdateId()
        if (lastUpdateId < 0) {
            // Primera vez con offset (instalación nueva o actualización a
            // 1.12): saltar todo lo que Telegram tenga guardado de antes
            // para no ejecutar comandos viejos al encender.
            while (isBotRunning && lastUpdateId < 0) {
                try {
                    val primeUrl = "https://api.telegram.org/bot$botToken/getUpdates?offset=-1&timeout=0"
                    client.newCall(Request.Builder().url(primeUrl).build()).execute().use { response ->
                        val body = response.body?.string()
                        if (response.isSuccessful && body != null) {
                            val result = JSONObject(body).optJSONArray("result")
                            lastUpdateId = if (result != null && result.length() > 0)
                                result.getJSONObject(result.length() - 1).getLong("update_id") else 0L
                            settings.saveTelegramLastUpdateId(lastUpdateId)
                            UploadTracker.addLog("SYSTEM: Offset de Telegram inicializado en $lastUpdateId; comandos anteriores al arranque descartados.")
                        }
                    }
                } catch (e: Exception) {
                    UploadTracker.addLog("BOT_NETWORK_WARN: No se pudo inicializar el offset de Telegram: ${e.message}")
                }
                if (lastUpdateId < 0) delay(5000)
            }
        }

        while (isBotRunning) {
            try {
                val url = "https://api.telegram.org/bot$botToken/getUpdates?offset=${lastUpdateId + 1}&timeout=30"
                val request = Request.Builder().url(url).build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string()
                        if (body != null) {
                            parseTelegramUpdates(body)
                        }
                    }
                }
            } catch (e: Exception) {
                UploadTracker.addLog("BOT_NETWORK_WARN: Error en polling de Telegram: ${e.message}")
                delay(5000) // Reintentar tras fallo de red
            }
            delay(1000)
        }
    }

    private suspend fun parseTelegramUpdates(jsonStr: String) = withContext(Dispatchers.Default) {
        val json = JSONObject(jsonStr)
        val ok = json.getBoolean("ok")
        if (!ok) return@withContext

        val result = json.getJSONArray("result")
        for (i in 0 until result.length()) {
            val update = result.getJSONObject(i)
            val updateId = update.getLong("update_id")
            // Ya procesado antes de un reinicio: no repetirlo.
            if (updateId <= lastUpdateId) continue

            if (update.has("callback_query")) {
                val callback = update.getJSONObject("callback_query")
                val callbackChat = callback.optJSONObject("message")?.optJSONObject("chat")
                val data = callback.optString("data", "")
                answerCallbackQuery(callback.getString("id"))
                if (callbackChat != null && data.isNotEmpty()) {
                    handleTelegramCommand(callbackChat.getLong("id").toString(), data)
                }
            }

            if (update.has("message")) {
                val message = update.getJSONObject("message")
                val chatId = message.getJSONObject("chat").getLong("id").toString()
                if (message.has("text")) {
                    val text = message.getString("text")
                    handleTelegramCommand(chatId, text)
                }
            }

            // Avanzar y persistir el offset solo después de procesar.
            lastUpdateId = updateId
            settings.saveTelegramLastUpdateId(updateId)
        }
    }

    /**
     * Cerradura del bot: solo el chat guardado en Ajustes puede comandar.
     * Si no hay ninguno guardado, el primer chat que escriba queda
     * registrado como el único autorizado (con aviso). Un chat distinto
     * se rechaza y queda en la terminal. chatId vacío = comando interno
     * desde la propia app (panel de botones), siempre permitido.
     */
    private fun chatAutorizado(chatId: String): Boolean {
        if (chatId.isEmpty()) return true
        val autorizado = settings.getTelegramChatId()
        if (autorizado.isEmpty()) {
            settings.saveTelegramChatId(chatId)
            UploadTracker.addLog("TELEGRAM: Chat $chatId registrado como único autorizado del bot.")
            sendTelegramMessage(chatId, "🔐 Este chat quedó registrado como el único que puede comandar el bot.\nSi algún día cambias de cuenta, borra el TELEGRAM_USER_CHAT_ID en Ajustes de la app y escribe de nuevo.")
            return true
        }
        if (chatId == autorizado) return true
        UploadTracker.addLog("TELEGRAM: Comando ignorado de chat NO autorizado $chatId.")
        sendTelegramMessage(chatId, "⛔ Este bot es privado.")
        return false
    }

    /**
     * Procesador de Comandos del Controlador Remoto de Telegram
     */
    private fun handleTelegramCommand(chatId: String, text: String) {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return
        if (!chatAutorizado(chatId)) return
        
        val args = trimmedText.split(Regex("\\s+"))
        val command = if (args[0].lowercase().contains("@")) {
            args[0].lowercase().substringBefore("@")
        } else {
            args[0].lowercase()
        }
        
        if ((emparejando || borrando) && command != "/cancel" && command in listOf("/sync", "/kdramas", "/series", "/repair", "/cleanup", "/upload", "/emparejar", "/m3u", "/borrar", "/borrar-confirmado", "/delete", "/rename")) {
            sendTelegramMessage(chatId, if (borrando)
                "⏳ Ya hay un borrado en curso. Espera a que termine o manda /cancel."
            else
                "⏳ Ya hay un emparejamiento en curso. Espera a que termine o manda /cancel.")
            return
        }
        if (command in listOf("/sync", "/kdramas", "/series", "/repair", "/cleanup", "/emparejar", "/borrar-confirmado")) {
            getSharedPreferences("hfmanager_pending", MODE_PRIVATE).edit().putString("pending_command", trimmedText).apply()
            // Proceso nuevo: limpiar la cancelación anterior, si no el
            // /repair y el /sync se cancelan solos al instante (la bandera
            // quedaba encendida desde el último Cancelar).
            UploadTracker.resetCancellation()
        }
        UploadTracker.addLog("TELEGRAM: Comando recibido: '$trimmedText' de chat $chatId")

        when (command) {
            "/start", "/help" -> {
                val helpText = """
                    🤗 *Hugging Face Android Manager Bot*
                    Controla remotamente tu celular y tus datasets sin necesidad de una computadora.

                    📌 *Comandos Disponibles:*
                    ⚡ `/status` - Estado del celular (RAM, batería, colas).
                    ⚙️ `/config` - Mostrar repositorio y almacenamiento configurado.
                    📁 `/list` - Listar archivos listos en la carpeta de tu celular.
                    🔄 `/upload <ext> [id_o_busqueda]` - Inteligente: busca local por nombre o ID TMDB, limpia, asocia, renombra físicamente en local y sube.
                    🔄 `/sync <ext>` - Sincronizacion dual: valida existencia en IA y HF, renombra localmente y sube lo faltante a la nube correspondiente.
                    📺 `/m3u` - Genera lista IPTV M3U unificada de IA y HF con posters de TMDB, la guarda en Hugging Face y te da el enlace RAW.
                    🛑 `/kdramas` y `/series` - Sincronizar capítulos de su carpeta (mp4/mkv desde 20 MB).\n                    🛑 `/cancel` - Cancelar la subida asíncrona que esté activa.
                    📝 `/rename <id_incorrecto> <id_correcto>` - Corrige un ID de película incorrecto remotamente y en local.
                    🔧 `/repair` - Auditoría completa: identifica, renombra local y repara subidas incompletas sin re-subir gigabytes.
                    📦 `/repos` - Listar todos tus repositorios en el Hub.
                    🆕 `/create <tipo> <nombre> [privado: true/false]` - Crea un nuevo repositorio (dataset, model, space) en el Hub.
                    🎯 `/select <tipo> <repo_id>` - Selecciona al instante el repositorio y tipo de sincronización activo en tu celular de forma remota.
                    🗑️ `/delete <archivo>` - Borrar un archivo remoto del Dataset.
                    🧹 `/cleanup` - Borra duplicados viejos de Archive cuando ya existe la copia tmdb_id_hash idéntica.
                    🔎 `/revision` - Revisa Archive vs Hugging Face y reporta qué películas faltan en cada lado. Solo lectura: no sube, no copia y no borra nada.
                    🔄 `/emparejar` - Empareja solo Archive y Hugging Face: copia a cada lado las películas que le faltan y unifica nombres. No borra nada.
                    🗑️ `/borrar` - Borrar películas marcadas por ti en la app (Archive, HF y celular), con confirmación de la lista exacta.
                """.trimIndent()
                sendTelegramMessage(chatId, helpText, withMenu = true)
                UploadTracker.addLog("TELEGRAM: Respondiendo ayuda /help")
            }

            "/status" -> {
                val runtime = Runtime.getRuntime()
                val usedMem = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
                val totalMem = runtime.maxMemory() / (1024 * 1024)

                val statusText = """
                    ⚡ *Estado del Dispositivo Android:*
                    🔋 CPU & RAM: Celular activo 24/7.
                    🧠 RAM de la App: $usedMem MB de un total de $totalMem MB.
                    📁 Repositorio Destino (HF): `${settings.getHfBackupRepo()}`
                    📁 Ítem Destino (IA): `${settings.getTargetRepo()}`
                """.trimIndent()
                sendTelegramMessage(chatId, statusText)
                UploadTracker.addLog("TELEGRAM: Respondiendo estado /status")
            }

            "/config" -> {
                val configText = """
                    ⚙️ *Configuración de Sincronización:*
                    📍 Repositorio ID (HF): `${settings.getHfBackupRepo()}`
                    🔑 Token HF: `${settings.getHfBackupToken().take(6)}...${settings.getHfBackupToken().takeLast(4)}`
                    📍 Ítem ID (IA): `${settings.getTargetRepo()}`
                    🔑 Token IA: `${settings.getToken().take(6)}...`
                    🌐 API TMDB: `${settings.getTmdbKey().take(6)}...`
                    📂 Ruta Local Android Configurada:
                    `${settings.getTargetFolderUri()}`
                """.trimIndent()
                sendTelegramMessage(chatId, configText)
                UploadTracker.addLog("TELEGRAM: Respondiendo configuración /config")
            }

            "/list" -> {
                val folderUriStr = settings.getTargetFolderUri()
                if (folderUriStr.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ No has configurado ninguna carpeta en la interfaz de la App.")
                    UploadTracker.addLog("TELEGRAM: Intento de /list sin carpeta configurada.")
                    return
                }

                val folderUri = folderUriStr.toUri()
                val documentFile = DocumentFile.fromTreeUri(applicationContext, folderUri)
                if (documentFile == null || !documentFile.exists()) {
                    sendTelegramMessage(chatId, "❌ Carpeta local no accesible o permisos revocados.")
                    UploadTracker.addLog("TELEGRAM: Carpeta local no accesible.")
                    return
                }

                val files = documentFile.listFiles()
                if (files.isEmpty()) {
                    sendTelegramMessage(chatId, "📂 La carpeta está vacía.")
                    UploadTracker.addLog("TELEGRAM: Carpeta escaneada vacía.")
                    return
                }

                val listBuilder = StringBuilder("📂 *Archivos locales en tu celular:*\\n")
                files.take(20).forEach { file ->
                    val sizeMb = file.length() / (1024 * 1024)
                    listBuilder.append("• `${file.name}` (${sizeMb} MB)\\n")
                }
                if (files.size > 20) {
                    listBuilder.append("\\n_...y ${files.size - 20} archivos más._")
                }
                sendTelegramMessage(chatId, listBuilder.toString())
                UploadTracker.addLog("TELEGRAM: Respondiendo /list con ${files.size} archivos escaneados")
            }

            "/upload" -> {
                if (args.size < 2) {
                    sendTelegramMessage(
                        chatId,
                        "⚠️ Modo de uso correcto:\n" +
                                "1. *Búsqueda por Palabra Clave (Recomendado):*\n" +
                                "`/upload <ext> <palabra_clave>` (Ej: `/upload mp4 salvacion` -> Busca archivo con 'salvacion', lo identifica en TMDB y sube)\n" +
                                "2. *Forzar por ID TMDB de Película:*\n" +
                                "`/upload <ext> <id_tmdb>` (Ej: `/upload mp4 687163` -> Obtiene título de TMDB, busca el archivo local correspondiente y sube)\n" +
                                "3. *Automático (Archivo más nuevo):*\n" +
                                "`/upload <ext>` (Ej: `/upload mp4` -> Sube el archivo .mp4 más reciente)"
                    )
                    return
                }
                val extension = args[1]
                // Une el resto de los argumentos en caso de que escriban una palabra clave con espacios (ej: "proyecto salvacion")
                val explicitTmdbIdOrQuery = if (args.size >= 3) args.drop(2).joinToString(" ") else null

                serviceScope.launch {
                    processUploadCommand(chatId, extension, explicitTmdbIdOrQuery)
                }
            }

            "/cancel" -> {
                getSharedPreferences("hfmanager_pending", MODE_PRIVATE).edit().remove("pending_command").apply()
                val state = UploadTracker.currentState.value
                if (state is UploadTracker.UploadState.Uploading || state is UploadTracker.UploadState.Processing) {
                    UploadTracker.triggerCancellation()
                    sendTelegramMessage(chatId, "⏹️ Cancelando la subida...")
                } else {
                    sendTelegramMessage(chatId, "ℹ️ No hay ninguna subida en curso.")
                }
            }

            "/create" -> {
                val token = settings.getHfBackupToken()
                if (token.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ No se ha configurado el Token de Hugging Face.")
                    return
                }
                if (args.size < 3) {
                    sendTelegramMessage(chatId, "⚠️ Modo de uso correcto: `/create <tipo> <nombre> [privado]`\nEjemplo: `/create dataset BOTtelegram true`\nTipos: `dataset`, `model` o `space`.")
                    return
                }
                val type = args[1].lowercase()
                val name = args[2]
                val private = if (args.size >= 4) args[3].toBoolean() else false

                if (type != "dataset" && type != "model" && type != "space") {
                    sendTelegramMessage(chatId, "❌ Tipo inválido. Debe ser `dataset`, `model` o `space`.")
                    return
                }

                sendTelegramMessage(chatId, "🆕 Creando un nuevo $type en Hugging Face: `$name`...")
                serviceScope.launch {
                    try {
                        val url = "https://huggingface.co/api/repos/create"
                        val jsonPayload = JSONObject().apply {
                            put("name", name)
                            put("type", type)
                            put("private", private)
                        }
                        val body = jsonPayload.toString().toRequestBody("application/json".toMediaType())
                        val request = Request.Builder()
                            .url(url)
                            .addHeader("Authorization", "Bearer $token")
                            .post(body)
                            .build()

                        client.newCall(request).enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                sendTelegramMessage(chatId, "❌ Error de conexión al crear repositorio: ${e.message}")
                            }

                            override fun onResponse(call: Call, response: Response) {
                                val bodyStr = response.body?.string() ?: "{}"
                                if (response.isSuccessful) {
                                    val jsonRes = JSONObject(bodyStr)
                                    val fullId = jsonRes.optString("id", name)
                                    val repoUrl = jsonRes.optString("url", "")
                                    sendTelegramMessage(chatId, "✅ *¡Repositorio Creado con Éxito!*\n📍 ID: `$fullId`\n📂 Tipo: `$type`\n🔒 Privado: `$private`\n🌐 URL: $repoUrl")
                                    UploadTracker.addLog("SUCCESS: Creado repositorio remoto '$fullId' ($type)")
                                } else {
                                    sendTelegramMessage(chatId, "❌ Error al crear repositorio (${response.code}): $bodyStr")
                                }
                                response.close()
                            }
                        })
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Excepción al crear repositorio: ${e.message}")
                    }
                }
            }

            "/select" -> {
                if (args.size < 3) {
                    sendTelegramMessage(chatId, "⚠️ Modo de uso correcto: `/select <tipo> <user/repo_id>`\nEjemplo: `/select dataset Hachetv/BOTtelegram`\nTipos: `dataset` o `model`.")
                    return
                }
                val type = args[1].lowercase()
                val repoId = args[2]

                if (type != "dataset" && type != "model") {
                    sendTelegramMessage(chatId, "❌ Tipo de repositorio inválido en celular. Debe ser `dataset` o `model`.")
                    return
                }

                // 🛡️ CORRECCIÓN DE ARQUITECTURA HÍBRIDA:
                // El comando /select remoto configura la subida a Hugging Face sin corromper
                // las credenciales locales guardadas para Internet Archive (TARGET_REPO / TARGET_REPO_TYPE)
                settings.saveHfBackupRepo(repoId)
                uploader = null // Forzar re-creación con la nueva configuración

                val successMsg = """
                    🎯 *¡Sincronización de Hugging Face reconfigurada de forma remota!*
                    📍 Repositorio de Backup Activo (HF): `${settings.getHfBackupRepo()}`
                    📦 Tipo: `dataset (LFS)`
                    
                    💡 Puedes mandar el comando `/repair` para auditar esta nueva carpeta de forma remota.
                """.trimIndent()
                sendTelegramMessage(chatId, successMsg)
                UploadTracker.addLog("TELEGRAM: Repositorio activo de Hugging Face cambiado a '$repoId'")
            }

            "/repos" -> {
                val token = settings.getHfBackupToken()
                if (token.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ No se ha configurado el Token de Hugging Face.")
                    return
                }

                sendTelegramMessage(chatId, "🔍 Consultando tus repositorios de Hugging Face...")
                serviceScope.launch {
                    try {
                        val url = "https://huggingface.co/api/settings/repositories"
                        val request = Request.Builder()
                            .url(url)
                            .addHeader("Authorization", "Bearer $token")
                            .build()

                        client.newCall(request).enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                sendTelegramMessage(chatId, "❌ Error al conectar con Hugging Face: ${e.message}")
                            }

                            override fun onResponse(call: Call, response: Response) {
                                val bodyStr = response.body?.string() ?: "[]"
                                if (!response.isSuccessful) {
                                    sendTelegramMessage(chatId, "❌ Código de error del Hub: ${response.code}")
                                    return
                                }
                                val jsonArr = JSONArray(bodyStr)
                                val repoList = StringBuilder("📦 *Tus Repositorios en Hugging Face:*\\n")
                                val maxToShow = minOf(jsonArr.length(), 15)
                                for (i in 0 until maxToShow) {
                                    val repo = jsonArr.getJSONObject(i)
                                    val id = repo.getString("id")
                                    val type = repo.optString("type", "model")
                                    val private = repo.optBoolean("private", false)
                                    val privateIcon = if (private) "🔒" else "🌐"
                                    repoList.append("• `$id` ($type) $privateIcon\\n")
                                }
                                sendTelegramMessage(chatId, repoList.toString())
                                response.close()
                            }
                        })
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error al obtener repositorios: ${e.message}")
                    }
                }
            }

            "/delete" -> {
                if (args.size < 2) {
                    sendTelegramMessage(chatId, "⚠️ Modo de uso correcto: `/delete <ruta_del_archivo_remoto>`\\nEjemplo: `/delete data/train.csv`")
                    return
                }
                val pathInRepo = args[1]
                val repoId = settings.getHfBackupRepo()
                val repoType = "dataset"
                val token = settings.getHfBackupToken()

                if (repoId.isEmpty() || token.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ Configura primero el Dataset y el Token en los ajustes de la app.")
                    return
                }

                sendTelegramMessage(chatId, "🗑️ Solicitando borrado del archivo `$pathInRepo` en `$repoId`...")

                serviceScope.launch {
                    try {
                        val typePath = if (repoType.lowercase() == "dataset") "datasets" else "models"
                        val url = "https://huggingface.co/api/$typePath/$repoId/commit/main"

                        val headerJson = JSONObject().apply {
                            put("key", "header")
                            put("value", JSONObject().apply {
                                put("summary", "Eliminado de forma remota via Telegram Bot: $pathInRepo")
                                put("description", "")
                            })
                        }
                        val delOp = JSONObject().apply {
                            put("key", "deletedFile")
                            put("value", JSONObject().apply {
                                put("path", pathInRepo)
                            })
                        }
                        val ndjsonBody = headerJson.toString() + "\n" + delOp.toString() + "\n"
                        val ndjsonBytes = ndjsonBody.toByteArray(Charsets.UTF_8)

                        val request = Request.Builder()
                            .url(url)
                            .addHeader("Authorization", "Bearer $token")
                            .addHeader("Content-Type", "application/x-ndjson")
                            .post(ndjsonBytes.toRequestBody("application/x-ndjson".toMediaType()))
                            .build()

                        client.newCall(request).enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                sendTelegramMessage(chatId, "❌ Conexión fallida: ${e.message}")
                            }

                            override fun onResponse(call: Call, response: Response) {
                                if (response.isSuccessful) {
                                    sendTelegramMessage(chatId, "✅ Archivo `$pathInRepo` eliminado del Hub con éxito.")
                                } else {
                                    sendTelegramMessage(chatId, "❌ Error al eliminar archivo (${response.code}): ${response.body?.string()}")
                                }
                                response.close()
                            }
                        })
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Excepción durante borrado: ${e.message}")
                    }
                }
            }

            "/rename" -> {
                if (args.size < 3) {
                    sendTelegramMessage(
                        chatId,
                        "⚠️ Modo de uso correcto: `/rename <id_incorrecto> <id_correcto>`\n" +
                                "Ejemplo: `/rename 687163 1368337` -> Corrige el ID de la película tanto en Hugging Face como en tu celular local."
                    )
                    return
                }
                val idIncorrecto = args[1]
                val idCorrecto = args[2]
                val repoId = settings.getHfBackupRepo()
                val repoType = "dataset"
                val token = settings.getHfBackupToken()

                if (repoId.isEmpty() || token.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ Configura primero el Dataset y el Token en los ajustes de la app.")
                    return
                }

                sendTelegramMessage(chatId, "🔍 Buscando archivo con ID incorrecto `$idIncorrecto` en tu dataset de Hugging Face...")
                UploadTracker.addLog("TELEGRAM: Iniciando proceso de renombrado remoto de $idIncorrecto a $idCorrecto")

                serviceScope.launch {
                    try {
                        val typePath = if (repoType.lowercase() == "dataset") "datasets" else "models"
                        // 1. Consultar el árbol de archivos para encontrar el nombre completo del archivo incorrecto
                        val treeUrl = "https://huggingface.co/api/$typePath/$repoId/tree/main/videos"
                        val treeRequest = Request.Builder()
                            .url(treeUrl)
                            .addHeader("Authorization", "Bearer $token")
                            .build()

                        client.newCall(treeRequest).enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                sendTelegramMessage(chatId, "❌ Fallo al consultar Hugging Face: ${e.message}")
                            }

                            override fun onResponse(call: Call, response: Response) {
                                val bodyStr = response.body?.string() ?: "[]"
                                if (!response.isSuccessful) {
                                    sendTelegramMessage(chatId, "❌ Error del servidor HF (${response.code}) al listar archivos.")
                                    return
                                }
                                val filesArray = JSONArray(bodyStr)
                                val items = mutableListOf<JSONObject>()
                                for (j in 0 until filesArray.length()) {
                                    items.add(filesArray.getJSONObject(j))
                                }
                                val foundFile = items.find { it.getString("path").contains("tmdb_${idIncorrecto}_") }

                                if (foundFile == null) {
                                    sendTelegramMessage(chatId, "❌ No encontré ningún archivo en Hugging Face que corresponda al ID incorrecto `$idIncorrecto`.")
                                    return
                                }

                                val pathInRepo = foundFile.getString("path")
                                val lfs = foundFile.optJSONObject("lfs")
                                if (lfs == null) {
                                    sendTelegramMessage(chatId, "❌ El archivo `$pathInRepo` no es de tipo Git LFS. No se puede renombrar de forma segura.")
                                    return
                                }

                                val sha256 = lfs.optString("oid").ifEmpty { lfs.optString("sha256") }
                                val size = lfs.optLong("size", foundFile.optLong("size"))
                                if (sha256.isEmpty() || size == 0L) {
                                    sendTelegramMessage(chatId, "❌ Hugging Face no devolvió el hash/tamaño de `$pathInRepo`; no renombré nada.")
                                    return
                                }
                                val newPath = pathInRepo.replace("tmdb_${idIncorrecto}_", "tmdb_${idCorrecto}_")

                                sendTelegramMessage(chatId, "🔄 Encontré película: `$pathInRepo`.\n" +
                                        "Aplicando renombrado seguro en Hugging Face a:\n" +
                                        "`$newPath`...")

                                // 2. Realizar Commit con operación 'add' LFS + 'del' del archivo anterior
                                val commitUrl = "https://huggingface.co/api/$typePath/$repoId/commit/main"

                                val headerJson = JSONObject().apply {
                                    put("key", "header")
                                    put("value", JSONObject().apply {
                                        put("summary", "Renombrado automatico via Telegram Bot: de $idIncorrecto a $idCorrecto")
                                        put("description", "Correccion de ID de TMDB incorrecto de forma remota sin transferencia fisica")
                                    })
                                }
                                val addOp = JSONObject().apply {
                                    put("key", "lfsFile")
                                    put("value", JSONObject().apply {
                                        put("path", newPath)
                                        put("algo", "sha256")
                                        put("oid", sha256)
                                        put("size", size)
                                    })
                                }
                                val delOp = JSONObject().apply {
                                    put("key", "deletedFile")
                                    put("value", JSONObject().apply {
                                        put("path", pathInRepo)
                                    })
                                }
                                val ndjsonBody = headerJson.toString() + "\n" + addOp.toString() + "\n" + delOp.toString() + "\n"
                                val ndjsonBytes = ndjsonBody.toByteArray(Charsets.UTF_8)

                                val commitRequest = Request.Builder()
                                    .url(commitUrl)
                                    .addHeader("Authorization", "Bearer $token")
                                    .addHeader("Content-Type", "application/x-ndjson")
                                    .post(ndjsonBytes.toRequestBody("application/x-ndjson".toMediaType()))
                                    .build()

                                client.newCall(commitRequest).enqueue(object : Callback {
                                    override fun onFailure(call: Call, e: IOException) {
                                        sendTelegramMessage(chatId, "❌ Conexión fallida al realizar commit: ${e.message}")
                                    }

                                    override fun onResponse(call: Call, response: Response) {
                                        if (response.isSuccessful) {
                                            sendTelegramMessage(chatId, "✅ *¡Renombrado Exitoso en Hugging Face!*\n" +
                                                    "• Viejo: `$pathInRepo` 🗑️\n" +
                                                    "• Nuevo: `$newPath` ✨")
                                            UploadTracker.addLog("SUCCESS: Archivo renombrado remotamente de '$pathInRepo' a '$newPath'")

                                            // 3. Renombrado Local Físico opcional en el celular si el archivo está guardado localmente
                                            val folderUriStrLocal = settings.getTargetFolderUri()
                                            if (folderUriStrLocal.isNotEmpty()) {
                                                val folderUriLocal = folderUriStrLocal.toUri()
                                                val documentFileLocal = DocumentFile.fromTreeUri(applicationContext, folderUriLocal)
                                                if (documentFileLocal != null && documentFileLocal.exists()) {
                                                    val localTargetFile = documentFileLocal.listFiles()
                                                        .firstOrNull { it.name?.contains("tmdb_${idIncorrecto}_") == true }
                                                    if (localTargetFile != null) {
                                                        val oldLocalName = localTargetFile.name ?: ""
                                                        val newLocalName = oldLocalName.replace("tmdb_${idIncorrecto}_", "tmdb_${idCorrecto}_")
                                                        val renombradoLocal = localTargetFile.renombrarSeguro(applicationContext, documentFileLocal, newLocalName)
                                                        if (renombradoLocal != null && renombradoLocal.name == newLocalName) {
                                                            sendTelegramMessage(chatId, "📱 *¡Sincronización Local Completa!*\n" +
                                                                    "También renombré físicamente el archivo de tu celular a:\n" +
                                                                    "`$newLocalName` ✓")
                                                            UploadTracker.addLog("PROCESS: Archivo local renombrado físicamente de '$oldLocalName' a '$newLocalName'")
                                                        }
                                                    }
                                                }
                                            }
                                            // 4. Corregir también Internet Archive y regenerar listas
                                            serviceScope.launch {
                                                try {
                                                    val iaItem = settings.getTargetRepo()
                                                    if (iaItem.isNotEmpty()) {
                                                        val iaFiles = getArchiveUploader().listArchiveFilesDetailed(iaItem)
                                                            .filter { it.name.contains("tmdb_${idIncorrecto}_") && !it.name.endsWith(".ia.mp4") }
                                                        for (f in iaFiles) {
                                                            val newName = f.name.replace("tmdb_${idIncorrecto}_", "tmdb_${idCorrecto}_")
                                                            if (getArchiveUploader().copyArchiveFile(iaItem, f.name, newName)) {
                                                                getArchiveUploader().deleteArchiveFile(iaItem, f.name)
                                                                sendTelegramMessage(chatId, "✅ Internet Archive corregido: `$newName`")
                                                            }
                                                        }
                                                    }
                                                } catch (e: Exception) {
                                                    sendTelegramMessage(chatId, "⚠️ Archive no se pudo corregir: ${e.message}")
                                                }
                                                handleTelegramCommand(chatId, "/m3u")
                                            }
                                        } else {
                                            sendTelegramMessage(chatId, "❌ Error al confirmar renombrado (${response.code}): ${response.body?.string()}")
                                        }
                                        response.close()
                                    }
                                })
                            }
                        })
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Excepción durante proceso de renombrado: ${e.message}")
                    }
                }
            }

            "/repair", "/reparar" -> {
                val folderUriStr = settings.getTargetFolderUri()
                val repoId = settings.getHfBackupRepo()
                val repoType = "dataset"
                val token = settings.getHfBackupToken()

                if (folderUriStr.isEmpty() || repoId.isEmpty() || token.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ Configura primero el Dataset, el Token y la Carpeta en la app.")
                    return
                }

                sendTelegramMessage(chatId, "🔍 *Iniciando Auditoría y Sincronización Automática...*\nEscaneando tus archivos locales y consultando Hugging Face en segundo plano...")
                UploadTracker.addLog("TELEGRAM: Comando /repair recibido. Iniciando auditoría.")

                serviceScope.launch {
                    try {
                        val folderUri = folderUriStr.toUri()
                        val documentFile = DocumentFile.fromTreeUri(applicationContext, folderUri)
                        if (documentFile == null || !documentFile.exists()) {
                            sendTelegramMessage(chatId, "❌ No pude leer la carpeta de películas. Revisa el permiso de la app.")
                            return@launch
                        }

                        // 1. Obtener archivos locales (.mp4 y .mkv)
                        val localFiles = documentFile.listFiles()
                            .filter { it.name?.endsWith("mp4", ignoreCase = true) == true || it.name?.endsWith("mkv", ignoreCase = true) == true }

                        if (localFiles.isEmpty()) {
                            sendTelegramMessage(chatId, "📂 Tu carpeta local está vacía o no tiene archivos de video (.mp4/.mkv).")
                            return@launch
                        }

                        // 2. Obtener lista remota de Hugging Face
                        val typePath = if (repoType.lowercase() == "dataset") "datasets" else "models"
                        val treeUrl = "https://huggingface.co/api/$typePath/$repoId/tree/main/videos"
                        val treeRequest = Request.Builder()
                            .url(treeUrl)
                            .addHeader("Authorization", "Bearer $token")
                            .build()

                        var remoteFilesList = listOf<String>()
                        try {
                            client.newCall(treeRequest).execute().use { response ->
                                if (response.isSuccessful) {
                                    val bodyStr = response.body?.string() ?: "[]"
                                    val filesArray = JSONArray(bodyStr)
                                    val list = mutableListOf<String>()
                                    for (j in 0 until filesArray.length()) {
                                        list.add(filesArray.getJSONObject(j).getString("path"))
                                    }
                                    remoteFilesList = list
                                } else if (response.code == 404) {
                                    UploadTracker.addLog("PROCESS: La carpeta /videos no existe aún en Hugging Face (repositorio nuevo o vacío). Se considerará que todos los archivos locales son nuevos.")
                                } else {
                                    UploadTracker.addLog("PROCESS_WARN: Hugging Face retornó código ${response.code} al listar archivos remotos.")
                                }
                            }
                        } catch (e: Exception) {
                            UploadTracker.addLog("PROCESS_WARN: No se pudo listar videos remotos: ${e.message}")
                        }

                        var totalChecked = 0
                        var alreadySynced = 0
                        var repairedCount = 0
                        var errors = 0
                        var omitidosPequenos = 0

                        val summaryList = StringBuilder("📊 *Resultados detallados:*\n")

                        for (file in localFiles) {
                            if (UploadTracker.isCancelled.value) {
                                sendTelegramMessage(chatId, "🛑 Reparación cancelada por el usuario.")
                                return@launch
                            }

                            val oldName = file.name ?: ""
                            totalChecked++
                            if (file.length() < minPeliculaBytes) {
                                omitidosPequenos++
                                UploadTracker.addLog("OMITIDO '$oldName': ${file.length() / (1024 * 1024)} MB, menos de 200 MB (solo películas).")
                                continue
                            }

                            try {
                                val extension = oldName.substringAfterLast(".", "mp4")

                                // Usar extractor inteligente multidiseño
                                var tmdbId = extractTmdbId(oldName)
                                var tituloQwen = ""
                                if (tmdbId.isEmpty()) {
                                    // Es un archivo raw. Lo limpiamos y buscamos en TMDB
                                    val cleanedName = getUploader().cleanMovieName(oldName)
                                    try {
                                        tmdbId = getUploader().fetchMovieIdFromTmdb(cleanedName)
                                    } catch (e: Exception) {
                                        UploadTracker.addLog("PROCESS_WARN: No se pudo identificar '$cleanedName' en TMDB: ${e.message}")
                                    }
                                    if (tmdbId.isEmpty()) {
                                        // Qwen igual que en /sync: título limpio y reintento TMDB.
                                        val analisis = QwenClient.analizar(settings.getQwenSpaceUrl(), oldName)
                                        if (analisis != null) {
                                            tituloQwen = analisis.titulo
                                            UploadTracker.addLog("QWEN '$oldName' -> '${analisis.titulo}' (${analisis.tipo}${analisis.anio?.let { ", $it" } ?: ""})")
                                            try {
                                                tmdbId = getUploader().fetchMovieIdFromTmdb(analisis.titulo)
                                            } catch (_: Exception) {}
                                        }
                                    }
                                }

                                if (tmdbId.isEmpty()) tmdbId = "0" // Sin TMDB: sube con nombre de hash y título

                                // Calcular metadatos (sin TMDB, con el título de Qwen)
                                val metadata = getUploader().calculateMetadata(
                                    file.uri, tmdbId, extension, "",
                                    if (tmdbId == "0") tituloQwen else ""
                                )

                                // Renombrar físicamente y quedarnos con el uri NUEVO:
                                // el viejo deja de existir en SAF y subir con él da
                                // FileNotFoundException "Missing file for primary:...".
                                val localNewName = metadata.newName.substringAfterLast("/")
                                val archivoActual = if (oldName != localNewName) {
                                    val renombrado = file.renombrarSeguro(applicationContext, documentFile, localNewName)
                                        ?: throw IOException("Renombré '$oldName' a '$localNewName' pero no pude localizar el archivo nuevo; no subo con el uri viejo. Corre /repair otra vez.")
                                    if (renombrado.name == localNewName) {
                                        UploadTracker.addLog("PROCESS: Renombrado físico local: '$oldName' -> '$localNewName'")
                                    } else {
                                        UploadTracker.addLog("PROCESS_WARN: No se pudo renombrar '$oldName'; sigo con el nombre actual.")
                                    }
                                    renombrado
                                } else file

                                // Verificar si ya existe en Hugging Face (metadata.newName ya contiene "videos/")
                                val remoteExpectedPath = metadata.newName
                                if (remoteFilesList.contains(remoteExpectedPath)) {
                                    alreadySynced++
                                    UploadTracker.addLog("PROCESS: '${metadata.newName}' ya existe en Hugging Face. Omitido.")
                                } else {
                                    // ¡Es un archivo fantasma o nuevo! Lo subimos / confirmamos commit
                                    UploadTracker.addLog("PROCESS: Reparando '${metadata.newName}'. Creando commit remoto...")
                                    val commitResult = getUploader().uploadLfsFile(
                                        repoId = repoId,
                                        repoType = repoType,
                                        uri = archivoActual.uri,
                                        metadata = metadata
                                    )
                                    repairedCount++
                                    UploadTracker.addLog("SUCCESS: Archivo reparado: ${metadata.newName} ($commitResult)")
                                    summaryList.append("• 🛠️ `${metadata.newName.substringAfterLast("/")}`: $commitResult\n")
                                }
                            } catch (e: Exception) {
                                errors++
                                summaryList.append("• ⚠️ `$oldName`: ${e.message}\n")
                                UploadTracker.addLog("PROCESS_ERROR: Fallo al auditar `$oldName`: ${e.message}")
                            }
                        }

                        val finalReport = """
                            ✅ *¡Auditoría y Reparación Completada!*
                            
                            📈 *Estadísticas de tu catálogo:*
                            • Total de archivos locales: $totalChecked
                            • Sincronizados previamente: $alreadySynced
                            • Reparados (Commit enviado en 2s): $repairedCount
                            • Omitidos por menos de 200 MB: $omitidosPequenos
                            • Errores o no identificados: $errors
                            
                            ${if (errors > 0 || repairedCount > 0) summaryList.toString() else "_¡Tus películas están perfectamente sincronizadas e indexadas en Hugging Face! ✓_"}
                        """.trimIndent()

                        sendTelegramMessage(chatId, finalReport)
                        UploadTracker.updateState(UploadTracker.UploadState.Idle)
                        // Regenerar el M3U solo, con el catalogo ya actualizado
                        handleTelegramCommand(chatId, "/m3u")
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error crítico durante la reparación: ${e.message}")
                        UploadTracker.updateState(UploadTracker.UploadState.Idle)
                    }
                }
            }

            "/sync", "/kdramas", "/series" -> {
                val esKdrama = command == "/kdramas"
                val esSerie = command == "/series"
                val esCapitulo = esKdrama || esSerie
                val folderUriStr = when (command) {
                    "/kdramas" -> settings.getKdramasFolderUri()
                    "/series" -> settings.getSeriesFolderUri()
                    else -> settings.getTargetFolderUri()
                }
                val hfRepoId = settings.getHfBackupRepo()
                val iaItemId = settings.getTargetRepo()
                val hfToken = settings.getHfBackupToken()
                val hfRepoType = "dataset"

                if (folderUriStr.isEmpty() || hfRepoId.isEmpty() || hfToken.isEmpty() || iaItemId.isEmpty()) {
                    sendTelegramMessage(chatId, if (esCapitulo)
                        "❌ Primero elige tu carpeta de ${if (esKdrama) "kdramas" else "series"} en la app: Ajustes → Carpeta de ${if (esKdrama) "kdramas" else "series"}."
                    else
                        "❌ Configura primero tu Dataset, Token, Carpeta e Item de Internet Archive.")
                    return
                }

                if (!esCapitulo && args.size < 2) {
                    sendTelegramMessage(chatId, "⚠️ Modo de uso correcto: `/sync <ext>` (Ej: `/sync mp4`)")
                    return
                }
                val ext = if (esCapitulo) "mp4" else args[1]
                // Películas: mínimo 200 MB. Kdramas: capítulos, mínimo 20 MB
                // solo para no subir clips sueltos.
                val minBytes = if (esCapitulo) 20L * 1024 * 1024 else minPeliculaBytes

                sendTelegramMessage(chatId, if (esCapitulo)
                    "${if (esKdrama) "🎎" else "📺"} Revisando tu carpeta de ${if (esKdrama) "kdramas" else "series"}...\nCapítulos mp4/mkv desde 20 MB, sin límite de arriba. Comparo con Internet Archive y Hugging Face y subo lo que falte."
                else
                    "🎬 Revisando tus películas...\nSolo archivos de 200 MB para arriba. Comparo tu celular con Internet Archive y Hugging Face y subo lo que falte.")
                UploadTracker.addLog("TELEGRAM: Comando $command recibido.")

                serviceScope.launch {
                    try {
                        val folderUri = folderUriStr.toUri()
                        val documentFile = DocumentFile.fromTreeUri(applicationContext, folderUri)
                        if (documentFile == null || !documentFile.exists()) {
                            sendTelegramMessage(chatId, "❌ No pude leer la carpeta de películas. Revisa el permiso de la app.")
                            return@launch
                        }

                        // 1. Obtener archivos locales (kdramas: mp4 y mkv)
                        val localFiles = documentFile.listFiles()
                            .filter {
                                val n = it.name ?: ""
                                if (esCapitulo) n.endsWith("mp4", true) || n.endsWith("mkv", true)
                                else n.endsWith(ext, ignoreCase = true)
                            }

                        if (localFiles.isEmpty()) {
                            sendTelegramMessage(chatId, if (esCapitulo) "📂 Tu carpeta local no tiene capítulos mp4/mkv." else "📂 Tu carpeta local no tiene archivos .$ext.")
                            return@launch
                        }

                        // 2. Obtener lista remota de Internet Archive
                        sendTelegramMessage(chatId, "⏳ Consultando catalogo de Internet Archive...")
                        val iaFilesList = getArchiveUploader().listArchiveItemFiles(iaItemId)

                        // 3. Obtener lista remota de Hugging Face
                        sendTelegramMessage(chatId, "⏳ Consultando catalogo de Hugging Face...")
                        val typePath = if (hfRepoType.lowercase() == "dataset") "datasets" else "models"
                        val treeUrl = "https://huggingface.co/api/$typePath/$hfRepoId/tree/main/videos"
                        val treeRequest = Request.Builder()
                            .url(treeUrl)
                            .addHeader("Authorization", "Bearer $hfToken")
                            .build()

                        var remoteHfFilesList = listOf<String>()
                        try {
                            client.newCall(treeRequest).execute().use { response ->
                                if (response.isSuccessful) {
                                    val bodyStr = response.body?.string() ?: "[]"
                                    val filesArray = JSONArray(bodyStr)
                                    val list = mutableListOf<String>()
                                    for (j in 0 until filesArray.length()) {
                                        list.add(filesArray.getJSONObject(j).getString("path"))
                                    }
                                    remoteHfFilesList = list
                                }
                            }
                        } catch (e: Exception) {
                            UploadTracker.addLog("PROCESS_WARN: No se pudo listar videos remotos de HF: ${e.message}")
                        }

                        var totalChecked = 0
                        var renamedCount = 0
                        var uploadedToIa = 0
                        var uploadedToHf = 0
                        var skippedCount = 0
                        var errors = 0
                        var omitidosPequenos = 0
                        val summaryList = StringBuilder("📊 *Resultados detallados de Sincronizacion:*\\n")

                        for (file in localFiles) {
                            if (UploadTracker.isCancelled.value) {
                                sendTelegramMessage(chatId, "🛑 Sincronizacion cancelada por el usuario.")
                                return@launch
                            }

                            val oldName = file.name ?: ""
                            totalChecked++
                            if (file.length() < minBytes) {
                                omitidosPequenos++
                                UploadTracker.addLog("OMITIDO '$oldName': ${file.length() / (1024 * 1024)} MB, menos del mínimo de ${minBytes / (1024 * 1024)} MB.")
                                continue
                            }

                            try {
                                var tmdbId = extractTmdbId(oldName)
                                var tituloQwen = ""
                                if (tmdbId.isEmpty() && !esCapitulo) {
                                    val cleanedName = getArchiveUploader().cleanMovieName(oldName)
                                    try {
                                        tmdbId = getArchiveUploader().fetchMovieIdFromTmdb(cleanedName)
                                    } catch (_: Exception) {}
                                    if (tmdbId.isEmpty()) {
                                        // Qwen (Space gratis): título limpio del nombre
                                        // sucio y segundo intento en TMDB con ese título.
                                        // Si el Space no responde, sigue como antes.
                                        val analisis = QwenClient.analizar(settings.getQwenSpaceUrl(), oldName)
                                        if (analisis != null) {
                                            tituloQwen = analisis.titulo
                                            UploadTracker.addLog("QWEN '$oldName' -> '${analisis.titulo}' (${analisis.tipo}${analisis.anio?.let { ", $it" } ?: ""})")
                                            try {
                                                tmdbId = getArchiveUploader().fetchMovieIdFromTmdb(analisis.titulo)
                                            } catch (_: Exception) {}
                                        }
                                    }
                                }

                                if (tmdbId.isEmpty()) tmdbId = "0" // Sin TMDB: sube con nombre de hash y título

                                // Calcular metadatos para ambas plataformas
                                val extArchivo = oldName.substringAfterLast(".", ext)
                                val prefijo = when { esKdrama -> "kdrama-"; esSerie -> "serie-"; else -> "" }
                                // Renombramiento automático de capítulos:
                                // "Serie capitulo 5.mp4" -> sin_tmdb_hash_kdrama-Serie-T01-E05.mp4
                                var tituloCapitulo = ""
                                if (esCapitulo) {
                                    val base = oldName.substringBeforeLast(".")
                                    val patrones = listOf(
                                        Regex("(?i)^(.*?)\\bS(\\d{1,2})\\s*E(\\d{1,3})\\b.*$"),
                                        Regex("(?i)^(.*?)\\bT(\\d{1,2})\\s*C(\\d{1,3})\\b.*$"),
                                        Regex("(?i)^(.*?)\\b(?:cap[ií]tulo|episodio|cap|ep)\\.?\\s*(\\d{1,3})\\b.*$"),
                                        Regex("(?i)^(.*?)\\s(\\d{1,3})$")
                                    )
                                    for ((idx, patron) in patrones.withIndex()) {
                                        val m = patron.find(base) ?: continue
                                        val serieNombre = m.groupValues[1].trim().trim('-', ' ')
                                        if (serieNombre.isEmpty()) break
                                        val temporada = if (idx < 2) m.groupValues[2].toIntOrNull() ?: 1 else 1
                                        val capitulo = (if (idx < 2) m.groupValues[3] else m.groupValues[2]).toIntOrNull() ?: 0
                                        if (capitulo > 0) {
                                            tituloCapitulo = prefijo + serieNombre +
                                                " T%02d E%02d".format(temporada, capitulo)
                                        }
                                        break
                                    }
                                }
                                // Sin TMDB pero con título de Qwen: el archivo se
                                // nombra sin_tmdb_<hash>_<título limpio> en las 3 partes.
                                if (tituloCapitulo.isEmpty() && tmdbId == "0" && tituloQwen.isNotEmpty()) {
                                    tituloCapitulo = tituloQwen
                                }
                                val iaMetadata = getArchiveUploader().calculateMetadata(file.uri, tmdbId, extArchivo, prefijo, tituloCapitulo)
                                val hfMetadata = getUploader().calculateMetadata(file.uri, tmdbId, extArchivo, prefijo, tituloCapitulo)

                                // Renombrado local fisico si es necesario
                                val localNewName = hfMetadata.newName.substringAfterLast("/")
                                val finalFile = if (oldName != localNewName) {
                                    val renombrado = file.renombrarSeguro(applicationContext, documentFile, localNewName)
                                        ?: throw IOException("Renombré '$oldName' a '$localNewName' pero no pude localizar el archivo nuevo; no subo con el uri viejo. Corre /sync otra vez.")
                                    if (renombrado.name == localNewName) {
                                        renamedCount++
                                        UploadTracker.addLog("PROCESS: Renombrado local: '$oldName' -> '$localNewName'")
                                    }
                                    renombrado
                                } else {
                                    file
                                }

                                val existsInIa = iaFilesList.contains(iaMetadata.newName)
                                val existsInHf = remoteHfFilesList.contains(hfMetadata.newName)

                                if (existsInIa && existsInHf) {
                                    skippedCount++
                                    continue
                                }

                                if (!existsInIa) {
                                    UploadTracker.addLog("PROCESS: Subiendo '${iaMetadata.newName}' a Internet Archive...")
                                    getArchiveUploader().uploadFile(iaItemId, finalFile.uri, iaMetadata)
                                    uploadedToIa++
                                    summaryList.append("• 🌐 `${iaMetadata.newName}`: Subido a IA\\n")
                                }

                                if (!existsInHf) {
                                    UploadTracker.addLog("PROCESS: Sincronizando respaldo '${hfMetadata.newName}' a Hugging Face...")
                                    getUploader().uploadLfsFile(hfRepoId, hfRepoType, finalFile.uri, hfMetadata)
                                    uploadedToHf++
                                    summaryList.append("• 🤗 `${hfMetadata.newName}`: Respaldado en HF\\n")
                                }

                            } catch (e: Exception) {
                                errors++
                                summaryList.append("• ⚠️ `$oldName`: ${e.message}\\n")
                                UploadTracker.addLog("PROCESS_ERROR: Fallo al sincronizar `$oldName`: ${e.message}")
                            }
                        }

                        val finalReport = """
                            ✅ *Sincronización terminada*
                            
                            📈 *Resumen:*
                            • Películas revisadas: $totalChecked
                            • Renombradas en tu celular: $renamedCount
                            • Subidos a Internet Archive: $uploadedToIa
                            • Respaldados en Hugging Face: $uploadedToHf
                            • Ya estaban en las dos nubes: $skippedCount
                            • Omitidos por tamaño: $omitidosPequenos
                            • Errores: $errors
                            
                            ${if (errors > 0 || uploadedToIa > 0 || uploadedToHf > 0) summaryList.toString() else "_No faltaba nada: todo ya estaba en Internet Archive y Hugging Face._"}
                        """.trimIndent()

                        sendTelegramMessage(chatId, finalReport)
                        UploadTracker.updateState(UploadTracker.UploadState.Idle)
                        // Regenerar el M3U solo, con el catalogo ya actualizado
                        handleTelegramCommand(chatId, "/m3u")
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ La sincronización se detuvo.\nMotivo: ${e.message}")
                        UploadTracker.updateState(UploadTracker.UploadState.Idle)
                    }
                }
            }

            "/m3u" -> {
                val hfRepoId = settings.getHfBackupRepo()
                val hfToken = settings.getHfBackupToken()
                val iaItemId = settings.getTargetRepo()
                val hfRepoType = "dataset"
                val tmdbApiKey = settings.getTmdbKey()

                if (hfRepoId.isEmpty() || hfToken.isEmpty() || iaItemId.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ Configura primero tus repositorios de Internet Archive y Hugging Face.")
                    return
                }

                sendTelegramMessage(chatId, "📝 *Generando lista de reproduccion IPTV M3U unificada...*\nEsto consultara Internet Archive y Hugging Face para armar tu catalogo con logos y detalles desde TMDB...")
                UploadTracker.addLog("TELEGRAM: Comando /m3u recibido.")

                serviceScope.launch {
                    try {
                        // 1. Obtener lista de Internet Archive
                        val iaFiles = getArchiveUploader().listArchiveItemFiles(iaItemId)
                            .filter { it.endsWith(".mp4", ignoreCase = true) || it.endsWith(".mkv", ignoreCase = true) }

                        // 2. Obtener lista de Hugging Face
                        val typePath = if (hfRepoType.lowercase() == "dataset") "datasets" else "models"
                        val treeUrl = "https://huggingface.co/api/$typePath/$hfRepoId/tree/main/videos"
                        val treeRequest = Request.Builder()
                            .url(treeUrl)
                            .addHeader("Authorization", "Bearer $hfToken")
                            .build()

                        var hfFiles = listOf<String>()
                        try {
                            client.newCall(treeRequest).execute().use { response ->
                                if (response.isSuccessful) {
                                    val bodyStr = response.body?.string() ?: "[]"
                                    val filesArray = JSONArray(bodyStr)
                                    val list = mutableListOf<String>()
                                    for (j in 0 until filesArray.length()) {
                                        list.add(filesArray.getJSONObject(j).getString("path"))
                                    }
                                    hfFiles = list
                                }
                            }
                        } catch (e: Exception) {
                            UploadTracker.addLog("PROCESS_WARN: No se pudieron obtener archivos de Hugging Face: ${e.message}")
                        }

                        if (iaFiles.isEmpty() && hfFiles.isEmpty()) {
                            sendTelegramMessage(chatId, "⚠️ No se encontraron archivos de video en ninguna de tus nubes.")
                            return@launch
                        }

                        // 3. Identificar todas las peliculas unicas por TMDB ID
                        val uniqueMovies = mutableMapOf<String, MovieEntry>()
                        val movieRegexIa = java.util.regex.Pattern.compile("(?:\\[tmdb-(\\d+)]|tmdb_(\\d+)_|sin_tmdb_([0-9a-f]{8})_)")
                        val movieRegexHf = java.util.regex.Pattern.compile("(?:tmdb_(\\d+)_|sin_tmdb_([0-9a-f]{8})_)")

                        // Procesar archivos de Internet Archive
                        for (file in iaFiles) {
                            val matcher = movieRegexIa.matcher(file)
                            if (matcher.find()) {
                                val tmdbId = matcher.group(1) ?: matcher.group(2) ?: ("sin_" + (matcher.group(3) ?: ""))
                                val entry = uniqueMovies.getOrPut(tmdbId) { MovieEntry(tmdbId) }
                                entry.iaFile = file
                            }
                        }

                        // Procesar archivos de Hugging Face
                        for (file in hfFiles) {
                            val filename = file.substringAfterLast("/")
                            val matcher = movieRegexHf.matcher(filename)
                            if (matcher.find()) {
                                val tmdbId = matcher.group(1) ?: ("sin_" + (matcher.group(2) ?: ""))
                                val entry = uniqueMovies.getOrPut(tmdbId) { MovieEntry(tmdbId) }
                                entry.hfPath = file
                            }
                        }                        // Fallback: Escanear la carpeta local en segundo plano para mapear IDs a nombres reales locales
                        val localMoviesMap = mutableMapOf<String, String>()
                        val localFolderUriStr = settings.getTargetFolderUri()
                        if (localFolderUriStr.isNotEmpty()) {
                            try {
                                val folderUri = localFolderUriStr.toUri()
                                val documentFile = DocumentFile.fromTreeUri(applicationContext, folderUri)
                                if (documentFile != null && documentFile.exists()) {
                                    for (file in documentFile.listFiles()) {
                                        val name = file.name ?: ""
                                        val tid = extractTmdbId(name)
                                        if (tid.isNotEmpty()) {
                                            val nameWithoutExt = name.substringBeforeLast(".")
                                            val baseName = nameWithoutExt.substringBefore(" [tmdb-").trim()
                                            val cleanTitle = if (baseName.endsWith(")") && baseName.contains(" (")) {
                                                baseName.substringBeforeLast(" (").trim()
                                            } else {
                                                baseName
                                            }
                                            localMoviesMap[tid] = cleanTitle
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                UploadTracker.addLog("PROCESS_WARN: Error al mapear titulos locales: ${e.message}")
                            }
                        }

                        // 4. Consultar TMDB para cada pelicula unica y armar el M3U
                        val m3uContent = StringBuilder("#EXTM3U\n")
                        var resolvedCount = 0
                        // Entradas con clave de orden: películas, series y
                        // kdramas agrupados por serie y capítulo en orden.
                        val entradasM3u = mutableListOf<Pair<String, String>>()
                        // Títulos ya subidos, para no duplicar el Top 100:
                        // si ya tienes el anime, su entrada real reemplaza
                        // el enlace temporal de AniList.
                        val titulosSubidos = mutableSetOf<String>()
                        // Caché TMDB TV por nombre de serie/kdrama/anime
                        val tvCache = mutableMapOf<String, Triple<Int, String, String>>()

                        for ((tmdbId, entry) in uniqueMovies) {
                            var movieTitle = "Pelicula $tmdbId"
                            var year = ""
                            var posterUrl = ""
                            var overview = "Sin descripcion disponible."
                            var genreGroup = "Peliculas"
                            var ratingStr = ""
                            var director = ""
                            val castList = mutableListOf<String>()

                            // 1. Extraer nombre real y año de estreno directamente desde el archivo de Internet Archive (si existe)
                            if (entry.iaFile != null) {
                                try {
                                    val nameWithoutExt = entry.iaFile!!.substringBeforeLast(".")
                                    val baseName = nameWithoutExt.substringBefore(" [tmdb-").trim()
                                    if (baseName.endsWith(")") && baseName.contains(" (")) {
                                        movieTitle = baseName.substringBeforeLast(" (").trim()
                                        year = " (" + baseName.substringAfterLast(" (").substringBefore(")").trim() + ")"
                                    } else {
                                        movieTitle = baseName
                                    }
                                } catch (e: Exception) {
                                    UploadTracker.addLog("PROCESS_WARN: No se pudo extraer titulo de archivo IA: ${e.message}")
                                }
                            }

                            if (tmdbId.startsWith("sin_")) {
                                val raw = (entry.iaFile ?: entry.hfPath ?: "").substringAfterLast("/").substringBeforeLast(".")
                                movieTitle = raw.removePrefix("sin_tmdb_").substringAfter("_").replace("-", " ").trim()
                                    .replaceFirstChar { it.uppercase() }.ifEmpty { "Sin título" }
                                genreGroup = "Sin TMDB"
                                overview = "Sin ficha TMDB. Póster: fotograma de Internet Archive."
                                if (movieTitle.startsWith("Serie ", ignoreCase = true)) {
                                    movieTitle = movieTitle.removePrefix("Serie ").removePrefix("serie ").trim()
                                    genreGroup = "Series"
                                    overview = "Capítulo de serie. Póster: fotograma de Internet Archive."
                                }
                                if (movieTitle.startsWith("Kdrama ", ignoreCase = true)) {
                                    movieTitle = movieTitle.removePrefix("Kdrama ").removePrefix("kdrama ").trim()
                                    genreGroup = "Kdramas"
                                    overview = "Capítulo de kdrama. Póster: fotograma de Internet Archive."
                                }
                                // Series, kdramas y anime: ficha y lista de
                                // capítulos desde TMDB TV (gratis, misma llave).
                                if ((genreGroup == "Series" || genreGroup == "Kdramas") && tmdbApiKey.isNotEmpty()) {
                                    try {
                                        val mEp = Regex("(?i)^(.*?)\\sT(\\d{1,2})\\sE(\\d{1,3})$").find(movieTitle)
                                        val nombreSerie = (mEp?.groupValues?.get(1) ?: movieTitle).trim()
                                        val tempEp = mEp?.groupValues?.get(2)?.toIntOrNull() ?: 1
                                        val numEp = mEp?.groupValues?.get(3)?.toIntOrNull() ?: 0
                                        var ficha = tvCache[nombreSerie.lowercase()]
                                        if (ficha == null) {
                                            val reqTv = Request.Builder()
                                                .url("https://api.themoviedb.org/3/search/tv?api_key=$tmdbApiKey&query=${Uri.encode(nombreSerie)}&language=es-MX&include_adult=true")
                                                .build()
                                            client.newCall(reqTv).execute().use { rTv ->
                                                if (rTv.isSuccessful) {
                                                    val arr = JSONObject(rTv.body?.string() ?: "{}").optJSONArray("results")
                                                    if (arr != null && arr.length() > 0) {
                                                        val primero = arr.getJSONObject(0)
                                                        val posterPath = primero.optString("poster_path", "")
                                                        ficha = Triple(
                                                            primero.optInt("id", 0),
                                                            if (posterPath.isNotEmpty()) "https://image.tmdb.org/t/p/w500$posterPath" else "",
                                                            primero.optString("overview", "")
                                                        )
                                                    }
                                                }
                                            }
                                            tvCache[nombreSerie.lowercase()] = ficha ?: Triple(0, "", "")
                                        }
                                        val (tvId, tvPoster, tvOverview) = ficha ?: Triple(0, "", "")
                                        if (tvPoster.isNotEmpty()) posterUrl = tvPoster
                                        if (tvOverview.isNotEmpty()) overview = tvOverview
                                        if (tvId > 0 && numEp > 0) {
                                            val reqEp = Request.Builder()
                                                .url("https://api.themoviedb.org/3/tv/$tvId/season/$tempEp/episode/$numEp?api_key=$tmdbApiKey&language=es-MX")
                                                .build()
                                            client.newCall(reqEp).execute().use { rEp ->
                                                if (rEp.isSuccessful) {
                                                    val epJson = JSONObject(rEp.body?.string() ?: "{}")
                                                    val epNombre = epJson.optString("name", "")
                                                    val epSinopsis = epJson.optString("overview", "")
                                                    if (epNombre.isNotEmpty()) {
                                                        movieTitle = "$nombreSerie T%02d E%02d · $epNombre".format(tempEp, numEp)
                                                    }
                                                    if (epSinopsis.isNotEmpty()) overview = epSinopsis
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        UploadTracker.addLog("PROCESS_WARN: TMDB TV '$movieTitle': ${e.message}")
                                    }
                                }
                                // Respaldo AniList (gratis, sin llave) si TMDB
                                // no trajo póster de la serie/kdrama/anime.
                                if ((genreGroup == "Series" || genreGroup == "Kdramas") && posterUrl.isEmpty()) {
                                    try {
                                        val nombreBusqueda = movieTitle
                                            .replace(Regex("(?i)\\sT\\d{1,2}\\sE\\d{1,3}.*$"), "").trim()
                                        val cuerpo = JSONObject()
                                            .put("query", "query(\$s:String){Media(search:\$s,type:ANIME){title{romaji english} episodes status coverImage{large} description(asHtml:false)}}")
                                            .put("variables", JSONObject().put("s", nombreBusqueda))
                                        val reqAl = Request.Builder()
                                            .url("https://graphql.anilist.co")
                                            .post(cuerpo.toString().toRequestBody("application/json".toMediaType()))
                                            .build()
                                        client.newCall(reqAl).execute().use { rAl ->
                                            if (rAl.isSuccessful) {
                                                val media = JSONObject(rAl.body?.string() ?: "{}")
                                                    .optJSONObject("data")?.optJSONObject("Media")
                                                val cover = media?.optJSONObject("coverImage")?.optString("large", "") ?: ""
                                                if (cover.isNotEmpty()) posterUrl = cover
                                                val desc = media?.optString("description", "") ?: ""
                                                if (desc.isNotEmpty() && overview.startsWith("Capítulo")) {
                                                    overview = desc.replace(Regex("<[^>]+>"), " ").trim()
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        UploadTracker.addLog("PROCESS_WARN: AniList '$movieTitle': ${e.message}")
                                    }
                                }
                                if (movieTitle.contains("joven genio", ignoreCase = true)) {
                                    posterUrl = "https://www.razon.com.mx/resizer/v2/GSMW4HL3RRCS5LW2Z6QJVI6GMQ.jpg?auth=2282cd8ab1ff75adc6c48ef0384bcc586a6d1b33c3077903d9d66515920d2d33&smart=true&width=750&height=1000&quality=85"
                                    overview = "Drama corto de GoodShort. Luis, rechazado por la familia López y acusado de copiar a Julián, lucha por limpiar su nombre y demostrar su talento en una competencia académica clave."
                                    genreGroup = "Drama corto"
                                }
                                // Qwen (Space gratis): descripción en español y
                                // géneros cuando TMDB/AniList no dieron ficha.
                                // Si no responde, queda el texto genérico de antes.
                                if (overview.startsWith("Sin ficha") || overview.startsWith("Capítulo")) {
                                    val analisis = QwenClient.analizar(settings.getQwenSpaceUrl(), movieTitle)
                                    if (analisis != null) {
                                        if (analisis.descripcion.isNotEmpty()) overview = analisis.descripcion
                                        if (genreGroup == "Sin TMDB" && analisis.generos.isNotEmpty()) {
                                            genreGroup = analisis.generos.take(2).joinToString(" / ")
                                        }
                                        if (year.isEmpty() && analisis.anio != null) year = " (${analisis.anio})"
                                    }
                                }
                                val foundPoster = if (posterUrl.isEmpty()) searchPosterUrl(movieTitle) else ""
                                if (foundPoster.isNotEmpty()) {
                                    posterUrl = foundPoster
                                    if (overview.startsWith("Sin ficha") || overview.startsWith("Capítulo")) {
                                        overview = "Sin ficha TMDB. Póster buscado automáticamente en la web."
                                    }
                                } else entry.iaFile?.let { ia ->
                                    val base = ia.substringBeforeLast(".")
                                    posterUrl = "https://archive.org/download/$iaItemId/$iaItemId.thumbs/${Uri.encode(base + "_000001.jpg")}"
                                }
                            }
                            // 2. Si hay API Key de TMDB, consultamos en vivo para obtener poster, sinopsis, generos, reparto y puntuacion
                            if (tmdbApiKey.isNotEmpty() && !tmdbId.startsWith("sin_")) {
                                try {
                                    val req = Request.Builder()
                                        .url("https://api.themoviedb.org/3/movie/$tmdbId?api_key=$tmdbApiKey&language=es-MX&append_to_response=credits")
                                        .build()
                                    client.newCall(req).execute().use { tRes ->
                                        if (tRes.isSuccessful) {
                                            val tBody = tRes.body?.string() ?: ""
                                            val tJson = JSONObject(tBody)
                                            val tmdbTitle = tJson.optString("title", "")
                                            if (tmdbTitle.isNotEmpty()) {
                                                movieTitle = tmdbTitle
                                            }
                                            val releaseDate = tJson.optString("release_date", "")
                                            if (releaseDate.length >= 4) {
                                                year = " (" + releaseDate.take(4) + ")"
                                            }
                                            val posterPath = tJson.optString("poster_path", "")
                                            if (posterPath.isNotEmpty() && posterPath != "null") {
                                                posterUrl = "https://image.tmdb.org/t/p/w500$posterPath"
                                            }
                                            overview = tJson.optString("overview", "Sin descripcion disponible.")

                                            // Parsear generos (hasta 2) para el group-title de IPTV
                                            val genresList = mutableListOf<String>()
                                            val genresArr = tJson.optJSONArray("genres")
                                            if (genresArr != null) {
                                                for (g in 0 until minOf(genresArr.length(), 2)) {
                                                    genresList.add(genresArr.getJSONObject(g).optString("name", ""))
                                                }
                                            }
                                            if (genresList.isNotEmpty()) {
                                                genreGroup = genresList.joinToString(" / ")
                                            }

                                            // Parsear puntuacion (Rating)
                                            val rating = tJson.optDouble("vote_average", 0.0)
                                            val voteCount = tJson.optInt("vote_count", 0)
                                            if (rating > 0.0) {
                                                ratingStr = "⭐ %.1f/10 (%d votos)".format(Locale.US, rating, voteCount)
                                            }

                                            // Parsear credits (director y reparto)
                                            val creditsObj = tJson.optJSONObject("credits")
                                            if (creditsObj != null) {
                                                val castArr = creditsObj.optJSONArray("cast")
                                                if (castArr != null) {
                                                    for (c in 0 until minOf(castArr.length(), 3)) {
                                                        castList.add(castArr.getJSONObject(c).optString("name", ""))
                                                    }
                                                }
                                                val crewArr = creditsObj.optJSONArray("crew")
                                                if (crewArr != null) {
                                                    for (cr in 0 until crewArr.length()) {
                                                        val crewItem = crewArr.getJSONObject(cr)
                                                        if (crewItem.optString("job", "") == "Director") {
                                                            director = crewItem.optString("name", "")
                                                            break
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    UploadTracker.addLog("PROCESS_WARN: Error consultando TMDB para M3U de ID $tmdbId: ${e.message}")
                                }
                            }

                            // 3. Aplicar fallback local si el titulo sigue siendo generico y existe localmente
                            if (movieTitle.startsWith("Pelicula ") && localMoviesMap.containsKey(tmdbId)) {
                                val fallbackTitle = localMoviesMap[tmdbId]
                                if (fallbackTitle != null) {
                                    movieTitle = fallbackTitle
                                }
                            }

                            // Capítulos/episodios: detectar S01E05, T1 C5,
                            // Capítulo 5, Episodio 5 o número al final, para
                            // agrupar por serie y ordenar por temporada/capítulo.
                            var claveOrden = "1-" + movieTitle.lowercase()
                            if (genreGroup == "Series" || genreGroup == "Kdramas") {
                                val patrones = listOf(
                                    Regex("(?i)^(.*?)\\bS(\\d{1,2})\\s*E(\\d{1,3})\\b.*$"),
                                    Regex("(?i)^(.*?)\\bT(\\d{1,2})\\s*C(\\d{1,3})\\b.*$"),
                                    Regex("(?i)^(.*?)\\b(?:cap[ií]tulo|episodio|cap|ep)\\.?\\s*(\\d{1,3})\\b.*$"),
                                    Regex("(?i)^(.*?)\\s(\\d{1,3})$")
                                )
                                var serieNombre = movieTitle.trim()
                                var temporada = 1
                                var capitulo = 0
                                for ((idx, patron) in patrones.withIndex()) {
                                    val m = patron.find(movieTitle) ?: continue
                                    serieNombre = m.groupValues[1].trim().trim('-', ' ').ifEmpty { movieTitle }
                                    if (idx < 2) {
                                        temporada = m.groupValues[2].toIntOrNull() ?: 1
                                        capitulo = m.groupValues[3].toIntOrNull() ?: 0
                                    } else {
                                        capitulo = m.groupValues[2].toIntOrNull() ?: 0
                                    }
                                    break
                                }
                                if (capitulo > 0) {
                                    movieTitle = "$serieNombre T%02d E%02d".format(temporada, capitulo)
                                }
                                genreGroup = "$genreGroup · $serieNombre"
                                val seccion = if (genreGroup.startsWith("Series")) "2" else "3"
                                claveOrden = "$seccion-" + serieNombre.lowercase() +
                                    "-%02d-%03d".format(temporada, capitulo)
                            }

                            // Sanitizar comillas dobles y saltos de linea para no romper el parser del reproductor IPTV
                            val cleanMovieTitle = movieTitle.replace("\"", "'").trim()
                            val cleanOverviewBody = overview.replace("\"", "'").replace("\n", " ").replace("\r", " ").trim()

                            // Construir descripcion detallada para la ficha tecnica de la app IPTV
                            val technicalDetails = StringBuilder()
                            if (ratingStr.isNotEmpty()) {
                                technicalDetails.append("[$ratingStr] ")
                            }
                            if (director.isNotEmpty()) {
                                technicalDetails.append("Dir: $director | ")
                            }
                            if (castList.isNotEmpty()) {
                                technicalDetails.append("Reparto: ${castList.joinToString(", ")} | ")
                            }
                            val cleanOverview = "$technicalDetails$cleanOverviewBody"

                            // Entrada para Internet Archive
                            if (entry.iaFile != null) {
                                val directUrl = "https://archive.org/download/$iaItemId/${Uri.encode(entry.iaFile)}"
                                val logoAttr = if (posterUrl.isNotEmpty()) " tvg-logo=\"$posterUrl\"" else ""
                                entradasM3u.add(claveOrden to "#EXTINF:-1$logoAttr group-title=\"$genreGroup\" description=\"$cleanOverview\",$cleanMovieTitle$year [IA]\n$directUrl\n")
                            }

                            // Entrada para Hugging Face
                            if (entry.hfPath != null) {
                                val directUrl = "https://huggingface.co/datasets/$hfRepoId/resolve/main/${Uri.encode(entry.hfPath)}"
                                val logoAttr = if (posterUrl.isNotEmpty()) " tvg-logo=\"$posterUrl\"" else ""
                                entradasM3u.add(claveOrden to "#EXTINF:-1$logoAttr group-title=\"$genreGroup\" description=\"$cleanOverview\",$cleanMovieTitle$year [HF]\n$directUrl\n")
                            }

                            titulosSubidos.add(
                                cleanMovieTitle.lowercase()
                                    .replace(Regex("(?i)\\sT\\d{1,2}\\sE\\d{1,3}.*$"), "")
                                    .replace(Regex("[^a-z0-9 ]"), "").trim()
                            )
                            resolvedCount++
                        }
                        entradasM3u.sortedBy { it.first }.forEach { m3uContent.append(it.second) }

                        // Top 100 animes más populares de AniList (gratis,
                        // sin llave) con póster, solo en hf_peliculas.m3u.
                        // El enlace temporal es la ficha de AniList, listo
                        // para cambiarlo por el enlace de descarga.
                        val hfM3uContent = StringBuilder(m3uContent)
                        var animeAgregados = 0
                        val cacheAnime = settings.getAnimeTop100Cache()
                        if (cacheAnime.isNotEmpty()) {
                            // Fuera de la caché los animes que ya subiste:
                            // su entrada real ya trae tu enlace.
                            val lineasCache = cacheAnime.lines()
                            var iCache = 0
                            while (iCache < lineasCache.size) {
                                val linea = lineasCache[iCache]
                                if (linea.startsWith("#EXTINF")) {
                                    val tituloCache = linea.substringAfterLast(",")
                                        .replace(Regex("^#\\d+\\s+"), "")
                                        .replace(Regex("\\s\\(\\d{4}\\)\\s\\[AniList\\]$"), "")
                                        .lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
                                    if (tituloCache in titulosSubidos) {
                                        iCache += 2
                                        continue
                                    }
                                    hfM3uContent.append(linea).append("\n")
                                    if (iCache + 1 < lineasCache.size) {
                                        hfM3uContent.append(lineasCache[iCache + 1]).append("\n")
                                    }
                                    animeAgregados++
                                    iCache += 2
                                } else iCache++
                            }
                        }
                        try {
                            if (animeAgregados == 0) {
                            var puesto = 0
                            for (pagina in 1..2) {
                                val cuerpo = JSONObject()
                                    .put("query", "query(\$p:Int){Page(page:\$p,perPage:50){media(type:ANIME,sort:POPULARITY_DESC,isAdult:false){title{romaji english} episodes averageScore seasonYear coverImage{extraLarge large} siteUrl genres description(asHtml:false)}}}")
                                    .put("variables", JSONObject().put("p", pagina))
                                val reqAl = Request.Builder()
                                    .url("https://graphql.anilist.co")
                                    .post(cuerpo.toString().toRequestBody("application/json".toMediaType()))
                                    .build()
                                client.newCall(reqAl).execute().use { rAl ->
                                    if (rAl.isSuccessful) {
                                        val lista = JSONObject(rAl.body?.string() ?: "{}")
                                            .optJSONObject("data")?.optJSONObject("Page")
                                            ?.optJSONArray("media")
                                        if (lista != null) {
                                            for (i in 0 until lista.length()) {
                                                val a = lista.getJSONObject(i)
                                                puesto++
                                                val titulos = a.optJSONObject("title")
                                                val nombreRomaji = titulos?.optString("romaji", "") ?: ""
                                                val nombreIngles = titulos?.optString("english", "") ?: ""
                                                fun normalizar(s: String) = s.lowercase()
                                                    .replace(Regex("[^a-z0-9 ]"), "").trim()
                                                if (normalizar(nombreRomaji) in titulosSubidos ||
                                                    normalizar(nombreIngles) in titulosSubidos) {
                                                    continue
                                                }
                                                val nombre = (titulos?.optString("english", "")?.ifEmpty { titulos.optString("romaji", "") }
                                                    ?: "Anime").replace("\"", "'")
                                                val anio = a.optInt("seasonYear", 0)
                                                val poster = a.optJSONObject("coverImage")?.optString("extraLarge", "")
                                                    ?.ifEmpty { a.optJSONObject("coverImage")?.optString("large", "") ?: "" } ?: ""
                                                val caps = a.optInt("episodes", 0)
                                                val nota = a.optInt("averageScore", 0)
                                                val generos = a.optJSONArray("genres")?.let { g ->
                                                    (0 until g.length()).joinToString(", ") { g.optString(it) }
                                                } ?: ""
                                                val desc = ("Top 100 AniList · Puesto $puesto" +
                                                    (if (caps > 0) " · $caps capítulos" else "") +
                                                    (if (nota > 0) " · Nota $nota/100" else "") +
                                                    (if (generos.isNotEmpty()) " · $generos" else "") +
                                                    ". Enlace temporal: ficha AniList, pendiente enlace de descarga.")
                                                    .replace("\"", "'")
                                                val logo = if (poster.isNotEmpty()) " tvg-logo=\"$poster\"" else ""
                                                val anioTxt = if (anio > 0) " ($anio)" else ""
                                                hfM3uContent.append("#EXTINF:-1$logo group-title=\"Anime Top 100\" description=\"$desc\",#$puesto $nombre$anioTxt [AniList]\n")
                                                hfM3uContent.append(a.optString("siteUrl", "https://anilist.co") + "\n")
                                                animeAgregados++
                                            }
                                        }
                                    }
                                }
                            }
                            }
                        } catch (e: Exception) {
                            UploadTracker.addLog("PROCESS_WARN: Top 100 AniList: ${e.message}")
                        }
                        if (cacheAnime.isEmpty() && animeAgregados > 0) {
                            settings.saveAnimeTop100Cache(
                                hfM3uContent.substring(m3uContent.length)
                            )
                        }
                        if (animeAgregados > 0) {
                            sendTelegramMessage(chatId, "🎌 Top 100 AniList agregado a hf_peliculas.m3u: $animeAgregados animes con póster.")
                        }

                        // 5. Guardar la lista M3U en Hugging Face en segundo plano
                        sendTelegramMessage(chatId, "💾 Guardando lista unificada en Hugging Face como `peliculas.m3u`...")
                        val commitUrl = "https://huggingface.co/api/$typePath/$hfRepoId/commit/main"

                        val headerJson = JSONObject().apply {
                            put("key", "header")
                            put("value", JSONObject().apply {
                                put("summary", "Actualizada lista de reproduccion IPTV peliculas.m3u")
                                put("description", "")
                            })
                        }
                        val fileJson = JSONObject().apply {
                            put("key", "file")
                            put("value", JSONObject().apply {
                                put("path", "peliculas.m3u")
                                put("content", android.util.Base64.encodeToString(m3uContent.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
                                put("encoding", "base64")
                            })
                        }

                        val hfFileJson = JSONObject().apply {
                            put("key", "file")
                            put("value", JSONObject().apply {
                                put("path", "hf_peliculas.m3u")
                                put("content", android.util.Base64.encodeToString(hfM3uContent.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
                                put("encoding", "base64")
                            })
                        }
                        val ndjsonBody = headerJson.toString() + "\n" + fileJson.toString() + "\n" + hfFileJson.toString() + "\n"
                        val ndjsonBytes = ndjsonBody.toByteArray(Charsets.UTF_8)

                        val commitRequest = Request.Builder()
                            .url(commitUrl)
                            .addHeader("Authorization", "Bearer $hfToken")
                            .addHeader("Content-Type", "application/x-ndjson")
                            .post(ndjsonBytes.toRequestBody("application/x-ndjson".toMediaType()))
                            .build()

                        client.newCall(commitRequest).execute().use { commitResponse ->
                            if (commitResponse.isSuccessful) {
                                val rawUrl = "https://huggingface.co/datasets/$hfRepoId/raw/main/peliculas.m3u"
                                val successText = """
                                    🎉 *¡Lista de reproduccion IPTV Generada con Exito!*
                                    
                                    🍿 Peliculas indexadas: $resolvedCount
                                    💾 Archivo: `peliculas.m3u`
                                    🌐 *Enlace RAW directo para tu app IPTV:*
                                    `$rawUrl`
                                    
                                    💡 Copia y pega este enlace en tu reproductor IPTV (VLC, Televizo) para disfrutar de tus peliculas en streaming inmediato con portadas y descripciones desde TMDB.
                                """.trimIndent()
                                sendTelegramMessage(chatId, successText)
                            } else {
                                val errBody = commitResponse.body?.string() ?: ""
                                sendTelegramMessage(chatId, "❌ Error al subir lista M3U a Hugging Face (${commitResponse.code}): $errBody")
                            }
                        }

                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error critico al generar lista M3U: ${e.message}")
                    }
                }
            }

            "/backup" -> {
                serviceScope.launch {
                    try {
                        val folder = DocumentFile.fromTreeUri(applicationContext, settings.getTargetFolderUri().toUri())
                            ?: throw Exception("Carpeta no configurada")
                        folder.findFile("hfmanager-backup.json")?.delete()
                        val file = folder.createFile("application/json", "hfmanager-backup.json")
                            ?: throw Exception("No pude crear el archivo")
                        val json = JSONObject().apply {
                            put("hfToken", settings.getHfBackupToken()); put("hfRepo", settings.getHfBackupRepo())
                            put("iaAccess", settings.getToken()); put("iaSecret", settings.getTargetRepoType())
                            put("iaItem", settings.getTargetRepo()); put("tmdb", settings.getTmdbKey())
                            put("telegramToken", settings.getTelegramToken()); put("telegramChat", settings.getTelegramChatId())
                            put("folderUri", settings.getTargetFolderUri())
                        }
                        contentResolver.openOutputStream(file.uri)?.use { it.write(json.toString().toByteArray()) }
                        sendTelegramMessage(chatId, "💾 Respaldo guardado en tu carpeta: hfmanager-backup.json\nGuárdalo aparte; trae tus tokens. Para restaurar: /restore", withMenu = true)
                    } catch (e: Exception) { sendTelegramMessage(chatId, "❌ Error de respaldo: ${e.message}") }
                }
            }

            "/restore" -> {
                serviceScope.launch {
                    try {
                        val folder = DocumentFile.fromTreeUri(applicationContext, settings.getTargetFolderUri().toUri())
                            ?: throw Exception("Carpeta no configurada")
                        val file = folder.findFile("hfmanager-backup.json") ?: throw Exception("No encontré hfmanager-backup.json en tu carpeta")
                        val text = contentResolver.openInputStream(file.uri)?.bufferedReader()?.readText() ?: throw Exception("Archivo vacío")
                        val json = JSONObject(text)
                        settings.saveHfBackupToken(json.optString("hfToken")); settings.saveHfBackupRepo(json.optString("hfRepo"))
                        settings.saveToken(json.optString("iaAccess")); settings.saveTargetRepoType(json.optString("iaSecret"))
                        settings.saveTargetRepo(json.optString("iaItem")); settings.saveTmdbKey(json.optString("tmdb"))
                        settings.saveTelegramToken(json.optString("telegramToken")); settings.saveTelegramChatId(json.optString("telegramChat"))
                        sendTelegramMessage(chatId, "✅ Ajustes restaurados desde hfmanager-backup.json. Reinicia el bot.", withMenu = true)
                    } catch (e: Exception) { sendTelegramMessage(chatId, "❌ Error al restaurar: ${e.message}") }
                }
            }

            "/catalog" -> {
                serviceScope.launch {
                    try {
                        val ia = getArchiveUploader().listArchiveFilesDetailed(settings.getTargetRepo())
                            .count { it.source == "original" && it.name.startsWith("tmdb_") }
                        sendTelegramMessage(chatId, "📚 Catálogo\nInternet Archive (copia nueva): $ia películas\nReproductor: abre tu espacio Reproductor tipo Netflix en Muse.", withMenu = true)
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error de catálogo: ${e.message}")
                    }
                }
            }


            "/revision" -> {
                // Revisión SOLO LECTURA (aprobada por Carlos el 2026-12-28):
                // compara Internet Archive y Hugging Face y reporta qué
                // películas faltan en cada lado. No sube, no copia, no
                // descarga y no borra nada.
                val iaItemId = settings.getTargetRepo()
                val hfRepoId = settings.getHfBackupRepo()
                val hfToken = settings.getHfBackupToken()
                if (iaItemId.isEmpty() || hfRepoId.isEmpty() || hfToken.isEmpty()) {
                    sendTelegramMessage(chatId, "⚠️ Para revisar faltan datos en Ajustes: ítem de Internet Archive, repositorio y token de Hugging Face.")
                    return
                }
                serviceScope.launch {
                    try {
                        sendTelegramMessage(chatId, "🔎 Revisando Internet Archive y Hugging Face… Solo lectura: no subo, no copio y no borro nada.")
                        // Archive: solo originales (los .ia.mp4 son derivados,
                        // no películas aparte). Si la lista falla, se reporta
                        // el error; nunca se trata como vacía.
                        val iaFiles = getArchiveUploader().listArchiveFilesDetailed(iaItemId)
                        if (iaFiles.isEmpty()) throw Exception("Internet Archive no devolvió archivos del ítem $iaItemId; no doy el conteo por bueno.")
                        val ia = linkedMapOf<String, String>()
                        for (f in iaFiles) {
                            if (f.source != "original") continue
                            val clave = clavePelicula(f.name) ?: continue
                            if (!ia.containsKey(clave)) ia[clave] = f.name
                        }
                        val hf = linkedMapOf<String, String>()
                        for (path in listarVideosHf(hfRepoId, hfToken)) {
                            val nombre = path.substringAfterLast("/")
                            val clave = clavePelicula(nombre) ?: continue
                            if (!hf.containsKey(clave)) hf[clave] = nombre
                        }
                        if (hf.isEmpty()) throw Exception("Hugging Face no devolvió películas en videos/ de $hfRepoId; no doy el conteo por bueno.")
                        val ambos = ia.keys.intersect(hf.keys)
                        val soloIa = ia.keys - hf.keys
                        val soloHf = hf.keys - ia.keys
                        val total = ia.keys.union(hf.keys).size
                        val reporte = StringBuilder()
                        reporte.append("🔎 *Revisión Archive vs Hugging Face*\n")
                        reporte.append("Solo lectura: no se subió, copió ni borró nada.\n\n")
                        reporte.append("🎞️ Películas en total: $total\n")
                        reporte.append("📦 Internet Archive: ${ia.size}\n")
                        reporte.append("🤗 Hugging Face: ${hf.size}\n")
                        reporte.append("✅ En ambos lados: ${ambos.size}\n")
                        if (soloIa.isEmpty() && soloHf.isEmpty()) {
                            reporte.append("\n🎉 Quedaron parejos: ambos lados tienen las mismas películas.")
                        } else {
                            reporte.append("\n❌ Faltan en Hugging Face (solo en Archive): ${soloIa.size}\n")
                            for (clave in soloIa.sorted()) {
                                reporte.append("• ${tituloParaReporte(clave, ia[clave] ?: clave)}\n")
                            }
                            reporte.append("\n❌ Faltan en Internet Archive (solo en Hugging Face): ${soloHf.size}\n")
                            for (clave in soloHf.sorted()) {
                                reporte.append("• ${tituloParaReporte(clave, hf[clave] ?: clave)}\n")
                            }
                        }
                        reporte.append("\nCapítulos de series/kdramas y derivados .ia.mp4 no cuentan como películas.")
                        // Telegram corta mensajes largos: enviar en partes.
                        var texto = reporte.toString()
                        while (texto.length > 3900) {
                            val corte = texto.lastIndexOf("\n", 3900).coerceAtLeast(1)
                            sendTelegramMessage(chatId, texto.substring(0, corte))
                            texto = texto.substring(corte + 1)
                        }
                        sendTelegramMessage(chatId, texto, withMenu = true)
                        UploadTracker.addLog("REVISION: IA=${ia.size} HF=${hf.size} ambos=${ambos.size} soloIA=${soloIa.size} soloHF=${soloHf.size}")
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error en la revisión: ${e.message}\nNo se subió, copió ni borró nada.", withMenu = true)
                    }
                }
            }

            "/emparejar" -> {
                serviceScope.launch { emparejar(chatId) }
            }

            "/borrar" -> {
                // La selección y la confirmación viven en la app, película
                // por película; desde Telegram no se borra a ciegas.
                sendTelegramMessage(chatId, "🗑️ Para borrar, abre HFmanager en tu celular y toca «Borrar películas (Archive, HF y celular)». Ahí marcas las que se subieron por error o quedaron mal renombradas, confirmas la lista exacta de archivos y yo borro de Archive, Hugging Face y tu celular, con reporte ✅/❌ por película aquí.", withMenu = true)
            }

            "/borrar-confirmado" -> {
                // Solo lo manda la app tras la confirmación de Carlos; la
                // selección viaja en preferencias, no en el comando.
                serviceScope.launch { borrarSeleccion(chatId) }
            }

            "/capitulos" -> {
                // Lista de capítulos desde TMDB TV (gratis, misma llave):
                // /capitulos <nombre> [temporada]
                val resto = args.drop(1)
                val temporada = resto.lastOrNull()?.toIntOrNull()
                val nombre = (if (temporada != null) resto.dropLast(1) else resto).joinToString(" ")
                if (nombre.isEmpty()) {
                    sendTelegramMessage(chatId, "Uso: `/capitulos <nombre de la serie> [temporada]`\nEj: `/capitulos El juego del calamar 1`")
                    return
                }
                val apiKey = settings.getTmdbKey()
                if (apiKey.isEmpty()) {
                    sendTelegramMessage(chatId, "❌ Falta tu llave TMDB en Ajustes.")
                    return
                }
                serviceScope.launch {
                    try {
                        var tvId = 0
                        var tvNombre = nombre
                        var temporadas = 1
                        val reqTv = Request.Builder()
                            .url("https://api.themoviedb.org/3/search/tv?api_key=$apiKey&query=${Uri.encode(nombre)}&language=es-MX&include_adult=true")
                            .build()
                        client.newCall(reqTv).execute().use { r ->
                            if (r.isSuccessful) {
                                val arr = JSONObject(r.body?.string() ?: "{}").optJSONArray("results")
                                if (arr != null && arr.length() > 0) {
                                    tvId = arr.getJSONObject(0).optInt("id", 0)
                                    tvNombre = arr.getJSONObject(0).optString("name", nombre)
                                }
                            }
                        }
                        if (tvId == 0) {
                            sendTelegramMessage(chatId, "❌ No encontré «$nombre» en TMDB (series/kdramas/anime).")
                            return@launch
                        }
                        val reqInfo = Request.Builder()
                            .url("https://api.themoviedb.org/3/tv/$tvId?api_key=$apiKey&language=es-MX")
                            .build()
                        client.newCall(reqInfo).execute().use { r ->
                            if (r.isSuccessful) {
                                temporadas = JSONObject(r.body?.string() ?: "{}").optInt("number_of_seasons", 1)
                            }
                        }
                        val temp = (temporada ?: 1).coerceIn(1, temporadas.coerceAtLeast(1))
                        val lineas = StringBuilder("📺 *$tvNombre* · Temporada $temp de $temporadas\n")
                        val reqEp = Request.Builder()
                            .url("https://api.themoviedb.org/3/tv/$tvId/season/$temp?api_key=$apiKey&language=es-MX")
                            .build()
                        client.newCall(reqEp).execute().use { r ->
                            if (r.isSuccessful) {
                                val eps = JSONObject(r.body?.string() ?: "{}").optJSONArray("episodes")
                                if (eps != null) {
                                    for (i in 0 until eps.length()) {
                                        val ep = eps.getJSONObject(i)
                                        lineas.append("E%02d · %s (%s)\n".format(
                                            ep.optInt("episode_number", i + 1),
                                            ep.optString("name", "Sin título"),
                                            ep.optString("air_date", "")
                                        ))
                                    }
                                }
                            }
                        }
                        sendTelegramMessage(chatId, lineas.toString().take(3900), withMenu = true)
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error consultando capítulos: ${e.message}")
                    }
                }
            }

            "/cleanup" -> {
                val iaItemId = settings.getTargetRepo()
                if (iaItemId.isEmpty()) {
                    sendTelegramMessage(chatId, "⚠️ Falta el ítem de Internet Archive en Ajustes.")
                    return
                }
                serviceScope.launch {
                    try {
                        sendTelegramMessage(chatId, "🧹 Revisando duplicados en Internet Archive…")
                        val files = getArchiveUploader().listArchiveFilesDetailed(iaItemId)
                            .filter { it.source == "original" && (it.name.endsWith(".mp4", true) || it.name.endsWith(".mkv", true)) }
                        fun tmdbIdOf(name: String): String? =
                            Regex("tmdb_(\\d+)_").find(name)?.groupValues?.get(1)
                                ?: Regex("\\[tmdb-(\\d+)\\]").find(name)?.groupValues?.get(1)
                                ?: Regex("^movie_(\\d+)").find(name)?.groupValues?.get(1)
                        var deleted = 0; var kept = 0; var skipped = 0
                        for ((_, group) in files.groupBy { tmdbIdOf(it.name) }) {
                            val keeper = group.firstOrNull { it.name.startsWith("tmdb_") } ?: continue
                            kept++
                            for (dup in group) {
                                if (dup.name == keeper.name) continue
                                // Solo borrar duplicado exacto: mismo tamaño y mismo MD5 que la copia nueva
                                if (dup.size == keeper.size && dup.md5.isNotEmpty() && dup.md5 == keeper.md5) {
                                    if (getArchiveUploader().deleteArchiveFile(iaItemId, dup.name)) deleted++ else skipped++
                                } else skipped++
                            }
                        }
                        sendTelegramMessage(chatId, "🧹 Limpieza lista.\nPelículas con copia nueva: $kept\nDuplicados viejos borrados: $deleted\nSin tocar (distinto tamaño o sin copia nueva): $skipped", withMenu = true)
                        handleTelegramCommand(chatId, "/m3u")
                    } catch (e: Exception) {
                        sendTelegramMessage(chatId, "❌ Error en limpieza: ${e.message}")
                    }
                }
            }

            else -> {
                sendTelegramMessage(chatId, "❓ Comando no reconocido. Usa /help para ver la lista de comandos disponibles.")
            }
        }
    }

    /**
     * Procesa, selecciona inteligentemente por título o palabra clave, busca ID de TMDB,
     * RENOMBRA EL ARCHIVO LOCAL FÍSICAMENTE en el celular, y luego lo sube asíncronamente a Hugging Face.
     */
    private suspend fun processUploadCommand(chatId: String, ext: String, explicitTmdbIdOrQuery: String?) {
        val folderUriStr = settings.getTargetFolderUri()
        val hfRepoId = settings.getHfBackupRepo()
        val iaItemId = settings.getTargetRepo()

        if (folderUriStr.isEmpty() || iaItemId.isEmpty()) {
            sendTelegramMessage(chatId, "❌ Carpeta local o identificador de Internet Archive no configurados en la App.")
            UploadTracker.addLog("PROCESS_ERROR: Falta configurar la carpeta o el identificador de Internet Archive.")
            return
        }

        val folderUri = folderUriStr.toUri()
        val documentFile = DocumentFile.fromTreeUri(applicationContext, folderUri)
        if (documentFile == null || !documentFile.exists()) {
            sendTelegramMessage(chatId, "❌ No pude leer la carpeta de películas. Revisa el permiso de la app.")
            UploadTracker.addLog("PROCESS_ERROR: No se puede leer la carpeta de origen local.")
            return
        }

        // Reseteamos el flag de cancelación al iniciar un proceso nuevo
        UploadTracker.resetCancellation()

        UploadTracker.addLog("PROCESS: Escaneando carpeta local buscando archivos .$ext...")

        val allFiles = documentFile.listFiles()
            .filter { it.name?.endsWith(ext, ignoreCase = true) == true }

        if (allFiles.isEmpty()) {
            sendTelegramMessage(chatId, "❌ No encontré ningún archivo con la extensión `$ext` en tu carpeta local.")
            UploadTracker.addLog("PROCESS_ERROR: Ningún archivo .$ext encontrado.")
            return
        }

        var targetFile: DocumentFile? = null
        var tmdbId = ""

        if (explicitTmdbIdOrQuery != null) {
            val isNumericId = explicitTmdbIdOrQuery.all { it.isDigit() }
            if (isNumericId) {
                tmdbId = explicitTmdbIdOrQuery
                sendTelegramMessage(chatId, "ℹ️ ID de TMDB provisto: `$tmdbId`\nBuscando archivo local que coincida...")
                UploadTracker.addLog("PROCESS: ID de TMDB provisto: $tmdbId")

                try {
                    // Obtener título oficial de TMDB para buscar de manera inteligente
                    val movieTitle = getArchiveUploader().fetchMovieTitleFromTmdb(tmdbId)
                    val cleanedMovieTitle = getArchiveUploader().cleanMovieName(movieTitle).lowercase()
                    UploadTracker.addLog("PROCESS: Título oficial de TMDB: '$movieTitle'. Buscando archivos coincidentes...")

                    val keywords = cleanedMovieTitle.split(" ")
                        .filter { it.length > 2 && it != "the" && it != "los" && it != "las" && it != "del" }

                    if (keywords.isNotEmpty()) {
                        targetFile = allFiles.firstOrNull { file ->
                            val cleanFileName = getArchiveUploader().cleanMovieName(file.name ?: "").lowercase()
                            val fileWords = cleanFileName.split(" ")
                            keywords.any { keyword -> fileWords.contains(keyword) }
                        }
                    }
                } catch (e: Exception) {
                    UploadTracker.addLog("PROCESS_WARN: No se pudo verificar título en TMDB: ${e.message}")
                }

                // Fallback por ID si no coincidió por título
                if (targetFile == null) {
                    targetFile = allFiles.firstOrNull { it.name?.contains(tmdbId) == true }
                }
            } else {
                // Es una palabra clave de búsqueda local (ej: "salvacion")
                val queryClean = explicitTmdbIdOrQuery.lowercase()
                targetFile = allFiles.firstOrNull { file ->
                    val cleanFileName = file.name?.lowercase() ?: ""
                    cleanFileName.contains(queryClean)
                }

                if (targetFile != null) {
                    UploadTracker.addLog("PROCESS: Seleccionado archivo por búsqueda local: '${targetFile.name}'")
                    sendTelegramMessage(chatId, "🎯 Archivo coincidente encontrado: `${targetFile.name}`\nBuscando ID de película en TMDB...")
                } else {
                    sendTelegramMessage(chatId, "❌ No encontré ningún archivo local que coincida con `$explicitTmdbIdOrQuery`.")
                    UploadTracker.addLog("PROCESS_ERROR: Sin coincidencias para palabra clave local '$explicitTmdbIdOrQuery'.")
                    return
                }
            }
        }

        // Fallback final: si no se encontró por búsqueda o no se especificó, tomar el más reciente
        if (targetFile == null) {
            if (explicitTmdbIdOrQuery != null) {
                UploadTracker.addLog("PROCESS_WARN: No se halló archivo coincidente para '$explicitTmdbIdOrQuery'. Tomando el más reciente.")
                sendTelegramMessage(chatId, "⚠️ No hallé coincidencia exacta para `$explicitTmdbIdOrQuery`. Usando el archivo más reciente...")
            }
            targetFile = allFiles.maxByOrNull { it.lastModified() }
        }

        if (targetFile == null) {
            sendTelegramMessage(chatId, "❌ No se pudo seleccionar ningún archivo para subir.")
            return
        }

        val fileSize = targetFile.length()
        val minSize = minPeliculaBytes // solo películas, igual que /sync y /repair
        if (fileSize < minSize) {
            val sizeMb = fileSize / (1024 * 1024)
            sendTelegramMessage(
                chatId,
                "⚠️ El archivo local `${targetFile.name}` pesa $sizeMb MB.\n" +
                        "Para proteger tu repositorio, los archivos renombrados deben pesar más de 200 MB (Límite de seguridad)."
            )
            UploadTracker.addLog("PROCESS_ERROR: El archivo seleccionado (${sizeMb} MB) is menor al límite mínimo de 200 MB.")
            return
        }

        val originalName = targetFile.name ?: "unknown_movie"

        // Si tmdbId está vacío, intentamos extraerlo con nuestro motor inteligente
        if (tmdbId.isEmpty()) {
            tmdbId = extractTmdbId(originalName)
        }

        // Si sigue vacío (porque se buscó por palabra clave local o no se pasó nada)
        var tituloQwen = ""
        if (tmdbId.isEmpty()) {
            sendTelegramMessage(chatId, "🧼 Limpiando el nombre del archivo original para buscar en TMDB...")
            val cleanedName = getArchiveUploader().cleanMovieName(originalName)
            sendTelegramMessage(chatId, "🔍 Nombre limpio para búsqueda: `$cleanedName`\nConectando asíncronamente con la API de TMDB...")
            UploadTracker.addLog("PROCESS: Nombre de búsqueda limpio: '$cleanedName'")

            try {
                tmdbId = getArchiveUploader().fetchMovieIdFromTmdb(cleanedName)
                sendTelegramMessage(chatId, "🎯 Película identificada con éxito.\nID obtenido de TMDB: `$tmdbId`")
            } catch (e: Exception) {
                // Qwen igual que en /sync y /repair antes de rendirse.
                val analisis = QwenClient.analizar(settings.getQwenSpaceUrl(), originalName)
                if (analisis != null) {
                    tituloQwen = analisis.titulo
                    UploadTracker.addLog("QWEN '$originalName' -> '${analisis.titulo}' (${analisis.tipo})")
                    try {
                        tmdbId = getArchiveUploader().fetchMovieIdFromTmdb(analisis.titulo)
                        sendTelegramMessage(chatId, "🎯 Identificada con título Qwen `${analisis.titulo}`.\nID obtenido de TMDB: `$tmdbId`")
                    } catch (_: Exception) {}
                }
                if (tmdbId.isEmpty()) {
                    // Sin TMDB ya no aborta: sube como sin_tmdb_<hash>_<título Qwen>,
                    // igual que /sync. Si Qwen tampoco respondió, título limpio local.
                    tmdbId = "0"
                    if (tituloQwen.isEmpty()) tituloQwen = cleanedName
                    sendTelegramMessage(chatId, "ℹ️ Sin ficha TMDB: sube como `sin_tmdb` con título `$tituloQwen`. Si tienes el ID, puedes corregir con `/rename`.")
                }
            }
        }

        UploadTracker.addLog("PROCESS: Iniciando cálculo de metadatos y renombrado de archivo...")

        var progressMessageId: Int? = null
        try {
            // 1. Calcular metadatos para Internet Archive e iniciar proceso de renombrado
            val iaMetadata = getArchiveUploader().calculateMetadata(
                targetFile.uri, tmdbId, ext, "",
                if (tmdbId == "0") tituloQwen else ""
            )

            // ------------------ RENOMBRADO LOCAL FÍSICO ------------------

            // Calculamos SHA-256 e info de Hugging Face para el renombrado local y respaldo posterior
            val hfMetadata = getUploader().calculateMetadata(
                targetFile.uri, tmdbId, ext, "",
                if (tmdbId == "0") tituloQwen else ""
            )
            // Nombre local = mismo nombre que en las nubes (tmdb_ o sin_tmdb_).
            val localNewName = hfMetadata.newName.substringAfterLast("/")

            val finalLocalFile = if (targetFile.name == localNewName) {
                UploadTracker.addLog("PROCESS: El archivo local ya se encuentra renombrado de forma correcta: '$localNewName'")
                targetFile
            } else {
                UploadTracker.addLog("PROCESS: Renombrando físicamente en el celular de '${targetFile.name}' a '$localNewName'...")
                val renombrado = targetFile.renombrarSeguro(applicationContext, documentFile, localNewName)
                    ?: throw IOException("Renombré a '$localNewName' pero no pude localizar el archivo nuevo; no subo con el uri viejo. Corre /upload otra vez.")
                if (renombrado.name == localNewName) {
                    UploadTracker.addLog("PROCESS: ¡Renombrado local exitoso! El archivo local físico ahora es: '${renombrado.name}'")
                } else {
                    UploadTracker.addLog("PROCESS_WARN: No se pudo renombrar el archivo local físicamente. Puede deberse a restricciones de Scoped Storage. Continuando con el nombre actual.")
                }
                renombrado
            }
            // -------------------------------------------------------------

            val prepText = """
                📝 *Procesando doble sincronización (IA + HF Backups):*
                📁 original: `${iaMetadata.originalName}`
                ✨ Local renombrado: `${finalLocalFile.name}`
                🌐 Destino (Internet Archive): `${iaMetadata.newName}`
                🤗 Destino (Hugging Face): `${hfMetadata.newName}`
                ⚖️ Peso: `${iaMetadata.size / (1024 * 1024)}` MB
                🔑 SHA-256: `${hfMetadata.sha256}`
                
                🚀 [1/2] Iniciando transmisión directa a Internet Archive S3 sin consumo de RAM...
            """.trimIndent()
            sendTelegramMessage(chatId, prepText)
            updateNotification("Subiendo a Internet Archive: ${iaMetadata.newName}...")

            var lastProgressNotificationTime = 0L

            // 📡 Enviamos el primer mensaje de progreso 0% de Internet Archive para capturar su ID
            val initId = sendTelegramMessageSync(chatId, "⬆️ Paso 1 de 2: subiendo a Internet Archive\n`${iaMetadata.newName}`\n*0%*")
            if (initId != null) {
                progressMessageId = initId
            }

            // --- FASE 1: SUBIR A INTERNET ARCHIVE ---
            getArchiveUploader().uploadFile(
                itemIdentifier = iaItemId,
                uri = finalLocalFile.uri,
                metadata = iaMetadata,
                progressListener = object : ArchiveUploader.ProgressListener {
                    override fun onProgress(bytesWritten: Long, totalBytes: Long) {
                        val now = System.currentTimeMillis()
                        if (now - lastProgressNotificationTime > 8000) {
                            lastProgressNotificationTime = now
                            val pct = (bytesWritten * 100) / totalBytes
                            val speedText = UploadTracker.currentState.value.let { 
                                if (it is UploadTracker.UploadState.Uploading && it.speed.isNotEmpty()) " [${it.speed}]" else ""
                            }
                            val progressText = "⬆️ Paso 1 de 2: subiendo a Internet Archive\n`${iaMetadata.newName}`\n*$pct%*$speedText"
                            updateNotification("Subiendo a IA: $pct% completado...")

                            serviceScope.launch {
                                val currentId = progressMessageId
                                if (currentId != null) {
                                    val success = editTelegramMessageSync(chatId, currentId, progressText)
                                    if (!success) {
                                        val newId = sendTelegramMessageSync(chatId, progressText)
                                        if (newId != null) {
                                            progressMessageId = newId
                                        }
                                    }
                                } else {
                                    val newId = sendTelegramMessageSync(chatId, progressText)
                                    if (newId != null) {
                                        progressMessageId = newId
                                    }
                                }
                            }
                        }
                    }
                }
            )

            // Confirmar éxito de Fase 1
            val finalIaId = progressMessageId
            if (finalIaId != null) {
                editTelegramMessageSync(chatId, finalIaId, "✅ Paso 1 de 2 listo: ya está en Internet Archive\n`https://archive.org/details/$iaItemId`")
            }

            // --- FASE 2: SINCRONIZAR RESPALDO EN SEGUNDO PLANO A HUGGING FACE ---
            if (hfRepoId.isNotEmpty() && settings.getHfBackupToken().isNotEmpty()) {
                sendTelegramMessage(chatId, "🔄 Paso 2 de 2: ahora el respaldo en Hugging Face...")
                updateNotification("Sincronizando a Hugging Face: ${hfMetadata.newName}...")

                // Enviamos mensaje de progreso inicial para Hugging Face LFS
                val hfInitId = sendTelegramMessageSync(chatId, "⬆️ Paso 2 de 2: respaldando en Hugging Face\n`${hfMetadata.newName}`\n*0%*")
                if (hfInitId != null) {
                    progressMessageId = hfInitId
                }

                lastProgressNotificationTime = 0L // Reset timer de notificaciones

                val hfResult = getUploader().uploadLfsFile(
                    repoId = hfRepoId,
                    repoType = "dataset",
                    uri = finalLocalFile.uri,
                    metadata = hfMetadata,
                    progressListener = object : HfLfsUploader.ProgressListener {
                        override fun onProgress(bytesWritten: Long, totalBytes: Long) {
                            val now = System.currentTimeMillis()
                            if (now - lastProgressNotificationTime > 8000) {
                                lastProgressNotificationTime = now
                                val pct = (bytesWritten * 100) / totalBytes
                                val speedText = UploadTracker.currentState.value.let { 
                                    if (it is UploadTracker.UploadState.Uploading && it.speed.isNotEmpty()) " [${it.speed}]" else ""
                                }
                                val progressText = "⬆️ Paso 2 de 2: respaldando en Hugging Face\n`${hfMetadata.newName}`\n*$pct%*$speedText"
                                updateNotification("Sincronizando a HF: $pct% completado...")

                                serviceScope.launch {
                                    val currentId = progressMessageId
                                    if (currentId != null) {
                                        val success = editTelegramMessageSync(chatId, currentId, progressText)
                                        if (!success) {
                                            val newId = sendTelegramMessageSync(chatId, progressText)
                                            if (newId != null) {
                                                progressMessageId = newId
                                            }
                                        }
                                    } else {
                                        val newId = sendTelegramMessageSync(chatId, progressText)
                                        if (newId != null) {
                                            progressMessageId = newId
                                        }
                                    }
                                }
                            }
                        }
                    }
                )

                // Confirmar éxito de Fase 2
                val finalHfId = progressMessageId
                if (finalHfId != null) {
                    editTelegramMessageSync(chatId, finalHfId, "✅ Paso 2 de 2 listo: respaldo guardado en Hugging Face\n$hfResult")
                }

                sendTelegramMessage(chatId, "🎉 Listo. La película quedó en Internet Archive y respaldada en Hugging Face, con el mismo nombre en los dos.")
            } else {
                sendTelegramMessage(chatId, "⚠️ No se hizo el respaldo en Hugging Face: falta tu token o el repositorio en Ajustes.")
            }

            updateNotification("Bot de Telegram listo")
        } catch (e: Exception) {
            val wasCancelled = UploadTracker.isCancelled.value
            if (wasCancelled || e.message?.contains("cancelled") == true) {
                UploadTracker.addLog("SYSTEM: Operación cancelada con éxito por solicitud del usuario.")
                if (progressMessageId != null) {
                    editTelegramMessageSync(chatId, progressMessageId, "🛑 *Subida cancelada por el usuario.* Transmisión de red detenida.")
                }
                sendTelegramMessage(chatId, "⏹️ Subida cancelada.")
                UploadTracker.updateState(UploadTracker.UploadState.Idle)
            } else {
                sendTelegramMessage(chatId, "❌ La subida falló.\nMotivo: ${e.message}\nPuedes volver a intentarlo con /sync.")
                UploadTracker.updateState(UploadTracker.UploadState.Error(originalName, e.message ?: "Fallo inesperado"))
            }
            UploadTracker.resetCancellation()
            updateNotification("Bot listo")
        }
    }



    /** Título normalizado sin prefijos de renombrado, para emparejar. */
    private fun slugTitulo(nombreArchivo: String): String {
        var t = nombreArchivo.substringAfterLast("/").substringBeforeLast(".")
        t = t.replace(Regex("(?i)^sin_tmdb_[0-9a-f]{6,}_"), "")
        t = t.replace(Regex("(?i)^sin[-_]tmdb[-_][0-9a-f]{6,}[-_]"), "")
        t = t.replace(Regex("(?i)\\[tmdb-\\d+]"), "")
        t = t.replace(Regex("(?i)^movie_\\d+"), "")
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        return t.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
    }

    private data class ArchivoHf(val path: String, val size: Long)
    private data class CopiaEmparejar(
        val titulo: String, val desdeArchive: Boolean, val origen: String,
        val destino: String, val size: Long, val tmdbId: String,
    )

    private suspend fun listarVideosHfDetalle(repoId: String, token: String): List<ArchivoHf> = withContext(Dispatchers.IO) {
        val rutas = mutableListOf<ArchivoHf>()
        var url: String? = "https://huggingface.co/api/datasets/$repoId/tree/main/videos"
        while (url != null) {
            val request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
            var siguiente: String? = null
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw Exception("Hugging Face respondió ${response.code} al listar videos/ de $repoId.")
                val arr = JSONArray(response.body?.string() ?: "[]")
                for (j in 0 until arr.length()) {
                    val item = arr.getJSONObject(j)
                    if (item.optString("type") == "file") {
                        rutas.add(ArchivoHf(item.getString("path"), item.optLong("size", 0L)))
                    }
                }
                siguiente = Regex("<([^>]+)>;\\s*rel=\"next\"").find(response.header("Link") ?: "")?.groupValues?.get(1)
            }
            url = siguiente
        }
        rutas
    }

    private fun esNombreUnificado(nombre: String): Boolean =
        Regex("(?i)^(tmdb_\\d+_[0-9a-f]{8}|sin_tmdb_[0-9a-f]{8}_)").containsMatchIn(nombre)

    /**
     * Emparejamiento automático Archive ⇄ Hugging Face (aprobado por
     * Carlos el 2026-12-28): copia a cada lado las películas que le
     * faltan y unifica el nombre cuando es la misma película con nombre
     * distinto. Pasa por un temporal en caché (el celular puede estar en
     * 0), un solo flujo a la vez, sin borrar nada; las listas M3U solo se
     * regeneran si todo salió bien.
     */
    private suspend fun emparejar(chatId: String) {
        val iaItem = settings.getTargetRepo()
        val hfRepo = settings.getHfBackupRepo()
        val hfToken = settings.getHfBackupToken()
        if (iaItem.isEmpty() || hfRepo.isEmpty() || hfToken.isEmpty()) {
            sendTelegramMessage(chatId, "⚠️ Para emparejar faltan datos en Ajustes: ítem de Internet Archive, repositorio y token de Hugging Face.")
            return
        }
        if (borrando) {
            sendTelegramMessage(chatId, "⏳ Ya hay un borrado en curso. Espera a que termine y vuelve a tocar Emparejar.")
            return
        }
        val estadoActual = UploadTracker.currentState.value
        if (estadoActual is UploadTracker.UploadState.Processing || estadoActual is UploadTracker.UploadState.Uploading) {
            sendTelegramMessage(chatId, "⏳ Ya hay una subida en curso. Espera a que termine y vuelve a tocar Emparejar.")
            return
        }
        emparejando = true
        val temp = File(cacheDir, "emparejar.tmp")
        try {
            sendTelegramMessage(chatId, "🔄 Emparejando Archive y Hugging Face… Reviso ambos lados; no borro nada.")
            val iaFiles = getArchiveUploader().listArchiveFilesDetailed(iaItem)
            if (iaFiles.isEmpty()) throw Exception("Internet Archive no devolvió archivos; no emparejo a ciegas.")
            val hfFiles = listarVideosHfDetalle(hfRepo, hfToken)
            if (hfFiles.isEmpty()) throw Exception("Hugging Face no devolvió películas; no emparejo a ciegas.")

            val ia = linkedMapOf<String, ArchiveUploader.ArchiveFile>()
            for (f in iaFiles) {
                if (f.source != "original") continue
                val clave = clavePelicula(f.name) ?: continue
                val previa = ia[clave]
                if (previa == null || (esNombreUnificado(f.name) && !esNombreUnificado(previa.name))) ia[clave] = f
            }
            val hf = linkedMapOf<String, ArchivoHf>()
            for (f in hfFiles) {
                val nombre = f.path.substringAfterLast("/")
                val clave = clavePelicula(nombre) ?: continue
                val previa = hf[clave]
                if (previa == null || (esNombreUnificado(nombre) && !esNombreUnificado(previa.path.substringAfterLast("/")))) hf[clave] = f
            }
            val iaNombres = iaFiles.filter { it.source == "original" }.map { it.name }.toSet()
            val hfNombres = hfFiles.map { it.path.substringAfterLast("/") }.toSet()

            val copias = mutableListOf<CopiaEmparejar>()
            val omitidas = mutableListOf<String>()
            fun agregar(copia: CopiaEmparejar) {
                if (copia.size in 1 until minPeliculaBytes) {
                    omitidas.add("${copia.titulo} (${copia.size / (1024 * 1024)} MB, menos de 200 MB)")
                } else copias.add(copia)
            }
            for (clave in (ia.keys + hf.keys)) {
                val a = ia[clave]; val h = hf[clave]
                val tmdbId = if (clave.startsWith("tmdb:")) clave.removePrefix("tmdb:") else ""
                when {
                    a != null && h == null -> agregar(CopiaEmparejar(
                        a.name, true, a.name, if (esNombreUnificado(a.name)) a.name else "", a.size, tmdbId))
                    a == null && h != null -> {
                        val nombre = h.path.substringAfterLast("/")
                        agregar(CopiaEmparejar(nombre, false, h.path, if (esNombreUnificado(nombre)) nombre else "", h.size, tmdbId))
                    }
                    a != null && h != null -> {
                        val nombreHf = h.path.substringAfterLast("/")
                        if (a.name == nombreHf) continue
                        // Misma película, nombre distinto: manda el nombre
                        // unificado; si ambos lo son, manda Archive.
                        when {
                            esNombreUnificado(a.name) && a.name !in hfNombres ->
                                agregar(CopiaEmparejar(a.name, true, a.name, a.name, a.size, tmdbId))
                            esNombreUnificado(nombreHf) && nombreHf !in iaNombres ->
                                agregar(CopiaEmparejar(nombreHf, false, h.path, nombreHf, h.size, tmdbId))
                            !esNombreUnificado(a.name) && !esNombreUnificado(nombreHf) ->
                                agregar(CopiaEmparejar(a.name, true, a.name, "", a.size, tmdbId))
                        }
                    }
                }
            }

            if (copias.isEmpty()) {
                val extra = if (omitidas.isEmpty()) "" else "\nOmitidas por pesar menos de 200 MB: ${omitidas.joinToString()}"
                sendTelegramMessage(chatId, "🎉 Ya están parejos: Archive ${ia.size} y Hugging Face ${hf.size} tienen las mismas películas.$extra", withMenu = true)
                return
            }
            val totalMb = copias.sumOf { it.size } / (1024 * 1024)
            val plan = StringBuilder("🔄 *Plan de emparejamiento: ${copias.size} copias, $totalMb MB en total*\n")
            copias.forEachIndexed { i, c ->
                plan.append("${i + 1}. ${c.titulo} (${c.size / (1024 * 1024)} MB) ${if (c.desdeArchive) "Archive → Hugging Face" else "Hugging Face → Archive"}\n")
            }
            if (omitidas.isNotEmpty()) plan.append("Omitidas (<200 MB): ${omitidas.joinToString()}\n")
            plan.append("Pasa por tu celular en segundo plano, una por una. No borro nada. /cancel para parar.")
            sendTelegramMessage(chatId, plan.toString().take(3900))

            val descarga = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS).readTimeout(10, TimeUnit.MINUTES).build()
            var hechas = 0
            val fallos = mutableListOf<String>()
            for ((indice, copia) in copias.withIndex()) {
                if (UploadTracker.isCancelled.value) {
                    sendTelegramMessage(chatId, "🛑 Emparejamiento cancelado. Hechas $hechas de ${copias.size}; lo ya copiado se queda.")
                    break
                }
                try {
                    sendTelegramMessage(chatId, "⏳ ${indice + 1}/${copias.size} ${copia.titulo}\n${if (copia.desdeArchive) "Archive → Hugging Face" else "Hugging Face → Archive"} · ${copia.size / (1024 * 1024)} MB")
                    if (copia.size > 0 && cacheDir.usableSpace < copia.size + 200L * 1024 * 1024) {
                        throw Exception("no hay espacio libre en el celular para el temporal (${cacheDir.usableSpace / (1024 * 1024)} MB libres, ocupo ${copia.size / (1024 * 1024)} MB + 200 MB)")
                    }
                    // Descargar al temporal calculando el SHA-256 de paso.
                    temp.delete()
                    val urlDescarga = if (copia.desdeArchive)
                        "https://archive.org/download/$iaItem/${Uri.encode(copia.origen)}"
                    else
                        "https://huggingface.co/datasets/$hfRepo/resolve/main/${copia.origen.split("/").joinToString("/") { Uri.encode(it) }}?download=true"
                    val reqBuilder = Request.Builder().url(urlDescarga)
                    if (!copia.desdeArchive) reqBuilder.addHeader("Authorization", "Bearer $hfToken")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var bajados = 0L
                    var ultimoAviso = 0L
                    descarga.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) throw Exception("descarga respondió ${resp.code}")
                        val body = resp.body ?: throw Exception("descarga sin cuerpo")
                        body.byteStream().use { entrada ->
                            temp.outputStream().use { salida ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    if (UploadTracker.isCancelled.value) throw IOException("Operation cancelled by user")
                                    val leidos = entrada.read(buffer)
                                    if (leidos < 0) break
                                    salida.write(buffer, 0, leidos)
                                    digest.update(buffer, 0, leidos)
                                    bajados += leidos
                                    val ahora = System.currentTimeMillis()
                                    if (ahora - ultimoAviso > 2000) {
                                        ultimoAviso = ahora
                                        val total = if (copia.size > 0) copia.size else bajados
                                        UploadTracker.updateState(UploadTracker.UploadState.Uploading(
                                            copia.titulo, "Descargando para emparejar", bajados, total,
                                            if (total > 0) bajados.toFloat() / total else 0f))
                                        updateNotification("Emparejando ${indice + 1}/${copias.size}: ${copia.titulo} ${if (total > 0) bajados * 100 / total else 0}%")
                                    }
                                }
                            }
                        }
                    }
                    if (copia.size > 0 && bajados != copia.size) {
                        throw Exception("descarga incompleta: $bajados de ${copia.size} bytes")
                    }
                    if (bajados < minPeliculaBytes) throw Exception("pesa menos de 200 MB, se omite")
                    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    val ext = copia.origen.substringAfterLast(".", "mp4")
                    val destino = copia.destino.ifEmpty {
                        MovieNaming.fileName(copia.tmdbId, sha256, ext, copia.titulo)
                    }
                    // Subir al lado que falta con el nombre unificado.
                    if (copia.desdeArchive) {
                        if (destino !in hfNombres) {
                            getUploader().uploadLfsFile(hfRepo, "dataset", Uri.fromFile(temp),
                                HfLfsUploader.FileMetadata(copia.titulo, "videos/$destino", bajados, sha256, null))
                        }
                        if (destino != copia.origen && destino !in iaNombres) {
                            getArchiveUploader().copyArchiveFile(iaItem, copia.origen, destino)
                        }
                    } else {
                        if (destino !in iaNombres) {
                            getArchiveUploader().uploadFile(iaItem, Uri.fromFile(temp),
                                ArchiveUploader.FileMetadata(copia.titulo, destino, bajados, null))
                        }
                        if (destino != copia.origen.substringAfterLast("/") && destino !in hfNombres) {
                            getUploader().uploadLfsFile(hfRepo, "dataset", Uri.fromFile(temp),
                                HfLfsUploader.FileMetadata(copia.titulo, "videos/$destino", bajados, sha256, null))
                        }
                    }
                    // Verificar que el destino ya existe con su tamaño.
                    var verificado = false
                    for (intento in 1..3) {
                        verificado = if (copia.desdeArchive) {
                            getUploader().verifyFileExistsOnHub(hfRepo, "dataset", "videos/$destino")
                        } else {
                            getArchiveUploader().listArchiveFilesDetailed(iaItem)
                                .any { it.name == destino && it.size == bajados }
                        }
                        if (verificado) break
                        delay(5000)
                    }
                    if (!verificado) throw Exception("la copia se envió pero aún no se verifica en el destino")
                    hechas++
                    sendTelegramMessage(chatId, "✅ ${indice + 1}/${copias.size} ${copia.titulo} ya está en ambos lados como $destino")
                } catch (e: Exception) {
                    if (UploadTracker.isCancelled.value || e.message?.contains("cancelled") == true) {
                        sendTelegramMessage(chatId, "🛑 Emparejamiento cancelado. Hechas $hechas de ${copias.size}; lo ya copiado se queda.")
                        break
                    }
                    fallos.add("${copia.titulo}: ${e.message}")
                    sendTelegramMessage(chatId, "❌ Falló ${copia.titulo}: ${e.message}\nSigo con la siguiente; nada se borró.")
                } finally {
                    temp.delete()
                }
            }

            // Conteo final honesto, releyendo ambos lados.
            var conteoFinal = ""
            try {
                val iaFinal = getArchiveUploader().listArchiveFilesDetailed(iaItem)
                    .filter { it.source == "original" }.mapNotNull { clavePelicula(it.name) }.toSet()
                val hfFinal = listarVideosHfDetalle(hfRepo, hfToken)
                    .mapNotNull { clavePelicula(it.path.substringAfterLast("/")) }.toSet()
                val faltan = (iaFinal - hfFinal).size + (hfFinal - iaFinal).size
                conteoFinal = "\n📦 Archive: ${iaFinal.size} · 🤗 Hugging Face: ${hfFinal.size}" +
                    if (faltan == 0) "\n🎉 Quedaron parejos." else "\nTodavía faltan $faltan por emparejar."
            } catch (e: Exception) {
                conteoFinal = "\nNo pude releer el conteo final: ${e.message}"
            }
            val resumen = StringBuilder("🔄 *Emparejamiento terminado*\nCopias hechas: $hechas de ${copias.size}")
            if (fallos.isNotEmpty()) resumen.append("\nFallos:\n• " + fallos.joinToString("\n• "))
            if (omitidas.isNotEmpty()) resumen.append("\nOmitidas (<200 MB): ${omitidas.joinToString()}")
            resumen.append(conteoFinal)
            if (fallos.isEmpty() && hechas > 0 && !UploadTracker.isCancelled.value) {
                resumen.append("\n📺 Regenero las listas M3U…")
                sendTelegramMessage(chatId, resumen.toString().take(3900), withMenu = true)
                emparejando = false
                handleTelegramCommand(chatId, "/m3u")
            } else {
                if (hechas > 0) resumen.append("\n📺 Las listas M3U no se tocaron porque hubo fallos o cancelación; manda /m3u cuando quieras.")
                sendTelegramMessage(chatId, resumen.toString().take(3900), withMenu = true)
            }
            UploadTracker.addLog("EMPAREJAR: hechas=$hechas/${copias.size} fallos=${fallos.size} omitidas=${omitidas.size}")
        } catch (e: Exception) {
            sendTelegramMessage(chatId, "❌ Error emparejando: ${e.message}\nNo se borró nada y las listas M3U no se tocaron.", withMenu = true)
        } finally {
            temp.delete()
            emparejando = false
            UploadTracker.updateState(UploadTracker.UploadState.Idle)
            updateNotification("Bot listo")
        }
    }


    private data class SeleccionBorrar(
        val clave: String, val nombre: String,
        val archive: List<String>, val hf: List<String>, val celular: List<String>,
    )

    /** Borra rutas de Hugging Face en un solo commit deletedFile. */
    private fun borrarEnHf(repoId: String, token: String, rutas: List<String>, titulo: String): Pair<Boolean, String> {
        val ndjson = StringBuilder()
        ndjson.append(JSONObject().apply {
            put("key", "header")
            put("value", JSONObject().apply {
                put("summary", "Borrado manual confirmado en HFmanager: $titulo")
                put("description", "")
            })
        }.toString()).append("\n")
        for (ruta in rutas) {
            ndjson.append(JSONObject().apply {
                put("key", "deletedFile")
                put("value", JSONObject().apply { put("path", ruta) })
            }.toString()).append("\n")
        }
        val request = Request.Builder()
            .url("https://huggingface.co/api/datasets/$repoId/commit/main")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Content-Type", "application/x-ndjson")
            // Bytes exactos sin charset, como en la subida LFS: con
            // charset el Hub rechaza el commit.
            .post(ndjson.toString().toByteArray(Charsets.UTF_8).toRequestBody("application/x-ndjson".toMediaType()))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) true to ""
                else false to "Hugging Face respondió ${response.code}: ${(response.body?.string() ?: "").take(200)}"
            }
        } catch (e: Exception) {
            false to "Hugging Face: ${e.message}"
        }
    }

    /**
     * Borrado manual confirmado en la app (aprobado por Carlos el
     * 2026-12-28): solo las películas que marcó y confirmó, revalidadas
     * contra las listas en vivo de Archive y Hugging Face antes de
     * borrar. Orden Archive → Hugging Face → celular al final, para no
     * perder la copia local si la nube falla; si un lado falla, esa
     * película se detiene ahí y se sigue con la siguiente. Las listas
     * M3U solo se regeneran si todo salió bien y verificado.
     */
    private suspend fun borrarSeleccion(chatId: String) {
        val prefs = getSharedPreferences("hfmanager_pending", MODE_PRIVATE)
        val json = prefs.getString("pending_delete_json", null)
        // Una sola vez: la selección confirmada no se reejecuta al reiniciar.
        prefs.edit().remove("pending_delete_json").apply()
        fun listaStrings(obj: JSONObject, clave: String): List<String> {
            val arr = obj.optJSONArray(clave) ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        }
        val seleccion = try {
            val arr = JSONArray(json ?: "[]")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SeleccionBorrar(
                    o.optString("clave"), o.optString("nombre"),
                    listaStrings(o, "archive"), listaStrings(o, "hf"), listaStrings(o, "celular"),
                )
            }.filter { it.archive.isNotEmpty() || it.hf.isNotEmpty() || it.celular.isNotEmpty() }
        } catch (e: Exception) {
            sendTelegramMessage(chatId, "❌ No pude leer la selección de borrado: ${e.message}\nNo se borró nada.", withMenu = true)
            return
        }
        if (seleccion.isEmpty()) {
            sendTelegramMessage(chatId, "🗑️ No hay películas marcadas para borrar. Márcalas en la app, en «Borrar películas».", withMenu = true)
            return
        }
        val iaItem = settings.getTargetRepo()
        val hfRepo = settings.getHfBackupRepo()
        val hfToken = settings.getHfBackupToken()
        if (iaItem.isEmpty() || hfRepo.isEmpty() || hfToken.isEmpty()) {
            sendTelegramMessage(chatId, "⚠️ Para borrar faltan datos en Ajustes: ítem de Internet Archive, repositorio y token de Hugging Face. No se borró nada.")
            return
        }
        if (emparejando || borrando) {
            sendTelegramMessage(chatId, "⏳ Ya hay otro flujo en curso. Espera a que termine y vuelve a confirmar el borrado en la app.")
            return
        }
        val estadoActual = UploadTracker.currentState.value
        if (estadoActual is UploadTracker.UploadState.Processing || estadoActual is UploadTracker.UploadState.Uploading) {
            sendTelegramMessage(chatId, "⏳ Ya hay una subida en curso. Espera a que termine y vuelve a confirmar el borrado en la app.")
            return
        }
        borrando = true
        try {
            sendTelegramMessage(chatId, "🗑️ Borrando ${seleccion.size} película(s) marcadas por ti. Reviso las listas en vivo antes de borrar; nada más se toca.")
            val iaVivos = getArchiveUploader().listArchiveFilesDetailed(iaItem)
                .filter { it.source == "original" }.map { it.name }.toSet()
            if (iaVivos.isEmpty()) throw Exception("Internet Archive no devolvió archivos; no borro a ciegas.")
            val hfVivos = listarVideosHfDetalle(hfRepo, hfToken).map { it.path }.toSet()
            if (hfVivos.isEmpty()) throw Exception("Hugging Face no devolvió películas; no borro a ciegas.")
            // Celular: carpeta de películas, por nombre exacto.
            val locales = mutableMapOf<String, DocumentFile>()
            var carpetaOk = false
            val folderUri = settings.getTargetFolderUri()
            if (folderUri.isNotEmpty()) {
                try {
                    val dir = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folderUri))
                    if (dir != null && dir.exists()) {
                        carpetaOk = true
                        for (f in dir.listFiles()) {
                            val n = f.name
                            if (f.isFile && n != null) locales[n] = f
                        }
                    }
                } catch (_: Exception) { carpetaOk = false }
            }

            var hechas = 0
            var cancelado = false
            val fallos = mutableListOf<String>()
            for ((indice, sel) in seleccion.withIndex()) {
                if (UploadTracker.isCancelled.value) { cancelado = true; break }
                UploadTracker.updateState(UploadTracker.UploadState.Processing(sel.nombre, "Borrando ${indice + 1}/${seleccion.size}…"))
                updateNotification("Borrando ${indice + 1}/${seleccion.size}: ${sel.nombre}")
                try {
                    // Revalidar: solo archivos confirmados que siguen vivos
                    // y cuya clave coincide con la película marcada.
                    val enArchive = sel.archive.filter { it in iaVivos && clavePelicula(it) == sel.clave }
                    val enHf = sel.hf.filter { it in hfVivos && clavePelicula(it.substringAfterLast("/")) == sel.clave }
                    val enCelular = sel.celular.filter { it in locales }
                    if (sel.celular.isNotEmpty() && !carpetaOk) {
                        throw Exception("no pude abrir tu carpeta de películas; no toqué ningún lado de esta película")
                    }
                    if (enArchive.isEmpty() && enHf.isEmpty() && enCelular.isEmpty()) {
                        hechas++
                        sendTelegramMessage(chatId, "✅ ${indice + 1}/${seleccion.size} ${sel.nombre}: ya no estaba en ningún lado.")
                        continue
                    }
                    // 1) Archive, con derivados (.ia.mp4 y miniaturas).
                    for (nombre in enArchive) {
                        if (UploadTracker.isCancelled.value) { cancelado = true; break }
                        if (!getArchiveUploader().deleteArchiveFile(iaItem, nombre, cascade = true)) {
                            throw Exception("Archive no aceptó borrar $nombre; Hugging Face y tu celular no se tocaron")
                        }
                    }
                    if (cancelado) break
                    // 2) Hugging Face, un commit por película.
                    if (enHf.isNotEmpty()) {
                        val (ok, error) = borrarEnHf(hfRepo, hfToken, enHf, sel.nombre)
                        if (!ok) throw Exception("$error; tu celular no se tocó" +
                            if (enArchive.isNotEmpty()) " (en Archive ya se borró)" else "")
                    }
                    if (UploadTracker.isCancelled.value) { cancelado = true; break }
                    // 3) Celular, al final.
                    for (nombre in enCelular) {
                        val archivo = locales[nombre]
                        if (archivo != null && archivo.exists() && !archivo.delete()) {
                            throw Exception("no pude borrar $nombre de tu celular" +
                                if (enArchive.isNotEmpty() || enHf.isNotEmpty()) " (en la nube ya se borró)" else "")
                        }
                    }
                    hechas++
                    val lados = mutableListOf<String>()
                    if (enArchive.isNotEmpty()) lados.add("Archive ${enArchive.size}")
                    if (enHf.isNotEmpty()) lados.add("HF ${enHf.size}")
                    if (enCelular.isNotEmpty()) lados.add("celular ${enCelular.size}")
                    sendTelegramMessage(chatId, "✅ ${indice + 1}/${seleccion.size} ${sel.nombre}: borrada (${lados.joinToString(", ")} archivo(s)).")
                } catch (e: Exception) {
                    fallos.add("${sel.nombre}: ${e.message}")
                    sendTelegramMessage(chatId, "❌ ${indice + 1}/${seleccion.size} ${sel.nombre}: ${e.message}\nSigo con la siguiente.")
                }
            }
            if (cancelado) {
                sendTelegramMessage(chatId, "🛑 Borrado cancelado. Hechas $hechas de ${seleccion.size}; lo ya borrado no vuelve y las listas M3U no se tocaron.")
            }

            // Conteo final honesto releyendo ambos lados, y verificación
            // de que los archivos confirmados ya no aparecen (Archive
            // puede tardar unos segundos en reflejar el borrado).
            var conteoFinal = ""
            var verificado = fallos.isEmpty() && !cancelado
            try {
                var iaFinal = emptySet<String>()
                var hfFinal = emptySet<String>()
                for (intento in 1..3) {
                    iaFinal = getArchiveUploader().listArchiveFilesDetailed(iaItem)
                        .filter { it.source == "original" }.map { it.name }.toSet()
                    hfFinal = listarVideosHfDetalle(hfRepo, hfToken).map { it.path }.toSet()
                    val quedan = seleccion.any { sel ->
                        sel.archive.any { it in iaFinal } || sel.hf.any { it in hfFinal }
                    }
                    if (!quedan) break
                    if (intento < 3) delay(5000) else if (verificado) {
                        verificado = false
                        fallos.add("algún archivo confirmado todavía se ve en Archive o Hugging Face; puede ser tardanza en reflejar el borrado, revísalo con Revisión")
                    }
                }
                val iaClaves = iaFinal.mapNotNull { clavePelicula(it) }.toSet()
                val hfClaves = hfFinal.mapNotNull { clavePelicula(it.substringAfterLast("/")) }.toSet()
                conteoFinal = "\n📦 Archive: ${iaClaves.size} películas · 🤗 Hugging Face: ${hfClaves.size} películas"
            } catch (e: Exception) {
                verificado = false
                conteoFinal = "\nNo pude releer el conteo final: ${e.message}"
            }
            val resumen = StringBuilder("🗑️ *Borrado terminado*\nPelículas borradas: $hechas de ${seleccion.size}")
            if (fallos.isNotEmpty()) resumen.append("\nFallos:\n• " + fallos.joinToString("\n• "))
            resumen.append(conteoFinal)
            if (verificado && hechas > 0) {
                resumen.append("\n📺 Regenero las listas M3U…")
                sendTelegramMessage(chatId, resumen.toString().take(3900), withMenu = true)
                borrando = false
                handleTelegramCommand(chatId, "/m3u")
            } else {
                if (hechas > 0 && !cancelado) resumen.append("\n📺 Las listas M3U no se tocaron porque no todo salió bien; manda /m3u cuando quieras.")
                sendTelegramMessage(chatId, resumen.toString().take(3900), withMenu = true)
            }
            UploadTracker.addLog("BORRAR: hechas=$hechas/${seleccion.size} fallos=${fallos.size} cancelado=$cancelado")
        } catch (e: Exception) {
            sendTelegramMessage(chatId, "❌ Error borrando: ${e.message}\nLas listas M3U no se tocaron.", withMenu = true)
        } finally {
            borrando = false
            UploadTracker.updateState(UploadTracker.UploadState.Idle)
            updateNotification("Bot listo")
        }
    }

    /**
     * Clave de película para comparar Archive y Hugging Face: el ID TMDB
     * (nombres tmdb_id_hash.ext y viejos «Título [tmdb-id].ext» cuentan como
     * la misma), o el hash en sin_tmdb_hash_... Capítulos de series/kdramas
     * y archivos que no son video devuelven null.
     */
    private fun clavePelicula(nombreArchivo: String): String? {
        val nombre = nombreArchivo.substringAfterLast("/")
        val lower = nombre.lowercase()
        if (!lower.endsWith(".mp4") && !lower.endsWith(".mkv")) return null
        if (lower.contains("_kdrama-") || lower.contains("_serie-")) return null
        Regex("tmdb_(\\d+)_").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
        Regex("\\[tmdb-(\\d+)]").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
        Regex("^movie_(\\d+)").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
        // sin_tmdb y nombres viejos: la misma película puede tener hash
        // distinto en cada lado (p. ej. Dale Dale); se empareja por el
        // título normalizado, no por el hash.
        val slug = slugTitulo(nombre)
        if (slug.isNotEmpty()) return "titulo:$slug"
        Regex("sin_tmdb_([0-9a-f]{6,})_").find(lower)?.let { return "sin:" + it.groupValues[1] }
        return "nombre:$lower"
    }

    /**
     * Lista videos/ del dataset de Hugging Face siguiendo la paginación
     * (encabezado Link) que pide el proveedor. Solo lectura; si la lista
     * falla lanza error en vez de devolver vacío.
     */
    private suspend fun listarVideosHf(repoId: String, token: String): List<String> = withContext(Dispatchers.IO) {
        val rutas = mutableListOf<String>()
        var url: String? = "https://huggingface.co/api/datasets/$repoId/tree/main/videos"
        while (url != null) {
            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .build()
            var siguiente: String? = null
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw Exception("Hugging Face respondió ${response.code} al listar videos/ de $repoId.")
                }
                val arr = JSONArray(response.body?.string() ?: "[]")
                for (j in 0 until arr.length()) {
                    val item = arr.getJSONObject(j)
                    if (item.optString("type") == "file") rutas.add(item.getString("path"))
                }
                val link = response.header("Link") ?: ""
                siguiente = Regex("<([^>]+)>;\\s*rel=\"next\"").find(link)?.groupValues?.get(1)
            }
            url = siguiente
        }
        rutas
    }

    /** Título legible para el reporte: TMDB si hay llave, si no el nombre. */
    private suspend fun tituloParaReporte(clave: String, nombreArchivo: String): String {
        if (clave.startsWith("tmdb:") && settings.getTmdbKey().isNotEmpty()) {
            try {
                val titulo = getArchiveUploader().fetchMovieTitleFromTmdb(clave.removePrefix("tmdb:"))
                if (titulo.isNotBlank()) return "$titulo ($nombreArchivo)"
            } catch (_: Exception) { }
        }
        return nombreArchivo
    }

    private fun mainMenuMarkup(): JSONObject {
        fun button(text: String, data: String) = JSONObject().apply {
            put("text", text); put("callback_data", data)
        }
        val rows = org.json.JSONArray().apply {
            put(org.json.JSONArray().apply { put(button("🎬 Películas", "/sync mp4")); put(button("🎎 Kdramas", "/kdramas")); put(button("📺 Series", "/series")) })
            put(org.json.JSONArray().apply { put(button("📺 Generar M3U", "/m3u")); put(button("📚 Catálogo", "/catalog")); put(button("🔎 Revisión", "/revision")) })
            put(org.json.JSONArray().apply { put(button("🔄 Emparejar", "/emparejar")); put(button("⚡ Estado", "/status")); put(button("💾 Respaldo", "/backup")) })
            put(org.json.JSONArray().apply { put(button("🗑️ Borrar", "/borrar")); put(button("🧹 Limpiar duplicados", "/cleanup")); put(button("❓ Ayuda", "/help")) })
        }
        return JSONObject().put("inline_keyboard", rows)
    }

    private fun answerCallbackQuery(callbackId: String) {
        val botToken = settings.getTelegramToken()
        if (botToken.isEmpty()) return
        val json = JSONObject().put("callback_query_id", callbackId)
        val request = Request.Builder()
            .url("https://api.telegram.org/bot$botToken/answerCallbackQuery")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    /** Busca póster en la web para títulos sin TMDB (dramas cortos, etc.). */
    private fun searchPosterUrl(title: String): String {
        return try {
            val q = Uri.encode("\"$title\" poster drama")
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$q")
                .header("User-Agent", "Mozilla/5.0 (Android)")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return ""
                val html = res.body?.string() ?: return ""
                val m = Regex("uddg=([^&\"]+)").find(html) ?: return ""
                val pageUrl = java.net.URLDecoder.decode(m.groupValues[1], "UTF-8")
                val pageReq = Request.Builder().url(pageUrl).header("User-Agent", "Mozilla/5.0 (Android)").build()
                client.newCall(pageReq).execute().use { page ->
                    if (!page.isSuccessful) return ""
                    val pageHtml = page.body?.string() ?: return ""
                    Regex("property=\"og:image\" content=\"([^\"]+)\"").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex("content=\"([^\"]+)\" property=\"og:image\"").find(pageHtml)?.groupValues?.get(1)
                        ?: ""
                }
            }
        } catch (e: Exception) { "" }
    }

    private fun sendTelegramMessage(chatId: String, text: String, withMenu: Boolean = false) {
        val botToken = settings.getTelegramToken()
        if (botToken.isEmpty() || chatId.isEmpty()) return

        val url = "https://api.telegram.org/bot$botToken/sendMessage"
        val json = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
            put("parse_mode", "Markdown")
            if (withMenu) put("reply_markup", mainMenuMarkup())
        }

        val request = Request.Builder()
            .url(url)
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                UploadTracker.addLog("TELEGRAM_SEND_FAIL: ${e.message}")
            }
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    /**
     * Envía un mensaje de Telegram de forma síncrona/suspending y retorna el ID del mensaje creado.
     */
    private suspend fun sendTelegramMessageSync(chatId: String, text: String): Int? = withContext(Dispatchers.IO) {
        val botToken = settings.getTelegramToken()
        if (botToken.isEmpty() || chatId.isEmpty()) return@withContext null

        val url = "https://api.telegram.org/bot$botToken/sendMessage"
        val json = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
            put("parse_mode", "Markdown")
        }

        val request = Request.Builder()
            .url(url)
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    if (body != null) {
                        val obj = JSONObject(body)
                        if (obj.optBoolean("ok", false)) {
                            return@withContext obj.getJSONObject("result").getInt("message_id")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext null
    }

    /**
     * Edita un mensaje de Telegram existente de forma síncrona/suspending.
     */
    private suspend fun editTelegramMessageSync(chatId: String, messageId: Int, text: String): Boolean = withContext(Dispatchers.IO) {
        val botToken = settings.getTelegramToken()
        if (botToken.isEmpty() || chatId.isEmpty()) return@withContext false

        val url = "https://api.telegram.org/bot$botToken/editMessageText"
        val json = JSONObject().apply {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("text", text)
            put("parse_mode", "Markdown")
        }

        val request = Request.Builder()
            .url(url)
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                return@withContext response.isSuccessful
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext false
    }
}

private data class MovieEntry(
    val tmdbId: String,
    var iaFile: String? = null,
    var hfPath: String? = null
)
