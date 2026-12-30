package com.streamvault.domain.model

/**
 * Status of a download item in the download lifecycle.
 */
enum class DownloadStatus {
    PENDING,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Type of content being downloaded.
 */
enum class DownloadContentType {
    MOVIE,
    SERIES_EPISODE
}

/** Identifies how the download worker should resolve the persisted stream URL. */
enum class DownloadSourceType {
    PROVIDER,
    DIRECT_URL,
    TORRENT_MAGNET
}

/**
 * Represents a single download item with its current state and metadata.
 */
data class DownloadItem(
    val id: String,
    val providerId: Long,
    val contentType: DownloadContentType,
    val contentId: Long,
    val contentName: String,
    val streamUrl: String,
    val sourceStreamUrl: String? = null,
    val sourceStreamId: Long? = null,
    val containerExtension: String? = null,
    val posterUrl: String? = null,
    val outputUri: String? = null,
    val outputDisplayPath: String? = null,
    val status: DownloadStatus = DownloadStatus.PENDING,
    val bytesWritten: Long = 0L,
    val totalBytes: Long? = null,
    val supportsResume: Boolean = false,
    val retryCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val failureReason: String? = null,
    val seriesId: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val sourceType: DownloadSourceType = DownloadSourceType.PROVIDER,
    /** Name of the series an episode belongs to; the Downloads screen groups episodes by it. */
    val seriesName: String? = null
) {
    init {
        require(id.isNotBlank()) { "id must not be blank" }
        require(bytesWritten >= 0) { "bytesWritten must be non-negative" }
        require(retryCount >= 0) { "retryCount must be non-negative" }
    }
}

/**
 * Request to enqueue a new download.
 */
data class DownloadRequest(
    val providerId: Long,
    val contentType: DownloadContentType,
    val contentId: Long,
    val contentName: String,
    val streamUrl: String,
    val sourceStreamUrl: String? = null,
    val sourceStreamId: Long? = null,
    val containerExtension: String? = null,
    val posterUrl: String? = null,
    val seriesId: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val sourceType: DownloadSourceType = DownloadSourceType.PROVIDER,
    val requestHeaders: Map<String, String> = emptyMap(),
    val seriesName: String? = null
)

/**
 * Configuration for download storage output.
 */
data class DownloadStorageConfig(
    val treeUri: String? = null,
    val displayName: String? = null,
    val outputDirectory: String? = null,
    val availableBytes: Long? = null,
    val isWritable: Boolean = false
)


/** Imported files are references to user-owned files, never files managed by the transfer queue. */
const val IMPORTED_DOWNLOAD_PREFIX = "local-import:"
const val IMPORTED_LOCAL_PLAYBACK_ID = -2L
const val LOCAL_DOWNLOAD_PROGRESS_PREFS = "local_download_watch_progress"

val DownloadItem.isImportedFile: Boolean get() = id.startsWith(IMPORTED_DOWNLOAD_PREFIX)

data class ExistingVideoName(
    val title: String,
    val extension: String,
    val seriesName: String? = null,
    val season: Int? = null,
    val episode: Int? = null
)

/** Only recognize real video extensions, not sidecars, partial transfers or hidden files. */
fun existingVideoName(filename: String): ExistingVideoName? {
    if (filename.startsWith(".")) return null
    val extension = filename.substringAfterLast('.', "").lowercase()
    if (extension !in setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mpg", "mpeg", "wmv", "3gp")) return null
    val title = filename.substringBeforeLast('.').trim().takeIf { it.isNotEmpty() } ?: return null
    val match = Regex("""(?i)(?<![A-Z0-9])S(\d{1,3})[ ._-]*E(\d{1,4})(?![A-Z0-9])""").find(title)
        ?: Regex("""(?i)(?<![A-Z0-9])(\d{1,3})x(\d{1,4})(?![A-Z0-9])""").find(title)
    val series = match?.let { title.substring(0, it.range.first).trimEnd(' ', '-', '.', '_').takeIf(String::isNotBlank) }
    return ExistingVideoName(title, extension, series,
        match?.groupValues?.get(1)?.toIntOrNull(), match?.groupValues?.get(2)?.toIntOrNull())
}

/** Position is stored separately from network/provider history and keyed by the SAF document URI. */
fun localDownloadProgressFraction(positionMs: Long, durationMs: Long): Float =
    if (durationMs <= 0L) 0f else (positionMs.toDouble() / durationMs).coerceIn(0.0, 1.0).toFloat()
