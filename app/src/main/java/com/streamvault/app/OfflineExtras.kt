package com.streamvault.app

import android.content.Context
import com.streamvault.domain.model.*
import com.streamvault.domain.model.Result
import com.streamvault.domain.repository.*
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class OfflineExtras @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadManager,
    private val subtitles: ExternalSubtitleRepository,
    private val movies: MovieRepository,
    private val captions: com.streamvault.feature.playback.cast.CastSubtitlePreparer,
    private val series: SeriesRepository
) {
    private val prefs = context.getSharedPreferences("frank_offline", 0)

    suspend fun start() = supervisorScope {
        launch(Dispatchers.IO) {
            val visited = mutableSetOf<String>()
            downloads.observeAllDownloads().conflate().collect { rows ->
                val completed = rows.filter { it.status == DownloadStatus.COMPLETED }
                    .mapNotNull { it.outputUri }.toSet()
                visited.retainAll(completed)
                for (uri in completed) {
                    if (visited.add(uri)) captions.indexDownload(uri)
                }
            }
        }
        val since = prefs.getLong("since", System.currentTimeMillis())
        prefs.edit().putLong("since", since).apply()
        launch {
            downloads.observeStorageState().map { it.availableBytes?.let { n -> n < 10_000_000_000L } == true }
                .distinctUntilChanged().collect { low ->
                    if (low) withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Downloadopslag bijna vol • minder dan 10 GB vrij", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
        }
        downloads.observeAllDownloads().map { rows ->
            rows.filter { !it.isImportedFile && it.status == DownloadStatus.COMPLETED && (it.completedAt ?: 0L) >= since }
        }.distinctUntilChanged().conflate().collect { rows ->
            for (row in rows) {
                val uri = row.outputUri ?: continue
                if (prefs.contains("done:" + row.id)) continue
                try {
                    val id = findSubtitle(row)
                    prefs.edit().putBoolean("done:" + row.id, true).apply {
                        if (id != null) putString(uri, id)
                    }.apply()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* A failed lookup must never interrupt the video queue. */ }
            }
        }
    }

    private suspend fun findSubtitle(row: DownloadItem): String? {
        val episode = row.contentType == DownloadContentType.SERIES_EPISODE
        val movie = if (!episode) movies.getMovie(row.contentId) else null
        val show = if (episode) row.seriesId?.let { series.getSeriesById(it) } else null
        val title = (movie?.name ?: show?.name ?: row.contentName.substringBefore(" - S0"))
            .substringAfterLast('┃').trim().ifBlank { row.contentName }
            .replace(Regex("""(?i)\s*\[(?:DOLBY|HDR|4K|FHD|HD|UHD)\]"""), "").trim()
        val results = subtitles.search(
            if (episode) ContentType.SERIES_EPISODE else ContentType.MOVIE,
            title, movie?.year?.toIntOrNull(), movie?.tmdbId, show?.tmdbId,
            row.seasonNumber, row.episodeNumber, "nl"
        )
        val pick = (results as? Result.Success)?.data?.filter { it.language == "nl" || it.language == "dut" }
            ?.maxByOrNull { it.downloadCount } ?: return null
        return if (subtitles.downloadToCache(pick) is Result.Success) pick.downloadId else null
    }
}
