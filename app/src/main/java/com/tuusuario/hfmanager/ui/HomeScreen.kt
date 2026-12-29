package com.tuusuario.hfmanager.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import com.tuusuario.hfmanager.data.SettingsManager
import com.tuusuario.hfmanager.data.UploadTracker
import com.tuusuario.hfmanager.network.ArchiveUploader
import com.tuusuario.hfmanager.service.TelegramBotService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

// Frente nuevo aprobado por Carlos el 2026-12-28 (imagen de referencia):
// oscuro tipo Netflix, estado real, un botón grande y lista con insignias.
// Solo lee datos existentes; la lógica de subida/sync/renombrado no cambia.
private val Fondo = Color(0xFF0B0B0F)
private val Tarjeta = Color(0xFF17171D)
private val Borde = Color(0xFF2A2A33)
private val Rojo = Color(0xFFE50914)
private val Verde = Color(0xFF2ECC71)
private val Amarillo = Color(0xFFF5C518)
private val Texto = Color(0xFFF5F5F7)
private val Tenue = Color(0xFF9A9AA5)

private data class PeliculaUi(
    val clave: String,
    val nombre: String,
    val enArchive: Boolean,
    val enHf: Boolean,
    val enCelular: Boolean,
    // Archivos exactos por lado, para el borrado manual confirmado:
    // si hay copias con nombre viejo y nuevo, van todas listadas.
    val archivosArchive: List<String> = emptyList(),
    val rutasHf: List<String> = emptyList(),
    val archivosCelular: List<String> = emptyList(),
    val tamanoMb: Long = 0,
)

private data class EstadoUi(
    val cargando: Boolean = true,
    val error: String? = null,
    val celular: Int? = null,
    val archive: Int? = null,
    val hf: Int? = null,
    val peliculas: List<PeliculaUi> = emptyList(),
    val sinIdentificar: List<String> = emptyList(),
)

private fun clavePelicula(nombreArchivo: String): String? {
    val nombre = nombreArchivo.substringAfterLast("/")
    val lower = nombre.lowercase()
    if (!lower.endsWith(".mp4") && !lower.endsWith(".mkv")) return null
    if (lower.contains("_kdrama-") || lower.contains("_serie-")) return null
    Regex("tmdb_(\\d+)_").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
    Regex("\\[tmdb-(\\d+)]").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
    Regex("^movie_(\\d+)").find(lower)?.let { return "tmdb:" + it.groupValues[1] }
    val slug = slugTituloUi(nombre)
    if (slug.isNotEmpty()) return "titulo:$slug"
    Regex("sin_tmdb_([0-9a-f]{6,})_").find(lower)?.let { return "sin:" + it.groupValues[1] }
    return "nombre:$lower"
}

private fun slugTituloUi(nombreArchivo: String): String {
    var t = nombreArchivo.substringAfterLast("/").substringBeforeLast(".")
    t = t.replace(Regex("(?i)^sin_tmdb_[0-9a-f]{6,}_"), "")
    t = t.replace(Regex("(?i)^sin[-_]tmdb[-_][0-9a-f]{6,}[-_]"), "")
    t = t.replace(Regex("(?i)\\[tmdb-\\d+]"), "")
    t = t.replace(Regex("(?i)^movie_\\d+"), "")
    t = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
    return t.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
}

private fun tituloDeNombre(nombre: String): String {
    var t = nombre.substringBeforeLast(".")
    t = t.replace(Regex("(?i)^tmdb_\\d+_[0-9a-f]+$"), "Sin título")
    t = t.replace(Regex("(?i)^sin_tmdb_[0-9a-f]+_"), "")
    t = t.replace('_', ' ').replace('.', ' ').trim()
    return t.ifEmpty { nombre }
}

