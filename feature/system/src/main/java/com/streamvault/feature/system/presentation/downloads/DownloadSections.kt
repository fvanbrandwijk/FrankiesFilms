package com.streamvault.feature.system.presentation.downloads

import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadItem

/** Two virtual folders; the selected video files themselves never move. */
internal enum class DownloadFolder { MOVIES, SERIES }

internal fun downloadsInFolder(downloads: List<DownloadItem>, folder: DownloadFolder): List<DownloadItem> =
    downloads.filter {
        if (folder == DownloadFolder.MOVIES) it.contentType == DownloadContentType.MOVIE
        else it.contentType == DownloadContentType.SERIES_EPISODE
    }

internal fun defaultDownloadFolder(downloads: List<DownloadItem>): DownloadFolder =
    if (downloads.none { it.contentType == DownloadContentType.MOVIE } &&
        downloads.any { it.contentType == DownloadContentType.SERIES_EPISODE }) DownloadFolder.SERIES
    else DownloadFolder.MOVIES

/** A headed block of the Downloads screen. */
internal sealed interface DownloadSection {
    val key: String
    val items: List<DownloadItem>

    data class Series(val name: String, override val items: List<DownloadItem>) : DownloadSection {
        override val key: String get() = "series:${name.lowercase()}"
    }

    /** Episodes saved without a series name. */
    data class OtherEpisodes(override val items: List<DownloadItem>) : DownloadSection {
        override val key: String get() = "other-episodes"
    }

    data class Movies(override val items: List<DownloadItem>) : DownloadSection {
        override val key: String get() = "movies"
    }
}

/**
 * One section per series, then episodes with no series name, then movies. [downloads] arrive newest
 * first, so the series downloaded to most recently comes first and movies stay newest first.
 * Episodes are listed in watching order.
 */
internal fun groupDownloads(downloads: List<DownloadItem>): List<DownloadSection> {
    val (episodes, movies) = downloads.partition { it.contentType == DownloadContentType.SERIES_EPISODE }
    val (named, unnamed) = episodes.partition { downloadSeriesDisplayName(it.seriesName).isNotBlank() }
    val series = named
        .groupBy { downloadSeriesDisplayName(it.seriesName).lowercase() }
        .values
        .map { items -> DownloadSection.Series(downloadSeriesDisplayName(items.first().seriesName), items.inWatchingOrder()) }

    return buildList {
        addAll(series)
        if (unnamed.isNotEmpty()) add(DownloadSection.OtherEpisodes(unnamed.inWatchingOrder()))
        if (movies.isNotEmpty()) add(DownloadSection.Movies(movies))
    }
}

private fun List<DownloadItem>.inWatchingOrder(): List<DownloadItem> = sortedWith(
    compareBy<DownloadItem> { it.seasonNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeNumber ?: Int.MAX_VALUE }
        .thenBy { it.createdAt }
)

/** Language tags in imported filenames are presentation metadata, not part of the series title. */
private fun downloadSeriesDisplayName(raw: String?): String =
    raw.orEmpty().trim().replace(Regex("""^\|\s*[A-Za-z]{2,3}\s*\|\s*"""), "").trim()

/** One tappable row per series; episodes remain in playback order inside the row. */
internal data class DownloadSeriesFolder(
    val key: String,
    val name: String?,
    val items: List<DownloadItem>,
    val posterUrl: String?
)

internal fun downloadSeriesFolders(downloads: List<DownloadItem>): List<DownloadSeriesFolder> {
    val sections = groupDownloads(downloads)
    val named = sections.filterIsInstance<DownloadSection.Series>()
        .sortedBy { it.name.lowercase() }
        .map { section ->
            DownloadSeriesFolder(section.key, section.name, section.items,
                section.items.firstNotNullOfOrNull { it.posterUrl?.takeIf(String::isNotBlank) })
        }
    val unnamed = sections.filterIsInstance<DownloadSection.OtherEpisodes>()
        .map { DownloadSeriesFolder(it.key, null, it.items,
            it.items.firstNotNullOfOrNull { item -> item.posterUrl?.takeIf(String::isNotBlank) }) }
    return named + unnamed
}
