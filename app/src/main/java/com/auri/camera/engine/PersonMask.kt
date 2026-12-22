package com.auri.camera.engine

import android.graphics.Bitmap
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Raw single-channel person confidence mask (`[0.0, 1.0]`, row-major, top-left origin).
 */
class PersonMaskData(
    val width: Int,
    val height: Int,
    val confidences: FloatArray
) {
    init {
        require(width > 0 && height > 0)
        require(confidences.size == width * height)
    }
}

/**
 * Pluggable backend for person segmentation (defaults to bundled ML Kit Selfie Segmentation).
 */
fun interface PersonMaskBackend {
    /**
     * Generates a person confidence mask from [bitmap] (`accurate = true` for full-res stills,
     * `false` for preview). Returns `null` when no person is present or segmentation fails.
     */
    fun segment(bitmap: Bitmap, accurate: Boolean): PersonMaskData?
}

/**
 * Bundled ML Kit Selfie Segmentation backend (offline, no Play Services network dependency).
 *
 * Replaces Apple Vision `VNGeneratePersonSegmentationRequest` (`LeicaReferenceAndTone.swift`
 * lines 1738-1790). When ML Kit reports no confident person pixels, returns `null` so callers
 * take the exact iOS "no mask" branch.
 */
class MlKitSelfieMaskBackend : PersonMaskBackend, AutoCloseable {
    private val segmenterLock = Any()
    private var fastSegmenter: Segmenter? = null
    private var accurateSegmenter: Segmenter? = null