private fun enviarComando(context: Context, comando: String) {
    val intent = Intent(context, TelegramBotService::class.java).apply {
        action = "com.tuusuario.hfmanager.ACTION_EXECUTE_COMMAND"
        putExtra("EXTRA_COMMAND", comando)
    }
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
        else context.startService(intent)
    } catch (_: Exception) { }
}

private suspend fun listarHf(repoId: String, token: String): List<Pair<String, Long>> = withContext(Dispatchers.IO) {
    val client = OkHttpClient()
    val rutas = mutableListOf<Pair<String, Long>>()
    var url: String? = "https://huggingface.co/api/datasets/$repoId/tree/main/videos"
    while (url != null) {
        val req = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
        var siguiente: String? = null
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw Exception("Hugging Face respondió ${r.code} al listar videos/.")
            val arr = JSONArray(r.body?.string() ?: "[]")
            for (j in 0 until arr.length()) {
                val item = arr.getJSONObject(j)
                if (item.optString("type") == "file") rutas.add(item.getString("path") to item.optLong("size", 0L))
            }
            siguiente = Regex("<([^>]+)>;\\s*rel=\"next\"").find(r.header("Link") ?: "")?.groupValues?.get(1)
        }
        url = siguiente
    }
    rutas
}

private suspend fun cargarEstado(context: Context, settings: SettingsManager): EstadoUi {
    val iaItem = settings.getTargetRepo()
    val hfRepo = settings.getHfBackupRepo()
    val hfToken = settings.getHfBackupToken()
    if (iaItem.isEmpty() || hfRepo.isEmpty() || hfToken.isEmpty()) {
        return EstadoUi(cargando = false, error = "Faltan datos en Ajustes: ítem de Archive, repositorio y token de Hugging Face.")
    }
    val uploader = ArchiveUploader(context, settings.getToken(), settings.getTargetRepoType(), settings.getTmdbKey())
    val iaFiles = uploader.listArchiveFilesDetailed(iaItem)
    if (iaFiles.isEmpty()) throw Exception("Internet Archive no devolvió archivos; conteo no disponible.")
    val ia = linkedMapOf<String, MutableList<Pair<String, Long>>>()
    for (f in iaFiles) {
        if (f.source != "original") continue
        val c = clavePelicula(f.name) ?: continue
        ia.getOrPut(c) { mutableListOf() }.add(f.name to f.size)
    }
    val hf = linkedMapOf<String, MutableList<Pair<String, Long>>>()
    for ((path, size) in listarHf(hfRepo, hfToken)) {
        val nombre = path.substringAfterLast("/")
        val c = clavePelicula(nombre) ?: continue
        hf.getOrPut(c) { mutableListOf() }.add(path to size)
    }
    if (hf.isEmpty()) throw Exception("Hugging Face no devolvió películas; conteo no disponible.")

    // Celular: carpeta de películas. El conteo sigue siendo el de /sync
    // (desde 200 MB), pero para borrar se listan también las copias
    // locales más chicas de una película marcada.
    val local = linkedMapOf<String, MutableList<Pair<String, Long>>>()
    val sinId = mutableListOf<String>()
    var celular: Int? = null
    val folderUri = settings.getTargetFolderUri()
    if (folderUri.isNotEmpty()) {
        try {
            val dir = DocumentFile.fromTreeUri(context, Uri.parse(folderUri))
            val archivos = dir?.listFiles()?.filter {
                it.isFile &&
                    (it.name?.lowercase()?.endsWith(".mp4") == true || it.name?.lowercase()?.endsWith(".mkv") == true)
            } ?: emptyList()
            var conteo = 0
            for (f in archivos) {
                val nombre = f.name ?: continue
                val grande = f.length() >= 200L * 1024 * 1024
                if (grande) conteo++
                val c = clavePelicula(nombre)
                if (c == null || (grande && c.startsWith("nombre:"))) {
                    if (grande) sinId.add(nombre)
                } else if (grande || c in ia.keys || c in hf.keys) {
                    // Chica solo si es copia local de una película que ya
                    // está en la nube; si no, no ensucia la lista.
                    local.getOrPut(c) { mutableListOf() }.add(nombre to f.length())
                }
            }
            celular = conteo
        } catch (_: Exception) { celular = null }
    }

    fun nombreVisible(nombres: List<String>): String? =
        nombres.firstOrNull { it.startsWith("tmdb_") || it.startsWith("sin_tmdb_") } ?: nombres.firstOrNull()
    val claves = (ia.keys + hf.keys + local.keys).toSet()
    val peliculas = claves.map { c ->
        val enIa = ia[c] ?: emptyList()
        val enHf = hf[c] ?: emptyList()
        val enLocal = local[c] ?: emptyList()
        PeliculaUi(
            clave = c,
            nombre = nombreVisible(enIa.map { it.first })
                ?: nombreVisible(enHf.map { it.first.substringAfterLast("/") })
                ?: nombreVisible(enLocal.map { it.first }) ?: c,
            enArchive = enIa.isNotEmpty(),
            enHf = enHf.isNotEmpty(),
            enCelular = enLocal.isNotEmpty(),
            archivosArchive = enIa.map { it.first },
            rutasHf = enHf.map { it.first },
            archivosCelular = enLocal.map { it.first },
            tamanoMb = maxOf(
                enIa.maxOfOrNull { it.second } ?: 0L,
                enHf.maxOfOrNull { it.second } ?: 0L,
                enLocal.maxOfOrNull { it.second } ?: 0L,
            ) / (1024 * 1024),
        )
    }.sortedWith(compareBy({ it.enArchive && it.enHf }, { tituloDeNombre(it.nombre).lowercase() }))

    return EstadoUi(
        cargando = false,
        celular = celular,
        archive = ia.size,
        hf = hf.size,
        peliculas = peliculas,
        sinIdentificar = sinId,
    )
}

