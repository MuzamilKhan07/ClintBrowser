package com.jhaiian.clint.browser.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.mediacapture.download.StreamRequestHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class VideoThumbnailCrop(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val isPercent: Boolean = false
)

internal data class VideoThumbnailCue(
    val startMs: Long,
    val endMs: Long,
    val imageUrl: String,
    val crop: VideoThumbnailCrop?
)

internal data class VideoThumbnailSource(
    val url: String,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap()
)

internal data class VideoThumbnailFrame(
    val bitmap: ImageBitmap,
    val srcOffset: IntOffset = IntOffset.Zero,
    val srcSize: IntSize = IntSize(bitmap.width, bitmap.height),
    val aspectRatio: Float = if (bitmap.height > 0) bitmap.width.toFloat() / bitmap.height else 16f / 9f
)

internal class VideoThumbnailTrack(val cues: List<VideoThumbnailCue>) {

    val sheetUrls: List<String> = cues.map { it.imageUrl }.distinct()
    private val sheetIndexByUrl: Map<String, Int> = sheetUrls.withIndex().associate { (index, url) -> url to index }

    fun cueAt(timeMs: Long): VideoThumbnailCue? {
        if (cues.isEmpty()) return null
        val target = timeMs.coerceAtLeast(0L)
        var low = 0
        var high = cues.lastIndex
        var candidate = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cue = cues[mid]
            if (cue.startMs <= target) {
                candidate = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (candidate < 0) return cues.first()
        val match = cues[candidate]
        if (target <= match.endMs) return match
        val next = cues.getOrNull(candidate + 1) ?: return match
        return if (abs(target - match.endMs) <= abs(next.startMs - target)) match else next
    }

    fun sheetIndexOf(url: String): Int = sheetIndexByUrl[url] ?: -1

    fun sheetUrlAt(index: Int): String? = sheetUrls.getOrNull(index)

    fun frameFrom(cue: VideoThumbnailCue, bitmap: ImageBitmap, sheetScale: Float = 1f): VideoThumbnailFrame {
        val bw = bitmap.width
        val bh = bitmap.height
        val crop = cue.crop ?: return VideoThumbnailFrame(
            bitmap = bitmap,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(bw, bh),
            aspectRatio = if (bh > 0) bw.toFloat() / bh else 16f / 9f
        )
        val rawX: Int
        val rawY: Int
        val rawW: Int
        val rawH: Int
        if (crop.isPercent) {
            rawX = (bw * crop.x / 100f).roundToInt()
            rawY = (bh * crop.y / 100f).roundToInt()
            rawW = (bw * crop.width / 100f).roundToInt()
            rawH = (bh * crop.height / 100f).roundToInt()
        } else {
            rawX = (crop.x * sheetScale).roundToInt()
            rawY = (crop.y * sheetScale).roundToInt()
            rawW = (crop.width * sheetScale).roundToInt()
            rawH = (crop.height * sheetScale).roundToInt()
        }
        val x = rawX.coerceIn(0, (bw - 1).coerceAtLeast(0))
        val y = rawY.coerceIn(0, (bh - 1).coerceAtLeast(0))
        val w = rawW.coerceIn(1, (bw - x).coerceAtLeast(1))
        val h = rawH.coerceIn(1, (bh - y).coerceAtLeast(1))
        return VideoThumbnailFrame(
            bitmap = bitmap,
            srcOffset = IntOffset(x, y),
            srcSize = IntSize(w, h),
            aspectRatio = w.toFloat() / h
        )
    }
}

internal object VideoThumbnailParser {

    private val LIKELY_TRACK = Regex(
        """thumb|thumbnail|sprite|storyboard|scrub|trickplay|preview|\.bif\b""",
        RegexOption.IGNORE_CASE
    )
    private val IMAGE_REF = Regex(
        """\.(?:jpe?g|png|webp|gif|avif|bmp)(?:[?#]|$)|#xywh=""",
        RegexOption.IGNORE_CASE
    )
    private val TIMING = Regex(
        """(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
    )
    private val XYWH = Regex(
        """#xywh=(percent:)?\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(\d+(?:\.\d+)?)\s*,\s*(\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val CONTROL_PREFIX = Regex("""^(?:WEBVTT|NOTE|STYLE|REGION)(?:\s|$)""", RegexOption.IGNORE_CASE)

    fun isLikelyThumbnailTrack(url: String?, label: String? = null, kind: String? = null): Boolean {
        if (kind.equals("thumbnails", ignoreCase = true)) return true
        val combined = "${url.orEmpty()} ${label.orEmpty()}"
        return LIKELY_TRACK.containsMatchIn(combined)
    }

    fun isThumbnailVttText(text: String): Boolean {
        if (text.contains("#xywh=", ignoreCase = true)) return true
        var timingCount = 0
        var imageCount = 0
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (TIMING.containsMatchIn(trimmed)) {
                timingCount++
            } else if (IMAGE_REF.containsMatchIn(trimmed)) {
                imageCount++
            }
            if (timingCount >= 2 && imageCount >= 2) return true
        }
        return timingCount > 0 && imageCount * 2 >= timingCount
    }

