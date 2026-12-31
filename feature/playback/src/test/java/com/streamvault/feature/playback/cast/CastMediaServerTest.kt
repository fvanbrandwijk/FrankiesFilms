package com.streamvault.feature.playback.cast

import com.google.common.truth.Truth.assertThat
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.api.CastSubtitleTrack
import com.streamvault.player.castbridge.CastBridgeResource
import com.streamvault.player.castbridge.CastBridgeSession
import com.streamvault.player.castbridge.CastBridgeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CastMediaServerTest {

    private val server = CastMediaServer { "127.0.0.1" }

    @Test
    fun slowSourcesNeverGateVideoOrLeakIntoAnotherCast() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val preparer = CastSubtitlePreparer(
            loader = { gate.await(); byteArrayOf(1) },
            server = server,
            converter = { _, _, _ -> "WEBVTT" },
            embeddedReader = { gate.await(); emptyList() }
        )
        val local = CastMediaRequest(url = "content://downloads/test", title = "Test")
        try {
            preparer.openMovie(local.url)
            assertThat(preparer.prepare(local)).isEmpty()
            val online = local.copy(url = "https://example.test/movie", subtitleTracks = listOf(
                CastSubtitleTrack("https://example.test/nl.srt", "", "nl")
            ))
            val path = URL(preparer.prepare(online).single().url).path
            preparer.stop()
            assertThat(preparer.prepare(online.copy(subtitleTracks = emptyList()))).isEmpty()
            assertThat(server.respondTo("GET", path).status).isEqualTo(404)
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun lateDutchCaptionsUseTheOriginalUrlWithoutReloadingTheMovie() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val preparer = CastSubtitlePreparer(
            loader = { null }, server = server, converter = { _, _, _ -> null },
            embeddedReader = {
                gate.await()
                listOf(MatroskaCastSubtitles.Document(
                    MatroskaCastSubtitles.Track(1L, "nld", null, "media3"), "WEBVTT\n\n"
                ))
            }
        )
        val request = CastMediaRequest("content://downloads/late", "Film",
            trackPreferences = com.streamvault.feature.playback.api.CastTrackPreferences(
                subtitlesEnabled = true, preferDutchSubtitles = true
            ))
        preparer.beginCast(request)
        val track = preparer.prepare(request).single()
        val ready = preparer.pendingCaption(track.url)!!
        assertThat(ready()).isFalse()
        gate.complete(Unit)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeout(5000) {
                while (!ready()) kotlinx.coroutines.delay(10)
            }
            assertThat(URL(track.url).readText()).isEqualTo("WEBVTT\n\n")
        }
        preparer.stop()
        assertThat(preparer.pendingCaption(track.url)).isNull()
    }

    @Test
    fun receiverLoadActivatesDutchAndServesVttForBothSources() = runTest {
        val text = "WEBVTT\n\n00:00:10.000 --> 00:00:12.000\nTien\n"
        val preparer = CastSubtitlePreparer(
            loader = { text.toByteArray() }, server = server,
            converter = { bytes, _, _ -> String(bytes) },
            embeddedReader = { listOf(MatroskaCastSubtitles.Document(
                MatroskaCastSubtitles.Track(1L, "dut", null, "media3"), text
            )) }
        )
        for (local in listOf(false, true)) {
            val request = CastMediaRequest(
                url = if (local) "content://downloads/movie" else "https://example.test/movie.mp4",
                title = "Film", mimeType = "video/mp4", startPositionMs = 10000L,
                subtitleTracks = if (local) emptyList() else listOf(
                    CastSubtitleTrack("https://example.test/en.vtt", "text/vtt", "en"),
                    CastSubtitleTrack("https://example.test/nl.vtt", "text/vtt", "nl")
                ),
                trackPreferences = com.streamvault.feature.playback.api.CastTrackPreferences(
                    subtitlesEnabled = true, preferDutchSubtitles = true
                )
            )
            preparer.beginCast(request)
            val prepared = preparer.prepare(request)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.withTimeout(5000) {
                    while (preparer.pendingCaption(prepared.first().url)?.invoke() == false)
                        kotlinx.coroutines.delay(10)
                }
            }
            val receiver = request.copy(
                url = if (local) "http://127.0.0.1/movie.mp4" else request.url, subtitleTracks = prepared
            )
            val load = buildCastLoad(receiver, preparer, true).data
            val active = load.activeTrackIds!!.single()
            val track = load.mediaInfo!!.mediaTracks!!.single { it.id == active }
            assertThat(track.language).isEqualTo("nl")
            assertThat(load.currentTime).isEqualTo(10000L)
            assertThat(URL(track.contentId!!).readText()).isEqualTo(text)
            val retry = buildCastLoad(receiver, preparer, false).data
            assertThat(retry.activeTrackIds?.size ?: 0).isEqualTo(0)
            assertThat(retry.mediaInfo!!.mediaTracks!!.size).isEqualTo(prepared.size)
            preparer.stop()
        }
    }

    @After
    fun tearDown() = server.stop()

    @Test
    fun `serves published subtitles with CORS and forgets them on the next publish`() {
        val first = server.publish(listOf("WEBVTT\n\nfirst")).orEmpty().single()

        val connection = URL(first).openConnection() as HttpURLConnection
        assertThat(connection.responseCode).isEqualTo(200)
        assertThat(connection.getHeaderField("Access-Control-Allow-Origin")).isEqualTo("*")
        assertThat(connection.contentType).startsWith("text/vtt")
        assertThat(connection.inputStream.bufferedReader().readText()).isEqualTo("WEBVTT\n\nfirst")

        server.publish(listOf("WEBVTT\n\nsecond"))
        assertThat((URL(first).openConnection() as HttpURLConnection).responseCode).isEqualTo(404)
    }

    @Test
    fun `only published paths and read methods are answered`() {
        val url = server.publish(listOf("WEBVTT")).orEmpty().single()
        val path = URL(url).path
        assertThat(server.respondTo("GET", path).status).isEqualTo(200)
        assertThat(server.respondTo("HEAD", path).status).isEqualTo(200)
        assertThat(server.respondTo("OPTIONS", path).status).isEqualTo(204)
        assertThat(server.respondTo("POST", path).status).isEqualTo(405)
        assertThat(server.respondTo("GET", "/cast-subtitles/guess.vtt").status).isEqualTo(404)
        assertThat(server.respondTo("GET", "/").status).isEqualTo(404)
        // Paths are 128-bit random tokens.
        assertThat(path.removePrefix("/cast-subtitles/").removeSuffix(".vtt")).hasLength(32)
    }

    private class FakeBridge : CastBridgeSession {
        val asked = mutableListOf<String>()
        override val state: StateFlow<CastBridgeState> = MutableStateFlow(CastBridgeState.Ready)
        override val isLive = true
        override fun read(name: String): CastBridgeResource? {
            asked += name
            return when (name) {
                "index.m3u8" -> CastBridgeResource("#EXTM3U\n".toByteArray(), "application/vnd.apple.mpegurl")
                "live-0.m4s" -> CastBridgeResource(ByteArray(3000) { 7 }, "video/iso.segment")
                else -> null
            }
        }
        override fun stop() = Unit
    }

    @Test
    fun `serves a bridge session's playlist and segments under its token`() {
        val bridge = FakeBridge()
        val playlistUrl = server.publishBridge(bridge)!!
        assertThat(playlistUrl).endsWith("/index.m3u8")

        val playlist = URL(playlistUrl).openConnection() as HttpURLConnection
        assertThat(playlist.responseCode).isEqualTo(200)
        assertThat(playlist.contentType).isEqualTo("application/vnd.apple.mpegurl")
        assertThat(playlist.getHeaderField("Access-Control-Allow-Origin")).isEqualTo("*")
        val segment = URL(playlistUrl.replace("index.m3u8", "live-0.m4s")).openConnection() as HttpURLConnection
        assertThat(segment.inputStream.readBytes()).hasLength(3000)

        val base = URL(playlistUrl).path.removeSuffix("index.m3u8")
        assertThat(server.respondTo("GET", base + "missing.m4s").status).isEqualTo(404)
        assertThat(server.respondTo("GET", base + "../index.m3u8").status).isEqualTo(404)
        assertThat(server.respondTo("GET", "/cast-media/0123456789abcdef0123456789abcdef/index.m3u8").status).isEqualTo(404)
        assertThat(server.respondTo("HEAD", base + "live-0.m4s").body).isNull()
    }

    @Test
    fun `clearing subtitles keeps a running bridge served`() {
        val bridge = FakeBridge()
        val playlistUrl = server.publishBridge(bridge)!!
        server.publish(listOf("WEBVTT"))
        server.clearSubtitles()

        assertThat((URL(playlistUrl).openConnection() as HttpURLConnection).responseCode).isEqualTo(200)

        server.unpublishBridge(bridge)
        assertThat(server.respondTo("GET", URL(playlistUrl).path).status).isEqualTo(404)
    }

    @Test
    fun `publishing without a network address serves nothing`() {
        val offline = CastMediaServer { null }
        assertThat(offline.publish(listOf("WEBVTT"))).isNull()
        assertThat(offline.publish(emptyList())).isEmpty()
    }

    @Test
    fun `preparer serves converted copies and keeps the shown subtitle first`() = runTest {
        val loaded = java.util.Collections.synchronizedList(mutableListOf<String>()) // loads run in parallel
        val preparer = CastSubtitlePreparer(
            loader = { track -> loaded += track.url; track.url.toByteArray() },
            server = server,
            converter = { data, _, _ -> "WEBVTT\n\n" + String(data) }
        )
        val prepared = preparer.prepare(
            CastMediaRequest(url = "https://cdn.test/movie.mp4", title = "Test film", subtitleTracks = listOf(
                CastSubtitleTrack("https://cdn.test/fr.srt", "", "fr"),
                CastSubtitleTrack("file:///cache/en.srt", "", "en", selected = true),
                CastSubtitleTrack("https://cdn.test/fr.srt", "", "fr")
            ))
        )

        prepared.forEach { URL(it.url).readBytes() }
        assertThat(loaded).containsExactly("file:///cache/en.srt", "https://cdn.test/fr.srt")
        assertThat(prepared.map { it.language }).containsExactly("en", "fr").inOrder()
        assertThat(prepared.first().selected).isTrue()
        assertThat(prepared.all { it.url.startsWith("http://127.0.0.1:") && it.mimeType == CAST_MIME_VTT }).isTrue()
        val body = (URL(prepared.first().url).openConnection() as HttpURLConnection).inputStream.bufferedReader().readText()
        assertThat(body).isEqualTo("WEBVTT\n\nfile:///cache/en.srt")
    }

    @Test
    fun `unreadable captions return 404 independently of video`() = runTest {
        val preparer = CastSubtitlePreparer(
            loader = { track -> if (track.url.contains("missing")) null else ByteArray(1) },
            server = server,
            converter = { _, _, url -> if (url.orEmpty().contains("image")) null else "WEBVTT" }
        )
        val prepared = preparer.prepare(
            CastMediaRequest(url = "https://cdn.test/movie.mp4", title = "Test film", subtitleTracks = listOf(
                CastSubtitleTrack("https://cdn.test/missing.srt", ""),
                CastSubtitleTrack("https://cdn.test/image.sup", ""),
                CastSubtitleTrack("https://cdn.test/ok.srt", "", "de")
            ))
        )
        assertThat(prepared.map {
            (URL(it.url).openConnection() as HttpURLConnection).responseCode
        }).containsExactly(404, 404, 200).inOrder()
    }

    @Test
    fun `without a network address the preparer falls back to links the TV can fetch`() = runTest {
        val preparer = CastSubtitlePreparer(
            loader = { ByteArray(1) },
            server = CastMediaServer { null },
            converter = { _, _, _ -> "WEBVTT" }
        )
        val prepared = preparer.prepare(
            CastMediaRequest(url = "https://cdn.test/movie.mp4", title = "Test film", subtitleTracks = listOf(
                CastSubtitleTrack("https://cdn.test/a.vtt", "text/vtt"),
                CastSubtitleTrack("https://cdn.test/b.srt", ""),
                CastSubtitleTrack("https://cdn.test/c.vtt", "text/vtt", headers = mapOf("Referer" to "x")),
                CastSubtitleTrack("file:///cache/d.vtt", "text/vtt")
            ))
        )
        assertThat(prepared.map { it.url }).containsExactly("https://cdn.test/a.vtt")
    }

    @Test
    fun `local download remains accessible while subtitles are published or cleared`() {
        val bytes = ByteArray(24) { it.toByte() }
        val video = CastLocalVideo(bytes.size.toLong(), "video/mp4") { start, count, output, active ->
            if (active()) output.write(bytes, start.toInt(), count.toInt())
        }
        val url = server.publishLocalVideo(video)!!
        assertThat(URL(url).path.removePrefix("/cast-local/")).hasLength(32)
        val subtitle = server.publish(listOf("WEBVTT"))!!.single()
        val get = URL(url).openConnection() as HttpURLConnection
        get.setRequestProperty("Range", "bytes=5-9")
        assertThat(get.responseCode).isEqualTo(206)
        assertThat(get.getHeaderField("Content-Range")).isEqualTo("bytes 5-9/24")
        assertThat(get.getHeaderField("Accept-Ranges")).isEqualTo("bytes")
        assertThat(get.getHeaderField("Access-Control-Allow-Origin")).isEqualTo("*")
        assertThat(get.inputStream.readBytes().toList()).containsExactlyElementsIn(bytes.slice(5..9)).inOrder()
        val head = URL(url).openConnection() as HttpURLConnection
        head.requestMethod = "HEAD"
        assertThat(head.responseCode).isEqualTo(200)
        assertThat(head.getHeaderField("Content-Length")).isEqualTo("24")
        assertThat(head.contentType).isEqualTo("video/mp4")
        val suffix = URL(url).openConnection() as HttpURLConnection
        suffix.setRequestProperty("Range", "bytes=-4")
        assertThat(suffix.responseCode).isEqualTo(206)
        assertThat(suffix.inputStream.readBytes().toList()).containsExactlyElementsIn(bytes.takeLast(4)).inOrder()
        val invalid = URL(url).openConnection() as HttpURLConnection
        invalid.setRequestProperty("Range", "bytes=25-")
        assertThat(invalid.responseCode).isEqualTo(416)
        assertThat(invalid.getHeaderField("Content-Range")).isEqualTo("bytes */24")
        assertThat((URL(subtitle).openConnection() as HttpURLConnection).responseCode).isEqualTo(200)
        server.clearSubtitles()
        val full = URL(url).openConnection() as HttpURLConnection
        assertThat(full.inputStream.readBytes().toList()).containsExactlyElementsIn(bytes.toList()).inOrder()
        server.publish(listOf("WEBVTT"))
        server.clearLocalVideo()
        assertThat((URL(url).openConnection() as HttpURLConnection).responseCode).isEqualTo(404)
    }

    @Test
    fun `local download uses actual served address and MIME instead of provider URL`() {
        val request = CastMediaRequest(
            url = "content://downloads/movie",
            title = "Local test",
            startPositionMs = 12345,
            rewriteRequiredReason = com.streamvault.feature.playback.api.CastRewriteRequiredReason.LOCAL_URI
        )
        val served = localVideoCastRequest(request, "http://192.0.2.1:5000/cast-local/token", "video/mp4")
        assertThat(served.url).isEqualTo("http://192.0.2.1:5000/cast-local/token")
        assertThat(served.mimeType).isEqualTo("video/mp4")
        assertThat(served.requiresCastRewrite).isFalse()
        assertThat(served.startPositionMs).isEqualTo(12345L)
        assertThat(castLocalVideoMimeType("example.mkv", "application/octet-stream")).isEqualTo("video/x-matroska")
    }

    @Test
    fun `subtitle extraction failure does not discard sidecars or stop a downloaded video`() = runTest {
        val video = CastLocalVideo(8L, "video/mp4") { _, count, output, active ->
            if (active()) output.write(ByteArray(count.toInt()))
        }
        val url = server.publishLocalVideo(video)!!
        val preparer = CastSubtitlePreparer(
            loader = { ByteArray(1) },
            server = server,
            converter = { _, _, _ -> "WEBVTT" },
            embeddedReader = { throw IllegalStateException("Unreadable subtitle container") }
        )
        preparer.openMovie("content://downloads/movie")
        val prepared = preparer.prepare(
            CastMediaRequest(
                url = "content://downloads/movie",
                title = "Local test",
                subtitleTracks = listOf(CastSubtitleTrack("file:///cache/nl.srt", "", "nl"))
            )
        )
        assertThat(prepared).hasSize(1)
        assertThat((URL(url).openConnection() as HttpURLConnection).inputStream.readBytes()).hasLength(8)
    }
}