@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val settings = remember { SettingsManager(context) }
    var pantalla by remember { mutableStateOf("inicio") }
    var estado by remember { mutableStateOf(EstadoUi()) }
    var soloPendientes by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val uploadState by UploadTracker.currentState.collectAsState()

    fun refrescar() {
        estado = estado.copy(cargando = true, error = null)
        scope.launch {
            estado = try { cargarEstado(context, settings) }
            catch (e: Exception) { EstadoUi(cargando = false, error = e.message ?: "No se pudo leer el estado.") }
        }
    }
    LaunchedEffect(Unit) { refrescar() }

    if (pantalla == "ajustes") {
        Column(Modifier.fillMaxSize().background(Fondo)) {
            BarraSuperior("Ajustes") { pantalla = "inicio" }
            Box(Modifier.weight(1f)) { ConfigTabContent(context, settings) }
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BotonSecundario("Monitor", Icons.Default.Sensors, Modifier.weight(1f)) { pantalla = "monitor" }
                BotonSecundario("Buscador", Icons.Default.Search, Modifier.weight(1f)) { pantalla = "buscador" }
            }
        }
        return
    }
    if (pantalla == "borrar") {
        PantallaBorrar(
            estado = estado,
            volver = { pantalla = "inicio" },
            alEnviar = {
                pantalla = "inicio"
                // Dar tiempo al borrado en segundo plano y releer conteos.
                scope.launch { kotlinx.coroutines.delay(6000); refrescar() }
            },
        )
        return
    }
    if (pantalla == "monitor" || pantalla == "buscador") {
        Column(Modifier.fillMaxSize().background(Fondo)) {
            BarraSuperior(if (pantalla == "monitor") "Monitor" else "Buscador") { pantalla = "ajustes" }
            Box(Modifier.weight(1f)) {
                if (pantalla == "monitor") MonitorTabContent(context) else BuscadorTabContent(context)
            }
        }
        return
    }

    val faltantes = estado.peliculas.count { !(it.enArchive && it.enHf) }
    val lista = if (soloPendientes) estado.peliculas.filter { !(it.enArchive && it.enHf) } else estado.peliculas

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Fondo).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 48.dp, bottom = 24.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(10.dp))
                        .background(Brush.linearGradient(listOf(Rojo, Color(0xFF8B0000)))),
                    contentAlignment = Alignment.Center,
                ) { Text("HF", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp) }
                Spacer(Modifier.width(10.dp))
                Text("HFmanager", color = Texto, fontWeight = FontWeight.ExtraBold, fontSize = 26.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = { pantalla = "ajustes" }) {
                    Icon(Icons.Default.Settings, contentDescription = "Ajustes", tint = Tenue)
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Conteo("Celular", estado.celular, Icons.Default.PhoneAndroid, Modifier.weight(1f))
                Conteo("Archive", estado.archive, Icons.Default.Inventory2, Modifier.weight(1f))
                Conteo("Hugging Face", estado.hf, Icons.Default.EmojiEmotions, Modifier.weight(1f))
            }
        }
        item {
            val (color, texto) = when {
                estado.cargando -> Amarillo to "Revisando Archive y Hugging Face…"
                estado.error != null -> Rojo to estado.error!!
                faltantes == 0 -> Verde to "Parejos: ambos lados tienen las mismas películas"
                else -> Amarillo to "Faltan $faltantes por emparejar"
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tarjeta)
                    .border(1.dp, Borde, RoundedCornerShape(14.dp))
                    .clickable { soloPendientes = !soloPendientes }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(10.dp))
                Text(texto, color = Texto, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = Tenue)
            }
        }
        item {
            Button(
                onClick = { enviarComando(context, "/sync mp4") },
                colors = ButtonDefaults.buttonColors(containerColor = Rojo, contentColor = Color.White),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Default.Sync, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Sincronizar", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BotonSecundario("Revisión", Icons.Default.Search, Modifier.weight(1f)) {
                    soloPendientes = true; refrescar(); enviarComando(context, "/revision")
                }
                BotonSecundario("Catálogo", Icons.Default.GridView, Modifier.weight(1f)) {
                    soloPendientes = false; refrescar()
                }
                BotonSecundario("Ajustes", Icons.Default.Tune, Modifier.weight(1f)) { pantalla = "ajustes" }
            }
        }
        item {
            BotonSecundario("Emparejar Archive ⇄ Hugging Face", Icons.Default.SwapHoriz, Modifier.fillMaxWidth()) {
                enviarComando(context, "/emparejar")
            }
        }
        item {
            BotonSecundario("Borrar películas (Archive, HF y celular)", Icons.Default.Delete, Modifier.fillMaxWidth()) {
                refrescar(); pantalla = "borrar"
            }
        }
        if (uploadState !is UploadTracker.UploadState.Idle) {
            item { TarjetaProgreso(uploadState) { UploadTracker.triggerCancellation(); enviarComando(context, "/cancel") } }
        }
        if (estado.sinIdentificar.isNotEmpty() || uploadState is UploadTracker.UploadState.Error) {
            item {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tarjeta)
                        .border(1.dp, Borde, RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Pendientes", color = Texto, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    (uploadState as? UploadTracker.UploadState.Error)?.let {
                        Text("Falló: ${it.fileName} — ${it.errorMessage}", color = Rojo, fontSize = 13.sp)
                    }
                    estado.sinIdentificar.take(10).forEach {
                        Text("Sin identificar: $it", color = Tenue, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BotonSecundario("Reintentar", Icons.Default.Refresh, Modifier.weight(1f)) { enviarComando(context, "/sync mp4") }
                        BotonSecundario("Reparar / renombrar", Icons.Default.Build, Modifier.weight(1f)) { enviarComando(context, "/repair") }
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (soloPendientes) "Por emparejar" else "Películas",
                    color = Texto, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.weight(1f),
                )
                if (estado.cargando) CircularProgressIndicator(Modifier.size(18.dp), color = Rojo, strokeWidth = 2.dp)
                else Text("${lista.size}", color = Tenue, fontSize = 14.sp)
            }
        }
        if (!estado.cargando && lista.isEmpty()) {
            item { Text("Sin datos para mostrar.", color = Tenue, fontSize = 14.sp) }
        }
        items(lista, key = { it.clave }) { p -> FilaPelicula(p, settings.getTmdbKey()) }
    }
}