    fun parseVtt(text: String, baseUrl: String): VideoThumbnailTrack? {
        val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val cues = ArrayList<VideoThumbnailCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) {
                i++
                continue
            }
            if (CONTROL_PREFIX.containsMatchIn(line)) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }
            val match = TIMING.find(line)
            if (match == null) {
                i++
                continue
            }
            val g = match.groupValues
            val startMs = toMillis(g[1], g[2], g[3], g[4])
            val endMs = toMillis(g[5], g[6], g[7], g[8])
            i++
            val bodyLine = buildString {
                while (i < lines.size && lines[i].isNotBlank() && !TIMING.containsMatchIn(lines[i])) {
                    val trimmed = lines[i].trim()
                    if (trimmed.isNotEmpty() && isEmpty()) append(trimmed)
                    i++
                }
            }
            if (endMs <= startMs || bodyLine.isEmpty()) continue
            parseCuePayload(bodyLine, baseUrl, startMs, endMs)?.let(cues::add)
        }
        if (cues.isEmpty()) return null
        val imageLike = cues.count { IMAGE_REF.containsMatchIn(it.imageUrl) || it.crop != null }
        if (imageLike * 2 < cues.size) return null
        return VideoThumbnailTrack(cues.sortedBy { it.startMs })
    }

    fun parseJsCues(array: JSONArray?, baseUrl: String): List<VideoThumbnailCue> {
        if (array == null || array.length() == 0) return emptyList()
        val out = ArrayList<VideoThumbnailCue>(array.length().coerceAtMost(1500))
        val limit = array.length().coerceAtMost(1500)
        for (i in 0 until limit) {
            val item = array.optJSONArray(i) ?: continue
            if (item.length() < 3) continue
            val startMs = (item.optDouble(0, -1.0) * 1000.0).toLong()
            val endMs = (item.optDouble(1, -1.0) * 1000.0).toLong()
            val payload = item.optString(2).trim()
            if (startMs < 0L || endMs <= startMs || payload.isEmpty()) continue
            parseCuePayload(payload, baseUrl, startMs, endMs)?.let(out::add)
        }
        return out.sortedBy { it.startMs }
    }

    private fun parseCuePayload(payload: String, baseUrl: String, startMs: Long, endMs: Long): VideoThumbnailCue? {
        val xywh = XYWH.find(payload)
        val rawUrl = if (xywh != null) payload.substring(0, xywh.range.first).trim() else payload.substringBefore('#').trim()
        if (rawUrl.isEmpty() || rawUrl.contains(' ') || rawUrl.contains('<')) return null
        val resolved = resolveUrl(baseUrl, rawUrl) ?: return null
        if (!resolved.startsWith("http://", ignoreCase = true) && !resolved.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val crop = xywh?.let {
            val isPercent = it.groupValues[1].isNotEmpty()
            val x = it.groupValues[2].toDoubleOrNull()?.roundToInt() ?: return@let null
            val y = it.groupValues[3].toDoubleOrNull()?.roundToInt() ?: return@let null
            val w = it.groupValues[4].toDoubleOrNull()?.roundToInt() ?: return@let null
            val h = it.groupValues[5].toDoubleOrNull()?.roundToInt() ?: return@let null
            if (w <= 0 || h <= 0) null else VideoThumbnailCrop(x, y, w, h, isPercent)
        }
        if (crop == null && !IMAGE_REF.containsMatchIn(resolved)) return null
        return VideoThumbnailCue(startMs, endMs, resolved, crop)
    }

    internal fun resolveUrl(baseUrl: String, relative: String): String? {
        val trimmed = relative.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            val scheme = runCatching { URI(baseUrl).scheme }.getOrNull()?.takeIf { it.isNotBlank() } ?: "https"
            return "$scheme:$trimmed"
        }
        if (baseUrl.isBlank()) return null
        return runCatching { URI(baseUrl).resolve(trimmed.replace(" ", "%20")).toString() }.getOrNull()
    }

    private fun toMillis(hours: String, minutes: String, seconds: String, fraction: String): Long {
        val h = hours.toLongOrNull() ?: 0L
        val m = minutes.toLongOrNull() ?: 0L
        val s = seconds.toLongOrNull() ?: 0L
        val f = when (fraction.length) {
            1 -> (fraction.toLongOrNull() ?: 0L) * 100L
            2 -> (fraction.toLongOrNull() ?: 0L) * 10L
            else -> fraction.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L) + (m * 60L) + s) * 1000L + f
    }
}

