package com.streamvault.feature.system.presentation.downloads

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import com.google.common.truth.Truth.assertThat
import com.streamvault.feature.system.R
import com.streamvault.core.navigation.AppDestination
import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.DownloadStatus
import com.streamvault.domain.model.PlaybackHistory
import com.streamvault.domain.model.PlaybackWatchedStatus
import com.streamvault.domain.model.DownloadSourceType
import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadItem
import com.streamvault.domain.model.DownloadRequest
import com.streamvault.domain.model.DownloadStorageConfig
import com.streamvault.domain.model.Result
import com.streamvault.domain.model.TorrentCacheClearResult
import com.streamvault.domain.model.TorrentCacheStatus
import com.streamvault.domain.manager.TorrentCacheManager
import com.streamvault.domain.repository.DownloadManager
import com.streamvault.domain.repository.PlaybackHistoryRepository
import com.streamvault.feature.system.api.SystemDownloadServiceStarter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun confirmDeleteClearsDialogAndDeletesSelectedItem() = runTest {
        val item = downloadFixture("download-7")
        val manager = RecordingDownloadManager()
        val viewModel = createViewModel(manager)

        viewModel.showDeleteConfirm(item)
        viewModel.confirmDelete()
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.deleteConfirmItem).isNull()
        assertThat(manager.deletedIds).containsExactly("download-7")
    }

    @Test
    fun clearingTheCacheSaysSoWhenItWorked() = runTest {
        val viewModel = createViewModel(RecordingDownloadManager())
        advanceUntilIdle()

        viewModel.showClearTorrentCacheConfirm()
        viewModel.confirmClearTorrentCache()
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.userMessage).isEqualTo("Temporary cache cleared.")
    }

    @Test
    fun downloadWithoutAFileHasNoPlaybackRequest() {
        val viewModel = createViewModel(RecordingDownloadManager())

        assertThat(viewModel.playbackRequest(downloadFixture("missing-output"))).isNull()
    }

    @Test
    fun providerEpisodePlaysItsFileWithItsCatalogIdentity() {
        val viewModel = createViewModel(RecordingDownloadManager())

        val request = viewModel.playbackRequest(
            downloadFixture("episode").copy(
                contentType = DownloadContentType.SERIES_EPISODE,
                outputUri = "content://downloads/episode",
                seriesId = 5L,
                seasonNumber = 1,
                episodeNumber = 2
            )
        )!!

        assertThat(request.streamUrl).isEqualTo("content://downloads/episode")
        assertThat(request.contentType).isEqualTo("SERIES_EPISODE")
        assertThat(request.internalId).isEqualTo(42L)
        assertThat(request.providerId).isEqualTo(7L)
        assertThat(request.seriesId).isEqualTo(5L)
        assertThat(request.seasonNumber).isEqualTo(1)
        assertThat(request.episodeNumber).isEqualTo(2)
        assertThat(request.returnDestination).isEqualTo(AppDestination.Downloads)
    }

    @Test
    fun existingVideoNamesRecognizeMoviesAndEpisodesButNotSidecars() {
        val episode = com.streamvault.domain.model.existingVideoName("NL Show (2026) - S01E02 - Episode 2.mkv")!!
        assertThat(episode.seriesName).isEqualTo("NL Show (2026)")
        assertThat(episode.season).isEqualTo(1)
        assertThat(episode.episode).isEqualTo(2)
        assertThat(com.streamvault.domain.model.existingVideoName("Show S1 E2.mkv")?.episode).isEqualTo(2)
        assertThat(com.streamvault.domain.model.existingVideoName("Show 1x03.mp4")?.episode).isEqualTo(3)
        assertThat(com.streamvault.domain.model.existingVideoName("Movie.MP4")?.extension).isEqualTo("mp4")
        assertThat(com.streamvault.domain.model.existingVideoName("movie.mkv.part")).isNull()
        assertThat(com.streamvault.domain.model.existingVideoName("movie.srt")).isNull()
        assertThat(com.streamvault.domain.model.existingVideoName(".hidden.mp4")).isNull()
    }

    @Test
    fun importedVideoHasLocalPlaybackIdentityAndRequiresExplicitDeleteConfirmation() = runTest {
        val manager = RecordingDownloadManager()
        val viewModel = createViewModel(manager)
        val item = downloadFixture("local-import:sample").copy(
            status = DownloadStatus.COMPLETED, sourceType = DownloadSourceType.DIRECT_URL,
            outputUri = "content://downloads/movie", providerId = -1L
        )
        val request = viewModel.playbackRequest(item)!!
        assertThat(request.internalId).isEqualTo(com.streamvault.domain.model.IMPORTED_LOCAL_PLAYBACK_ID)
        assertThat(request.providerId).isNull()
        assertThat(request.streamUrl).isEqualTo(item.outputUri)
        viewModel.deleteDownload(item)
        advanceUntilIdle()
        assertThat(manager.deletedIds).isEmpty()
        assertThat(manager.importedDeletedIds).isEmpty()
        viewModel.showDeleteConfirm(item)
        assertThat(viewModel.uiState.value.deleteConfirmItem).isEqualTo(item)
        viewModel.dismissDeleteConfirm()
        viewModel.confirmDelete()
        advanceUntilIdle()
        assertThat(manager.importedDeletedIds).isEmpty()
        viewModel.showDeleteConfirm(item)
        viewModel.confirmDelete()
        advanceUntilIdle()
        assertThat(manager.importedDeletedIds).containsExactly(item.id)
        assertThat(manager.deletedIds).isEmpty()
        assertThat(viewModel.uiState.value.deleteConfirmItem).isNull()
        assertThat(com.streamvault.domain.model.localDownloadProgressFraction(25_000, 100_000)).isEqualTo(0.25f)
    }

    @Test
    fun importedVideoShowsLocalWatchProgress() = runTest {
        val item = downloadFixture("local-import:sample").copy(
            status = DownloadStatus.COMPLETED, sourceType = DownloadSourceType.DIRECT_URL,
            outputUri = "content://downloads/movie"
        )
        val manager = RecordingDownloadManager().apply { downloads.value = listOf(item) }
        val application = mock<Context>()
        val prefs = mock<android.content.SharedPreferences>()
        whenever(application.getSharedPreferences(com.streamvault.domain.model.LOCAL_DOWNLOAD_PROGRESS_PREFS, Context.MODE_PRIVATE))
            .thenReturn(prefs)
        whenever(prefs.getLong("position:content://downloads/movie", 0L)).thenReturn(25_000L)
        whenever(prefs.getLong("duration:content://downloads/movie", 0L)).thenReturn(100_000L)
        val viewModel = createViewModel(manager, application)
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).containsEntry(item.id, 0.25f)
        whenever(prefs.getLong("position:content://downloads/movie", 0L)).thenReturn(50_000L)
        viewModel.refreshWatchProgress()
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).containsEntry(item.id, 0.5f)
    }

    @Test
    fun addonDownloadPlaysItsFileWithoutACatalogIdentity() {
        val viewModel = createViewModel(RecordingDownloadManager())

        val request = viewModel.playbackRequest(
            downloadFixture("addon").copy(
                sourceType = DownloadSourceType.DIRECT_URL,
                outputUri = "content://downloads/addon",
                seriesId = 5L
            )
        )!!

        assertThat(request.streamUrl).isEqualTo("content://downloads/addon")
        assertThat(request.internalId).isEqualTo(-1L)
        assertThat(request.providerId).isNull()
        assertThat(request.seriesId).isNull()
    }

    @Test
    fun completedProviderDownloadShowsSavedWatchProgressWhenReturningFromPlayer() = runTest {
        val item = downloadFixture("movie").copy(
            outputUri = "content://downloads/movie",
            status = DownloadStatus.COMPLETED
        )
        val manager = RecordingDownloadManager().apply { downloads.value = listOf(item) }
        val repository = mock<PlaybackHistoryRepository>()
        val history = PlaybackHistory(
            contentId = item.contentId,
            contentType = ContentType.MOVIE,
            providerId = item.providerId,
            title = item.contentName,
            streamUrl = item.streamUrl,
            resumePositionMs = 25_000L,
            totalDurationMs = 100_000L
        )
        whenever(repository.getPlaybackHistory(42L, ContentType.MOVIE, 7L, null, null, null))
            .thenReturn(history)
        val viewModel = createViewModel(manager, history = repository)
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).containsEntry("movie", 0.25f)

        whenever(repository.getPlaybackHistory(42L, ContentType.MOVIE, 7L, null, null, null))
            .thenReturn(history.copy(resumePositionMs = 0L, watchedStatus = PlaybackWatchedStatus.COMPLETED_AUTO))
        viewModel.refreshWatchProgress()
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).containsEntry("movie", 1f)

        manager.downloads.value = emptyList()
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).isEmpty()
    }

    @Test
    fun transferProgressAndNonCatalogDownloadsDoNotMasqueradeAsWatchProgress() = runTest {
        val manager = RecordingDownloadManager().apply {
            downloads.value = listOf(
                downloadFixture("pending").copy(status = DownloadStatus.DOWNLOADING, bytesWritten = 25L, totalBytes = 100L),
                downloadFixture("addon").copy(status = DownloadStatus.COMPLETED, sourceType = DownloadSourceType.DIRECT_URL,
                    outputUri = "content://downloads/addon")
            )
        }
        val viewModel = createViewModel(manager)
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.watchProgressByDownloadId).isEmpty()
    }

    @Test
    fun resumeUsesSelectedIdAndPublishesMessage() = runTest {
        val manager = RecordingDownloadManager()
        val viewModel = createViewModel(manager)

        viewModel.resumeDownload(downloadFixture("download-8"))
        advanceUntilIdle()

        assertThat(manager.resumedIds).containsExactly("download-8")
        assertThat(viewModel.uiState.value.userMessage).isEqualTo("Downloads resumed")
        assertThat(serviceStarter.starts).isEqualTo(1)
    }

    @Test
    fun failedResumeReportsFailureAndDoesNotStartService() = runTest {
        val manager = RecordingDownloadManager().apply { resumeResult = Result.error("boom") }
        val viewModel = createViewModel(manager)

        viewModel.resumeDownload(downloadFixture("download-9"))
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.userMessage).isEqualTo("Could not resume")
        assertThat(serviceStarter.starts).isEqualTo(0)
    }

    @Test
    fun failedDeleteReportsFailure() = runTest {
        val manager = RecordingDownloadManager().apply { deleteResult = Result.error("boom") }
        val viewModel = createViewModel(manager)

        viewModel.deleteDownload(downloadFixture("download-10"))
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.userMessage).isEqualTo("Could not delete")
    }

    @Test
    fun folderIsNotSavedWhenPermissionCannotBePersisted() = runTest {
        val manager = RecordingDownloadManager()
        val application = mock<Context>()
        val resolver = mock<android.content.ContentResolver>()
        val treeUri = Uri.parse("content://downloads/tree/movies")
        whenever(application.contentResolver).thenReturn(resolver)
        doThrow(SecurityException("no grant")).whenever(resolver).takePersistableUriPermission(any(), any())
        val viewModel = createViewModel(manager, application)

        viewModel.onFolderSelected(treeUri)
        advanceUntilIdle()

        assertThat(manager.storageUpdates).isEmpty()
        assertThat(viewModel.uiState.value.userMessage).isEqualTo("Folder access failed")
    }

    @Test
    fun folderSelectionPersistsPermissionAndDisplayName() = runTest {
        val manager = RecordingDownloadManager()
        val application = mock<Context>()
        val resolver = mock<android.content.ContentResolver>()
        val cursor = mock<Cursor>()
        val treeUri = Uri.parse("content://downloads/tree/movies")
        whenever(application.contentResolver).thenReturn(resolver)
        whenever(resolver.query(any(), any(), anyOrNull(), anyOrNull(), anyOrNull()))
            .thenReturn(cursor)
        whenever(cursor.moveToFirst()).thenReturn(true)
        whenever(cursor.getColumnIndex("_display_name")).thenReturn(0)
        whenever(cursor.getString(0)).thenReturn("Movies")
        val viewModel = createViewModel(manager, application)

        viewModel.onFolderSelected(treeUri)
        advanceUntilIdle()

        verify(resolver).takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        assertThat(manager.storageUpdates).containsExactly(treeUri.toString() to "Movies")
    }

    @Test
    fun changeDownloadFolderCreatesDocumentTreeIntent() {
        val viewModel = createViewModel(RecordingDownloadManager())

        assertThat(viewModel.changeDownloadFolder().action)
            .isEqualTo("android.intent.action.OPEN_DOCUMENT_TREE")
    }

    private fun createViewModel(
        manager: RecordingDownloadManager,
        application: Context = mock(),
        history: PlaybackHistoryRepository = mock()
    ): DownloadsViewModel {
        whenever(history.syncableHistoryChanges).thenReturn(kotlinx.coroutines.flow.emptyFlow())
        whenever(application.getString(R.string.downloads_deleted)).thenReturn("Downloads deleted")
        whenever(application.getString(R.string.downloads_resumed)).thenReturn("Downloads resumed")
        whenever(application.getString(R.string.torrent_cache_cleared)).thenReturn("Temporary cache cleared.")
        whenever(application.getString(R.string.downloads_resume_failed)).thenReturn("Could not resume")
        whenever(application.getString(R.string.downloads_delete_failed)).thenReturn("Could not delete")
        whenever(application.getString(R.string.download_folder_permission_failed)).thenReturn("Folder access failed")
        return DownloadsViewModel(
            downloadManager = manager,
            torrentCacheManager = object : TorrentCacheManager {
                override suspend fun getStatus() = TorrentCacheStatus(
                    cachedBytes = 0L,
                    cacheLimitBytes = 8L * 1024L * 1024L * 1024L,
                    availableStorageBytes = null,
                    activeSessionCount = 0
                )

                override suspend fun clearCache() = TorrentCacheClearResult.CLEARED
            },
            application = application,
            downloadServiceStarter = serviceStarter,
            playbackHistoryRepository = history
        )
    }

    private val serviceStarter = RecordingServiceStarter()

    private class RecordingServiceStarter : SystemDownloadServiceStarter {
        var starts = 0

        override fun startDownloadService() {
            starts++
        }
    }

    private fun downloadFixture(id: String) = DownloadItem(
        id = id,
        providerId = 7L,
        contentType = DownloadContentType.MOVIE,
        contentId = 42L,
        contentName = "Test movie",
        streamUrl = "https://example.test/movie.mp4"
    )

    private class RecordingDownloadManager : DownloadManager {
        val downloads = MutableStateFlow<List<DownloadItem>>(emptyList())
        private val storage = MutableStateFlow(DownloadStorageConfig())
        val deletedIds = mutableListOf<String>()
        val importedDeletedIds = mutableListOf<String>()
        val resumedIds = mutableListOf<String>()
        val storageUpdates = mutableListOf<Pair<String?, String?>>()
        var resumeResult: Result<Unit> = Result.Success(Unit)
        var deleteResult: Result<Unit> = Result.Success(Unit)

        override fun observeAllDownloads(): Flow<List<DownloadItem>> = downloads

        override fun observeDownload(id: String): Flow<DownloadItem?> = flowOf(null)

        override fun observeStorageState(): Flow<DownloadStorageConfig> = storage

        override suspend fun enqueueDownload(request: DownloadRequest): Result<DownloadItem> =
            Result.error("not used")

        override suspend fun resumeDownload(id: String): Result<Unit> {
            resumedIds += id
            return resumeResult
        }

        override suspend fun recoverInterruptedDownloads(): Result<Int> = Result.Success(0)

        override suspend fun cancelDownload(id: String): Result<Unit> = Result.Success(Unit)

        override fun onPlaybackStarted() = Unit

        override fun onPlaybackStopped() = Unit

        override suspend fun deleteImportedVideo(id: String): Result<Unit> {
            importedDeletedIds += id
            return deleteResult
        }

        override suspend fun deleteDownload(id: String): Result<Unit> {
            deletedIds += id
            return deleteResult
        }

        override suspend fun updateStorageConfig(
            treeUri: String?,
            displayName: String?
        ): Result<DownloadStorageConfig> {
            storageUpdates += treeUri to displayName
            return Result.Success(storage.value)
        }
    }

    @Test
    fun fileSizeFormattingPreservesBinaryThresholds() {
        assertThat(formatDownloadFileSize(1023)).isEqualTo("1023 B")
        assertThat(formatDownloadFileSize(1024)).isEqualTo("1 KB")
        assertThat(formatDownloadFileSize(1024L * 1024)).isEqualTo("1 MB")
        assertThat(formatDownloadFileSize(1024L * 1024 * 1024)).isEqualTo("1 GB")
    }
}
