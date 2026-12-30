package com.streamvault.feature.system.presentation.downloads

import com.streamvault.domain.util.runSuspendCatching
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamvault.feature.system.R
import com.streamvault.core.navigation.AppDestination
import com.streamvault.core.navigation.PlayerNavigationRequest
import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadStatus
import com.streamvault.domain.model.PlaybackWatchedStatus
import com.streamvault.domain.model.DownloadItem
import com.streamvault.domain.model.DownloadSourceType
import com.streamvault.domain.model.IMPORTED_LOCAL_PLAYBACK_ID
import com.streamvault.domain.model.LOCAL_DOWNLOAD_PROGRESS_PREFS
import com.streamvault.domain.model.isImportedFile
import com.streamvault.domain.model.localDownloadProgressFraction
import com.streamvault.domain.model.Result
import com.streamvault.domain.model.TorrentCacheClearResult
import com.streamvault.domain.repository.DownloadManager
import com.streamvault.domain.repository.PlaybackHistoryRepository
import com.streamvault.domain.manager.TorrentCacheManager
import com.streamvault.feature.system.api.SystemDownloadServiceStarter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * ViewModel for the Downloads screen.
 *
 * Manages download state, playback requests, deletion, and storage folder configuration.
 */
@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val downloadManager: DownloadManager,
    private val torrentCacheManager: TorrentCacheManager,
    @param:ApplicationContext private val application: Context,
    private val downloadServiceStarter: SystemDownloadServiceStarter,
    private val playbackHistoryRepository: PlaybackHistoryRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val watchProgressRefresh = MutableStateFlow(0L)

    init {
        viewModelScope.launch {
            downloadManager.observeAllDownloads().collect { downloads ->
                _uiState.update {
                    it.copy(downloads = downloads, isLoading = false)
                }
            }
        }

        viewModelScope.launch {
            downloadManager.observeStorageState().collect { storageConfig ->
                _uiState.update { it.copy(storageConfig = storageConfig) }
            }
        }
        viewModelScope.launch {
            downloadManager.observeStorageState().map { it.treeUri }.distinctUntilChanged().collectLatest { tree ->
                if (!tree.isNullOrBlank()) importFolder(tree)
            }
        }

        // Provider downloads use catalog history; imported existing files use local-only progress.
        viewModelScope.launch {
            val completedDownloads = uiState.map { state ->
                state.downloads.filter {
                    it.status == DownloadStatus.COMPLETED &&
                        (it.sourceType == DownloadSourceType.PROVIDER || it.isImportedFile) &&
                        !it.outputUri.isNullOrBlank()
                }
            }.distinctUntilChanged()
            combine(completedDownloads, watchProgressRefresh) { items, _ -> items }
                .collectLatest { items ->
                    val progress = buildMap<String, Float> {
                        for (item in items) {
                            if (item.isImportedFile) {
                                val uri = item.outputUri ?: continue
                                val fraction = runCatching {
                                    val prefs = application.getSharedPreferences(LOCAL_DOWNLOAD_PROGRESS_PREFS, Context.MODE_PRIVATE)
                                    localDownloadProgressFraction(prefs.getLong("position:" + uri, 0L), prefs.getLong("duration:" + uri, 0L))
                                }.getOrDefault(0f)
                                if (fraction > 0f) put(item.id, fraction)
                                continue
                            }
                            val contentType = when (item.contentType) {
                                DownloadContentType.MOVIE -> ContentType.MOVIE
                                DownloadContentType.SERIES_EPISODE -> ContentType.SERIES_EPISODE
                            }
                            val history = runSuspendCatching {
                                playbackHistoryRepository.getPlaybackHistory(
                                    contentId = item.contentId,
                                    contentType = contentType,
                                    providerId = item.providerId,
                                    seriesId = item.seriesId,
                                    seasonNumber = item.seasonNumber,
                                    episodeNumber = item.episodeNumber
                                )
                            }.getOrNull() ?: continue
                            val fraction = if (
                                history.watchedStatus != PlaybackWatchedStatus.IN_PROGRESS
                            ) {
                                1f
                            } else if (history.totalDurationMs > 0L) {
                                (history.resumePositionMs.toDouble() /
                                    history.totalDurationMs.toDouble()).coerceIn(0.0, 1.0).toFloat()
                            } else {
                                0f
                            }
                            if (fraction > 0f) put(item.id, fraction)
                        }
                    }
                    _uiState.update { it.copy(watchProgressByDownloadId = progress) }
                }
        }

        viewModelScope.launch {
            playbackHistoryRepository.syncableHistoryChanges.collect {
                refreshWatchProgress()
            }
        }

        refreshTorrentCacheStatus()
    }

    /** Re-read the existing watch history when returning from the local player. */
    fun refreshWatchProgress() {
        watchProgressRefresh.update { it + 1L }
    }

    /**
     * Returns the request that plays [item]'s file in the app's player, or null if it has no file.
     */
    fun playbackRequest(item: DownloadItem): PlayerNavigationRequest? {
        val uri = item.outputUri?.takeIf { it.isNotBlank() } ?: return null
        // Only provider downloads point at the catalog, which resume and next episode need. A Stremio
        // download holds an add-on id where the provider id goes.
        val inCatalog = item.sourceType == DownloadSourceType.PROVIDER
        return PlayerNavigationRequest(
            streamUrl = uri,
            title = item.contentName,
            internalId = if (item.isImportedFile) IMPORTED_LOCAL_PLAYBACK_ID else if (inCatalog) item.contentId else -1L,
            providerId = item.providerId.takeIf { inCatalog },
            contentType = if (item.isImportedFile) ContentType.MOVIE.name else item.contentType.name,
            artworkUrl = item.posterUrl,
            returnDestination = AppDestination.Downloads,
            seriesId = item.seriesId?.takeIf { inCatalog },
            seasonNumber = item.seasonNumber,
            episodeNumber = item.episodeNumber
        )
    }

    /**
     * Deletes the download [item] and sets a user message confirming deletion.
     */
    fun deleteDownload(item: DownloadItem) {
        if (item.isImportedFile) return
        viewModelScope.launch {
            val result = downloadManager.deleteDownload(item.id)
            val message = if (result is Result.Error) {
                application.getString(R.string.downloads_delete_failed)
            } else {
                application.getString(R.string.downloads_deleted)
            }
            _uiState.update { it.copy(userMessage = message) }
        }
    }

    fun resumeDownload(item: DownloadItem) {
        viewModelScope.launch {
            val result = downloadManager.resumeDownload(item.id)
            val message = if (result is Result.Error) {
                application.getString(R.string.downloads_resume_failed)
            } else {
                // The resumed download needs the foreground service to survive leaving the app.
                runCatching { downloadServiceStarter.startDownloadService() }
                application.getString(R.string.downloads_resumed)
            }
            _uiState.update { it.copy(userMessage = message) }
        }
    }

    fun showDeleteConfirm(item: DownloadItem) {
        _uiState.update { it.copy(deleteConfirmItem = item) }
    }

    fun dismissDeleteConfirm() {
        _uiState.update { it.copy(deleteConfirmItem = null) }
    }

    fun confirmDelete() {
        val item = _uiState.value.deleteConfirmItem ?: return
        _uiState.update { it.copy(deleteConfirmItem = null) }
        if (item.isImportedFile) {
            viewModelScope.launch {
                val result = downloadManager.deleteImportedVideo(item.id)
                val message = application.getString(if (result is Result.Error) R.string.downloads_delete_failed else R.string.downloads_deleted)
                _uiState.update { it.copy(userMessage = message) }
            }
        } else deleteDownload(item)
    }

    /**
     * Returns an [Intent] with [Intent.ACTION_OPEN_DOCUMENT_TREE] to let the user pick
     * a download folder.
     */
    fun changeDownloadFolder(): Intent {
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
    }

    /**
     * Handles the result from [changeDownloadFolder] after the user selects a folder.
     * Persists the [treeUri] and its display name via [DownloadManager.updateStorageConfig].
     */
    fun onFolderSelected(treeUri: Uri) {
        viewModelScope.launch {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val persisted = runCatching {
                application.contentResolver.takePersistableUriPermission(treeUri, flags)
            }.isSuccess
            if (!persisted) {
                // Without a persisted grant, downloads into this folder fail after a reboot.
                val message = application.getString(R.string.download_folder_permission_failed)
                _uiState.update { it.copy(userMessage = message) }
                return@launch
            }
            // The previous folder's grant is kept: paused or completed downloads may still live there.
            val displayName = getDisplayName(treeUri)
            val same = _uiState.value.storageConfig.treeUri == treeUri.toString()
            val result = downloadManager.updateStorageConfig(treeUri.toString(), displayName)
            if (same && result is Result.Success) importFolder(treeUri.toString())
        }
    }

    private suspend fun importFolder(treeUri: String) {
        if (downloadManager.importExistingDownloads(treeUri) is Result.Error) {
            _uiState.update { it.copy(userMessage = application.getString(R.string.download_folder_permission_failed)) }
        }
    }

    /**
     * Resets the user-facing message to null.
     */
    fun clearUserMessage() {
        _uiState.update { it.copy(userMessage = null) }
    }

    fun showClearTorrentCacheConfirm() {
        if (_uiState.value.torrentCacheStatus?.activeSessionCount == 0) {
            _uiState.update { it.copy(showClearTorrentCacheConfirm = true) }
        }
    }

    fun dismissClearTorrentCacheConfirm() {
        _uiState.update { it.copy(showClearTorrentCacheConfirm = false) }
    }

    fun confirmClearTorrentCache() {
        if (_uiState.value.isClearingTorrentCache) return
        _uiState.update {
            it.copy(showClearTorrentCacheConfirm = false, isClearingTorrentCache = true)
        }
        viewModelScope.launch {
            val result = runSuspendCatching { torrentCacheManager.clearCache() }
                .getOrElse { TorrentCacheClearResult.FAILED }
            val status = runSuspendCatching { torrentCacheManager.getStatus() }.getOrNull()
            val message = when (result) {
                TorrentCacheClearResult.CLEARED -> application.getString(R.string.torrent_cache_cleared)
                TorrentCacheClearResult.PLAYBACK_ACTIVE -> application.getString(R.string.torrent_cache_active)
                TorrentCacheClearResult.FAILED -> application.getString(R.string.torrent_cache_clear_failed)
            }
            _uiState.update {
                it.copy(
                    torrentCacheStatus = status ?: it.torrentCacheStatus,
                    isClearingTorrentCache = false,
                    userMessage = message
                )
            }
        }
    }

    fun refreshTorrentCacheStatus() {
        viewModelScope.launch {
            runSuspendCatching { torrentCacheManager.getStatus() }.getOrNull()?.let { status ->
                _uiState.update { it.copy(torrentCacheStatus = status) }
            }
        }
    }

    private fun getDisplayName(uri: Uri): String? {
        return try {
            // A tree URI has no display name of its own; query the tree's root document.
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            val displayNameColumn = DocumentsContract.Document.COLUMN_DISPLAY_NAME
            application.contentResolver.query(
                documentUri,
                arrayOf(displayNameColumn),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(displayNameColumn)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun onCleared() {
        super.onCleared()
        viewModelScope.cancel()
    }
}
