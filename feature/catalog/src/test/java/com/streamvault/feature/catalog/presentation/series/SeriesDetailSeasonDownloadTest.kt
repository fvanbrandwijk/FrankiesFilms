package com.streamvault.feature.catalog.presentation.series

import com.google.common.truth.Truth.assertThat
import com.streamvault.domain.model.*
import org.junit.Test

class SeriesDetailSeasonDownloadTest {
    private val episode = Episode(id = 3, title = "Pilot", episodeNumber = 1, seasonNumber = 2, seriesId = 5, providerId = 7)
    private val row = DownloadItem(id = "a", providerId = 7, contentType = DownloadContentType.SERIES_EPISODE,
        contentId = 3, contentName = "Pilot", streamUrl = "", seriesId = 5, seasonNumber = 2, episodeNumber = 1)

    @Test fun queuedPausedAndCompleteAreSkipped() {
        for (status in DownloadStatus.values()) {
            assertThat(row.copy(status = status).matchesActiveEpisode(episode, 5))
                .isEqualTo(status !in listOf(DownloadStatus.CANCELLED, DownloadStatus.FAILED))
        }
    }

    @Test fun matchBySeasonAndEpisodeOnlyWithinSameSeriesAndProvider() {
        val alternate = row.copy(contentId = 90)
        assertThat(alternate.matchesActiveEpisode(episode, 5)).isTrue()
        assertThat(alternate.copy(providerId = 9).matchesActiveEpisode(episode, 5)).isFalse()
        assertThat(alternate.copy(seriesId = 99).matchesActiveEpisode(episode, 5)).isFalse()
        assertThat(alternate.copy(seasonNumber = 1).matchesActiveEpisode(episode, 5)).isFalse()
        assertThat(row.copy(contentType = DownloadContentType.MOVIE).matchesActiveEpisode(episode, 5)).isFalse()
    }
}
