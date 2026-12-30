package com.streamvault.feature.playback.player

import com.streamvault.domain.repository.DownloadManager
import com.streamvault.player.PlaybackState
import javax.inject.Inject
import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadItem
import com.streamvault.domain.model.DownloadStatus
import com.streamvault.domain.model.Episode

/**
 * Tells the download queue when the in-app player plays, for "Pause downloads while playing"
 * (the download manager checks the setting). Playing starts the hold; a pause or a rebuffer keeps
 * it, so downloads do not restart on every stall; stopping, ending, an error, or leaving the
 * player ([release]) always lets the downloads resume.
 */
class PlayerDownloadPlaybackGate @Inject constructor(
    internal val downloadManager: DownloadManager
) {
    private var holding = false

    fun onPlayerState(isPlaying: Boolean, state: PlaybackState) {
        val next = playbackHoldsDownloads(isPlaying = isPlaying, state = state, currentlyHolding = holding)
        if (next == holding) return
        holding = next
        if (next) downloadManager.onPlaybackStarted() else downloadManager.onPlaybackStopped()
    }

    fun release() {
        if (!holding) return
        holding = false
        downloadManager.onPlaybackStopped()
    }
}

internal fun playbackHoldsDownloads(isPlaying: Boolean, state: PlaybackState, currentlyHolding: Boolean): Boolean = when {
    isPlaying -> true
    state == PlaybackState.IDLE || state == PlaybackState.ENDED || state == PlaybackState.ERROR -> false
    else -> currentlyHolding
}

internal fun DownloadItem.asLocalEpisode(): Episode? {
    if (contentType != DownloadContentType.SERIES_EPISODE ||
        status != DownloadStatus.COMPLETED || outputUri.isNullOrBlank()) return null
    return Episode(
        id = contentId, title = contentName, episodeNumber = episodeNumber ?: return null,
        seasonNumber = seasonNumber ?: return null, streamUrl = outputUri.orEmpty(),
        coverUrl = posterUrl, providerId = providerId, seriesId = seriesId ?: return null
    )
}

internal fun DownloadItem.nextLocalEpisode(rows: List<DownloadItem>): Episode? {
    val current = asLocalEpisode() ?: return null
    return rows.asSequence().mapNotNull { it.asLocalEpisode() }.firstOrNull {
        it.providerId == providerId && it.seriesId == seriesId && it.seasonNumber == current.seasonNumber &&
            it.episodeNumber == current.episodeNumber + 1
    }
}