    private fun segmenterFor(accurate: Boolean): Segmenter = synchronized(segmenterLock) {
        if (accurate) {
            accurateSegmenter ?: Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                    .build()
            ).also { accurateSegmenter = it }
        } else {
            fastSegmenter ?: Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .build()
            ).also { fastSegmenter = it }
        }
    }

    override fun segment(bitmap: Bitmap, accurate: Boolean): PersonMaskData? {
        return try {
            val input = InputImage.fromBitmap(bitmap, 0)
            val mask = Tasks.await(segmenterFor(accurate).process(input), SEGMENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val w = mask.width
            val h = mask.height
            if (w <= 2 || h <= 2) return null

            val buf = mask.buffer
            buf.rewind()
            val count = w * h
            val confidences = FloatArray(count)
            for (i in 0 until count) {
                val c = buf.float
                confidences[i] = if (c.isFinite()) c.coerceIn(0.0f, 1.0f) else 0.0f
            }
            buf.rewind()

            // ML Kit always returns a buffer even when no person is present; return null so
            // applyPersonMaskedFinish matches iOS's exact "no mask" branch.
            if (!PersonMask.hasPerson(confidences, w, h)) {
                return null
            }
            PersonMaskData(w, h, confidences)
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {
        synchronized(segmenterLock) {
            try { fastSegmenter?.close() } catch (_: Throwable) {}
            try { accurateSegmenter?.close() } catch (_: Throwable) {}
            fastSegmenter = null
            accurateSegmenter = null
        }
    }

    companion object {
        private const val SEGMENT_TIMEOUT_MS = 5_000L
    }
}

/**
 * Person segmentation manager matching iOS `LeicaQuality80Engine` preview refresh and full-res
 * mask rules (`LeicaReferenceAndTone.swift` lines 1682-1790):
 * - Preview: non-blocking async refresh every ~0.45s on a <= 256px snapshot, cached and softened
 *   with Gaussian blur radius 3.0.
 * - Full-res: synchronous segmentation on a <= 1024px downscale (avoids 12-50 MP heap bitmaps),
 *   softened with Gaussian blur radius 6.0.
 * - No person: returns `null` so `applyPersonMaskedFinish` returns `graded` unmodified.
 */
class PersonMask(
    private val backend: PersonMaskBackend = MlKitSelfieMaskBackend(),
    private val clockNanos: () -> Long = { System.nanoTime() }
) {
    private val maskLock = Any()
    private var cachedPreviewData: PersonMaskData? = null
    private var previewMaskVersion: Long = 0L
    private var lastMaskTimeNanos: Long = 0L
    private var hasAttemptedPreview: Boolean = false
    private var maskBusy: Boolean = false

    // GPU-thread cache for preview blurred mask (owned by preview GpuContext)
    private var cachedBlurredPreviewTex: GpuImage? = null
    private var cachedBlurredPreviewVersion: Long = -1L

    private val maskExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Auri-PersonMask").apply { isDaemon = true }
    }

    /**
     * Runs [block] with a blurred [Fmt.RGBA16F] person mask [GpuImage] (or `null` when no person
     * is detected / preview mask is not yet available). Manages all mask GPU textures automatically.
     */
    fun <R> withPersonMask(
        gpu: Gpu,
        original: GpuImage,
        isPreview: Boolean,
        block: (GpuImage?) -> R
    ): R {
        if (original.width <= 16 || original.height <= 16) {
            return block(null)
        }
        return if (isPreview) {
            maybeRefreshPreviewMask(gpu, original)
            val data: PersonMaskData?
            val version: Long
            synchronized(maskLock) {
                data = cachedPreviewData
                version = previewMaskVersion
            }
            if (data == null) {
                cachedBlurredPreviewTex?.close()
                cachedBlurredPreviewTex = null
                cachedBlurredPreviewVersion = -1L
                block(null)
            } else {
                var tex = cachedBlurredPreviewTex
                if (tex == null || tex.isClosed || cachedBlurredPreviewVersion != version) {
                    tex?.close()
                    tex = uploadAndBlurMask(gpu, data, PREVIEW_BLUR_RADIUS)
                    cachedBlurredPreviewTex = tex
                    cachedBlurredPreviewVersion = version
                }
                block(tex)
            }
        } else {
            val data = generateMaskSync(gpu, original, accurate = true)
            if (data == null) {
                block(null)
            } else {
                uploadAndBlurMask(gpu, data, ACCURATE_BLUR_RADIUS).use { blurred ->
                    block(blurred)
                }
            }
        }
    }

    /**
     * Generates a freshly owned blurred person mask [GpuImage] for full-resolution still or
     * >16 MP strip processing (caller owns and must close the returned [GpuImage]).
     * Returns `null` when no person is detected.
     */
    fun generateFullResMask(gpu: Gpu, original: GpuImage): GpuImage? {
        if (original.width <= 16 || original.height <= 16) return null
        val data = generateMaskSync(gpu, original, accurate = true) ?: return null
        return uploadAndBlurMask(gpu, data, ACCURATE_BLUR_RADIUS)
    }

    /** Clears cached preview mask data and releases any cached preview GPU texture. */
    fun releaseGpuCache() {
        cachedBlurredPreviewTex?.close()
        cachedBlurredPreviewTex = null
        cachedBlurredPreviewVersion = -1L
        synchronized(maskLock) {
            cachedPreviewData = null
            previewMaskVersion++
            hasAttemptedPreview = false
            lastMaskTimeNanos = 0L
        }
    }

    private fun maybeRefreshPreviewMask(gpu: Gpu, original: GpuImage) {
        val now = clockNanos()
        val shouldRun = synchronized(maskLock) {
            val due = !hasAttemptedPreview || (now - lastMaskTimeNanos) >= PREVIEW_REFRESH_INTERVAL_NS
            if (!maskBusy && due) {
                maskBusy = true
                hasAttemptedPreview = true
                lastMaskTimeNanos = now
                true
            } else {
                false
            }
        }
        if (!shouldRun) return

        val smallBitmap = try {
            downloadDownscaledBitmap(gpu, original, PREVIEW_MAX_EDGE)
        } catch (_: Throwable) {
            synchronized(maskLock) { maskBusy = false }
            return
        }

        maskExecutor.execute {
            try {
                val mask = backend.segment(smallBitmap, accurate = false)
                synchronized(maskLock) {
                    cachedPreviewData = mask
                    previewMaskVersion++
                    maskBusy = false
                }
            } catch (_: Throwable) {
                synchronized(maskLock) {
                    maskBusy = false
                }
            } finally {
                smallBitmap.recycle()
            }
        }
    }

    private fun generateMaskSync(gpu: Gpu, original: GpuImage, accurate: Boolean): PersonMaskData? {
        val maxEdge = if (accurate) FULLRES_MAX_EDGE else PREVIEW_MAX_EDGE
        val bmp = downloadDownscaledBitmap(gpu, original, maxEdge)
        return try {
            backend.segment(bmp, accurate = accurate)
        } finally {
            bmp.recycle()
        }
    }

    private fun downloadDownscaledBitmap(gpu: Gpu, original: GpuImage, maxEdge: Int): Bitmap {
        val longEdge = max(original.width, original.height)
        if (longEdge <= maxEdge) {
            return gpu.download(original)
        }
        val scale = maxEdge.toFloat() / longEdge.toFloat()
        val tw = max(16, (original.width * scale).roundToInt())
        val th = max(16, (original.height * scale).roundToInt())
        return CiOps.lanczosScale(gpu, original, outputWidth = tw, outputHeight = th).use { small ->
            gpu.download(small)
        }
    }

    /**
     * Uploads single-channel mask confidences as [Fmt.RGBA16F] (so linear filtering is guaranteed
     * on Adreno/Mali when upsampled to full resolution) and softens edges with Gaussian blur.
     */
    private fun uploadAndBlurMask(gpu: Gpu, data: PersonMaskData, blurRadius: Float): GpuImage {
        val count = data.width * data.height
        val rgba = FloatArray(count * 4)
        val conf = data.confidences
        for (i in 0 until count) {
            val v = conf[i]
            val p = i * 4
            rgba[p] = v
            rgba[p + 1] = v
            rgba[p + 2] = v
            rgba[p + 3] = 1.0f
        }
        return gpu.uploadFloats(data.width, data.height, rgba, Fmt.RGBA16F, linear = false).use { raw ->
            CiOps.gaussianBlur(gpu, raw, radius = blurRadius)
        }
    }

    companion object {
        const val PREVIEW_REFRESH_INTERVAL_NS = 450_000_000L // 0.45s (~2.2Hz, matches iOS)
        const val PREVIEW_MAX_EDGE = 256
        const val FULLRES_MAX_EDGE = 1024
        const val PREVIEW_BLUR_RADIUS = 3.0f
        const val ACCURATE_BLUR_RADIUS = 6.0f

        const val PERSON_PIXEL_THRESHOLD = 0.50f
        const val MIN_PERSON_FRACTION = 0.002f
        const val MIN_PERSON_PIXELS = 4

        val shared: PersonMask by lazy { PersonMask() }

        /**
         * Determines whether an ML Kit confidence buffer actually contains a person.
         *
         * Returns `false` when no confident foreground region exists so callers take the exact
         * iOS "no mask" branch (`rawMask == nil` -> return `graded` unchanged).
         */
        fun hasPerson(confidences: FloatArray, width: Int, height: Int): Boolean {
            val total = width * height
            if (total <= 0 || confidences.size < total) return false
            val minPixels = max(MIN_PERSON_PIXELS, (total * MIN_PERSON_FRACTION).toInt())
            var count = 0
            for (i in 0 until total) {
                if (confidences[i] >= PERSON_PIXEL_THRESHOLD) {
                    count++
                    if (count >= minPixels) return true
                }
            }
            return false
        }
    }
}
