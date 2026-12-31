package com.streamvault.feature.playback.cast

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** Text tracks in a seekable MKV: skip video/audio payloads rather than copying the movie. */
internal object MatroskaCastSubtitles {
    data class Track(val number: Long, val language: String?, val label: String?, val codec: String)
    data class Document(val track: Track, val webVtt: String)
    private data class Element(val id: Long, val start: Long, val end: Long)
    private data class Cue(val startMs: Long, val durationMs: Long?, val text: String)
    private data class Block(val track: Long, val relativeTime: Int, val text: String)
    private const val MAX_TEXT = 64 * 1024
    private const val MAX_CUES = 20_000
    private const val MAX_TRACKS = 12

    /** Reads file offsets only; the caller owns and closes the channel. */
    fun read(channel: FileChannel, offset: Long, length: Long, cancelled: () -> Boolean): List<Document> {
        if (offset < 0 || length < 8 || offset > Long.MAX_VALUE - length) return emptyList()
        return try {
            Parser(Reader(channel, offset, length), cancelled).parse()
        } catch (_: IOException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    private class Reader(private val channel: FileChannel, private val base: Long, val size: Long) {
        private val cache = ByteBuffer.allocate(8192)
        private var cacheOffset = -1L
        private var cached = 0
        fun byte(at: Long): Int {
            if (at !in 0 until size) throw IOException("Out of bounds")
            if (at < cacheOffset || at >= cacheOffset + cached) {
                cache.clear()
                cache.limit(minOf(cache.capacity().toLong(), size - at).toInt())
                val count = channel.read(cache, base + at)
                if (count <= 0) throw IOException("Unexpected end")
                cacheOffset = at
                cached = count
            }
            return cache.get((at - cacheOffset).toInt()).toInt() and 255
        }
        fun vint(at: Long, keepMarker: Boolean): Pair<Long, Int> {
            val first = byte(at)
            if (first == 0) throw IOException("Invalid EBML integer")
            var marker = 128
            var width = 1
            while (first and marker == 0) { marker = marker shr 1; width++ }
            var value = (if (keepMarker) first else first and (marker - 1)).toLong()
            repeat(width - 1) { value = (value shl 8) or byte(at + 1 + it).toLong() }
            if (!keepMarker && value == (1L shl (7 * width)) - 1) return -1L to width
            return value to width
        }
        fun element(at: Long, limit: Long): Element {
            val (id, idWidth) = vint(at, true)
            val (length, lengthWidth) = vint(at + idWidth, false)
            val start = at + idWidth + lengthWidth
            if (start > limit || (length >= 0 && length > limit - start)) throw IOException("Invalid EBML size")
            return Element(id, start, if (length < 0) limit else start + length)
        }
        fun uint(e: Element): Long {
            if (e.end - e.start !in 1L..8L) return 0
            var result = 0L
            for (i in e.start until e.end) result = (result shl 8) or byte(i).toLong()
            return result
        }
        fun string(start: Long, end: Long): String {
            val n = end - start
            if (n !in 1L..MAX_TEXT.toLong()) return ""
            return ByteArray(n.toInt()) { byte(start + it).toByte() }.toString(Charsets.UTF_8)
        }
    }

    private class Parser(private val r: Reader, private val cancelled: () -> Boolean) {
        private var scaleNs = 1_000_000L
        private val tracks = linkedMapOf<Long, Track>()
        private val cues = linkedMapOf<Long, MutableList<Cue>>()
        private val textBytes = mutableMapOf<Long, Int>()
        private var elements = 0
        private fun check() {
            if (++elements > 2_000_000 || cancelled()) throw IOException("Subtitle extraction stopped")
        }
        private inline fun children(start: Long, end: Long, block: (Element) -> Unit) {
            var at = start
            while (at < end) {
                check()
                val e = r.element(at, end)
                block(e)
                if (e.end <= at) throw IOException("Invalid child")
                at = e.end
            }
        }
        fun parse(): List<Document> {
            if (r.element(0, r.size).id != 0x1A45DFA3L) return emptyList()
            children(0, r.size) { e ->
                if (e.id == 0x18538067L) parseSegment(e)
            }
            return tracks.values.mapNotNull { track ->
                val list = cues[track.number].orEmpty().sortedBy { it.startMs }
                if (list.isEmpty()) return@mapNotNull null
                val vtt = buildString {
                    append("WEBVTT\n\n")
                    list.forEachIndexed { i, cue ->
                        val end = cue.durationMs?.takeIf { it > 0 }?.let { cue.startMs + it }
                            ?: list.getOrNull(i + 1)?.startMs?.takeIf { it > cue.startMs }?.coerceAtMost(cue.startMs + 5000)
                            ?: cue.startMs + 5000
                        if (end > cue.startMs) {
                            append(time(cue.startMs)).append(" --> ").append(time(end)).append('\n')
                            append(cue.text).append("\n\n")
                        }
                    }
                }
                Document(track, vtt)
            }
        }

        private fun parseSegment(segment: Element) {
            // Tracks/Info normally precede Clusters. Seek past payloads and do not read unrelated attachments.
            children(segment.start, segment.end) { e ->
                when (e.id) {
                    0x1549A966L -> children(e.start, e.end) { info ->
                        if (info.id == 0x2AD7B1L) r.uint(info).takeIf { it in 1L..1_000_000_000L }?.let { scaleNs = it }
                    }
                    0x1654AE6BL -> children(e.start, e.end) { if (it.id == 0xAEL) parseTrack(it) }
                    0x1F43B675L -> if (tracks.isNotEmpty()) parseCluster(e)
                }
            }
        }

        private fun parseTrack(entry: Element) {
            var number = 0L; var type = 0L; var codec = ""; var language: String? = null
            var ietf: String? = null; var label: String? = null
            children(entry.start, entry.end) { e ->
                when (e.id) {
                    0xD7L -> number = r.uint(e)
                    0x83L -> type = r.uint(e)
                    0x86L -> codec = r.string(e.start, e.end)
                    0x22B59CL -> language = r.string(e.start, e.end)
                    0x22B59DL -> ietf = r.string(e.start, e.end)
                    0x536EL -> label = r.string(e.start, e.end)
                }
            }
            if (type == 17L && number > 0 && codec in setOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA") &&
                tracks.size < MAX_TRACKS) {
                tracks[number] = Track(number, ietf ?: language, label, codec)
            }
        }

        private fun parseCluster(cluster: Element) {
            var clusterTime = 0L
            children(cluster.start, cluster.end) { e ->
                when (e.id) {
                    0xE7L -> clusterTime = r.uint(e)
                    0xA3L -> readBlock(e)?.let { add(it, clusterTime, null) }
                    0xA0L -> {
                        var block: Block? = null; var duration: Long? = null
                        children(e.start, e.end) { part ->
                            when (part.id) {
                                0xA1L -> block = readBlock(part)
                                0x9BL -> duration = r.uint(part)
                            }
                        }
                        block?.let { add(it, clusterTime, duration) }
                    }
                }
            }
        }

        private fun readBlock(e: Element): Block? {
            val (track, width) = r.vint(e.start, false)
            val selected = tracks[track] ?: return null
            val header = e.start + width
            if (e.end - header < 4 || e.end - header > MAX_TEXT + 3) return null
            val relative = ((r.byte(header) shl 8) or r.byte(header + 1)).toShort().toInt()
            // Laced subtitle samples are not supported.
            if (r.byte(header + 2) and 0x06 != 0) return null
            var text = r.string(header + 3, e.end)
            if (selected.codec != "S_TEXT/UTF8") {
                text = text.split(',', limit = 9).getOrNull(8).orEmpty()
                    .replace(Regex("\\{[^}]*}"), "")
                    .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            }
            text = text.replace("\r\n", "\n").replace("\r", "\n")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .lines().filter { it.isNotBlank() }.joinToString("\n").trim()
            return text.takeIf { it.isNotBlank() }?.let { Block(track, relative, it) }
        }

        private fun add(block: Block, clusterTime: Long, duration: Long?) {
            val time = clusterTime + block.relativeTime
            if (time < 0 || time > Long.MAX_VALUE / scaleNs) return
            val list = cues.getOrPut(block.track) { mutableListOf() }
            val bytes = (textBytes[block.track] ?: 0) + block.text.length
            if (list.size >= MAX_CUES || bytes > 4_000_000) return
            textBytes[block.track] = bytes
            val durationMs = duration?.takeIf { it >= 0 && it <= Long.MAX_VALUE / scaleNs }
                ?.let { it * scaleNs / 1_000_000 }
            list += Cue(time * scaleNs / 1_000_000, durationMs, block.text)
        }
    }

    private fun time(ms: Long): String = "%02d:%02d:%02d.%03d".format(
        Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000
    )
}
