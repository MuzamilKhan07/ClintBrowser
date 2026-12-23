package com.jhaiian.clint.browser.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.scale
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.mediacapture.download.DashSegmentResolver
import com.jhaiian.clint.mediacapture.download.HlsAesDecryptor
import com.jhaiian.clint.mediacapture.download.HlsKeyInfo
import com.jhaiian.clint.mediacapture.download.HlsSubtitleResolver
import com.jhaiian.clint.mediacapture.download.ResolvedTrack
import com.jhaiian.clint.mediacapture.download.SegmentSpec
import com.jhaiian.clint.mediacapture.download.StreamRequestHeaders
import com.jhaiian.clint.mediacapture.download.TrackKind
import com.jhaiian.clint.util.ignoreErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal data class VideoThumbnailVideoSource(
    val url: String,
    val format: String = "",
    val groupUrl: String? = null,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val width: Int? = null,
    val height: Int? = null,
    val bandwidthBitsPerSec: Long? = null,
    val representationId: String? = null
)

internal class VideoThumbnailPreviewState {
    var frame by mutableStateOf<VideoThumbnailFrame?>(null)
    var loading by mutableStateOf(false)
    var aspectRatio by mutableFloatStateOf(16f / 9f)
    var hasSource by mutableStateOf(false)
    var hasStoryboard by mutableStateOf(false)

    fun reset() {
        frame = null
        loading = false
        aspectRatio = 16f / 9f
        hasSource = false
        hasStoryboard = false
    }
}

private data class TimedSegment(
    val startMs: Long,
    val endMs: Long,
    val spec: SegmentSpec,
    val init: SegmentSpec?,
    val isMp4: Boolean
)

private data class ResolvedSegmentPlan(
    val segments: List<TimedSegment>,
    val headers: Map<String, String>,
    val pageUrl: String,
    val isHls: Boolean
)

