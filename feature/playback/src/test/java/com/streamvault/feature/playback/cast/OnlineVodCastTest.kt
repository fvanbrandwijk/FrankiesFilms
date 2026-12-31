package com.streamvault.feature.playback.cast

import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.common.truth.Truth.assertThat
import com.streamvault.feature.playback.api.CastHlsSegmentFormat
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.api.CastRewriteRequiredReason
import com.streamvault.feature.playback.api.CastSubtitleTrack
import com.streamvault.feature.playback.api.CastTrackPreferences
import com.streamvault.feature.playback.api.CastUrlRewriter
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OnlineVodCastTest {
    private val movie = CastMediaRequest(
        url = "https://example.test/movie.mp4",
        title = "Movie",
        subtitle = "Drama",
        mimeType = "video/*",
        startPositionMs = 582_000L
    )

    private fun rewriteTo(url: String?) = object : CastUrlRewriter {
        override suspend fun rewrite(request: CastMediaRequest) = url
    }

    @Test
    fun onlineMovieAndHlsEpisodeUseOriginalReceiverLoadEvenWhenPhoneHasSidecars() = runTest {
        val episode = movie.copy(
            url = "https://example.test/episode.m3u8",
            mimeType = CastMediaRequestFactory.MIME_HLS,
            hlsSegmentFormat = CastHlsSegmentFormat.FMP4,
            subtitleTracks = listOf(CastSubtitleTrack("file:///tablet/nl.srt", "text/srt", "nl", selected = true)),
            trackPreferences = CastTrackPreferences(subtitlesEnabled = true, preferDutchSubtitles = true)
        )
        for (source in listOf(movie, episode)) {
            val resolved = requireNotNull(resolveOnlineVod(source, rewriteTo(source.url)))
            val load = buildOnlineVodLoad(resolved)
            val info = requireNotNull(load.data.mediaInfo)
            assertThat(info.contentId).isEqualTo(source.url)
            assertThat(info.contentType).isEqualTo(source.mimeType)
            assertThat(info.streamType).isEqualTo(MediaInfo.STREAM_TYPE_BUFFERED)
            assertThat(info.metadata?.getString(MediaMetadata.KEY_TITLE)).isEqualTo(source.title)
            assertThat(info.metadata?.getString(MediaMetadata.KEY_SUBTITLE)).isEqualTo(source.subtitle)
            assertThat(load.data.currentTime).isEqualTo(source.startPositionMs)
            assertThat(load.data.autoplay).isTrue()
            assertThat(info.mediaTracks.orEmpty()).isEmpty()
            assertThat(load.data.activeTrackIds?.size ?: 0).isEqualTo(0)
            assertThat(load.captionReady).isNull()
        }
    }

    @Test
    fun privateStreamsStillRequireAReceiverSafeUrl() = runTest {
        val restricted = movie.copy(rewriteRequiredReason = CastRewriteRequiredReason.CUSTOM_HEADERS)
        for (url in listOf(null, "", "  " + movie.url, "file:///local.mp4")) {
            assertThat(resolveOnlineVod(restricted, rewriteTo(url))).isNull()
        }
        val safe = "https://relay.test/movie.mp4"
        val resolved = requireNotNull(resolveOnlineVod(restricted, rewriteTo(safe)))
        assertThat(buildOnlineVodLoad(resolved).data.mediaInfo?.contentId).isEqualTo(safe)
    }

    @Test
    fun localDownloadsAndLiveTvStayOnTheirOwnPath() = runTest {
        for (other in listOf(movie.copy(isLive = true), movie.copy(url = "content://sd/movie"),
            movie.copy(url = "file:///movie.mp4"))) {
            assertThat(other.isOnlineVod).isFalse()
            assertThat(resolveOnlineVod(other, rewriteTo(movie.url))).isNull()
        }
    }

    @Test
    fun receiverAudioFallbackKeepsCaptionsAndRespectsAnExistingAudioChoice() {
        assertThat(defaultAudioSelection(emptyList(), longArrayOf(10))).isNull()
        assertThat(defaultAudioSelection(listOf(1L, 2L), longArrayOf(10, 2))).isNull()
        assertThat(defaultAudioSelection(listOf(1L, 2L), longArrayOf(10))?.toList())
            .containsExactly(10L, 1L).inOrder()
    }
}
