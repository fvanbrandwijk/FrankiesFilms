package com.streamvault.feature.playback.cast

import com.google.common.truth.Truth.assertThat
import com.streamvault.domain.model.CastAudioConversionPreference
import com.streamvault.feature.playback.api.CastHlsSegmentFormat
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.player.applyPhoneTrackState
import com.streamvault.player.HlsSegmentContainer
import com.streamvault.player.PlayerExternalSubtitle
import com.streamvault.player.PlayerTrack
import com.streamvault.player.SubtitleTrackSource
import com.streamvault.player.SubtitleWebVttConverter
import com.streamvault.player.TrackType
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Uses real subtitle conversion and loopback HTTP. Receiver track reports are simulated. */
@RunWith(RobolectricTestRunner::class)
class OnlineVodCastTest {
    private val server = CastMediaServer { "127.0.0.1" }
    private val movie = CastMediaRequest(
        url = "https://example.test/movie.m3u8",
        title = "Film",
        mimeType = CastMediaRequestFactory.MIME_HLS,
        startPositionMs = 1_800_000L
    )
    private val receiverTracks = listOf(
        CastReceiverTrack(1, CastReceiverTrackType.VIDEO, null),
        CastReceiverTrack(2, CastReceiverTrackType.AUDIO, "fr"),
        CastReceiverTrack(3, CastReceiverTrackType.AUDIO, "eng"),
        CastReceiverTrack(4, CastReceiverTrackType.TEXT, "en"),
        CastReceiverTrack(5, CastReceiverTrackType.TEXT, "dut")
    )

    @After
    fun tearDown() = server.stop()

    private fun tabletRequest(source: SubtitleTrackSource?, external: PlayerExternalSubtitle? = null) =
        applyPhoneTrackState(
            request = movie,
            audioTracks = listOf(
                PlayerTrack(id = "audio", name = "English", language = "en", type = TrackType.AUDIO, isSelected = true)
            ),
            subtitleTracks = listOfNotNull(source?.let {
                PlayerTrack(
                    id = "text", name = "Nederlands", language = "nl", type = TrackType.TEXT,
                    isSelected = true, subtitleSource = it
                )
            }),
            externalSubtitle = external,
            hlsSegmentContainer = HlsSegmentContainer.FMP4
        )

    @Test
    fun selectedDutchFileIsServedAtOriginalMovieTimeAndKeepsEnglishAudio() = runTest {
        val external = PlayerExternalSubtitle(
            uri = "file:///cache/movie.nl.srt", language = "nl", label = "Nederlands",
            source = SubtitleTrackSource.ONLINE
        )
        val request = tabletRequest(SubtitleTrackSource.ONLINE, external)
        val direct = requireNotNull(resolveCastRequest(request, movie.url))
        assertThat(direct.url).isEqualTo(movie.url)
        assertThat(direct.startPositionMs).isEqualTo(1_800_000L)
        assertThat(direct.hlsSegmentFormat).isEqualTo(CastHlsSegmentFormat.FMP4)

        val preparer = CastSubtitlePreparer(
            loader = { track ->
                assertThat(track.url).isEqualTo(external.uri)
                "1\n00:30:01,250 --> 00:30:03,750\nWe zijn er.\n".toByteArray()
            },
            server = server,
            converter = SubtitleWebVttConverter::toWebVtt
        )
        val prepared = preparer.prepare(direct.subtitleTracks)
        val track = castableSubtitleTracks(prepared, direct.trackPreferences).single()
        assertThat(track.selected).isTrue()
        assertThat(track.language).isEqualTo("nl")
        assertThat(track.mimeType).isEqualTo("text/vtt")
        assertThat(track.url).startsWith("http://127.0.0.1:")
        val connection = URL(track.url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            assertThat(connection.responseCode).isEqualTo(200)
            assertThat(connection.getHeaderField("Access-Control-Allow-Origin")).isEqualTo("*")
            val vtt = connection.inputStream.bufferedReader().use { it.readText() }
            assertThat(vtt).startsWith("WEBVTT")
            assertThat(vtt).contains("00:30:01.250 --> 00:30:03.750\nWe zijn er.")
        } finally {
            connection.disconnect()
        }
        val textId = sideloadedSubtitleTrackId(0)
        val selection = chooseCastActiveTrackIds(
            tracks = receiverTracks + CastReceiverTrack(textId, CastReceiverTrackType.TEXT, track.language),
            activeTrackIds = listOf(1L, 2L, 4L),
            preferences = direct.trackPreferences,
            selectedSideloadedTrackId = textId
        )
        assertThat(selection).containsExactly(1L, 3L, textId)
    }

    @Test
    fun embeddedDutchMatchesTheTabletAndPreservesVideoAndEnglishAudio() {
        val request = tabletRequest(SubtitleTrackSource.PROVIDER)
        assertThat(request.subtitleTracks).isEmpty()
        val selection = chooseCastActiveTrackIds(
            tracks = receiverTracks,
            activeTrackIds = listOf(1L, 2L, 4L),
            preferences = request.trackPreferences,
            selectedSideloadedTrackId = null
        )
        assertThat(selection).containsExactly(1L, 3L, 5L)
    }

    @Test
    fun movieWithoutSubtitlesNeedsNoFileAndKeepsAudio() = runTest {
        val request = tabletRequest(null)
        val preparer = CastSubtitlePreparer(
            loader = { error("No subtitle file should be loaded") },
            server = server,
            converter = SubtitleWebVttConverter::toWebVtt
        )
        assertThat(preparer.prepare(request.subtitleTracks)).isEmpty()
        assertThat(request.trackPreferences.subtitlesEnabled).isFalse()
        val selection = chooseCastActiveTrackIds(
            tracks = receiverTracks.filterNot { it.type == CastReceiverTrackType.TEXT },
            activeTrackIds = listOf(1L, 2L),
            preferences = request.trackPreferences,
            selectedSideloadedTrackId = null
        )
        assertThat(selection).containsExactly(1L, 3L)
    }

    @Test
    fun aacStaysDirectAndAc3HonoursConversionPreference() {
        fun convert(audio: String, preference: CastAudioConversionPreference) = shouldConvertCastAudio(
            preference = preference,
            audioMimeType = audio,
            videoMimeType = "video/avc",
            isLive = movie.isLive,
            vodDurationMs = 3_600_000L,
            previousCastConverted = false
        )
        assertThat(convert("audio/mp4a-latm", CastAudioConversionPreference.CONVERT_UNSUPPORTED)).isFalse()
        assertThat(convert("audio/ac3", CastAudioConversionPreference.CONVERT_UNSUPPORTED)).isTrue()
        assertThat(convert("audio/ac3", CastAudioConversionPreference.KEEP_DOLBY)).isFalse()
        assertThat(convert("audio/ac3", CastAudioConversionPreference.OFF)).isFalse()
    }
}
