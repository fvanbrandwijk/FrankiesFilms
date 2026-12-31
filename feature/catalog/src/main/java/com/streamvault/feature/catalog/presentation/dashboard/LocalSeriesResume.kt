package com.streamvault.feature.catalog.presentation.dashboard

import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadItem
import com.streamvault.domain.model.DownloadStatus
import com.streamvault.domain.model.IMPORTED_LOCAL_PLAYBACK_ID
import com.streamvault.domain.model.PlaybackHistory
import com.streamvault.domain.model.isImportedFile
import com.streamvault.domain.util.isPlaybackComplete
import java.util.Locale

internal data class LocalSeriesProgress(val position: Long, val duration: Long, val updatedAt: Long)

internal fun buildLocalSeriesResume(
    downloads: List<DownloadItem>,
    progress: (String) -> LocalSeriesProgress
): List<PlaybackHistory> = downloads.asSequence()
    .filter {
        it.isImportedFile && it.status == DownloadStatus.COMPLETED &&
            it.contentType == DownloadContentType.SERIES_EPISODE
    }
    .mapNotNull { item ->
        val uri = item.outputUri?.takeIf { it.startsWith("content://") } ?: return@mapNotNull null
        val saved = progress(uri)
        if (saved.position <= 0L || saved.duration <= 0L) return@mapNotNull null
        PlaybackHistory(
            contentId = IMPORTED_LOCAL_PLAYBACK_ID,
            contentType = ContentType.SERIES_EPISODE,
            providerId = -1L,
            title = item.seriesName ?: item.contentName,
            posterUrl = item.posterUrl,
            streamUrl = uri,
            resumePositionMs = saved.position.coerceAtMost(saved.duration),
            totalDurationMs = saved.duration,
            lastWatchedAt = saved.updatedAt.coerceAtLeast(0L),
            seasonNumber = item.seasonNumber,
            episodeNumber = item.episodeNumber
        )
    }
    .sortedWith(compareByDescending<PlaybackHistory> { it.lastWatchedAt }
        .thenByDescending { it.seasonNumber }.thenByDescending { it.episodeNumber })
    .distinctBy { it.title.lowercase(Locale.ROOT) }
    .filterNot { isPlaybackComplete(it.resumePositionMs, it.totalDurationMs) }
    .take(12)
    .mapIndexed { index, history -> history.copy(id = -(index + 1L)) }
    .toList()
