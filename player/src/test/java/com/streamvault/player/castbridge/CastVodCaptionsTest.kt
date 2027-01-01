package com.streamvault.player.castbridge

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CastVodCaptionsTest {
    private val track = CastVodCaptions(3_601_500_000L, 6_000_000L, "nl")
    private fun read(name: String) = checkNotNull(track.read(name)).body.decodeToString()

    @Test fun playlistReferencesVideoAndSubtitleSegmentsOnSameGrid() {
        val master = read("index.m3u8")
        assertThat(master).contains("video.m3u8")
        assertThat(master).contains("LANGUAGE=\"nl\",URI=\"text.m3u8\"")
        assertThat(master).contains("SUBTITLES=\"text\"")
        val text = read("text.m3u8")
        assertThat(text).doesNotContain("EXT-X-MAP")
        assertThat(text).contains("#EXTINF:1.500,\nvod-600.vtt\n#EXT-X-ENDLIST")
        assertThat(track.read("vod-601.vtt")).isNull()
    }

    @Test fun resumeCrossSegmentAndSeekBackKeepMovieTimes() {
        track.seek(1_800_000_000L)
        track.cue(1_805_250_000L, "Jan & Piet")
        track.cue(1_807_750_000L, "")
        track.advance(1_812_000_000L)
        assertThat(read("vod-300.vtt")).contains("00:30:05.250 --> 00:30:06.000\nJan &amp; Piet")
        assertThat(read("vod-301.vtt")).contains("00:30:06.000 --> 00:30:07.750\nJan &amp; Piet")
        track.seek(12_000_000L)
        track.cue(12_500_000L, "Terug")
        track.cue(13_000_000L, "")
        track.advance(18_000_000L)
        assertThat(read("vod-2.vtt")).contains("00:00:12.500 --> 00:00:13.000\nTerug")
        assertThat(read("vod-2.vtt")).doesNotContain("Jan")
    }

    @Test fun silentSegmentAndStop() {
        track.advance(6_000_000L)
        assertThat(read("vod-0.vtt")).startsWith("WEBVTT\nX-TIMESTAMP-MAP")
        assertThat(read("vod-0.vtt")).doesNotContain("-->")
        track.close()
        assertThat(track.read("vod-1.vtt")).isNull()
    }
}
