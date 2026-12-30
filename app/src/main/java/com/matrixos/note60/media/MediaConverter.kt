package com.matrixos.note60.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.matrixos.note60.data.MatrixFrame
import com.matrixos.note60.hardware.MatrixSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

enum class MediaPreset(val label: String) {
    AUTO("Auto"),
    SHARP("Nítido"),
    EDGES("Bordes"),
    RETRO("Retro"),
    SILHOUETTE("Silueta")
}

enum class CropMode(val label: String) {
    FILL("Rellenar"),
    FIT("Completo")
}

data class MediaProbeInfo(
    val displayName: String,
    val isVideo: Boolean,
    val durationMs: Long
)

data class DecodedMediaSource(
    val displayName: String,
    val isVideo: Boolean,
    val totalDurationMs: Long,
    val hasBrightBackground: Boolean,
    val frames: List<RawBitmapFrame>
)

data class RawBitmapFrame(
    val workBitmap: Bitmap,
    val durationMs: Int
)

data class ConversionOptions(
    val preset: MediaPreset = MediaPreset.AUTO,
    val cropMode: CropMode = CropMode.FILL,
    val zoom: Float = 1.0f,
    val invertColors: Boolean = false,
    val speedMultiplier: Float = 1.0f,
    val pingPong: Boolean = false,
    val contrast: Float = 1.0f,
    val threshold: Int = 0,
    val gamma: Float = 2.2f
)

/**
 * Pipeline de conversión optimizado para los 288 LEDs monocromáticos (20×15):
 * - Decodificador GIF89a cuadro por cuadro (delays reales + disposal/transparencia).
 * - Decodificador de video con OPTION_CLOSEST y recorte Inicio–Fin (hasta 180 frames, 15..24 FPS).
 * - Downscale con promediado de área + luminancia perceptual + percentiles 2%-98% + Gamma LED + Sobel + Bayer 4x4.
 */
class MediaConverter(context: Context) {

    companion object {
        private const val TAG = "MediaConverter"
        const val MAX_SAMPLED_FRAMES = 180
        private const val WORK_MAX_SIDE = 120
        const val MAX_VIDEO_SPAN_MS = 12_000L

        private val BAYER_4X4 = arrayOf(
            intArrayOf(0, 8, 2, 10),
            intArrayOf(12, 4, 14, 6),
            intArrayOf(3, 11, 1, 9),
            intArrayOf(15, 7, 13, 5)
        )
        private val LED_5_LEVELS = intArrayOf(0, 64, 128, 192, 255)
    }

    private val appContext = context.applicationContext