internal fun originOf(url: String): String? {
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val defaultPort = (scheme.equals("http", true) && uri.port == 80) || (scheme.equals("https", true) && uri.port == 443)
    val port = if (uri.port > 0 && !defaultPort) ":${uri.port}" else ""
    return "$scheme://$host$port"
}

internal fun withOriginHeader(headers: Map<String, String>, pageUrl: String): Map<String, String> {
    if (headers.keys.any { it.equals("Origin", ignoreCase = true) }) return headers
    val origin = originOf(pageUrl) ?: return headers
    return LinkedHashMap(headers).apply { put("Origin", origin) }
}

internal data class VideoThumbnailSheet(val bitmap: ImageBitmap, val scale: Float = 1f)

internal class VideoThumbnailSheetCache {

    companion object {
        private const val MAX_SHEET_BYTES = 8 * 1024 * 1024
        private const val MAX_SHEET_DIMENSION = 4096
        private const val CACHE_MAX_KB = 32 * 1024
        private const val READ_CHUNK_BYTES = 16 * 1024
        private const val CALL_TIMEOUT_SECONDS = 12L
    }

    private val client = ClintDownloadManager.httpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val cache = object : LruCache<String, VideoThumbnailSheet>(CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: VideoThumbnailSheet): Int =
            ((value.bitmap.width.toLong() * value.bitmap.height.toLong() * 2L) / 1024L).toInt().coerceAtLeast(1)
    }

    private val inFlight = ConcurrentHashMap<String, Deferred<VideoThumbnailSheet?>>()
    private val failed: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    fun getCached(url: String): VideoThumbnailSheet? = cache.get(url)

    fun isFailed(url: String): Boolean = url in failed

    suspend fun load(
        scope: CoroutineScope,
        url: String,
        pageUrl: String,
        headers: Map<String, String>
    ): VideoThumbnailSheet? {
        cache.get(url)?.let { return it }
        if (url in failed) return null
        val existing = inFlight[url]
        if (existing != null && existing.isActive) return existing.await()

        val deferred = CompletableDeferred<VideoThumbnailSheet?>()
        val winner = inFlight.putIfAbsent(url, deferred)
        if (winner != null) return winner.await()

        scope.launch(Dispatchers.IO) {
            try {
                val decoded = fetchAndDecode(url, pageUrl, headers)
                if (decoded != null) {
                    cache.put(url, decoded)
                } else {
                    failed += url
                }
                deferred.complete(decoded)
            } catch (e: CancellationException) {
                deferred.cancel(e)
                throw e
            } catch (_: Exception) {
                failed += url
                deferred.complete(null)
            } finally {
                inFlight.remove(url, deferred)
            }
        }
        return deferred.await()
    }

    fun clear() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        failed.clear()
        cache.evictAll()
    }

    private fun fetchAndDecode(url: String, pageUrl: String, headers: Map<String, String>): VideoThumbnailSheet? {
        val builder = Request.Builder().url(url).header("Accept", "image/webp,image/avif,image/*,*/*;q=0.8")
        StreamRequestHeaders.apply(builder, url, pageUrl, "", "", withOriginHeader(headers, pageUrl))
        val bytes = readBytes(builder.build()) ?: return null
        return decodeRgb565(bytes)
    }

    private fun readBytes(request: Request): ByteArray? =
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (contentLength > MAX_SHEET_BYTES) return null
            val stream = resp.body.byteStream()
            val out = ByteArrayOutputStream(if (contentLength in 1..MAX_SHEET_BYTES) contentLength.toInt() else 64 * 1024)
            val chunk = ByteArray(READ_CHUNK_BYTES)
            while (out.size() <= MAX_SHEET_BYTES) {
                val read = stream.read(chunk)
                if (read <= 0) break
                out.write(chunk, 0, read)
            }
            if (out.size() > MAX_SHEET_BYTES || out.size() == 0) null else out.toByteArray()
        }

    private fun decodeRgb565(bytes: ByteArray): VideoThumbnailSheet? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_SHEET_DIMENSION || bounds.outHeight / sample > MAX_SHEET_DIMENSION) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scale = if (bounds.outWidth > 0) bitmap.width.toFloat() / bounds.outWidth else 1f
        return VideoThumbnailSheet(bitmap.asImageBitmap(), scale)
    }
}
