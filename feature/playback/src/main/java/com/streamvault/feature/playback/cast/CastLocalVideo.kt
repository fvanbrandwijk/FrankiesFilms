package com.streamvault.feature.playback.cast

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale

/** A single, already-authorized video; no directory or arbitrary URL is exposed to the receiver. */
internal class CastLocalVideo(
    val size: Long,
    val mimeType: String,
    val copy: (start: Long, count: Long, output: OutputStream, stillPublished: () -> Boolean) -> Unit
)

internal fun isCastLocalVideoUrl(url: String): Boolean =
    url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

/** Opens the exact selected download with its existing SAF/file permission; never copies the movie. */
internal fun openCastLocalVideo(context: Context, url: String): CastLocalVideo? {
    if (!isCastLocalVideoUrl(url)) return null
    val uri = Uri.parse(url)
    val resolver = context.contentResolver
    return try {
        val size = resolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
            asset.createInputStream().use { input ->
                val remaining = input.channel.size() - asset.startOffset
                val declared = asset.declaredLength
                if (declared >= 0L) minOf(declared, remaining) else remaining
            }
        }?.takeIf { it > 0L } ?: return null
        val name = if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull()
        } else uri.lastPathSegment
        val declaredType = runCatching { resolver.getType(uri) }.getOrNull()
        val mime = castLocalVideoMimeType(name ?: uri.lastPathSegment, declaredType)
        CastLocalVideo(size, mime) { start, count, output, stillPublished ->
            val asset = resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("Local video unavailable")
            asset.use {
                it.createInputStream().use { input ->
                    val channel = input.channel
                    val buffer = ByteBuffer.allocate(128 * 1024)
                    var position = it.startOffset + start
                    var remaining = count
                    while (remaining > 0 && stillPublished()) {
                        buffer.clear()
                        buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                        val read = channel.read(buffer, position)
                        if (read <= 0) throw EOFException("Local video ended unexpectedly")
                        output.write(buffer.array(), 0, read)
                        position += read
                        remaining -= read
                    }
                }
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }
}

internal fun castLocalVideoMimeType(name: String?, declaredType: String?): String {
    val type = declaredType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    if (type != null && type.startsWith("video/") && type != "video/*") return type
    return when (name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "ts", "m2ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        else -> "video/*"
    }
}

/** Single RFC 7233 byte range. Multipart requests are not needed by the Cast receiver. */
internal data class CastVideoRange(val start: Long, val end: Long) {
    val count: Long get() = end - start + 1L

    companion object {
        fun parse(header: String?, size: Long): CastVideoRange? {
            require(size > 0L)
            if (header.isNullOrBlank()) return null
            require(header.startsWith("bytes=", ignoreCase = true))
            val value = header.substringAfter('=').trim()
            require(',' !in value && value.count { it == '-' } == 1)
            val first = value.substringBefore('-').trim()
            val last = value.substringAfter('-').trim()
            if (first.isEmpty()) {
                val suffix = last.toLongOrNull() ?: throw IllegalArgumentException()
                require(suffix > 0L)
                return CastVideoRange((size - suffix).coerceAtLeast(0L), size - 1L)
            }
            val start = first.toLongOrNull() ?: throw IllegalArgumentException()
            val end = if (last.isEmpty()) size - 1L else last.toLongOrNull() ?: throw IllegalArgumentException()
            require(start in 0 until size && end >= start)
            return CastVideoRange(start, minOf(end, size - 1L))
        }
    }
}