    suspend fun probeMedia(uri: Uri): Result<MediaProbeInfo> = withContext(Dispatchers.IO) {
        try {
            val resolver = appContext.contentResolver
            val mime = resolver.getType(uri)?.lowercase() ?: ""
            val name = queryDisplayName(uri) ?: "MatrixOS Media"
            val isVideo = mime.startsWith("video/")
            val durationMs = if (isVideo) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(appContext, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.coerceAtLeast(100L) ?: 1000L
                } finally {
                    retriever.release()
                }
            } else {
                0L
            }
            Result.success(MediaProbeInfo(name, isVideo, durationMs))
        } catch (t: Throwable) {
            Log.w(TAG, "probeMedia failed", t)
            Result.failure(t)
        }
    }

    suspend fun decodeUri(
        uri: Uri,
        videoStartMs: Long = 0L,
        videoEndMs: Long = 6000L,
        videoFps: Int = 15
    ): Result<DecodedMediaSource> = withContext(Dispatchers.IO) {
        try {
            val resolver = appContext.contentResolver
            val mime = resolver.getType(uri)?.lowercase() ?: ""
            val name = queryDisplayName(uri) ?: "MatrixOS Media"
            val isVideo = mime.startsWith("video/") || name.lowercase().endsWith(".mp4") || name.lowercase().endsWith(".webm")
            val isGif = mime == "image/gif" || name.lowercase().endsWith(".gif")

            var totalDurationMs = 0L
            val frames = when {
                isVideo -> {
                    val (vidFrames, dur) = decodeVideoSegment(uri, videoStartMs, videoEndMs, videoFps)
                    totalDurationMs = dur
                    vidFrames
                }
                isGif -> {
                    val gifFrames = decodeGifStream(uri)
                    if (gifFrames.isNotEmpty()) {
                        totalDurationMs = gifFrames.sumOf { it.durationMs.toLong() }
                        gifFrames
                    } else {
                        decodeSingleImage(uri)
                    }
                }
                else -> decodeSingleImage(uri)
            }

            if (frames.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("No se pudieron decodificar frames"))
            }

            val brightBg = detectBrightBorderBackground(frames)
            Result.success(
                DecodedMediaSource(
                    displayName = name,
                    isVideo = isVideo,
                    totalDurationMs = totalDurationMs.coerceAtLeast(frames.sumOf { it.durationMs.toLong() }),
                    hasBrightBackground = brightBg,
                    frames = frames
                )
            )
        } catch (t: Throwable) {
            Log.w(TAG, "decodeUri failed", t)
            Result.failure(t)
        }
    }

    fun processFrames(
        source: DecodedMediaSource,
        options: ConversionOptions
    ): List<MatrixFrame> {
        val speed = options.speedMultiplier.coerceIn(0.25f, 4.0f)
        val base = source.frames.map { raw ->
            val adjustedDur = (raw.durationMs / speed).roundToInt().coerceIn(25, 4000)
            MatrixFrame(
                durationMs = adjustedDur,
                pixels20x15 = convertBitmapToMatrix(raw.workBitmap, options)
            )
        }
        return if (options.pingPong && base.size > 2) {
            val reversedMiddle = base.subList(1, base.size - 1).reversed()
            base + reversedMiddle
        } else {
            base
        }
    }

    fun convertBitmapToMatrix(
        src: Bitmap,
        options: ConversionOptions
    ): IntArray {
        val sw = src.width
        val sh = src.height
        if (sw <= 0 || sh <= 0) return IntArray(MatrixSpec.LOGICAL_PIXELS)

        val srcPixels = IntArray(sw * sh)
        src.getPixels(srcPixels, 0, sw, 0, 0, sw, sh)

        // Luminancia perceptual del bitmap fuente
        val srcLuma = FloatArray(sw * sh)
        for (i in srcPixels.indices) {
            val c = srcPixels[i]
            val a = ((c ushr 24) and 0xFF) / 255f
            val r = ((c ushr 16) and 0xFF).toFloat()
            val g = ((c ushr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val yVal = (0.299f * r + 0.587f * g + 0.114f * b) * a
            srcLuma[i] = if (options.invertColors) (255f - yVal) else yVal
        }

        // Si el preset es BORDES (Sobel), calculamos gradientes sobre la resolución fuente antes de promediar área
        val featureLuma = if (options.preset == MediaPreset.EDGES && sw >= 4 && sh >= 4) {
            applySobelEdges(srcLuma, sw, sh)
        } else {
            srcLuma
        }

        // Promediado de área con encuadre (Rellenar vs Completo) y Zoom (1.0..2.5)
        val gridLuma = sampleAreaAveraged(
            src = featureLuma,
            sw = sw,
            sh = sh,
            cropMode = options.cropMode,
            zoom = options.zoom.coerceIn(1.0f, 2.5f)
        )

        // Auto-contraste por percentiles 2%..98%
        val stretched = applyPercentileAutoContrast(gridLuma, lowPct = 0.02f, highPct = 0.98f)

        val out = IntArray(MatrixSpec.LOGICAL_PIXELS)
        val gamma = options.gamma.coerceIn(1.0f, 3.2f)
        val userContrast = options.contrast.coerceIn(0.4f, 3.0f)

        for (y in 0 until MatrixSpec.HEIGHT) {
            for (x in 0 until MatrixSpec.WIDTH) {
                val idx = y * MatrixSpec.WIDTH + x
                if (!MatrixSpec.isPhysicalLed(x, y)) {
                    out[idx] = 0
                    continue
                }
                var v = stretched[idx]
                if (userContrast != 1.0f) {
                    v = ((v - 127.5f) * userContrast + 127.5f).coerceIn(0f, 255f)
                }
                if (options.threshold > 0 && v < options.threshold) {
                    v = 0f
                }

                out[idx] = when (options.preset) {
                    MediaPreset.AUTO -> applyLedGamma(v, blackFloor = 14f, gamma = gamma)
                    MediaPreset.SHARP -> {
                        val boosted = ((v - 127.5f) * 1.8f + 127.5f).coerceIn(0f, 255f)
                        applyLedGamma(boosted, blackFloor = 58f, gamma = (gamma * 0.9f).coerceAtLeast(1.4f))
                    }
                    MediaPreset.EDGES -> {
                        val boosted = (v * 1.35f).coerceIn(0f, 255f)
                        applyLedGamma(boosted, blackFloor = 22f, gamma = 1.6f)
                    }
                    MediaPreset.RETRO -> {
                        val gVal = applyLedGamma(v, blackFloor = 14f, gamma = gamma).toFloat()
                        applyBayer4x4(gVal, x, y)
                    }
                    MediaPreset.SILHOUETTE -> {
                        val cutoff = if (options.threshold > 0) options.threshold.toFloat() else 128f
                        if (v >= cutoff) 255 else 0
                    }
                }
            }
        }
        return out
    }

    private fun sampleAreaAveraged(
        src: FloatArray,
        sw: Int,
        sh: Int,
        cropMode: CropMode,
        zoom: Float
    ): FloatArray {
        val dstW = MatrixSpec.WIDTH
        val dstH = MatrixSpec.HEIGHT
        val out = FloatArray(dstW * dstH)

        val targetAspect = dstW.toFloat() / dstH.toFloat() // 4:3
        val srcAspect = sw.toFloat() / sh.toFloat()

        // Rectángulo virtual en coordenadas normalizadas o de píxel fuente
        val baseW: Float
        val baseH: Float
        if (cropMode == CropMode.FILL) {
            if (srcAspect > targetAspect) {
                baseH = sh.toFloat()
                baseW = baseH * targetAspect
            } else {
                baseW = sw.toFloat()
                baseH = baseW / targetAspect
            }
        } else {
            if (srcAspect > targetAspect) {
                baseW = sw.toFloat()
                baseH = baseW / targetAspect
            } else {
                baseH = sh.toFloat()
                baseW = baseH * targetAspect
            }
        }

        val viewW = baseW / zoom
        val viewH = baseH / zoom
        val viewLeft = (sw - viewW) * 0.5f
        val viewTop = (sh - viewH) * 0.5f

        val cellW = viewW / dstW
        val cellH = viewH / dstH

        for (y in 0 until dstH) {
            val sy0 = (viewTop + y * cellH)
            val sy1 = (sy0 + cellH)
            val iy0 = sy0.toInt()
            val iy1 = kotlin.math.ceil(sy1.toDouble()).toInt()
            for (x in 0 until dstW) {
                val sx0 = (viewLeft + x * cellW)
                val sx1 = (sx0 + cellW)
                val ix0 = sx0.toInt()
                val ix1 = kotlin.math.ceil(sx1.toDouble()).toInt()

                var sum = 0f
                var count = 0
                for (py in iy0 until iy1) {
                    for (px in ix0 until ix1) {
                        if (px in 0 until sw && py in 0 until sh) {
                            sum += src[py * sw + px]
                        }
                        count++
                    }
                }
                out[y * dstW + x] = if (count > 0) (sum / count) else 0f
            }
        }
        return out
    }

    private fun applySobelEdges(src: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val a00 = src[(y - 1) * w + (x - 1)]
                val a01 = src[(y - 1) * w + x]
                val a02 = src[(y - 1) * w + (x + 1)]
                val a10 = src[y * w + (x - 1)]
                val a12 = src[y * w + (x + 1)]
                val a20 = src[(y + 1) * w + (x - 1)]
                val a21 = src[(y + 1) * w + x]
                val a22 = src[(y + 1) * w + (x + 1)]

                val gx = -a00 + a02 - 2f * a10 + 2f * a12 - a20 + a22
                val gy = -a00 - 2f * a01 - a02 + a20 + 2f * a21 + a22
                out[y * w + x] = (hypot(gx, gy) * 0.45f).coerceIn(0f, 255f)
            }
        }
        return out
    }

    private fun applyPercentileAutoContrast(grid: FloatArray, lowPct: Float, highPct: Float): FloatArray {
        val physicalVals = ArrayList<Float>(MatrixSpec.LED_COUNT)
        for (y in 0 until MatrixSpec.HEIGHT) {
            for (x in 0 until MatrixSpec.WIDTH) {
                if (MatrixSpec.isPhysicalLed(x, y)) {
                    physicalVals.add(grid[y * MatrixSpec.WIDTH + x])
                }
            }
        }
        if (physicalVals.isEmpty()) return grid
        physicalVals.sort()
        val low = physicalVals[(physicalVals.lastIndex * lowPct).roundToInt().coerceIn(0, physicalVals.lastIndex)]
        val high = physicalVals[(physicalVals.lastIndex * highPct).roundToInt().coerceIn(0, physicalVals.lastIndex)]
        val span = high - low
        if (span < 22f) return grid.copyOf()

        return FloatArray(grid.size) { i ->
            (((grid[i] - low) / span) * 255f).coerceIn(0f, 255f)
        }
    }

    private fun applyLedGamma(v: Float, blackFloor: Float, gamma: Float): Int {
        if (v <= blackFloor) return 0
        val norm = ((v - blackFloor) / (255f - blackFloor)).coerceIn(0f, 1f)
        return (norm.pow(gamma) * 255f).roundToInt().coerceIn(0, 255)
    }

    private fun applyBayer4x4(value: Float, x: Int, y: Int): Int {
        val thresholdShift = (BAYER_4X4[y and 3][x and 3] / 16f - 0.5f) * 60f
        val dithered = (value + thresholdShift).coerceIn(0f, 255f)
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (lvl in LED_5_LEVELS) {
            val d = kotlin.math.abs(dithered - lvl)
            if (d < bestDist) {
                bestDist = d
                best = lvl
            }
        }
        return best
    }

    private fun detectBrightBorderBackground(frames: List<RawBitmapFrame>): Boolean {
        val sampleCount = minOf(3, frames.size)
        var sum = 0f
        var cnt = 0
        for (i in 0 until sampleCount) {
            val bmp = frames[i].workBitmap
            val w = bmp.width
            val h = bmp.height
            if (w <= 2 || h <= 2) continue
            for (x in 0 until w) {
                sum += pixelLuma(bmp.getPixel(x, 0))
                sum += pixelLuma(bmp.getPixel(x, h - 1))
                cnt += 2
            }
            for (y in 1 until h - 1) {
                sum += pixelLuma(bmp.getPixel(0, y))
                sum += pixelLuma(bmp.getPixel(w - 1, y))
                cnt += 2
            }
        }
        return cnt > 0 && (sum / cnt) > 180f
    }

    private fun pixelLuma(c: Int): Float {
        val a = ((c ushr 24) and 0xFF) / 255f
        val r = ((c ushr 16) and 0xFF).toFloat()
        val g = ((c ushr 8) and 0xFF).toFloat()
        val b = (c and 0xFF).toFloat()
        return (0.299f * r + 0.587f * g + 0.114f * b) * a
    }

    private fun decodeGifStream(uri: Uri): List<RawBitmapFrame> {
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                GifDecoder.decode(stream).map { gf ->
                    RawBitmapFrame(workBitmap = resizeWorkBitmap(gf.bitmap), durationMs = gf.delayMs)
                }
            }.orEmpty()
        } catch (e: Throwable) {
            Log.w(TAG, "GifDecoder failed, falling back to ImageDecoder", e)
            emptyList()
        }
    }

    private fun decodeSingleImage(uri: Uri): List<RawBitmapFrame> {
        val source = ImageDecoder.createSource(appContext.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
        return listOf(RawBitmapFrame(workBitmap = resizeWorkBitmap(bitmap), durationMs = 1500))
    }

    private fun decodeVideoSegment(
        uri: Uri,
        requestedStartMs: Long,
        requestedEndMs: Long,
        requestedFps: Int
    ): Pair<List<RawBitmapFrame>, Long> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, uri)
            val totalDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(100L)
                ?: 1000L

            val startMs = requestedStartMs.coerceIn(0L, (totalDurationMs - 200L).coerceAtLeast(0L))
            val maxSpanEnd = minOf(totalDurationMs, startMs + MAX_VIDEO_SPAN_MS)
            val endMs = requestedEndMs.coerceIn((startMs + 400L).coerceAtMost(totalDurationMs), maxSpanEnd)
            val spanMs = (endMs - startMs).coerceAtLeast(250L)

            val fps = requestedFps.coerceIn(4, 24)
            val count = ((spanMs * fps) / 1000L).toInt().coerceIn(4, MAX_SAMPLED_FRAMES)
            val stepMs = spanMs.toFloat() / count.toFloat()
            val frameDurationMs = stepMs.roundToInt().coerceAtLeast(33)

            val out = ArrayList<RawBitmapFrame>(count)
            for (i in 0 until count) {
                val timeUs = (startMs + (i * stepMs).roundToInt()) * 1000L
                val frameBmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                val softwareBmp = if (frameBmp.config != Bitmap.Config.ARGB_8888) {
                    frameBmp.copy(Bitmap.Config.ARGB_8888, false).also { frameBmp.recycle() }
                } else {
                    frameBmp
                }
                out.add(RawBitmapFrame(workBitmap = resizeWorkBitmap(softwareBmp), durationMs = frameDurationMs))
            }
            out to totalDurationMs
        } finally {
            retriever.release()
        }
    }

    private fun resizeWorkBitmap(src: Bitmap): Bitmap {
        val maxSide = max(src.width, src.height)
        if (maxSide <= WORK_MAX_SIDE) return src
        val scale = WORK_MAX_SIDE.toFloat() / maxSide.toFloat()
        val nw = (src.width * scale).roundToInt().coerceAtLeast(20)
        val nh = (src.height * scale).roundToInt().coerceAtLeast(15)
        return Bitmap.createScaledBitmap(src, nw, nh, true).also {
            if (it !== src) src.recycle()
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Throwable) {
            null
        }
    }
}
