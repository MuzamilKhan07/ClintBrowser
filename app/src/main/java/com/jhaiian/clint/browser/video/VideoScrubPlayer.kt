@file:OptIn(markerClass = [UnstableApi::class])

package com.jhaiian.clint.browser.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.jhaiian.clint.browser.webview.GenericUserAgent
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.mediacapture.download.StreamRequestHeaders
import com.jhaiian.clint.util.ignoreErrors
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Muted, lowest-bitrate secondary ExoPlayer bound to a TextureView inside the seek preview card.
 *
 * Handles HLS (TS/fMP4/AES-128/disguised segments), DASH, MP4, WebM, MKV, and local files with
 * hardware decoding, a 20-second back-buffer, fast CLOSEST_SYNC drag seeking, and automatic EXACT
 * frame refinement when the finger slows down.
 */
internal class VideoScrubPlayer(
    context: Context,
    private val onFrameCaptured: (timeMs: Long, bitmap: Bitmap) -> Unit
) {
    companion object {
        private const val MIN_BUFFER_MS = 1_500
        private const val MAX_BUFFER_MS = 3_000
        private const val PLAYBACK_BUFFER_MS = 150
        private const val REBUFFER_BUFFER_MS = 150
        private const val BACK_BUFFER_MS = 20_000
        private const val SEEK_COALESCE_MS = 55L
        private const val EXACT_REFINE_DELAY_MS = 95L
        private const val PREWARM_DELAY_MS = 350L
        private const val SNAPSHOT_MAX_SIDE = 224
        private const val CALL_TIMEOUT_SECONDS = 10L
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = ClintDownloadManager.httpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    var ready by mutableStateOf(false)
        private set
    var hasLiveFrame by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        private set
    var videoAspectRatio by mutableFloatStateOf(16f / 9f)
        private set

    private var player: ExoPlayer? = null
    private var textureView: TextureView? = null
    private var candidates: List<VideoThumbnailVideoSource> = emptyList()
    private var candidateIndex = 0
    private var currentKey: String? = null
    private var suspended = false
    private var released = false
    private var scrubbing = false
    private var durationMs = -1L
    private var pendingTargetMs: Long? = null
    private var lastSeekAt = 0L
    private var lastSeekTargetMs = -1L
    private var lastCapturedBucket = -1L
    private var prewarmTargetMs = 0L

    private val prewarmRunnable = Runnable {
        if (!released && !suspended && candidates.isNotEmpty() && player == null) {
            prepareCurrentCandidate(prewarmTargetMs)
        }
    }

    private val seekRunnable = Runnable {
        val target = pendingTargetMs ?: return@Runnable
        pendingTargetMs = null
        performSeek(target, exact = false)
    }

    private val exactRefineRunnable = Runnable {
        if (!scrubbing || lastSeekTargetMs < 0L) return@Runnable
        performSeek(lastSeekTargetMs, exact = true)
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            textureView?.let { tv -> player?.setVideoTextureView(tv) }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            textureView?.let { tv -> player?.clearVideoTextureView(tv) }
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            if (!active || released) return
            hasLiveFrame = true
            captureSnapshotIfNeeded()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                ready = true
            }
        }

        override fun onRenderedFirstFrame() {
            ready = true
            hasLiveFrame = true
            captureSnapshotIfNeeded()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val dar = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                if (dar.isFinite() && dar > 0f) {
                    videoAspectRatio = dar.coerceIn(0.55f, 2.4f)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (released || suspended) return
            val next = candidateIndex + 1
            if (next < candidates.size) {
                candidateIndex = next
                releasePlayerOnly()
                prepareCurrentCandidate(if (lastSeekTargetMs >= 0L) lastSeekTargetMs else prewarmTargetMs)
            } else {
                releasePlayerOnly()
                active = false
                ready = false
                hasLiveFrame = false
            }
        }
    }

    fun attachTextureView(view: TextureView) {
        if (textureView === view) return
        textureView?.let { old ->
            old.surfaceTextureListener = null
            player?.clearVideoTextureView(old)
        }
        textureView = view
        view.surfaceTextureListener = textureListener
        if (view.isAvailable) {
            player?.setVideoTextureView(view)
        }
    }

    fun updateSources(
        durationMs: Long,
        mediaSources: List<VideoThumbnailVideoSource>,
        directVideoUrl: String?,
        pageUrl: String,
        userAgent: String,
        currentPositionMs: Long,
        suspendForStoryboard: Boolean
    ) {
        if (released) return
        this.durationMs = durationMs
        prewarmTargetMs = currentPositionMs.coerceAtLeast(0L)

        if (suspendForStoryboard || durationMs <= 0L) {
            suspended = true
            mainHandler.removeCallbacks(prewarmRunnable)
            mainHandler.removeCallbacks(seekRunnable)
            mainHandler.removeCallbacks(exactRefineRunnable)
            releasePlayerOnly()
            active = false
            ready = false
            hasLiveFrame = false
            return
        }
        suspended = false

        val built = buildCandidates(mediaSources, directVideoUrl, pageUrl, userAgent)
        if (built.isEmpty()) {
            candidates = emptyList()
            releasePlayerOnly()
            active = false
            ready = false
            hasLiveFrame = false
            return
        }

        val key = built.joinToString("|") { "${it.format}:${it.url}" }
        if (key == currentKey) {
            if (player == null && active) {
                mainHandler.removeCallbacks(prewarmRunnable)
                mainHandler.postDelayed(prewarmRunnable, PREWARM_DELAY_MS)
            }
            return
        }

        currentKey = key
        candidates = built
        candidateIndex = 0
        lastCapturedBucket = -1L
        lastSeekTargetMs = -1L
        active = true
        ready = false
        hasLiveFrame = false
        releasePlayerOnly()

        mainHandler.removeCallbacks(prewarmRunnable)
        mainHandler.postDelayed(prewarmRunnable, PREWARM_DELAY_MS)
    }

    fun onScrub(timeMs: Long) {
        if (released || suspended || !active || durationMs <= 0L) return
        scrubbing = true
        val target = timeMs.coerceIn(0L, durationMs)
        if (player == null && candidates.isNotEmpty()) {
            mainHandler.removeCallbacks(prewarmRunnable)
            prepareCurrentCandidate(target)
            return
        }

        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastSeekAt
        if (lastSeekAt == 0L || elapsed >= SEEK_COALESCE_MS) {
            mainHandler.removeCallbacks(seekRunnable)
            pendingTargetMs = null
            performSeek(target, exact = false)
        } else {
            pendingTargetMs = target
            mainHandler.removeCallbacks(seekRunnable)
            mainHandler.postDelayed(seekRunnable, SEEK_COALESCE_MS - elapsed)
        }

        mainHandler.removeCallbacks(exactRefineRunnable)
        mainHandler.postDelayed(exactRefineRunnable, EXACT_REFINE_DELAY_MS)
    }

    fun onScrubEnd() {
        scrubbing = false
        pendingTargetMs = null
        mainHandler.removeCallbacks(seekRunnable)
        mainHandler.removeCallbacks(exactRefineRunnable)
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        textureView?.let { tv ->
            tv.surfaceTextureListener = null
            player?.clearVideoTextureView(tv)
        }
        textureView = null
        releasePlayerOnly()
        active = false
        ready = false
        hasLiveFrame = false
    }

    private fun performSeek(targetMs: Long, exact: Boolean) {
        val p = player ?: return
        lastSeekAt = SystemClock.elapsedRealtime()
        lastSeekTargetMs = targetMs
        p.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        p.seekTo(targetMs)
    }

    private fun captureSnapshotIfNeeded() {
        if (!scrubbing || lastSeekTargetMs < 0L) return
        val tv = textureView ?: return
        if (!tv.isAvailable || tv.width <= 0 || tv.height <= 0) return
        val bucket = (lastSeekTargetMs / 1000L) * 1000L
        if (bucket == lastCapturedBucket) return
        lastCapturedBucket = bucket

        val ratio = videoAspectRatio.coerceIn(0.55f, 2.4f)
        val snapW: Int
        val snapH: Int
        if (ratio >= 1f) {
            snapW = SNAPSHOT_MAX_SIDE
            snapH = (SNAPSHOT_MAX_SIDE / ratio).roundToInt().coerceAtLeast(1)
        } else {
            snapH = SNAPSHOT_MAX_SIDE
            snapW = (SNAPSHOT_MAX_SIDE * ratio).roundToInt().coerceAtLeast(1)
        }
        val raw = runCatching { tv.getBitmap(snapW, snapH) }.getOrNull() ?: return
        val rgb565 = if (raw.config == Bitmap.Config.RGB_565) raw else {
            val copy = raw.copy(Bitmap.Config.RGB_565, false)
            if (copy != null) {
                raw.recycle()
                copy
            } else raw
        }
        onFrameCaptured(bucket, rgb565)
    }

    private fun prepareCurrentCandidate(startMs: Long) {
        val source = candidates.getOrNull(candidateIndex) ?: return
        if (released || suspended) return
        releasePlayerOnly()

        val trackSelector = DefaultTrackSelector(appContext).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setForceLowestBitrate(true)
                .build()
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, PLAYBACK_BUFFER_MS, REBUFFER_BUFFER_MS)
            .setBackBuffer(BACK_BUFFER_MS, true)
            .build()

        val mediaSource = buildMediaSource(source)
        val exo = ExoPlayer.Builder(appContext)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .build()
            .apply {
                volume = 0f
                playWhenReady = false
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
                addListener(playerListener)
                textureView?.let { if (it.isAvailable) setVideoTextureView(it) }
                setMediaSource(mediaSource, startMs.coerceAtLeast(0L))
                prepare()
            }
        player = exo
        active = true
    }

    private fun releasePlayerOnly() {
        val p = player ?: return
        player = null
        ignoreErrors { p.removeListener(playerListener) }
        ignoreErrors { textureView?.let { p.clearVideoTextureView(it) } }
        ignoreErrors { p.release() }
    }

    private fun buildMediaSource(source: VideoThumbnailVideoSource): MediaSource {
        val fallbackUa = runCatching { GenericUserAgent.resolve(appContext) }.getOrNull().orEmpty()
        val ua = source.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: fallbackUa
        val headersWithOrigin = withOriginHeader(source.headers, source.pageUrl)
        val requestProps = StreamRequestHeaders
            .buildMap(source.url, source.pageUrl, "", "", headersWithOrigin)
            .filterKeys { !it.equals("User-Agent", ignoreCase = true) }

        val dataSourceFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent(ua)
            .setDefaultRequestProperties(requestProps)

        val fmt = source.format.uppercase(Locale.ROOT)
        val ext = source.url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mimeType = when {
            fmt == "HLS" || ext == "m3u8" -> MimeTypes.APPLICATION_M3U8
            fmt == "DASH" || ext == "mpd" -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        val mediaItem = MediaItem.Builder().setUri(source.url).apply {
            if (mimeType != null) setMimeType(mimeType)
        }.build()

        return when {
            fmt == "HLS" || ext == "m3u8" -> HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
            fmt == "DASH" || ext == "mpd" -> DashMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
            else -> ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        }
    }

    private fun buildCandidates(
        mediaSources: List<VideoThumbnailVideoSource>,
        directVideoUrl: String?,
        pageUrl: String,
        userAgent: String
    ): List<VideoThumbnailVideoSource> {
        val baseHeaders = withOriginHeader(
            buildMap {
                if (userAgent.isNotBlank()) put("User-Agent", userAgent)
                if (pageUrl.startsWith("http://", ignoreCase = true) || pageUrl.startsWith("https://", ignoreCase = true)) {
                    put("Referer", pageUrl)
                }
            },
            pageUrl
        )
        val out = ArrayList<VideoThumbnailVideoSource>()
        val seen = HashSet<String>()
        fun add(src: VideoThumbnailVideoSource) {
            if (src.url.isNotBlank() && seen.add(src.url)) out += src
        }

        val vod = mediaSources.filter { !it.isLive }
        // Prefer master playlist (groupUrl) so ExoPlayer can automatically select the lowest-bitrate variant.
        vod.firstOrNull { !it.groupUrl.isNullOrBlank() && (it.format.equals("HLS", true) || it.format.equals("DASH", true)) }?.let { master ->
            add(master.copy(url = master.groupUrl!!, headers = withOriginHeader(master.headers.ifEmpty { baseHeaders }, master.pageUrl.ifBlank { pageUrl })))
        }
        // Fallback to individual variants sorted lowest-height/lowest-bandwidth first.
        vod.sortedWith(compareBy<VideoThumbnailVideoSource> { it.height ?: Int.MAX_VALUE }.thenBy { it.bandwidthBitsPerSec ?: Long.MAX_VALUE })
            .forEach { src ->
                add(src.copy(headers = withOriginHeader(src.headers.ifEmpty { baseHeaders }, src.pageUrl.ifBlank { pageUrl })))
            }
        // Direct non-blob URL from <video>.currentSrc.
        directVideoUrl?.takeIf {
            val lower = it.lowercase(Locale.ROOT)
            lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("file://") || lower.startsWith("content://")
        }?.let { direct ->
            add(VideoThumbnailVideoSource(url = direct, pageUrl = pageUrl, headers = baseHeaders))
        }
        return out.take(4)
    }
}
