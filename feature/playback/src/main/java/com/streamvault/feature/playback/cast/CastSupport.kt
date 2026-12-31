package com.streamvault.feature.playback.cast

import com.streamvault.feature.playback.api.CastHlsSegmentFormat
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.api.CastUrlRewriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keeps only the latest cast load running, so zaps cannot finish out of order. */
class CastLoadJobHolder {
    private var job: Job? = null

    fun launch(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit): Job {
        job?.cancel()
        return scope.launch(block = block).also { job = it }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}

/** Last position reported by the receiver for the media this app loaded; VOD only. */
class CastRemoteProgressTracker {
    @Volatile
    private var positionMs: Long? = null

    @Volatile
    private var tracking = false

    fun onMediaLoaded(isLive: Boolean) {
        positionMs = null
        tracking = !isLive
    }

    fun onProgress(positionMs: Long) {
        if (tracking && positionMs >= 0L) this.positionMs = positionMs
    }

    /** Returns the last known position and clears it, so it is applied at most once. */
    fun consume(): Long? {
        val value = positionMs
        positionMs = null
        tracking = false
        return value?.takeIf { it > 0L }
    }
}

/**
 * The Default Media Receiver cannot play raw MPEG-TS, so such a request is castable only when
 * the URL rewriter turned it into an HLS URL. Returns null when the request cannot be cast.
 */
internal fun resolveCastRequest(request: CastMediaRequest, rewrittenUrl: String): CastMediaRequest? {
    val unchanged = rewrittenUrl.trim() == request.url.trim()
    if (request.requiresCastRewrite && unchanged) return null
    if (request.mimeType.equals(CastMediaRequestFactory.MIME_MPEG_TS, ignoreCase = true)) {
        val isHls = rewrittenUrl.substringBefore('?').substringBefore('#').trim()
            .endsWith(".m3u8", ignoreCase = true)
        if (unchanged || !isHls) return null
        // The rewriter repackages the transport stream as HLS, so its segments are TS.
        return request.copy(
            url = rewrittenUrl,
            mimeType = CastMediaRequestFactory.MIME_HLS,
            hlsSegmentFormat = request.hlsSegmentFormat ?: CastHlsSegmentFormat.TS
        )
    }
    val isHls = request.mimeType.equals(CastMediaRequestFactory.MIME_HLS, ignoreCase = true)
    // Live IPTV HLS is TS. Without a declared format the receiver may assume another audio segment
    // format and play video with no sound.
    val segmentFormat = request.hlsSegmentFormat
        ?: CastHlsSegmentFormat.TS.takeIf { isHls && request.isLive }
    return request.copy(
        url = rewrittenUrl,
        hlsSegmentFormat = segmentFormat.takeIf { isHls }
    )
}

/** The phone's file server replaces the inaccessible Android URI, not the provider URL. */
internal fun localVideoCastRequest(
    request: CastMediaRequest,
    lanUrl: String,
    mimeType: String
): CastMediaRequest = request.copy(
    url = lanUrl,
    mimeType = mimeType,
    artworkUrl = request.artworkUrl?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) },
    rewriteRequiredReason = null,
    headers = emptyMap(),
    hlsSegmentFormat = null
)

/** Classify before a local file or a converted stream gets its LAN address. */
internal val CastMediaRequest.isOnlineVod: Boolean
    get() = !isLive && !isCastLocalVideoUrl(url)

/** The plugin may need to supply a receiver-safe URL for headers, proxy or local-only access. */
internal suspend fun resolveOnlineVod(request: CastMediaRequest, rewriter: CastUrlRewriter): CastMediaRequest? {
    if (!request.isOnlineVod) return null
    val url = rewriter.rewrite(request)?.takeIf { it.isNotBlank() } ?: return null
    if (request.requiresCastRewrite && url.trim() == request.url.trim()) return null
    if (isCastLocalVideoUrl(url)) return null
    return request.copy(url = url)
}

/** Preserve every existing track (including text) when enabling missing audio. */
internal fun defaultAudioSelection(audioIds: List<Long>, activeIds: LongArray?): LongArray? {
    if (audioIds.isEmpty()) return null
    val active = activeIds?.toList().orEmpty()
    if (active.any { it in audioIds }) return null
    return (active + audioIds.first()).distinct().toLongArray()
}