@Composable
private fun BarraSuperior(titulo: String, volver: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 40.dp, start = 8.dp, end = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = volver) { Icon(Icons.Default.ArrowBack, contentDescription = "Volver", tint = Texto) }
        Text(titulo, color = Texto, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp)
    }
}

@Composable
private fun Conteo(etiqueta: String, valor: Int?, icono: ImageVector, modifier: Modifier = Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(Tarjeta)
            .border(1.dp, Borde, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icono, contentDescription = null, tint = Rojo, modifier = Modifier.size(26.dp))
        Text(etiqueta, color = Tenue, fontSize = 13.sp, maxLines = 1)
        Text(valor?.toString() ?: "—", color = Texto, fontWeight = FontWeight.ExtraBold, fontSize = 30.sp)
        Text(if (valor == null) "no disponible" else "películas", color = Tenue, fontSize = 12.sp)
    }
}

@Composable
private fun BotonSecundario(texto: String, icono: ImageVector, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = Tarjeta, contentColor = Texto),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.height(52.dp).border(1.dp, Borde, RoundedCornerShape(14.dp)),
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) {
        Icon(icono, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(5.dp))
        Text(texto, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun TarjetaProgreso(state: UploadTracker.UploadState, cancelar: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tarjeta)
            .border(1.dp, Borde, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (state) {
            is UploadTracker.UploadState.Processing -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Rojo, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(state.step, color = Texto, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(state.fileName, color = Tenue, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = cancelar) { Icon(Icons.Default.Close, contentDescription = "Cancelar", tint = Rojo) }
                }
            }
            is UploadTracker.UploadState.Uploading -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Subiendo", color = Texto, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(state.newName, color = Tenue, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text("${(state.progress * 100).toInt()}%", color = Texto, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp)
                    IconButton(onClick = cancelar) { Icon(Icons.Default.Close, contentDescription = "Cancelar", tint = Rojo) }
                }
                LinearProgressIndicator(
                    progress = { state.progress.coerceIn(0f, 1f) },
                    color = Rojo, trackColor = Borde,
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                )
                val mb = state.bytesWritten / (1024 * 1024)
                val totalMb = state.totalBytes / (1024 * 1024)
                Text(
                    "$mb MB / $totalMb MB" + if (state.speed.isNotEmpty()) " · ${state.speed}" else "",
                    color = Tenue, fontSize = 12.sp,
                )
            }
            is UploadTracker.UploadState.Success ->
                Text("Listo: ${state.fileName}", color = Verde, fontSize = 14.sp)
            is UploadTracker.UploadState.Error ->
                Text("Falló: ${state.fileName} — ${state.errorMessage}", color = Rojo, fontSize = 14.sp)
            is UploadTracker.UploadState.Idle -> {}
        }
    }
}

