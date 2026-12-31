package com.streamvault.feature.playback.cast

import com.google.android.gms.common.ConnectionResult
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.GoogleApiAvailability
import com.streamvault.feature.playback.api.CastHlsSegmentFormat
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.api.CastTrackPreferences
import com.streamvault.feature.playback.api.CastUrlRewriter
import com.streamvault.player.castbridge.CastAudioBridge
import com.streamvault.player.castbridge.CastBridgeRequest
import com.streamvault.player.castbridge.CastBridgeSession
import com.streamvault.player.castbridge.CastBridgeState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CastManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val castUrlRewriter: CastUrlRewriter,
    private val subtitlePreparer: CastSubtitlePreparer,
    private val audioBridge: CastAudioBridge,
    private val mediaServer: CastMediaServer,
    private val bridgeForeground: CastBridgeForegroundController
) {

    private val _connectionState = MutableStateFlow(CastConnectionState.UNAVAILABLE)
    val connectionState: StateFlow<CastConnectionState> = _connectionState.asStateFlow()

    private val _playbackEvents = MutableSharedFlow<CastPlaybackEvent>(extraBufferCapacity = 8)
    val playbackEvents: SharedFlow<CastPlaybackEvent> = _playbackEvents.asSharedFlow()

    private var castContext: CastContext? = null
    private var initialized = false
    private var pendingRequest: PendingCast? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loadJob: Deferred<Boolean>? = null
    private var loadSerial = 0L
    private var startedAt = 0L
    private var localCastUrl: String? = null
    private var awaitingPlayback: String? = null

    internal fun openMovie(url: String) = subtitlePreparer.openMovie(url)

    private fun timing(stage: String) {
        Log.i("CastTiming", "$stage elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
    }

    // A route chooser may outlive the screen that opened it. Keep the original
    // source kind: a download will also have an HTTP URL after publication.
    private sealed interface PendingCast {
        data class Online(val request: CastMediaRequest) : PendingCast
        data class Assisted(
            val direct: CastMediaRequest?,
            val original: CastMediaRequest,
            val bridge: CastAudioBridgeSource?
        ) : PendingCast
    }

    /** The phone's converted-audio stream that the receiver plays now. */
    private class ActiveBridge(val session: CastBridgeSession, val url: String, val title: String) {
        var client: RemoteMediaClient? = null
        var watchJob: Job? = null
    }

    private var activeBridge: ActiveBridge? = null
    private val bridgeStatusCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = checkBridgeStillPlaying()
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val remoteProgress = CastRemoteProgressTracker()
    private var progressClient: RemoteMediaClient? = null
    private val progressListener = RemoteMediaClient.ProgressListener { progress, _ ->
        remoteProgress.onProgress(progress)
        val client = progressClient
        if (awaitingPlayback != null && client?.isPlaying == true &&
            client.mediaInfo?.contentId == awaitingPlayback) {
            timing("receiver_playing")
            awaitingPlayback = null
        }
    }

    /**
     * Position the receiver reached for the VOD item this app loaded, or null for live or when
     * unknown. Returned once; call after the session ends.
     */
    fun consumeRemotePositionMs(): Long? = remoteProgress.consume()

    private fun attachProgressListener(session: CastSession) {
        val client = session.remoteMediaClient ?: return
        if (progressClient === client) return
        detachProgressListener()
        client.addProgressListener(progressListener, PROGRESS_INTERVAL_MS)
        progressClient = client
    }

    private fun detachProgressListener() {
        stopDefaultAudioSelection()
        progressClient?.removeProgressListener(progressListener)
        progressClient = null
        clearPendingTrackSelection()
    }

    // As in 1.2.8.1, let the receiver choose its own tracks. Some receivers
    // announce audio late and leave it muted until an audio id is activated.
    private var onlineContentId: String? = null
    private val defaultAudioCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = ensureDefaultAudioTrack()
        override fun onMetadataUpdated() = ensureDefaultAudioTrack()
    }

    private fun stopDefaultAudioSelection() {
        if (onlineContentId == null) return
        onlineContentId = null
        progressClient?.unregisterCallback(defaultAudioCallback)
    }

    private fun ensureDefaultAudioTrack() {
        val client = progressClient ?: return
        val status = client.mediaStatus ?: return
        val info = status.mediaInfo ?: return
        if (onlineContentId == null || info.contentId != onlineContentId) return
        val audioIds = info.mediaTracks.orEmpty().filter { it.type == MediaTrack.TYPE_AUDIO }.map { it.id }
        defaultAudioSelection(audioIds, status.activeTrackIds)?.let { client.setActiveMediaTracks(it) }
    }

    /**
     * Track choice still to send for the media this app loaded. Embedded HLS renditions and
     * captions are listed only once the receiver has read the stream, so the choice waits for them.
     */
    private class PendingTrackSelection(
        val client: RemoteMediaClient,
        val contentId: String,
        val preferences: CastTrackPreferences,
        val selectedSideloadedTrackId: Long?,
        val captionReady: (() -> Boolean)?,
        val deadlineMs: Long
    ) {
        var inFlight = false
        var nextAttemptMs = 0L
    }

    private var pendingTrackSelection: PendingTrackSelection? = null
    private val trackSelectionCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = applyPendingTrackSelection()
        override fun onMetadataUpdated() = applyPendingTrackSelection()
    }

    private fun startTrackSelection(
        client: RemoteMediaClient,
        request: CastMediaRequest,
        selectedSideloadedTrackId: Long?,
        captionReady: (() -> Boolean)?
    ) {
        clearPendingTrackSelection()
        pendingTrackSelection = PendingTrackSelection(
            client = client,
            contentId = request.url,
            preferences = request.trackPreferences,
            selectedSideloadedTrackId = selectedSideloadedTrackId,
            captionReady = captionReady,
            deadlineMs = SystemClock.elapsedRealtime() + when {
                captionReady != null -> 95_000L
                request.trackPreferences.preferDutchSubtitles -> 15_000L
                else -> TRACK_SELECTION_WAIT_MS
            }
        )
        client.registerCallback(trackSelectionCallback)
        mainHandler.removeCallbacks(trackSelectionPoll)
        mainHandler.postDelayed(trackSelectionPoll, TRACK_SELECTION_POLL_MS)
        applyPendingTrackSelection()
    }

    private val trackSelectionPoll = object : Runnable {
        override fun run() {
            applyPendingTrackSelection()
            if (pendingTrackSelection != null) mainHandler.postDelayed(this, TRACK_SELECTION_POLL_MS)
        }
    }

    private fun clearPendingTrackSelection() {
        mainHandler.removeCallbacks(trackSelectionPoll)
        pendingTrackSelection?.client?.unregisterCallback(trackSelectionCallback)
        pendingTrackSelection = null
    }

    private fun applyPendingTrackSelection() {
        val pending = pendingTrackSelection ?: return
        val expired = SystemClock.elapsedRealtime() >= pending.deadlineMs
        if (pending.captionReady?.invoke() == false) {
            if (expired) clearPendingTrackSelection()
            return
        }
        val status = pending.client.mediaStatus
        val mediaInfo = status?.mediaInfo
        if (status == null || mediaInfo == null || mediaInfo.contentId != pending.contentId) {
            // A load can complete before the receiver replaces its previous status.
            if (expired) clearPendingTrackSelection()
            return
        }
        val tracks = mediaInfo.mediaTracks.orEmpty().map { it.toReceiverTrack() }
        val dutchReady = tracks.any {
            it.type == CastReceiverTrackType.TEXT && castLanguagesMatch(it.language, "nl")
        }
        val textReady = tracks.any {
            it.type == CastReceiverTrackType.TEXT &&
                (it.id == pending.selectedSideloadedTrackId ||
                    pending.preferences.preferDutchSubtitles ||
                    pending.preferences.subtitleLanguage.isNullOrBlank() ||
                    castLanguagesMatch(it.language, pending.preferences.subtitleLanguage))
        }
        // Audio/video metadata often precedes the HLS subtitle renditions.
        if (!expired && (tracks.isEmpty() || (pending.preferences.subtitlesEnabled && !textReady))) return
        // Keep the callback alive until the local receiver confirms the chosen track is active.
        if (pending.preferences.preferDutchSubtitles &&
            (pending.inFlight || SystemClock.elapsedRealtime() < pending.nextAttemptMs) && !expired) return
        if (!pending.preferences.preferDutchSubtitles || expired) clearPendingTrackSelection()
        val activeIds = chooseCastActiveTrackIds(
            tracks = tracks,
            activeTrackIds = status.activeTrackIds?.toList().orEmpty(),
            preferences = pending.preferences,
            selectedSideloadedTrackId = pending.selectedSideloadedTrackId
        )
        if (activeIds == null) {
            // A receiver can advertise the sidecar before the embedded Dutch HLS rendition.
            if (expired || !pending.preferences.subtitlesEnabled ||
                (textReady && (!pending.preferences.preferDutchSubtitles || dutchReady))) clearPendingTrackSelection()
            return
        }
        timing("select_tracks dutchAvailable=$dutchReady")
        pending.inFlight = true
        pending.nextAttemptMs = SystemClock.elapsedRealtime() + 1_000L
        pending.client.setActiveMediaTracks(activeIds.toLongArray()).setResultCallback { result ->
            pending.inFlight = false
            if (!result.status.isSuccess) {
                Log.w(TAG, "Cast track selection failed: ${result.status.statusCode}")
            }
        }
    }

    private fun captureFinalPosition(session: CastSession) {
        val client = session.remoteMediaClient ?: progressClient
        if (client != null) {
            remoteProgress.onProgress(client.approximateStreamPosition)
        }
        detachProgressListener()
    }

    private val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            _connectionState.value = CastConnectionState.CONNECTING
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            _connectionState.value = CastConnectionState.CONNECTED
            loadPendingRequest(session)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            _connectionState.value = CastConnectionState.DISCONNECTED
            subtitlePreparer.stop()
            mediaServer.clearLocalVideo()
            cancelLoad()
            stopBridge()
            val request = pendingRequest
            pendingRequest = null
            if (request != null) {
                _playbackEvents.tryEmit(CastPlaybackEvent.SessionStartFailed(error))
            }
            Log.w(TAG, "Cast session failed to start: $error")
        }

        override fun onSessionEnding(session: CastSession) {
            captureFinalPosition(session)
            _connectionState.value = CastConnectionState.DISCONNECTED
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            detachProgressListener()
            subtitlePreparer.stop()
            mediaServer.clearLocalVideo()
            cancelLoad()
            stopBridge()
            _connectionState.value = CastConnectionState.DISCONNECTED
            pendingRequest = null
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            _connectionState.value = CastConnectionState.CONNECTING
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            _connectionState.value = CastConnectionState.CONNECTED
            loadPendingRequest(session)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            _connectionState.value = CastConnectionState.DISCONNECTED
            subtitlePreparer.stop()
            mediaServer.clearLocalVideo()
            cancelLoad()
            stopBridge()
            val request = pendingRequest
            pendingRequest = null
            if (request != null) {
                _playbackEvents.tryEmit(CastPlaybackEvent.SessionStartFailed(error))
            }
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            _connectionState.value = CastConnectionState.CONNECTING
        }
    }

    /**
     * True when Cast can start on this device: Google Play services present and current, and the Cast framework
     * loads. Many Android TV boxes have no Play services; Cast buttons are hidden there. Call on the main thread.
     */
    fun isSupported(): Boolean {
        val playServicesReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (!playServicesReady) return false
        ensureInitialized()
        return castContext != null
    }

    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        runCatching {
            CastContext.getSharedInstance(context)
        }.onSuccess { resolvedContext ->
            castContext = resolvedContext
            resolvedContext.sessionManager.addSessionManagerListener(sessionManagerListener, CastSession::class.java)
            _connectionState.value = currentConnectionState(resolvedContext)
        }.onFailure { throwable ->
            _connectionState.value = CastConnectionState.UNAVAILABLE
            Log.w(TAG, "Google Cast is unavailable on this device", throwable)
        }
    }

    fun buildRouteSelector(): MediaRouteSelector = MediaRouteSelector.Builder()
        .addControlCategory(
            CastMediaControlIntent.categoryForCast(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
        )
        .build()

    /** Use the original receiver-only path for online movies and episodes. */
    suspend fun startCasting(request: CastMediaRequest, bridge: CastAudioBridgeSource? = null): CastStartResult {
        startedAt = SystemClock.elapsedRealtime()
        timing("request")
        ensureInitialized()
        val resolvedContext = castContext ?: return CastStartResult.UNAVAILABLE
        if (!isRequestSupported(request)) {
            return CastStartResult.UNSUPPORTED
        }
        cancelLoad()
        pendingRequest = null
        mediaServer.clearLocalVideo()
        localCastUrl = null
        val pending = if (request.isOnlineVod) {
            val resolved = resolveOnlineVod(request, castUrlRewriter) ?: return CastStartResult.UNSUPPORTED
            PendingCast.Online(resolved)
        } else {
            prepareAssistedCast(request, bridge) ?: return CastStartResult.UNSUPPORTED
        }
        pendingRequest = pending
        val activeSession = resolvedContext.sessionManager.currentCastSession
        return if (activeSession?.isConnected == true) {
            pendingRequest = null
            val loaded = launchPendingCast(activeSession, pending).await()
            when {
                loaded -> CastStartResult.STARTED
                activeSession.remoteMediaClient == null -> CastStartResult.UNAVAILABLE
                else -> CastStartResult.UNSUPPORTED
            }
        } else {
            CastStartResult.ROUTE_SELECTION_REQUIRED
        }
    }

    private suspend fun prepareAssistedCast(
        request: CastMediaRequest,
        bridge: CastAudioBridgeSource?
    ): PendingCast.Assisted? {
        val localSource = isCastLocalVideoUrl(request.url)
        // A receiver cannot open Android content:// or file:// URIs. Serve the selected
        // download on the tablet's LAN address, with real byte ranges for seeking.
        val receiverRequest = if (localSource) {
            withContext(Dispatchers.IO) {
                val video = openCastLocalVideo(context, request.url)
                video?.let { source ->
                    mediaServer.publishLocalVideo(source)?.let { url ->
                        localVideoCastRequest(request, url, source.mimeType)
                    }
                }
            } ?: castUrlRewriter.rewrite(request)?.let { resolveCastRequest(request, it) }
        } else {
            castUrlRewriter.rewrite(request)?.let { resolveCastRequest(request, it) }
        }
        localCastUrl = receiverRequest?.url?.takeIf { localSource }
        if (receiverRequest == null && bridge == null) {
            Log.w(TAG, "Cast request has no receiver-safe URL (rewrite or HLS required)")
            mediaServer.clearLocalVideo()
            return null
        }
        // Publish only a ready snapshot after route selection. No provider or file scans here.
        val original = if (request.isLive) request else request.copy(
            trackPreferences = request.trackPreferences.copy(subtitlesEnabled = true, preferDutchSubtitles = true)
        )
        subtitlePreparer.beginCast(original)
        val chosenBridge = bridge?.takeUnless {
            it.localContainerCompatibilityOnly && receiverRequest != null &&
                receiverRequest.mimeType !in setOf("video/x-matroska", "video/matroska", "video/mp2t", "video/x-msvideo")
        }
        return PendingCast.Assisted(
            direct = receiverRequest,
            original = original,
            bridge = chosenBridge
        )
    }

    /** Change the receiver's text track without replacing its audio/video selection. */
    fun selectReceiverSubtitle(enabled: Boolean, language: String?, label: String?) {
        val client = castContext?.sessionManager?.currentCastSession?.remoteMediaClient ?: return
        val status = client.mediaStatus ?: return
        val tracks = status.mediaInfo?.mediaTracks.orEmpty()
        val textTracks = tracks.filter { it.type == MediaTrack.TYPE_TEXT }
        val chosen = if (enabled) {
            textTracks.firstOrNull { label != null && it.name == label &&
                (language.isNullOrBlank() || castLanguagesMatch(it.language, language)) }
                ?: textTracks.firstOrNull { castLanguagesMatch(it.language, language) }
                ?: textTracks.firstOrNull().takeIf { language.isNullOrBlank() }
                ?: return
        } else null
        clearPendingTrackSelection()
        val textIds = textTracks.mapTo(hashSetOf()) { it.id }
        val active = status.activeTrackIds?.filterNot { it in textIds }.orEmpty().toMutableList()
        // The receiver must not be muted if it reports the audio track but no active id.
        val audio = tracks.filter { it.type == MediaTrack.TYPE_AUDIO }
        if (audio.isNotEmpty() && audio.none { it.id in active }) active += audio.first().id
        chosen?.let { active += it.id }
        client.setActiveMediaTracks(active.toLongArray()).setResultCallback { result ->
            if (!result.status.isSuccess) Log.w(TAG, "Cast subtitle change failed: ${result.status.statusCode}")
        }
    }

    fun stopCasting() {
        ensureInitialized()
        pendingRequest = null
        subtitlePreparer.stop()
        mediaServer.clearLocalVideo()
        cancelLoad()
        stopBridge()
        castContext?.sessionManager?.currentCastSession?.let(::captureFinalPosition)
        castContext?.sessionManager?.endCurrentSession(true)
        _connectionState.value = CastConnectionState.DISCONNECTED
    }

    fun onRouteChooserClosed() {
        val request = pendingRequest ?: return
        mainHandler.postDelayed({
            if (pendingRequest == request && _connectionState.value == CastConnectionState.DISCONNECTED) {
                pendingRequest = null
                subtitlePreparer.stop()
                mediaServer.clearLocalVideo()
                stopBridge()
                _playbackEvents.tryEmit(CastPlaybackEvent.RouteSelectionCancelled)
            }
        }, ROUTE_SELECTION_CANCEL_CHECK_DELAY_MS)
    }

    private fun loadPendingRequest(session: CastSession) {
        val pending = pendingRequest ?: return
        pendingRequest = null
        launchPendingCast(session, pending)
    }

    private fun launchPendingCast(session: CastSession, pending: PendingCast): Deferred<Boolean> {
        cancelLoad()
        return scope.async { loadPendingCast(session, pending) }.also { loadJob = it }
    }

    private fun cancelLoad() {
        clearPendingTrackSelection()
        stopDefaultAudioSelection()
        awaitingPlayback = null
        loadSerial++
        loadJob?.cancel()
        loadJob = null
    }

    private suspend fun loadPendingCast(session: CastSession, pending: PendingCast): Boolean =
        when (pending) {
            is PendingCast.Online -> {
                stopBridge()
                subtitlePreparer.stop()
                loadMedia(session, pending.request, online = true)
            }
            is PendingCast.Assisted -> loadAssistedCast(session, pending)
        }

    private suspend fun loadAssistedCast(session: CastSession, pending: PendingCast.Assisted): Boolean {
        val bridge = pending.bridge
        val original = pending.original
        val subtitles = subtitlePreparer.prepare(original)
        val direct = pending.direct?.copy(subtitleTracks = subtitles, trackPreferences = original.trackPreferences)
        val bridged = original.copy(subtitleTracks = subtitles)
        if (bridge?.localContainerCompatibilityOnly == true && direct != null) {
            stopBridge()
            // Let capable receivers play the original file. Only remux following a rejection.
            return loadMedia(session, direct, onRejected = {
                launchPendingCast(session, pending.copy(direct = null))
            })
        }
        if (bridge != null) {
            timing("bridge_start")
            val playlistUrl = startBridge(session, bridged, bridge)
            if (playlistUrl != null) {
                val converted = bridged.copy(
                    url = playlistUrl,
                    mimeType = CastMediaRequestFactory.MIME_HLS,
                    hlsSegmentFormat = CastHlsSegmentFormat.FMP4,
                    rewriteRequiredReason = null,
                    headers = emptyMap()
                )
                return loadMedia(session, converted, CastAudioConversion.CONVERTED)
            }
            stopBridge()
            if (direct == null) {
                _playbackEvents.tryEmit(CastPlaybackEvent.MediaLoadFailed(original.title))
                return false
            }
            return loadMedia(session, direct, CastAudioConversion.FAILED)
        }
        if (direct == null) return false
        stopBridge()
        return loadMedia(session, direct, CastAudioConversion.NONE)
    }

    /**
     * Starts converting [request]'s audio on the phone and returns the playlist URL to load, or
     * null when the stream cannot be converted. Stops the phone's own playback first.
     */
    private suspend fun startBridge(
        castSession: CastSession,
        request: CastMediaRequest,
        source: CastAudioBridgeSource
    ): String? {
        stopBridge()
        source.releaseLocalPlayback()
        val session = audioBridge.start(
            CastBridgeRequest(
                streamInfo = source.streamInfo,
                isLive = request.isLive,
                startPositionMs = request.startPositionMs,
                durationMs = source.durationMs,
                audioLanguage = source.audioLanguage
            )
        )
        var ready = false
        try {
            val url = withContext(Dispatchers.IO) { mediaServer.publishBridge(session) } ?: run {
                Log.w(TAG, "No local network address for the Cast audio bridge")
                return null
            }
            val outcome = withTimeoutOrNull(BRIDGE_READY_TIMEOUT_MS) {
                session.state.first { it !is CastBridgeState.Starting }
            }
            if (outcome != CastBridgeState.Ready) {
                Log.w(TAG, "Cast audio bridge did not start: $outcome")
                return null
            }
            ready = true
            val active = ActiveBridge(session, url, request.title)
            activeBridge = active
            active.watchJob = scope.launch {
                val failed = session.state.first { it is CastBridgeState.Failed }
                if (activeBridge === active) {
                    Log.w(TAG, "Cast audio bridge stopped during the cast: $failed")
                    stopBridge()
                    _playbackEvents.tryEmit(CastPlaybackEvent.AudioConversionStopped(active.title))
                }
            }
            bridgeForeground.start(castSession.castDevice?.friendlyName)
            return url
        } finally {
            if (!ready) {
                mediaServer.unpublishBridge(session)
                session.stop()
            }
        }
    }

    private fun stopBridge() {
        val active = activeBridge ?: return
        activeBridge = null
        active.watchJob?.cancel()
        active.client?.unregisterCallback(bridgeStatusCallback)
        mediaServer.unpublishBridge(active.session)
        active.session.stop()
        bridgeForeground.stop()
    }

    /** Stops converting once the receiver has moved on: other media, the end, or an error. */
    private fun checkBridgeStillPlaying() {
        val active = activeBridge ?: return
        val status = active.client?.mediaStatus ?: return
        val contentId = status.mediaInfo?.contentId
        val finished = status.playerState == com.google.android.gms.cast.MediaStatus.PLAYER_STATE_IDLE &&
            status.idleReason != com.google.android.gms.cast.MediaStatus.IDLE_REASON_NONE
        if ((contentId != null && contentId != active.url) || finished) {
            Log.i(TAG, "Receiver no longer plays the converted stream; stopping the audio bridge")
            stopBridge()
        }
    }

    private fun loadMedia(
        session: CastSession,
        request: CastMediaRequest,
        conversion: CastAudioConversion = CastAudioConversion.NONE,
        online: Boolean = false,
        activateAtLoad: Boolean = true,
        subtitleFallbackUsed: Boolean = false,
        onRejected: (() -> Unit)? = null
    ): Boolean {
        val serial = ++loadSerial
        val remoteMediaClient = session.remoteMediaClient ?: run {
            mediaServer.clearLocalVideo()
            _playbackEvents.tryEmit(CastPlaybackEvent.ReceiverUnavailable(request.title))
            return false
        }
        remoteProgress.onMediaLoaded(request.isLive)
        attachProgressListener(session)
        val load = if (online) {
            onlineContentId = request.url
            remoteMediaClient.registerCallback(defaultAudioCallback)
            buildOnlineVodLoad(request)
        } else {
            buildCastLoad(request, subtitlePreparer, activateAtLoad)
        }
        val selectedSideloadedTrackId = load.selectedTrack
        val captionReady = load.captionReady
        val initialTrack = load.initialTrack
        val mediaTracks = load.data.mediaInfo?.mediaTracks.orEmpty()
        clearPendingTrackSelection()
        activeBridge?.takeIf { conversion == CastAudioConversion.CONVERTED && it.url == request.url }?.let { active ->
            if (active.client !== remoteMediaClient) {
                active.client?.unregisterCallback(bridgeStatusCallback)
                active.client = remoteMediaClient
                remoteMediaClient.registerCallback(bridgeStatusCallback)
            }
        }
        awaitingPlayback = request.url
        timing("load conversion=$conversion captions=${mediaTracks.size}")
        remoteMediaClient.load(load.data).setResultCallback { result ->
            if (serial != loadSerial) return@setResultCallback
            if (result.status.isSuccess) {
                timing("accepted")
                if (online) ensureDefaultAudioTrack()
                else startTrackSelection(remoteMediaClient, request, selectedSideloadedTrackId, captionReady)
                _playbackEvents.tryEmit(CastPlaybackEvent.MediaLoadSucceeded(
                    request.title, conversion,
                    subtitleUnavailable = subtitleFallbackUsed ||
                        (request.url == localCastUrl && selectedSideloadedTrackId == null)
                ))
            } else {
                Log.w(TAG, "Cast media load failed: ${result.status.statusCode}")
                awaitingPlayback = null
                if (online) stopDefaultAudioSelection()
                if (initialTrack != null) {
                    // Some receivers only accept selection after the initial media load.
                    loadMedia(session, request, conversion, activateAtLoad = false, onRejected = onRejected)
                    return@setResultCallback
                }
                if (mediaTracks.isNotEmpty() && !subtitleFallbackUsed) {
                    loadMedia(
                        session,
                        request.copy(subtitleTracks = emptyList(),
                            trackPreferences = request.trackPreferences.copy(subtitlesEnabled = false, preferDutchSubtitles = false)),
                        conversion,
                        subtitleFallbackUsed = true, onRejected = onRejected
                    )
                    return@setResultCallback
                }
                if (onRejected != null && session.isConnected) {
                    onRejected()
                    return@setResultCallback
                }
                mediaServer.clearLocalVideo()
                if (activeBridge?.url == request.url) stopBridge()
                _playbackEvents.tryEmit(
                    CastPlaybackEvent.MediaLoadFailed(
                        title = request.title,
                        statusCode = result.status.statusCode
                    )
                )
            }
        }
        return true
    }

    private fun currentConnectionState(castContext: CastContext): CastConnectionState {
        val activeSession = castContext.sessionManager.currentCastSession
        return when {
            activeSession?.isConnected == true -> CastConnectionState.CONNECTED
            activeSession != null -> CastConnectionState.CONNECTING
            else -> CastConnectionState.DISCONNECTED
        }
    }

    private fun isRequestSupported(request: CastMediaRequest): Boolean {
        val normalizedUrl = request.url.trim().lowercase()
        val mimeType = request.mimeType.orEmpty().lowercase()
        if (
            normalizedUrl.startsWith("rtsp://") ||
            normalizedUrl.startsWith("rtsps://") ||
            normalizedUrl.startsWith("rtmp://") ||
            normalizedUrl.startsWith("rtmps://")
        ) {
            return false
        }
        return mimeType.isBlank() || mimeType != "application/x-rtsp"
    }

    private companion object {
        const val TAG = "CastManager"
        const val PROGRESS_INTERVAL_MS = 1_000L
        const val ROUTE_SELECTION_CANCEL_CHECK_DELAY_MS = 1_000L

        /** The bridge gives up on its own after 25 s; this only guards against a lost state. */
        const val BRIDGE_READY_TIMEOUT_MS = 35_000L

        /** Allow the receiver time to discover embedded HLS subtitle renditions. */
        const val TRACK_SELECTION_WAIT_MS = 8_000L
        const val TRACK_SELECTION_POLL_MS = 500L
    }
}

