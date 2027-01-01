package com.streamvault.feature.catalog.presentation.dashboard

import com.google.common.truth.Truth.assertThat
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING_MOVIES
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING_SERIES
import com.streamvault.domain.model.AppHomeDashboardShelf.RECENT_CHANNELS
import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.PlaybackHistory
import org.junit.Test

class DashboardResumeRowsTest {
    private val film = PlaybackHistory(
        id = 1L, contentId = 34L, contentType = ContentType.MOVIE, providerId = 2L,
        title = "A film", streamUrl = "https://example.test/film", resumePositionMs = 45000L,
        totalDurationMs = 90000L, lastWatchedAt = 10L
    )
    private val episode = film.copy(id = 2L, contentType = ContentType.SERIES_EPISODE, episodeNumber = 5)
    private val local = episode.copy(id = -1L, providerId = -1L, streamUrl = "content://episode", lastWatchedAt = 20L)
    private val vod = film.copy(id = 3L, contentType = ContentType.VOD, lastWatchedAt = 12L)
    private val state = DashboardUiState(
        continueWatching = listOf(vod, episode, film),
        continueWatchingMovies = listOf(film),
        continueWatchingSeriesItems = listOf(episode)
    )

    @Test
    fun mixedAndDedicatedShelvesShowEachGroupAndProgressOnce() {
        val rows = DashboardResumeRows(
            state, listOf(local),
            listOf(RECENT_CHANNELS, CONTINUE_WATCHING, CONTINUE_WATCHING_MOVIES, CONTINUE_WATCHING_SERIES)
        )
        assertThat(rows.home).containsExactly(CONTINUE_WATCHING_MOVIES, CONTINUE_WATCHING_SERIES).inOrder()
        assertThat(rows.all).containsExactly(RECENT_CHANNELS, CONTINUE_WATCHING_MOVIES, CONTINUE_WATCHING_SERIES).inOrder()
        for (onHome in listOf(true, false)) {
            assertThat(rows.items(CONTINUE_WATCHING_MOVIES, onHome)).containsExactly(vod, film).inOrder()
            assertThat(rows.items(CONTINUE_WATCHING_SERIES, onHome)).containsExactly(local, episode).inOrder()
        }
    }

    @Test
    fun hiddenOnlineRowsStayHiddenOnAllAndLocalResumeRemainsAvailable() {
        val rows = DashboardResumeRows(state, listOf(local), listOf(RECENT_CHANNELS))
        assertThat(rows.all).containsExactly(CONTINUE_WATCHING_SERIES, RECENT_CHANNELS).inOrder()
        assertThat(rows.items(CONTINUE_WATCHING_SERIES, onHome = false)).containsExactly(local)
        assertThat(rows.items(CONTINUE_WATCHING_SERIES, onHome = true)).containsExactly(local, episode)
    }

    @Test
    fun noEmptyHeadersOrLiveChannelsWhenTheScopedHistoryIsStillLoading() {
        val live = film.copy(id = 4L, contentType = ContentType.LIVE)
        val rows = DashboardResumeRows(
            DashboardUiState(continueWatching = listOf(live, episode)), emptyList(), listOf(CONTINUE_WATCHING)
        )
        assertThat(rows.home).containsExactly(CONTINUE_WATCHING_SERIES)
        assertThat(rows.all).containsExactly(CONTINUE_WATCHING_SERIES)
        assertThat(rows.items(CONTINUE_WATCHING_SERIES, onHome = true)).containsExactly(episode)
        assertThat(DashboardResumeRows(DashboardUiState(), emptyList(), emptyList()).home).isEmpty()
    }
}
