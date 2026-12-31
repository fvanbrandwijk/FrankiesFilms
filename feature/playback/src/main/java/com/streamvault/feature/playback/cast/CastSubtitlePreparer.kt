package com.streamvault.feature.playback.cast

import android.content.Context
import android.util.Log
import android.net.Uri
import android.os.SystemClock
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.isActive
import com.streamvault.feature.playback.api.CastMediaRequest
import com.streamvault.feature.playback.api.CastSubtitleTrack
import com.streamvault.player.SubtitleWebVttConverter
import com.streamvault.player.LocalCastSubtitleReader
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Makes subtitles usable on a Cast receiver: the phone reads or downloads each file (with the
 * headers the receiver cannot send), converts it to WebVTT and serves it on the local network.
 * That covers downloaded and device files, SRT and ASS, and servers without CORS.
 */
@Singleton
class CastSubtitlePreparer internal constructor(
    private val loader: CastSubtitleLoader,
    private val server: CastMediaServer,
    private val converter: (ByteArray, String?, String?) -> String?,
    private val cache: DownloadCaptionCache? = null,
    private val embeddedReader: suspend (String) -> List<MatroskaCastSubtitles.Document> = { emptyList() }
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
        server: CastMediaServer
    ) : this(
        loader = DefaultCastSubtitleLoader(context, okHttpClient),
        server = server,
        converter = SubtitleWebVttConverter::toWebVtt,
        cache = DownloadCaptionCache(context),
        embeddedReader = { readLocalEmbeddedSubtitles(context, it) }
    )

    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Snapshot(val url: String) {
        @Volatile var finished = false
        @Volatile var documents = emptyList<MatroskaCastSubtitles.Document>()
    }
    @Volatile private var current: Snapshot? = null

    // Reserve one receiver URL for a Dutch track still being extracted at LOAD.
    // Activation is deferred until bytes are available, without reloading the film.
    @Volatile private var lateTrack: Pair<String, Snapshot>? = null

    internal fun pendingCaption(url: String): (() -> Boolean)? {
        val (path, snapshot) = lateTrack ?: return null
        if (path != url) return null
        return { dutchDocument(snapshot) != null }
    }

    private fun dutchDocument(snapshot: Snapshot) = snapshot.documents.firstOrNull {
        castLanguagesMatch(it.track.language, "nl") ||
            castLanguagesMatch(castSubtitleLanguage(CastSubtitleTrack("", CAST_MIME_VTT, it.track.language, it.track.label)), "nl")
    }

    @Synchronized
    internal fun beginCast(request: CastMediaRequest) {
        if (!request.isLive && isLocalSubtitleMedia(request.url) && current?.url != request.url) {
            openMovie(request.url)
        }
        prefetched = request.subtitleTracks.sortedByDescending { castLanguagesMatch(castSubtitleLanguage(it), "nl") }
            .distinctBy { it.url }.take(MAX_SUBTITLE_TRACKS).associateWith { externalSource(it) }
    }

    @Volatile private var prefetched = emptyMap<CastSubtitleTrack, () -> ByteArray?>()

    suspend fun indexDownload(url: String) {
        if (isLocalSubtitleMedia(url)) optionalSubtitle { cache?.warm(url) }
    }

    @Synchronized
    internal fun openMovie(url: String) {
        if (!isLocalSubtitleMedia(url)) {
            current = null
            return
        }
        val snapshot = Snapshot(url)
        current = snapshot
        workers.launch {
            val ready = optionalSubtitle { cache?.read(url) }.orEmpty()
            if (ready.isNotEmpty()) {
                snapshot.documents = ready
                snapshot.finished = true
                return@launch
            }
            if (current !== snapshot) return@launch
            // A storage provider may support playback but expose no stable cache key.
            // Read the selected movie independently of the background indexing queue.
            snapshot.documents = optionalSubtitle { embeddedReader(url) }.orEmpty()
            snapshot.finished = true
        }
    }

    // Only the receiver's subtitle HTTP request can wait for the provider.
    private fun externalSource(track: CastSubtitleTrack): () -> ByteArray? {
        val content = CompletableFuture<ByteArray?>()
        workers.launch {
            content.complete(optionalSubtitle { convert(track)?.toByteArray() })
        }
        return { runCatching { content.get(9, TimeUnit.SECONDS) }.getOrNull() }
    }

    /**
     * Returns the tracks to send, pointing at the phone's copies. When the phone cannot serve
     * them (no local network address), falls back to the links the receiver can fetch itself.
     */
    suspend fun prepare(request: CastMediaRequest): List<CastSubtitleTrack> = withContext(Dispatchers.IO) {
        val tracks = request.subtitleTracks
        // The subtitle the phone shows goes first, so it survives the de-duplication and the cap.
        val candidates = tracks.sortedByDescending { it.selected }
            .sortedByDescending { request.trackPreferences.preferDutchSubtitles && castLanguagesMatch(castSubtitleLanguage(it), "nl") }
            .distinctBy { it.url.trim() }
            .take(MAX_SUBTITLE_TRACKS)
        val external = candidates.map { it to (prefetched[it] ?: externalSource(it)) }
        val snapshot = current?.takeIf { !request.isLive && it.url == request.url }
        val scanning = snapshot?.finished == false
        val embedded = if (!request.isLive && isLocalSubtitleMedia(request.url)) {
            snapshot?.documents.orEmpty().map { document ->
                val bytes = document.webVtt.toByteArray()
                CastSubtitleTrack(
                    url = "embedded:${document.track.number}",
                    mimeType = CAST_MIME_VTT,
                    language = document.track.language,
                    label = document.track.label ?: document.track.language
                ) to { bytes }
            }
        } else emptyList()
        // Keep a selected sidecar first, then local embedded tracks; use the receiver's text track menu.
        val pending = if (snapshot != null && scanning && embedded.isEmpty() &&
            request.trackPreferences.preferDutchSubtitles &&
            candidates.isEmpty()) {
            val source: () -> ByteArray? = { dutchDocument(snapshot)?.webVtt?.toByteArray() }
            listOf(CastSubtitleTrack("embedded:pending", CAST_MIME_VTT, "nl") to source)
        } else emptyList()
        val converted = (embedded + external + pending).let { entries ->
            if (request.trackPreferences.preferDutchSubtitles) entries.sortedByDescending {
                castLanguagesMatch(castSubtitleLanguage(it.first), "nl")
            } else entries
        }.take(MAX_SUBTITLE_TRACKS)
        lateTrack = null
        val urls = optionalSubtitle { server.publishSources(converted.map { it.second }) }
        if (urls == null) {
            Log.w(TAG, "No local network address for cast subtitles; sending direct links only")
            return@withContext directlyFetchable(candidates)
        }
        val served = converted.zip(urls) { (track, _), url ->
            if (track.url == "embedded:pending" && snapshot != null) lateTrack = url to snapshot
            track.copy(url = url, mimeType = CAST_MIME_VTT, headers = emptyMap())
        }
        val convertedUrls = converted.mapTo(hashSetOf()) { it.first.url }
        served + directlyFetchable(candidates.filterNot { it.url in convertedUrls })
    }

    fun stop() {
        lateTrack = null
        prefetched = emptyMap()
        server.clearSubtitles()
    }

    /** A broken subtitle or non-seekable file must never abort video playback. */
    private suspend fun <T> optionalSubtitle(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Cast subtitle preparation skipped: ${e.javaClass.simpleName}")
        null
    }

    private suspend fun convert(track: CastSubtitleTrack): String? {
        val data = try {
            loader.load(track) ?: return null
        } catch (e: IOException) {
            Log.w(TAG, "Cast subtitle unavailable: ${e.javaClass.simpleName}")
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return converter(data, track.mimeType.takeIf { it.isNotBlank() }, track.url)
    }

    private fun directlyFetchable(tracks: List<CastSubtitleTrack>): List<CastSubtitleTrack> =
        tracks.filter { it.headers.isEmpty() && castSubtitleMimeType(it.url, it.mimeType) != null }

    private companion object {
        const val TAG = "CastSubtitlePreparer"
        const val MAX_SUBTITLE_TRACKS = 12
    }
}

