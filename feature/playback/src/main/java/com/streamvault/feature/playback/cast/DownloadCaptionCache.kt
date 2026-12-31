package com.streamvault.feature.playback.cast

import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Private, disposable WebVTT copies. Neither Cast URLs nor provider credentials go to disk. */
internal class DownloadCaptionCache(private val context: Context) {
    private val lock = Mutex()
    private val directory get() = File(context.cacheDir, "cast-vtt-v1")

    private fun entry(url: String): File? {
        val key = context.contentResolver.openAssetFileDescriptor(Uri.parse(url), "r")?.use {
            val stat = Os.fstat(it.fileDescriptor)
            if (stat.st_size <= 0 || stat.st_mtime <= 0) return null
            "$url|${it.startOffset}|${it.declaredLength}|${stat.st_ino}|${stat.st_size}|${stat.st_mtime}"
        } ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(directory, digest.joinToString("") { "%02x".format(it) })
    }

    suspend fun warm(url: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = entry(url) ?: return@withLock
            if (file.isFile) return@withLock
            val docs = readLocalEmbeddedSubtitles(context, url)
            if (docs.isEmpty() || entry(url) != file) return@withLock
            val rows = JSONArray()
            for ((track, text) in docs) {
                rows.put(JSONArray().put(track.number).put(track.language.orEmpty())
                    .put(track.label.orEmpty()).put(track.codec).put(text))
            }
            directory.mkdirs()
            val temp = File.createTempFile("vtt", ".tmp", directory)
            try {
                temp.writeText(rows.toString())
                if (temp.length() <= 12_000_000L) temp.renameTo(file)
            } finally {
                temp.delete()
            }
            var bytes = 0L
            directory.listFiles()?.sortedByDescending { it.lastModified() }?.forEach {
                bytes += it.length()
                if (bytes > 64_000_000L) it.delete()
            }
        }
    }

    fun read(url: String): List<MatroskaCastSubtitles.Document> {
        val file = entry(url)?.takeIf { it.isFile } ?: return emptyList()
        val rows = JSONArray(file.readText())
        return List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            MatroskaCastSubtitles.Document(
                MatroskaCastSubtitles.Track(row.getLong(0), row.getString(1).ifEmpty { null },
                    row.getString(2).ifEmpty { null }, row.getString(3)), row.getString(4)
            )
        }
    }
}