private class ProgressiveSession(
    val url: String,
    val pageUrl: String,
    val headers: Map<String, String>,
    val isLocal: Boolean
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class VideoThumbnailProvider(
    context: Context,
    val state: VideoThumbnailPreviewState = VideoThumbnailPreviewState()
) {
    companion object {
        private const val TARGET_WIDTH = 288
        private const val TARGET_HEIGHT = 162
        private const val FRAME_CACHE_MAX_KB = 12 * 1024
        private const val PASSIVE_MAX_FRAMES = 180
        private const val NEAREST_FALLBACK_WINDOW_MS = 15_000L
        private const val REMOTE_COALESCE_MS = 16L
        private const val MAX_VTT_BYTES = 2 * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 4 * 1024 * 1024
        private const val TS_PREFIX_CAP_BYTES = 1536 * 1024
        private const val TS_PACKET_SIZE = 188
        private const val TS_SYNC_BYTE = 0x47.toByte()
        private const val MAX_DATA_URL_CHARS = 180_000
        private const val READ_CHUNK_BYTES = 16 * 1024
        private const val CALL_TIMEOUT_SECONDS = 10L
        private val ATTR_REGEX = Regex("""([A-Za-z0-9\-]+)=("([^"]*)"|[^,]*)""")
        private val VIDEO_CODEC_PREFIXES = listOf("avc1", "avc3", "hev1", "hvc1", "vp8", "vp9", "vp09", "av01", "mp4v")
        private val PROGRESSIVE_EXTENSIONS = setOf("mp4", "m4v", "webm", "mov", "mkv", "3gp", "3g2")
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val extractorDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val httpClient = ClintDownloadManager.httpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val sheetCache = VideoThumbnailSheetCache()
    private val frameCache = object : LruCache<Long, ImageBitmap>(FRAME_CACHE_MAX_KB) {
        override fun sizeOf(key: Long, value: ImageBitmap): Int =
            ((value.width.toLong() * value.height.toLong() * 2L) / 1024L).toInt().coerceAtLeast(1)
    }
    private val passiveFrames = ConcurrentHashMap<Long, ImageBitmap>()
    private val initSegmentCache = ConcurrentHashMap<String, ByteArray>()
    private val triedVttUrls = HashSet<String>()

    private val scrubRequests = MutableStateFlow<Long?>(null)
    private var collectorJob: Job? = null
    private var resolveJob: Job? = null
    private var prefetchJob: Job? = null

    @Volatile private var activeCall: Call? = null
    @Volatile private var durationMs: Long = -1L
    @Volatile private var track: VideoThumbnailTrack? = null
    @Volatile private var trackHeaders: Map<String, String> = emptyMap()
    @Volatile private var trackPageUrl: String = ""
    @Volatile private var segmentPlan: ResolvedSegmentPlan? = null
    @Volatile private var progressiveSession: ProgressiveSession? = null
    @Volatile private var retriever: MediaMetadataRetriever? = null
    @Volatile private var rangeDataSource: BufferedRangeDataSource? = null
    @Volatile private var retrieverKey: String? = null
    @Volatile private var retrieverFailed = false

    private val tempDir = File(appContext.cacheDir, "video_thumb_frames")
    private val tempSegmentFile = File(tempDir, "seg_${UUID.randomUUID()}.bin")

    private var lastConfigKey: String? = null
    private var lastSourceIdentity: String? = null
    private var lastScrubMissAt = 0L
    private var scrubActive = false
    private var lastResolvedSegmentKey: String? = null

    init {
        startCollector()
    }

    fun updateSources(
        durationMs: Long,
        videoWidth: Int,
        videoHeight: Int,
        tracks: List<VideoThumbnailSource>,
        jsCues: List<VideoThumbnailCue>,
        mediaSources: List<VideoThumbnailVideoSource>,
        directVideoUrl: String?,
        pageUrl: String,
        userAgent: String,
        currentPositionMs: Long
    ) {
        this.durationMs = durationMs
        if (videoWidth > 0 && videoHeight > 0) {
            state.aspectRatio = (videoWidth.toFloat() / videoHeight).coerceIn(0.55f, 2.4f)
        }
        if (durationMs <= 0L) {
            state.hasSource = false
            return
        }

        val trackKey = tracks.joinToString("|") { it.url }
        val jsKey = if (jsCues.isEmpty()) "" else "${jsCues.size}:${jsCues.first().imageUrl}"
        val mediaKey = mediaSources.joinToString("|") { "${it.url}@${it.height}@${it.bandwidthBitsPerSec}" }
        val configKey = "$trackKey\u0000$jsKey\u0000$mediaKey\u0000${directVideoUrl.orEmpty()}\u0000$pageUrl"
        if (configKey == lastConfigKey) return

        val primaryIdentity = directVideoUrl?.takeIf { it.isNotBlank() }
            ?: mediaSources.firstOrNull { !it.isLive }?.let { it.groupUrl ?: it.url }
            ?: pageUrl
        val sourceChanged = lastSourceIdentity != null &&
            primaryIdentity.isNotBlank() &&
            lastSourceIdentity != pageUrl &&
            primaryIdentity != lastSourceIdentity
        lastConfigKey = configKey
        if (primaryIdentity.isNotBlank()) lastSourceIdentity = primaryIdentity

        if (sourceChanged) {
            resetCaches()
        }

        val hasAny = jsCues.isNotEmpty() || tracks.isNotEmpty() || !directVideoUrl.isNullOrBlank() || mediaSources.any { !it.isLive }
        state.hasSource = hasAny

        if (jsCues.isNotEmpty()) {
            val parsed = VideoThumbnailTrack(jsCues.sortedBy { it.startMs })
            track = parsed
            trackPageUrl = pageUrl
            trackHeaders = withOriginHeader(buildBaseHeaders(pageUrl, userAgent), pageUrl)
            state.hasStoryboard = true
            prefetchAround(currentPositionMs)
        }

        resolveJob?.cancel()
        resolveJob = scope.launch {
            if (track == null && tracks.isNotEmpty()) {
                for (source in tracks) {
                    if (source.url in triedVttUrls) continue
                    triedVttUrls += source.url
                    val resolved = withContext(Dispatchers.IO) { fetchAndParseVtt(source) }
                    if (resolved != null) {
                        track = resolved
                        trackPageUrl = source.pageUrl.ifBlank { pageUrl }
                        trackHeaders = withOriginHeader(source.headers.ifEmpty { buildBaseHeaders(pageUrl, userAgent) }, trackPageUrl)
                        state.hasStoryboard = true
                        prefetchAround(currentPositionMs)
                        if (scrubActive) scrubRequests.value?.let { applyInstantIfCached(it) }
                        break
                    }
                }
            }

            if (track == null && segmentPlan == null && progressiveSession == null) {
                configureFallbackSource(directVideoUrl, mediaSources, pageUrl, userAgent)
            }
        }
    }

    fun putExternalFrame(timeMs: Long, bitmap: Bitmap) {
        if (durationMs <= 0L) {
            bitmap.recycle()
            return
        }
        val bucket = bucketFor(timeMs)
        val image = bitmap.asImageBitmap()
        frameCache.put(bucket, image)
        if (scrubActive && state.frame == null) {
            state.frame = VideoThumbnailFrame(image)
        }
    }

    fun hasCachedExactFrame(timeMs: Long): Boolean {
        val currentTrack = track
        if (currentTrack != null) {
            val cue = currentTrack.cueAt(timeMs) ?: return false
            return sheetCache.getCached(cue.imageUrl) != null
        }
        val bucket = bucketFor(timeMs)
        return frameCache.get(bucket) != null || passiveFrames.containsKey(bucket)
    }

    fun onPassiveFrame(timeMs: Long, dataUrl: String?) {
        if (dataUrl.isNullOrEmpty() || dataUrl.length > MAX_DATA_URL_CHARS) return
        if (track != null || durationMs <= 0L) return
        val bucket = bucketFor(timeMs)
        if (passiveFrames.containsKey(bucket) || passiveFrames.size >= PASSIVE_MAX_FRAMES) return
        val comma = dataUrl.indexOf(',')
        if (comma < 0 || !dataUrl.substring(0, comma).startsWith("data:image/", ignoreCase = true)) return
        scope.launch(Dispatchers.IO) {
            if (passiveFrames.containsKey(bucket) || passiveFrames.size >= PASSIVE_MAX_FRAMES) return@launch
            val decoded = runCatching {
                val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
            }.getOrNull() ?: return@launch
            passiveFrames[bucket] = decoded
        }
    }

    fun onScrub(timeMs: Long) {
        if (durationMs <= 0L) return
        val target = timeMs.coerceIn(0L, durationMs)
        if (!scrubActive) {
            scrubActive = true
            lastScrubMissAt = 0L
        }
        if (applyInstantIfCached(target)) {
            state.loading = false
            // Still prefetch neighboring sprite sheets when scrubbing VTT storyboards.
            track?.let { t ->
                t.cueAt(target)?.let { cue -> prefetchNeighbors(t, cue.imageUrl) }
            }
            return
        }
        // Show nearest cached frame immediately while fetching the exact target.
        nearestCachedFrame(target)?.let { state.frame = it }
        state.loading = state.hasSource
        if (track == null && scrubRequests.value?.let(::bucketFor) != bucketFor(target)) {
            activeCall?.cancel()
        }
        scrubRequests.value = target
    }

    fun onScrubEnd() {
        scrubActive = false
        scrubRequests.value = null
        activeCall?.cancel()
        state.loading = false
    }

    fun release() {
        resolveJob?.cancel()
        prefetchJob?.cancel()
        collectorJob?.cancel()
        activeCall?.cancel()
        activeCall = null
        scope.cancel()
        sheetCache.clear()
        frameCache.evictAll()
        passiveFrames.clear()
        initSegmentCache.clear()
        releaseRetrieverBlocking()
        ignoreErrors { if (tempSegmentFile.exists()) tempSegmentFile.delete() }
        state.reset()
    }

    private fun resetCaches() {
        resolveJob?.cancel()
        prefetchJob?.cancel()
        activeCall?.cancel()
        activeCall = null
        track = null
        segmentPlan = null
        progressiveSession = null
        lastResolvedSegmentKey = null
        retrieverFailed = false
        triedVttUrls.clear()
        sheetCache.clear()
        frameCache.evictAll()
        passiveFrames.clear()
        initSegmentCache.clear()
        scope.launch(extractorDispatcher) { releaseRetrieverBlocking() }
        state.reset()
    }

    private fun startCollector() {
        collectorJob = scope.launch {
            scrubRequests.collectLatest { target ->
                if (target == null) return@collectLatest
                activeCall?.cancel()
                if (applyInstantIfCached(target)) {
                    state.loading = false
                    return@collectLatest
                }
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - lastScrubMissAt
                if (lastScrubMissAt > 0L && elapsed < REMOTE_COALESCE_MS) {
                    delay(REMOTE_COALESCE_MS - elapsed)
                }
                lastScrubMissAt = SystemClock.elapsedRealtime()

                val frame = resolveFrameFor(target)
                if (frame != null && scrubActive) {
                    state.frame = frame
                    state.aspectRatio = frame.aspectRatio.coerceIn(0.55f, 2.4f)
                }
                if (scrubRequests.value == target) {
                    state.loading = false
                }
            }
        }
    }

    private fun applyInstantIfCached(timeMs: Long): Boolean {
        val currentTrack = track
        if (currentTrack != null) {
            val cue = currentTrack.cueAt(timeMs) ?: return false
            val sheet = sheetCache.getCached(cue.imageUrl) ?: return false
            val frame = currentTrack.frameFrom(cue, sheet.bitmap, sheet.scale)
            state.frame = frame
            state.aspectRatio = frame.aspectRatio.coerceIn(0.55f, 2.4f)
            return true
        }
        val bucket = bucketFor(timeMs)
        val cached = frameCache.get(bucket) ?: passiveFrames[bucket]
        if (cached != null) {
            state.frame = VideoThumbnailFrame(cached)
            return true
        }
        return false
    }

    private fun nearestCachedFrame(timeMs: Long): VideoThumbnailFrame? {
        if (track != null) return null
        val step = bucketStepMs()
        val center = bucketFor(timeMs)
        val maxSteps = (NEAREST_FALLBACK_WINDOW_MS / step).toInt().coerceAtLeast(1)
        for (delta in 1..maxSteps) {
            val after = center + delta * step
            val before = center - delta * step
            val hit = frameCache.get(after) ?: passiveFrames[after]
                ?: if (before >= 0L) frameCache.get(before) ?: passiveFrames[before] else null
            if (hit != null) return VideoThumbnailFrame(hit)
        }
        return null
    }

    private suspend fun resolveFrameFor(targetMs: Long): VideoThumbnailFrame? {
        val currentTrack = track
        if (currentTrack != null) {
            val cue = currentTrack.cueAt(targetMs) ?: return null
            val sheet = sheetCache.load(scope, cue.imageUrl, trackPageUrl, trackHeaders) ?: return null
            prefetchNeighbors(currentTrack, cue.imageUrl)
            return currentTrack.frameFrom(cue, sheet.bitmap, sheet.scale)
        }

        val bucket = bucketFor(targetMs)
        frameCache.get(bucket)?.let { return VideoThumbnailFrame(it) }
        passiveFrames[bucket]?.let { return VideoThumbnailFrame(it) }

        val plan = segmentPlan
        if (plan != null) {
            val image = extractFromSegmentPlan(plan, targetMs, bucket)?.asImageBitmap() ?: return null
            frameCache.put(bucket, image)
            return VideoThumbnailFrame(image)
        }

        val progressive = progressiveSession
        if (progressive != null && !retrieverFailed) {
            val image = extractFromProgressive(progressive, targetMs)?.asImageBitmap() ?: return null
            frameCache.put(bucket, image)
            return VideoThumbnailFrame(image)
        }

        return null
    }

    private fun prefetchAround(timeMs: Long) {
        val currentTrack = track ?: return
        val cue = currentTrack.cueAt(timeMs) ?: currentTrack.cues.firstOrNull() ?: return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            sheetCache.load(scope, cue.imageUrl, trackPageUrl, trackHeaders)
            prefetchNeighbors(currentTrack, cue.imageUrl)
        }
    }

    private fun prefetchNeighbors(currentTrack: VideoThumbnailTrack, currentUrl: String) {
        val index = currentTrack.sheetIndexOf(currentUrl)
        if (index < 0) return
        val neighbors = listOfNotNull(
            currentTrack.sheetUrlAt(index + 1),
            currentTrack.sheetUrlAt(index + 2),
            currentTrack.sheetUrlAt(index - 1)
        )
        neighbors.forEach { url ->
            if (sheetCache.getCached(url) == null && !sheetCache.isFailed(url)) {
                scope.launch { sheetCache.load(scope, url, trackPageUrl, trackHeaders) }
            }
        }
    }

    private suspend fun configureFallbackSource(
        directVideoUrl: String?,
        mediaSources: List<VideoThumbnailVideoSource>,
        pageUrl: String,
        userAgent: String
    ) {
        val baseHeaders = buildBaseHeaders(pageUrl, userAgent)
        // 1. Prefer lowest-bandwidth HLS/DASH VOD variants from MediaCaptureStore
        val vodCandidates = mediaSources.filter { !it.isLive }
        val hls = vodCandidates.filter { it.format.equals("HLS", ignoreCase = true) || isExtension(it.url, "m3u8") }
            .sortedWith(compareBy<VideoThumbnailVideoSource> { it.height ?: Int.MAX_VALUE }.thenBy { it.bandwidthBitsPerSec ?: Long.MAX_VALUE })
        if (hls.isNotEmpty()) {
            val pick = hls.first()
            val key = "hls:${pick.groupUrl ?: pick.url}"
            if (key != lastResolvedSegmentKey) {
                lastResolvedSegmentKey = key
                val headers = pick.headers.ifEmpty { baseHeaders }
                val ref = pick.pageUrl.ifBlank { pageUrl }
                val plan = withContext(Dispatchers.IO) { resolveHlsPlan(pick, ref, headers) }
                if (plan != null) {
                    segmentPlan = plan
                    state.hasSource = true
                    return
                }
            }
        }

        val dash = vodCandidates.filter { it.format.equals("DASH", ignoreCase = true) || isExtension(it.url, "mpd") }
            .sortedWith(compareBy<VideoThumbnailVideoSource> { it.height ?: Int.MAX_VALUE }.thenBy { it.bandwidthBitsPerSec ?: Long.MAX_VALUE })
        if (dash.isNotEmpty()) {
            val pick = dash.first()
            val key = "dash:${pick.groupUrl ?: pick.url}"
            if (key != lastResolvedSegmentKey) {
                lastResolvedSegmentKey = key
                val headers = pick.headers.ifEmpty { baseHeaders }
                val ref = pick.pageUrl.ifBlank { pageUrl }
                val plan = withContext(Dispatchers.IO) { resolveDashPlan(pick, ref, headers) }
                if (plan != null) {
                    segmentPlan = plan
                    state.hasSource = true
                    return
                }
            }
        }

        // 2. Direct progressive video URL (either from <video>.currentSrc or MediaCaptureStore)
        val directCandidate = directVideoUrl?.takeIf {
            val lower = it.lowercase(Locale.ROOT)
            lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("file://") || lower.startsWith("content://")
        }?.takeUnless { isExtension(it, "m3u8") || isExtension(it, "mpd") }
            ?: vodCandidates.firstOrNull {
                val ext = extensionOf(it.url)
                ext in PROGRESSIVE_EXTENSIONS || it.format.uppercase(Locale.ROOT) in PROGRESSIVE_EXTENSIONS.map(String::uppercase)
            }?.url

        if (directCandidate != null) {
            val matched = vodCandidates.firstOrNull { it.url == directCandidate }
            val lower = directCandidate.lowercase(Locale.ROOT)
            progressiveSession = ProgressiveSession(
                url = directCandidate,
                pageUrl = matched?.pageUrl?.ifBlank { pageUrl } ?: pageUrl,
                headers = matched?.headers?.ifEmpty { baseHeaders } ?: baseHeaders,
                isLocal = lower.startsWith("file://") || lower.startsWith("content://")
            )
            state.hasSource = true
        }
    }

    private fun fetchAndParseVtt(source: VideoThumbnailSource): VideoThumbnailTrack? {
        val text = fetchText(source.url, source.pageUrl, source.headers, MAX_VTT_BYTES) ?: return null
        if (HlsSubtitleResolver.looksLikePlaylist(text)) {
            val hlsTrack = HlsSubtitleResolver.resolveTrack(source.url, source.pageUrl, "", source.headers) ?: return null
            if (hlsTrack.segments.isEmpty() || hlsTrack.segments.size > 60) return null
            val merged = HlsSubtitleResolver.downloadAndMerge(hlsTrack, source.pageUrl, "", source.headers, { false }, httpClient)
                ?: return null
            return VideoThumbnailParser.parseVtt(merged, source.url)
        }
        if (!VideoThumbnailParser.isThumbnailVttText(text)) return null
        return VideoThumbnailParser.parseVtt(text, source.url)
    }

    private fun resolveHlsPlan(
        source: VideoThumbnailVideoSource,
        pageUrl: String,
        headers: Map<String, String>
    ): ResolvedSegmentPlan? {
        var playlistUrl = source.url
        var text = fetchText(playlistUrl, pageUrl, headers, MAX_VTT_BYTES) ?: return null
        if (!text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) return null

        // If master playlist, pick lowest resolution / bandwidth video variant!
        if (text.contains("#EXT-X-STREAM-INF")) {
            val lowestVariant = pickLowestHlsVariant(text, playlistUrl) ?: return null
            playlistUrl = lowestVariant
            text = fetchText(playlistUrl, pageUrl, headers, MAX_VTT_BYTES) ?: return null
        }

        val parsed = parseHlsTimedSegments(text, playlistUrl) ?: return null
        return ResolvedSegmentPlan(parsed, headers, pageUrl, isHls = true)
    }

    private fun pickLowestHlsVariant(masterText: String, baseUrl: String): String? {
        var pendingAttrs: Map<String, String>? = null
        var bestUrl: String? = null
        var bestScore = Long.MAX_VALUE
        for (raw in masterText.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingAttrs = parseAttributes(line.substringAfter(":"))
            } else if (line.isNotEmpty() && !line.startsWith("#") && pendingAttrs != null) {
                val attrs = pendingAttrs
                pendingAttrs = null
                val codecs = attrs["CODECS"]?.lowercase(Locale.ROOT)
                val res = attrs["RESOLUTION"]
                val isVideo = res != null || codecs == null || VIDEO_CODEC_PREFIXES.any { codecs.contains(it) }
                if (!isVideo) continue
                val height = res?.substringAfter('x', "")?.toLongOrNull() ?: Long.MAX_VALUE / 4
                val bw = (attrs["AVERAGE-BANDWIDTH"] ?: attrs["BANDWIDTH"])?.toLongOrNull() ?: Long.MAX_VALUE / 4
                val score = if (height < Long.MAX_VALUE / 4) height * 100_000_000L + bw else bw
                if (score < bestScore) {
                    bestScore = score
                    bestUrl = resolveUrl(baseUrl, line)
                }
            }
        }
        return bestUrl
    }

    private fun parseHlsTimedSegments(text: String, playlistUrl: String): List<TimedSegment>? {
        val lines = text.lines()
        var sequenceNumber = 0L
        var lastByteRangeEnd = 0L
        var pendingByteRange: Pair<Long, Long>? = null
        var pendingDurationMs = 0L
        var activeKey: HlsKeyInfo? = null
        var initSegment: SegmentSpec? = null
        var isMp4 = false
        var hasEndlist = false
        var cursorMs = 0L
        val segments = ArrayList<TimedSegment>()

        for (raw in lines) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    sequenceNumber = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-ENDLIST") ->
                    hasEndlist = true
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(":"))
                    val method = attrs["METHOD"] ?: "NONE"
                    activeKey = if (method == "NONE") null else {
                        val uri = attrs["URI"] ?: return null
                        if (!HlsAesDecryptor.isSupported(method)) return null
                        HlsKeyInfo(resolveUrl(playlistUrl, uri), attrs["IV"]?.removePrefix("0x")?.removePrefix("0X"), method)
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(":"))
                    val uri = attrs["URI"] ?: continue
                    val br = attrs["BYTERANGE"]?.let { parseByteRange(it, 0L) }
                    isMp4 = true
                    initSegment = SegmentSpec(
                        url = resolveUrl(playlistUrl, uri),
                        byteRangeOffset = br?.first,
                        byteRangeLength = br?.second,
                        key = activeKey
                    )
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val br = parseByteRange(line.substringAfter(":").trim(), lastByteRangeEnd)
                    pendingByteRange = br
                    lastByteRangeEnd = br.first + br.second
                }
                line.startsWith("#EXTINF:") -> {
                    val secs = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    pendingDurationMs = (secs * 1000.0).toLong().coerceAtLeast(100L)
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val clean = line.substringBefore('?').lowercase(Locale.ROOT)
                    if (!isMp4 && (clean.endsWith(".m4s") || clean.endsWith(".mp4"))) isMp4 = true
                    val br = pendingByteRange
                    pendingByteRange = null
                    val segDur = if (pendingDurationMs > 0L) pendingDurationMs else 4000L
                    pendingDurationMs = 0L
                    val spec = SegmentSpec(
                        url = resolveUrl(playlistUrl, line),
                        byteRangeOffset = br?.first,
                        byteRangeLength = br?.second,
                        sequenceNumber = sequenceNumber,
                        key = activeKey?.let {
                            if (it.ivHex == null) it.copy(ivHex = sequenceIv(sequenceNumber)) else it
                        }
                    )
                    segments += TimedSegment(cursorMs, cursorMs + segDur, spec, initSegment, isMp4)
                    cursorMs += segDur
                    sequenceNumber++
                }
            }
        }
        if (segments.isEmpty() || (!hasEndlist && cursorMs <= 0L)) return null
        return segments
    }

    private fun resolveDashPlan(
        source: VideoThumbnailVideoSource,
        pageUrl: String,
        headers: Map<String, String>
    ): ResolvedSegmentPlan? {
        val mpdUrl = source.groupUrl ?: source.url
        val resolved: ResolvedTrack = DashSegmentResolver.fetch(
            mpdUrl = mpdUrl,
            referer = pageUrl,
            cookies = "",
            userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty(),
            kind = TrackKind.VIDEO,
            targetWidth = source.width,
            targetHeight = source.height,
            targetBandwidth = source.bandwidthBitsPerSec,
            extraHeaders = headers,
            targetRepresentationId = source.representationId
        ) ?: return null
        if (resolved.isLive || resolved.segments.isEmpty()) return null
        val totalMs = ((resolved.durationSeconds ?: (durationMs / 1000.0)) * 1000.0).toLong()
        if (totalMs <= 0L) return null
        val segCount = resolved.segments.size
        val perSegMs = (totalMs / segCount).coerceAtLeast(100L)
        val timed = resolved.segments.mapIndexed { idx, spec ->
            TimedSegment(idx * perSegMs, if (idx == segCount - 1) totalMs else (idx + 1) * perSegMs, spec, resolved.initSegment, true)
        }
        return ResolvedSegmentPlan(timed, headers, pageUrl, isHls = false)
    }

    private suspend fun extractFromSegmentPlan(
        plan: ResolvedSegmentPlan,
        targetMs: Long,
        @Suppress("UNUSED_PARAMETER") bucket: Long
    ): Bitmap? {
        val seg = findSegment(plan.segments, targetMs) ?: return null
        val initBytes = seg.init?.let { init ->
            initSegmentCache[init.url] ?: fetchSegmentBytes(init, plan.pageUrl, plan.headers, truncateTs = false)?.also {
                initSegmentCache[init.url] = it
            }
        }
        val rawBytes = fetchSegmentBytes(seg.spec, plan.pageUrl, plan.headers, truncateTs = !seg.isMp4 && seg.spec.key == null)
            ?: return null
        val mediaBytes = if (seg.spec.key != null) {
            HlsAesDecryptor.decrypt(rawBytes, seg.spec.key, plan.pageUrl, "", "", plan.headers) ?: return null
        } else rawBytes

        val localOffsetUs = ((targetMs - seg.startMs).coerceAtLeast(0L) * 1000L)
        return withContext(extractorDispatcher) {
            extractFrameFromSegmentBytes(initBytes, mediaBytes, localOffsetUs)
        }
    }

    private fun extractFrameFromSegmentBytes(initBytes: ByteArray?, mediaBytes: ByteArray, offsetUs: Long): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            if (!tempDir.exists()) tempDir.mkdirs()
            FileOutputStream(tempSegmentFile).use { out ->
                if (initBytes != null) out.write(initBytes)
                out.write(mediaBytes)
            }
            r.setDataSource(tempSegmentFile.absolutePath)
            val raw = extractScaledFrame(r, offsetUs) ?: extractScaledFrame(r, 0L)
            raw?.let(::toRgb565)
        } catch (_: Exception) {
            null
        } finally {
            ignoreErrors { r.release() }
        }
    }

    private suspend fun extractFromProgressive(session: ProgressiveSession, targetMs: Long): Bitmap? =
        withContext(extractorDispatcher) {
            val r = ensureProgressiveRetriever(session) ?: return@withContext null
            try {
                val raw = extractScaledFrame(r, targetMs.coerceAtLeast(0L) * 1000L) ?: return@withContext null
                toRgb565(raw)
            } catch (_: Exception) {
                null
            }
        }

    private fun ensureProgressiveRetriever(session: ProgressiveSession): MediaMetadataRetriever? {
        val key = "${session.url}|${session.pageUrl}"
        if (retriever != null && retrieverKey == key) return retriever
        releaseRetrieverBlocking()
        val r = MediaMetadataRetriever()
        return try {
            if (session.isLocal) {
                val uri = Uri.parse(session.url)
                if (uri.scheme.equals("file", ignoreCase = true)) {
                    r.setDataSource(uri.path ?: return null)
                } else {
                    r.setDataSource(appContext, uri)
                }
            } else {
                val ds = BufferedRangeDataSource(
                    url = session.url,
                    pageUrl = session.pageUrl,
                    headers = session.headers,
                    client = httpClient,
                    onCallStarted = { activeCall = it }
                )
                rangeDataSource = ds
                r.setDataSource(ds)
            }
            retriever = r
            retrieverKey = key
            r
        } catch (_: Exception) {
            retrieverFailed = true
            ignoreErrors { r.release() }
            ignoreErrors { rangeDataSource?.close() }
            rangeDataSource = null
            null
        }
    }

    private fun releaseRetrieverBlocking() {
        ignoreErrors { retriever?.release() }
        retriever = null
        retrieverKey = null
        ignoreErrors { rangeDataSource?.close() }
        rangeDataSource = null
    }

    private fun extractScaledFrame(r: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            r.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, TARGET_WIDTH, TARGET_HEIGHT)
        } else {
            r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleDown(it, TARGET_WIDTH) }
        }
        return raw
    }

    private fun toRgb565(bitmap: Bitmap): Bitmap {
        if (bitmap.config == Bitmap.Config.RGB_565) return bitmap
        val copy = bitmap.copy(Bitmap.Config.RGB_565, false)
        if (copy != null) {
            bitmap.recycle()
            return copy
        }
        return bitmap
    }

    private fun scaleDown(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width
        val scaled = bitmap.scale(maxWidth, (bitmap.height * ratio).toInt().coerceAtLeast(1))
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private suspend fun fetchSegmentBytes(
        spec: SegmentSpec,
        pageUrl: String,
        headers: Map<String, String>,
        truncateTs: Boolean
    ): ByteArray? = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(spec.url)
        StreamRequestHeaders.apply(builder, spec.url, pageUrl, "", "", withOriginHeader(headers, pageUrl))
        builder.header("Accept-Encoding", "identity")
        if (spec.byteRangeOffset != null && spec.byteRangeLength != null && spec.byteRangeLength > 0L) {
            val end = spec.byteRangeOffset + spec.byteRangeLength - 1
            builder.header("Range", "bytes=${spec.byteRangeOffset}-$end")
        }
        val call = httpClient.newCall(builder.build())
        activeCall = call
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val cap = if (truncateTs) TS_PREFIX_CAP_BYTES else MAX_SEGMENT_BYTES
                val stream = resp.body.byteStream()
                val out = ByteArrayOutputStream(minOf(cap, 128 * 1024))
                val chunk = ByteArray(READ_CHUNK_BYTES)
                while (out.size() < cap) {
                    val read = stream.read(chunk, 0, minOf(chunk.size, cap - out.size()))
                    if (read <= 0) break
                    out.write(chunk, 0, read)
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) return@use null
                if (truncateTs) {
                    val syncStart = findTsSyncOffset(bytes)
                    if (syncStart >= 0) {
                        val available = bytes.size - syncStart
                        val aligned = (available / TS_PACKET_SIZE) * TS_PACKET_SIZE
                        if (aligned > TS_PACKET_SIZE && (syncStart > 0 || aligned < available)) {
                            return@use bytes.copyOfRange(syncStart, syncStart + aligned)
                        }
                    }
                }
                bytes
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun findTsSyncOffset(bytes: ByteArray): Int {
        val maxSearch = minOf(bytes.size - TS_PACKET_SIZE * 2 - 1, 64 * 1024)
        if (maxSearch < 0) return -1
        for (i in 0..maxSearch) {
            if (bytes[i] == TS_SYNC_BYTE &&
                bytes[i + TS_PACKET_SIZE] == TS_SYNC_BYTE &&
                bytes[i + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
            ) {
                return i
            }
        }
        return -1
    }

    private fun fetchText(url: String, pageUrl: String, headers: Map<String, String>, maxBytes: Int): String? {
        val builder = Request.Builder().url(url)
        StreamRequestHeaders.apply(builder, url, pageUrl, "", "", withOriginHeader(headers, pageUrl))
        return try {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(READ_CHUNK_BYTES)
                val stream = resp.body.byteStream()
                while (out.size() < maxBytes) {
                    val read = stream.read(chunk, 0, minOf(chunk.size, maxBytes - out.size()))
                    if (read <= 0) break
                    out.write(chunk, 0, read)
                }
                if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findSegment(segments: List<TimedSegment>, targetMs: Long): TimedSegment? {
        if (segments.isEmpty()) return null
        var low = 0
        var high = segments.lastIndex
        var result = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            val seg = segments[mid]
            if (seg.startMs <= targetMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return segments[result]
    }

    private fun bucketStepMs(): Long = when {
        durationMs <= 5_400_000L -> 1_000L
        else -> 2_000L
    }

    private fun bucketFor(timeMs: Long): Long {
        val step = bucketStepMs()
        return (timeMs.coerceAtLeast(0L) / step) * step
    }

    private fun buildBaseHeaders(pageUrl: String, userAgent: String): Map<String, String> = withOriginHeader(
        buildMap {
            if (userAgent.isNotBlank()) put("User-Agent", userAgent)
            if (pageUrl.startsWith("http://", ignoreCase = true) || pageUrl.startsWith("https://", ignoreCase = true)) {
                put("Referer", pageUrl)
            }
        },
        pageUrl
    )

    private fun parseAttributes(s: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (m in ATTR_REGEX.findAll(s)) {
            val key = m.groupValues[1].uppercase(Locale.ROOT)
            val quoted = m.groupValues[3]
            result[key] = if (quoted.isNotEmpty()) quoted else m.groupValues[2].trim().trim('"')
        }
        return result
    }

    private fun parseByteRange(value: String, previousEnd: Long): Pair<Long, Long> {
        val parts = value.split("@")
        val length = parts[0].trim().toLongOrNull() ?: 0L
        val offset = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: previousEnd
        return offset to length
    }

    private fun sequenceIv(sequenceNumber: Long): String {
        val bytes = ByteArray(16)
        var value = sequenceNumber
        for (i in 15 downTo 0) {
            bytes[i] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun resolveUrl(base: String, relative: String): String {
        val trimmed = relative.trim().trim('"')
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching { URI(base).resolve(trimmed).toString() }.getOrDefault(trimmed)
    }

    private fun extensionOf(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    private fun isExtension(url: String, ext: String): Boolean = extensionOf(url) == ext
}

private class BufferedRangeDataSource(
    private val url: String,
    private val pageUrl: String,
    private val headers: Map<String, String>,
    private val client: okhttp3.OkHttpClient,
    private val onCallStarted: (Call) -> Unit
) : MediaDataSource() {

    companion object {
        private const val BLOCK_BYTES = 128 * 1024
        private const val PIN_HEAD_BLOCKS = 4L
        private const val PIN_TAIL_BLOCKS = 8L
        private const val MAX_MIDDLE_BLOCKS = 96
        private const val READ_CHUNK_BYTES = 16 * 1024
    }

    @Volatile var wasCancelled = false
        private set
    private var totalSize = -1L
    private var rangeSupported = true
    private val pinned = HashMap<Long, ByteArray>()
    private val middle = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > MAX_MIDDLE_BLOCKS
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0L) return -1
        if (size <= 0) return 0
        if (totalSize >= 0L && position >= totalSize) return -1
        var copied = 0
        var current = position
        while (copied < size) {
            val idx = current / BLOCK_BYTES
            val block = blockAt(idx) ?: break
            val inBlock = (current - idx * BLOCK_BYTES).toInt()
            if (inBlock >= block.size) break
            val count = minOf(size - copied, block.size - inBlock)
            System.arraycopy(block, inBlock, buffer, offset + copied, count)
            copied += count
            current += count
            if (block.size < BLOCK_BYTES) break
        }
        return if (copied > 0) copied else -1
    }

    @Synchronized
    override fun getSize(): Long = totalSize

    @Synchronized
    override fun close() {
        pinned.clear()
        middle.clear()
    }

    private fun blockAt(index: Long): ByteArray? {
        pinned[index]?.let { return it }
        middle[index]?.let { return it }
        if (!rangeSupported && index > 0L) return null
        val start = index * BLOCK_BYTES
        if (totalSize >= 0L && start >= totalSize) return null
        val end = if (totalSize >= 0L) minOf(start + BLOCK_BYTES - 1, totalSize - 1) else start + BLOCK_BYTES - 1
        val data = fetchRange(start, end) ?: return null
        val isPinnedTail = totalSize > 0L && index >= ((totalSize - 1) / BLOCK_BYTES) - PIN_TAIL_BLOCKS
        if (index < PIN_HEAD_BLOCKS || isPinnedTail) {
            pinned[index] = data
        } else {
            middle[index] = data
        }
        return data
    }

    private fun fetchRange(start: Long, end: Long): ByteArray? {
        val builder = Request.Builder().url(url)
        StreamRequestHeaders.apply(builder, url, pageUrl, "", "", withOriginHeader(headers, pageUrl))
        builder.header("Accept-Encoding", "identity")
        builder.header("Range", "bytes=$start-$end")
        val want = (end - start + 1).toInt()
        val call = client.newCall(builder.build())
        wasCancelled = false
        onCallStarted(call)
        return try {
            call.execute().use { resp ->
                when (resp.code) {
                    206 -> {
                        resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()?.let { totalSize = it }
                        readFully(resp.body.byteStream(), want)
                    }
                    200 -> {
                        rangeSupported = false
                        resp.header("Content-Length")?.toLongOrNull()?.let { totalSize = it }
                        if (start == 0L) readFully(resp.body.byteStream(), want) else null
                    }
                    else -> null
                }
            }
        } catch (_: Exception) {
            if (call.isCanceled()) wasCancelled = true
            null
        }?.takeIf { it.isNotEmpty() }
    }

    private fun readFully(stream: InputStream, want: Int): ByteArray {
        val out = ByteArrayOutputStream(want)
        val chunk = ByteArray(READ_CHUNK_BYTES)
        while (out.size() < want) {
            val read = stream.read(chunk, 0, minOf(chunk.size, want - out.size()))
            if (read <= 0) break
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }
}