private val cacheTmdb = mutableMapOf<String, Pair<String, String>>()

@Composable
private fun FilaPelicula(p: PeliculaUi, tmdbKey: String) {
    var titulo by remember(p.clave) { mutableStateOf(cacheTmdb[p.clave]?.first ?: tituloDeNombre(p.nombre)) }
    var poster by remember(p.clave) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(p.clave) {
        val id = p.clave.removePrefix("tmdb:")
        if (p.clave.startsWith("tmdb:") && tmdbKey.isNotEmpty()) {
            try {
                val (t, url) = cacheTmdb[p.clave] ?: withContext(Dispatchers.IO) {
                    val client = OkHttpClient()
                    val req = Request.Builder()
                        .url("https://api.themoviedb.org/3/movie/$id?api_key=$tmdbKey&language=es-MX").build()
                    client.newCall(req).execute().use { r ->
                        val json = JSONObject(r.body?.string() ?: "{}")
                        val path = json.optString("poster_path", "")
                        json.optString("title", "") to if (path.isNotEmpty()) "https://image.tmdb.org/t/p/w185$path" else ""
                    }
                }.also { cacheTmdb[p.clave] = it }
                if (t.isNotBlank()) titulo = t
                if (url.isNotEmpty()) {
                    poster = withContext(Dispatchers.IO) {
                        try {
                            OkHttpClient().newCall(Request.Builder().url(url).build()).execute().use { r ->
                                r.body?.byteStream()?.let { BitmapFactory.decodeStream(it)?.asImageBitmap() }
                            }
                        } catch (_: Exception) { null }
                    }
                }
            } catch (_: Exception) { }
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tarjeta)
            .border(1.dp, Borde, RoundedCornerShape(14.dp)).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(width = 46.dp, height = 66.dp).clip(RoundedCornerShape(8.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF3A3A44), Color(0xFF1C1C22)))),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = poster
            if (bmp != null) Image(bmp, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Icon(Icons.Default.Movie, contentDescription = null, tint = Tenue)
        }
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Texto, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(p.nombre, color = Tenue, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Insignia("Archive", p.enArchive)
        Insignia("HF", p.enHf)
    }
}

