package com.tuusuario.hfmanager.network

import android.content.Context
import android.net.Uri
import com.tuusuario.hfmanager.data.UploadTracker
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Mueve el índice moov al inicio (faststart) sin recodificar. */
object Faststart {
    private data class Box(val type: String, val start: Long, val size: Long)

    fun prepare(context: Context, uri: Uri, name: String): Uri {
        return try {
            if (!name.endsWith(".mp4", true) && !name.endsWith(".m4v", true)) return uri
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return uri
            pfd.use {
                FileInputStream(it.fileDescriptor).channel.use { channel ->
                    val boxes = mutableListOf<Box>()
                    var pos = 0L
                    val header = ByteBuffer.allocate(16)
                    while (pos + 8 <= channel.size()) {
                        header.clear(); header.limit(8)
                        if (channel.read(header, pos) < 8) break
                        header.flip()
                        var size = header.int.toLong() and 0xFFFFFFFFL
                        val type = String(ByteArray(4).also { b -> header.get(b) }, Charsets.US_ASCII)
                        var headerSize = 8L
                        if (size == 1L) {
                            header.clear(); header.limit(8)
                            if (channel.read(header, pos + 8) < 8) break
                            header.flip(); size = header.long; headerSize = 16L
                        } else if (size == 0L) size = channel.size() - pos
                        if (size < headerSize) break
                        boxes.add(Box(type, pos, size))
                        pos += size
                    }
                    val moov = boxes.firstOrNull { it.type == "moov" } ?: return uri
                    val mdat = boxes.firstOrNull { it.type == "mdat" } ?: return uri
                    if (moov.start < mdat.start) return uri
                    if (moov.size > 64L * 1024 * 1024) return uri

                    UploadTracker.addLog("FASTSTART: corrigiendo '$name' (moov al final)…")
                    val moovBytes = ByteArray(moov.size.toInt())
                    val moovBuffer = ByteBuffer.wrap(moovBytes)
                    var readPos = moov.start
                    while (moovBuffer.hasRemaining()) {
                        val r = channel.read(moovBuffer, readPos)
                        if (r < 0) break
                        readPos += r
                    }
                    adjustChunkOffsets(moovBytes, moov.size)

                    val dir = File(context.cacheDir, "faststart").apply { mkdirs() }
                    val outFile = File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                    FileOutputStream(outFile).channel.use { out ->
                        // ftyp primero, luego moov, luego el resto en orden original sin moov
                        boxes.filter { it.type == "ftyp" }.forEach { copyBox(channel, out, it) }
                        out.write(ByteBuffer.wrap(moovBytes))
                        boxes.filter { it.type != "ftyp" && it.type != "moov" }.forEach { copyBox(channel, out, it) }
                    }
                    UploadTracker.addLog("FASTSTART: '$name' corregido, moov al inicio.")
                    Uri.fromFile(outFile)
                }
            }
        } catch (e: Exception) {
            UploadTracker.addLog("FASTSTART: no se pudo corregir '$name' (${e.message}); sube original.")
            uri
        }
    }

    private fun copyBox(input: FileChannel, out: FileChannel, box: Box) {
        var pos = box.start
        var remaining = box.size
        while (remaining > 0) {
            val transferred = input.transferTo(pos, remaining, out)
            if (transferred <= 0) break
            pos += transferred; remaining -= transferred
        }
    }

    private fun adjustChunkOffsets(data: ByteArray, shift: Long) {
        var i = 0
        while (i + 8 < data.size) {
            val type = String(data, i + 4, 4, Charsets.US_ASCII)
            if (type == "stco" || type == "co64") {
                val count = ByteBuffer.wrap(data, i + 12, 4).int
                var p = i + 16
                repeat(count) {
                    if (type == "stco") {
                        if (p + 4 <= data.size) {
                            val v = ByteBuffer.wrap(data, p, 4).int.toLong() and 0xFFFFFFFFL
                            ByteBuffer.wrap(data, p, 4).putInt((v + shift).toInt())
                        }
                        p += 4
                    } else {
                        if (p + 8 <= data.size) {
                            val v = ByteBuffer.wrap(data, p, 8).long
                            ByteBuffer.wrap(data, p, 8).putLong(v + shift)
                        }
                        p += 8
                    }
                }
            }
            i++
        }
    }
}