internal fun interface CastSubtitleLoader {
    /** The file's bytes, or null when it is not a source the phone may read. */
    suspend fun load(track: CastSubtitleTrack): ByteArray?
}

internal class DefaultCastSubtitleLoader(
    private val context: Context,
    okHttpClient: OkHttpClient
) : CastSubtitleLoader {
    private val client = okHttpClient.newBuilder()
        .callTimeout(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override suspend fun load(track: CastSubtitleTrack): ByteArray? {
        val url = track.url.trim()
        return when (url.substringBefore("://", missingDelimiterValue = "").lowercase()) {
            "http", "https" -> download(url, track.headers)
            "file" -> readAppFile(url)
            "content" -> readContentFile(url)
            else -> null
        }
    }

    private fun download(url: String, headers: Map<String, String>): ByteArray? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> runCatching { header(name, value) } }
        }.build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_SUBTITLE_BYTES) return null
            return body.byteStream().readAtMost(MAX_SUBTITLE_BYTES)
        }
    }

    /** Android grants access to files selected with the system file picker. */
    private fun readContentFile(url: String): ByteArray? = try {
        context.contentResolver.openInputStream(Uri.parse(url))?.use { it.readAtMost(MAX_SUBTITLE_BYTES) }
    } catch (_: SecurityException) {
        null
    }

    /** Only files in this app's own storage, where downloaded and picked subtitles are kept. */
    private fun readAppFile(url: String): ByteArray? {
        val file = runCatching { File(URI(url)) }.getOrNull()?.canonicalFile ?: return null
        val allowedRoots = listOfNotNull(context.cacheDir, context.filesDir).map { it.canonicalFile }
        if (allowedRoots.none { root -> file.startsWith(root) }) return null
        if (!file.isFile || file.length() > MAX_SUBTITLE_BYTES) return null
        return file.inputStream().use { it.readAtMost(MAX_SUBTITLE_BYTES) }
    }

    private companion object {
        const val DOWNLOAD_TIMEOUT_SECONDS = 8L
    }
}