@Composable
private fun Insignia(texto: String, activa: Boolean) {
    Row(
        Modifier.clip(RoundedCornerShape(20.dp))
            .background(if (activa) Verde.copy(alpha = 0.16f) else Borde.copy(alpha = 0.5f))
            .border(1.dp, if (activa) Verde else Borde, RoundedCornerShape(20.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (activa) Icons.Default.Check else Icons.Default.Remove,
            contentDescription = null,
            tint = if (activa) Verde else Tenue,
            modifier = Modifier.size(13.dp),
        )
        Spacer(Modifier.width(3.dp))
        Text(texto, color = if (activa) Verde else Tenue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * Borrado manual película por película (aprobado por Carlos el
 * 2026-12-28): marca las que se subieron por error o quedaron mal
 * renombradas, confirma la lista exacta de archivos y el servicio
 * borra de Archive, Hugging Face y celular, en ese orden. Aquí no se
 * borra nada: solo se guarda la selección confirmada y se manda el
 * comando interno; el servicio revalida contra las listas en vivo.
 */
@Composable
private fun PantallaBorrar(estado: EstadoUi, volver: () -> Unit, alEnviar: () -> Unit) {
    val context = LocalContext.current
    var busqueda by remember { mutableStateOf("") }
    var marcadas by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmar by remember { mutableStateOf(false) }
    val lista = estado.peliculas.filter {
        busqueda.isBlank() ||
            tituloDeNombre(it.nombre).contains(busqueda, ignoreCase = true) ||
            it.nombre.contains(busqueda, ignoreCase = true)
    }.sortedBy { tituloDeNombre(it.nombre).lowercase() }
    val seleccion = estado.peliculas.filter { it.clave in marcadas }

    Column(Modifier.fillMaxSize().background(Fondo)) {
        BarraSuperior("Borrar películas") { volver() }
        Text(
            "Marca las películas que se subieron por error o quedaron mal renombradas. " +
                "Se borran de Archive, Hugging Face y tu celular, solo las marcadas y tras confirmar la lista exacta.",
            color = Tenue, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        OutlinedTextField(
            value = busqueda,
            onValueChange = { busqueda = it },
            label = { Text("Buscar película") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Texto, unfocusedTextColor = Texto,
                focusedBorderColor = Rojo, unfocusedBorderColor = Borde,
                focusedLabelColor = Tenue, unfocusedLabelColor = Tenue,
            ),
        )
        when {
            estado.cargando -> Row(
                Modifier.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Rojo, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Revisando Archive, Hugging Face y celular…", color = Texto, fontSize = 14.sp)
            }
            estado.error != null ->
                Text(estado.error!!, color = Rojo, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 16.dp))
            lista.isEmpty() ->
                Text("Sin películas para mostrar.", color = Tenue, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 16.dp))
        }
        LazyColumn(
            modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            items(lista, key = { it.clave }) { p ->
                val marcada = p.clave in marcadas
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tarjeta)
                        .border(1.dp, if (marcada) Rojo else Borde, RoundedCornerShape(14.dp))
                        .clickable { marcadas = if (marcada) marcadas - p.clave else marcadas + p.clave }
                        .padding(horizontal = 6.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = marcada,
                        onCheckedChange = { marcadas = if (it) marcadas + p.clave else marcadas - p.clave },
                        colors = CheckboxDefaults.colors(checkedColor = Rojo, uncheckedColor = Tenue),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            tituloDeNombre(p.nombre), color = Texto, fontWeight = FontWeight.Bold,
                            fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            p.nombre + if (p.tamanoMb > 0) " · ${p.tamanoMb} MB" else "",
                            color = Tenue, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        val copias = p.archivosArchive.size + p.rutasHf.size + p.archivosCelular.size
                        if (copias > 3) Text(
                            "$copias archivos en total (copias con nombre viejo y nuevo)",
                            color = Amarillo, fontSize = 11.sp,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Insignia("Archive", p.enArchive)
                        Insignia("HF", p.enHf)
                        Insignia("Celular", p.enCelular)
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("${seleccion.size} marcadas", color = Texto, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (seleccion.isNotEmpty()) {
                BotonSecundario("Limpiar", Icons.Default.Close, Modifier.width(110.dp)) { marcadas = emptySet() }
            }
            Button(
                onClick = { confirmar = true },
                enabled = seleccion.isNotEmpty() && !estado.cargando,
                colors = ButtonDefaults.buttonColors(containerColor = Rojo, contentColor = Color.White),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(52.dp),
            ) {
                Icon(Icons.Default.Delete, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Borrar", fontWeight = FontWeight.Bold)
            }
        }
    }

    if (confirmar) {
        AlertDialog(
            onDismissRequest = { confirmar = false },
            containerColor = Tarjeta,
            title = { Text("¿Borrar ${seleccion.size} película(s)?", color = Texto, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Se borran estos archivos exactos. No se puede deshacer:",
                        color = Tenue, fontSize = 13.sp,
                    )
                    seleccion.forEach { p ->
                        Column {
                            Text(tituloDeNombre(p.nombre), color = Texto, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            p.archivosArchive.forEach {
                                Text("📦 Archive: $it (+ derivados)", color = Tenue, fontSize = 11.sp)
                            }
                            p.rutasHf.forEach {
                                Text("🤗 HF: $it", color = Tenue, fontSize = 11.sp)
                            }
                            p.archivosCelular.forEach {
                                Text("📱 Celular: $it", color = Tenue, fontSize = 11.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val arr = JSONArray()
                        seleccion.forEach { p ->
                            arr.put(JSONObject().apply {
                                put("clave", p.clave)
                                put("nombre", p.nombre)
                                put("archive", JSONArray(p.archivosArchive))
                                put("hf", JSONArray(p.rutasHf))
                                put("celular", JSONArray(p.archivosCelular))
                            })
                        }
                        context.getSharedPreferences("hfmanager_pending", Context.MODE_PRIVATE)
                            .edit().putString("pending_delete_json", arr.toString()).apply()
                        confirmar = false
                        enviarComando(context, "/borrar-confirmado")
                        alEnviar()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Rojo, contentColor = Color.White),
                ) { Text("Sí, borrar") }
            },
            dismissButton = {
                TextButton(onClick = { confirmar = false }) { Text("Cancelar", color = Tenue) }
            },
        )
    }
}
