package com.streamvault.player.castbridge

import com.streamvault.player.escapeWebVtt
import com.streamvault.player.formatWebVttTime
import java.util.TreeMap

/** One session's selected text track. Only subtitle HTTP requests wait for cues.
 * The VOD muxer keeps original media PTS, including after seeks. */
internal class CastVodCaptions(
    private val durationUs: Long,
    private val stepUs: Long,
    private val language: String
) {
    private val lock = Object()
    private val changes = TreeMap<Long, String>()
    private val ready = mutableSetOf<Int>()
    private val count = vodSegmentCount(durationUs, stepUs)
    private var next = 0
    private var stopped = false

    fun seek(positionUs: Long) = synchronized(lock) {
        next = (positionUs.coerceAtLeast(0) / stepUs).toInt()
        changes[next * stepUs] = ""
    }

    fun cue(timeUs: Long, text: String) = synchronized(lock) {
        if (timeUs in 0..durationUs) {
            changes[timeUs] = escapeWebVtt(text.lineSequence().filter { it.isNotBlank() }.joinToString("\n"))
        }
    }

    fun advance(positionUs: Long) = synchronized(lock) {
        while (next < count && minOf(durationUs, (next + 1L) * stepUs) <= positionUs) {
            ready.add(next++)
        }
        lock.notifyAll()
    }

    fun close() = synchronized(lock) {
        stopped = true
        lock.notifyAll()
    }

    private fun playlist(body: String) = CastBridgeResource(body.toByteArray(), "application/vnd.apple.mpegurl")

    fun read(name: String): CastBridgeResource? {
        if (name == BRIDGE_PLAYLIST_NAME) {
            val tag = language.takeIf { it.matches(Regex("[a-zA-Z0-9-]{1,35}")) } ?: "und"
            return playlist("""
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="text",NAME="$tag",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="$tag",URI="text.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=12000000,SUBTITLES="text"
                video.m3u8
            """.trimIndent() + "\n")
        }
        if (name == "text.m3u8") {
            return playlist(buildVodPlaylist(durationUs, stepUs).lineSequence()
                .filterNot { it.startsWith("#EXT-X-MAP:") }
                .map { if (it.endsWith(".m4s")) it.removeSuffix(".m4s") + ".vtt" else it }
                .joinToString("\n"))
        }
        if (!name.startsWith("vod-") || !name.endsWith(".vtt")) return null
        val index = name.removePrefix("vod-").removeSuffix(".vtt").toIntOrNull() ?: return null
        if (index !in 0 until count) return null
        return synchronized(lock) {
            val deadline = System.nanoTime() + 8_000_000_000L
            while (!stopped && index !in ready) {
                val left = deadline - System.nanoTime()
                if (left <= 0) break
                lock.wait((left / 1_000_000).coerceAtLeast(1L))
            }
            if (stopped) return null
            val start = index * stepUs
            val end = minOf(start + stepUs, durationUs)
            val document = buildString {
                append("WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:0\n\n")
                var entry = changes.floorEntry(start) ?: changes.ceilingEntry(start)
                while (entry != null && entry.key < end) {
                    val from = maxOf(start, entry.key)
                    val following = changes.higherEntry(entry.key)
                    val until = minOf(end, following?.key ?: end)
                    if (entry.value.isNotBlank() && until / 1000 > from / 1000) {
                        append(formatWebVttTime(from)).append(" --> ").append(formatWebVttTime(until))
                        append('\n').append(entry.value).append("\n\n")
                    }
                    entry = following
                }
            }
            CastBridgeResource(document.toByteArray(), "text/vtt; charset=utf-8")
        }
    }
}