/** Subtitle files are small; anything larger is not a subtitle and is not loaded. */
internal const val MAX_SUBTITLE_BYTES = 4L * 1024 * 1024

private fun InputStream.readAtMost(limit: Long): ByteArray? {
    val bytes = readNBytesCompat(limit + 1)
    return bytes.takeIf { it.size <= limit }
}

private fun InputStream.readNBytesCompat(max: Long): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (total < max) {
        val read = read(buffer, 0, minOf(buffer.size.toLong(), max - total).toInt())
        if (read < 0) break
        out.write(buffer, 0, read)
        total += read
    }
    return out.toByteArray()
}


private fun isLocalSubtitleMedia(url: String): Boolean =
    url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

/** Read only the current local video, with its existing Android storage permission. */
internal suspend fun readLocalEmbeddedSubtitles(context: Context, url: String): List<MatroskaCastSubtitles.Document> {
    if (!isLocalSubtitleMedia(url)) return emptyList()
    val job = coroutineContext
    val deadline = SystemClock.elapsedRealtime() + 90_000L
    return try {
        context.contentResolver.openAssetFileDescriptor(Uri.parse(url), "r")?.use { asset ->
            asset.createInputStream().use { stream ->
                val channel = stream.channel
                val offset = asset.startOffset
                val length = asset.declaredLength.takeIf { it >= 0 } ?: (channel.size() - offset)
                val cancelled = { !job.isActive || SystemClock.elapsedRealtime() >= deadline }
                val parsed = try {
                    LocalCastSubtitleReader.read(channel, offset, length, cancelled).map {
                        MatroskaCastSubtitles.Document(
                            MatroskaCastSubtitles.Track(it.number.toLong(), it.language, it.label, "media3"),
                            it.webVtt
                        )
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w("CastSubtitlePreparer", "Media3 subtitle extraction: ${e.javaClass.simpleName}")
                    emptyList()
                }
                // Keep the established MKV reader as a fallback for text the newer extractor missed.
                if (parsed.isNotEmpty() || cancelled()) parsed else
                    MatroskaCastSubtitles.read(channel, offset, length, cancelled)
            }
        }.orEmpty()
    } catch (_: IOException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