private fun MediaTrack.toReceiverTrack(): CastReceiverTrack = CastReceiverTrack(
    id = id,
    type = when (type) {
        MediaTrack.TYPE_AUDIO -> CastReceiverTrackType.AUDIO
        MediaTrack.TYPE_TEXT -> CastReceiverTrackType.TEXT
        MediaTrack.TYPE_VIDEO -> CastReceiverTrackType.VIDEO
        else -> CastReceiverTrackType.OTHER
    },
    language = language
)

internal class CastLoad(
    val data: MediaLoadRequestData,
    val selectedTrack: Long?,
    val initialTrack: Long?,
    val captionReady: (() -> Boolean)?
)

internal fun buildCastLoad(
    request: CastMediaRequest,
    subtitlePreparer: CastSubtitlePreparer,
    activateAtLoad: Boolean
): CastLoad {
    val metadata = castMetadata(request)
    val subtitleTracks = castableSubtitleTracks(request.subtitleTracks, request.trackPreferences)
    val mediaTracks = subtitleTracks.mapIndexedNotNull { index, track ->
        try {
            MediaTrack.Builder(sideloadedSubtitleTrackId(index), MediaTrack.TYPE_TEXT)
            .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
            .setContentId(track.url)
            .setContentType(track.mimeType)
            .apply {
                track.language?.takeIf { it.isNotBlank() }?.let(::setLanguage)
                (track.label ?: track.language)?.takeIf { it.isNotBlank() }?.let(::setName)
            }
            .build()
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    val selectedSideloadedTrackId = subtitleTracks.indexOfFirst { it.selected }
        .takeIf { it >= 0 }
        ?.let(::sideloadedSubtitleTrackId)
        ?.takeIf { id -> mediaTracks.any { it.id == id } }

    val captionReady = subtitleTracks.firstOrNull { it.selected }?.let {
        subtitlePreparer.pendingCaption(it.url)
    }
    val initialTrack = selectedSideloadedTrackId?.takeIf { activateAtLoad && captionReady?.invoke() != false }
    val mediaInfo = MediaInfo.Builder(request.url)
        .setContentType(request.mimeType ?: "application/x-mpegURL")
        .setStreamType(if (request.isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
        .apply {
            if (mediaTracks.isNotEmpty()) setMediaTracks(mediaTracks)
            when (request.hlsSegmentFormat) {
                CastHlsSegmentFormat.TS -> {
                    setHlsSegmentFormat(HlsSegmentFormat.TS)
                    setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
                }
                CastHlsSegmentFormat.FMP4 -> {
                    setHlsSegmentFormat(HlsSegmentFormat.FMP4)
                    setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
                }
                null -> Unit
            }
        }
        .build()

    val data = MediaLoadRequestData.Builder()
        .setMediaInfo(mediaInfo)
        .setAutoplay(true)
        .setCurrentTime(request.startPositionMs)
        .apply { initialTrack?.let { setActiveTrackIds(longArrayOf(it)) } }
        .build()
    return CastLoad(data, selectedSideloadedTrackId, initialTrack, captionReady)
}

private fun castMetadata(request: CastMediaRequest): MediaMetadata {
    val metadataType = if (request.isLive) MediaMetadata.MEDIA_TYPE_TV_SHOW else MediaMetadata.MEDIA_TYPE_MOVIE
    return MediaMetadata(metadataType).apply {
        putString(MediaMetadata.KEY_TITLE, request.title)
        request.subtitle?.takeIf { it.isNotBlank() }?.let {
            putString(MediaMetadata.KEY_SUBTITLE, it)
        }
        request.artworkUrl?.takeIf { it.isNotBlank() }?.let {
            addImage(com.google.android.gms.common.images.WebImage(Uri.parse(it)))
        }
    }
}

/** Same LOAD fields as the original v1.2.8.1 online player. No phone-hosted resources. */
internal fun buildOnlineVodLoad(request: CastMediaRequest): CastLoad {
    val mediaInfo = MediaInfo.Builder(request.url)
        .setContentType(request.mimeType ?: CastMediaRequestFactory.MIME_HLS)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(castMetadata(request))
        .build()
    val data = MediaLoadRequestData.Builder()
        .setMediaInfo(mediaInfo)
        .setAutoplay(true)
        .setCurrentTime(request.startPositionMs)
        .build()
    return CastLoad(data, selectedTrack = null, initialTrack = null, captionReady = null)
}
