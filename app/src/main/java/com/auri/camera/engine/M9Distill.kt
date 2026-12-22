package com.auri.camera.engine

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.ml.FloatTensor
import com.auri.camera.ml.InferenceEngine
import com.auri.camera.ml.InferenceEngines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.max

/**
 * Aspect-preserving 16-aligned `lowres` shape for `m9_distill` (both axes in `[64, 256]`).
 */
data class M9ShapeKey(
    val width: Int,
    val height: Int
) {
    val gridLowW: Int get() = width / 16
    val gridLowH: Int get() = height / 16
    val midW: Int get() = width / 4
    val midH: Int get() = height / 4
}

/**
 * CPU-resident packed RGBA32F affine grid + clipped residual arrays ready for GPU upload.
 */
class M9GridData(
    val shape: M9ShapeKey,
    val midW: Int,
    val midH: Int,
    val a0: FloatArray,
    val a1: FloatArray,
    val a2: FloatArray,
    val res: FloatArray
)

/**
 * GPU-resident RGBA32F textures for `leica_m9_apply_affine.comp`.
 */
class M9GridTextures(
    val shape: M9ShapeKey,
    val a0: GpuImage,
    val a1: GpuImage,
    val a2: GpuImage,
    val res: GpuImage
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            a0.close()
            a1.close()
            a2.close()
            res.close()
        }
    }
}

/**
 * Neural `m9_distill` runner backed by the shared [InferenceEngine] (ONNX Runtime CPU).
 *
 * Uses the derived `m9_distill_lowres.onnx` graph (`lowres` input only -> `/head_grid/Conv_output_0`
 * and `/dec/dec.6/Conv_output_0`), reproducing iOS `LeicaApkEngine.swift` pre/post-processing
 * verbatim:
 * 1. Aspect-preserving 16-aligned `lowres` fit (`[64, 256]`).
 * 2. Encoded sRGB `[0, 1]` NCHW float32 tensor (row 0 = top, RGB).
 * 3. Stage-1 `half_pixel` bilinear resize of `head_grid` from `[lowH/16, lowW/16]` to `[lowH/4, lowW/4]`.
 * 4. Residual clipped to `[-16, 16]` at `[lowH/4, lowW/4]` BEFORE GPU upsampling (iOS wins over ONNX).
 * 5. Four `RGBA32F` textures sampled via manual `half_pixel` bilinear `texelFetch` in
 *    `leica_m9_apply_affine.comp`.
 *
 * For live preview (`applyPreview`), grids refresh asynchronously on `Dispatchers.Default` at
 * ~4.5 Hz (every 220 ms) and NEVER block the preview GL thread.
 */
class M9Distill(
    private val inferenceEngine: InferenceEngine,
    private val modelName: String = InferenceEngines.MODEL_M9_DISTILL_LOWRES,
    private val previewRefreshIntervalMs: Long = DEFAULT_PREVIEW_REFRESH_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ownsScope: Boolean = true,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : AutoCloseable {

    private class PendingGrid(
        val data: M9GridData,
        val generation: Long
    )

    private val previewLock = Any()
    private var previewEpoch: Long = 0L
    private var cachedTextures: M9GridTextures? = null
    private var uploadedGeneration: Long = 0L
    private var pendingGrid: PendingGrid? = null
    private var completedGeneration: Long = 0L
    private var lastRequestedShape: M9ShapeKey? = null
    private var lastRefreshTriggerMs: Long = Long.MIN_VALUE / 4
    private var inFlightEpoch: Long = -1L
    private val closed = AtomicBoolean(false)

    val isModelReady: Boolean
        get() = !closed.get() && inferenceEngine.isModelAvailable(modelName)

    val previewGridGeneration: Long
        get() = synchronized(previewLock) { completedGeneration }

    val hasCachedPreviewGrid: Boolean
        get() = synchronized(previewLock) { cachedTextures != null || pendingGrid != null }

    val isPreviewInferenceInFlight: Boolean
        get() = synchronized(previewLock) { inFlightEpoch == previewEpoch }

    /** Pre-warms the ORT session off the preview thread. */
    fun warmUp() {
        if (!closed.get() && inferenceEngine.isModelAvailable(modelName)) {
            inferenceEngine.warmUp(modelName)
        }
    }

    /**
     * Runs `m9_distill_lowres` synchronously on a prepared NCHW `[1, 3, lowH, lowW]` tensor and
     * performs iOS Stage-1 resize (`lowres/16 -> lowres/4`), residual clipping `[-16, 16]`, and
     * 4-texture RGBA32F packing.
     */
    fun inferGridDataFromNchw(lowresNchw: FloatArray, shape: M9ShapeKey): M9GridData {
        val inputTensor = FloatTensor(
            shape = longArrayOf(1L, 3L, shape.height.toLong(), shape.width.toLong()),
            data = lowresNchw
        )
        val outputs = inferenceEngine.run(
            modelName = modelName,
            inputs = mapOf(INPUT_LOWRES to inputTensor),
            outputNames = OUTPUT_NAMES
        )
        val gridLow = outputs[OUTPUT_HEAD_GRID]
            ?: error("Missing ONNX output '$OUTPUT_HEAD_GRID'")
        val resLow = outputs[OUTPUT_DEC_RESIDUAL]
            ?: error("Missing ONNX output '$OUTPUT_DEC_RESIDUAL'")

        return postProcessOutputs(
            gridLow = gridLow.data,
            resMid = resLow.data,
            shape = shape
        )
    }

    /**
     * Synchronous full-resolution inference: bilinear GPU downscale to `fitLowresShape` (rounded to
     * 8 bits), ORT execution, Stage-1 resize, residual clip, and upload to 4 `RGBA32F` textures.
     * Caller owns the returned [M9GridTextures] and must close it.
     */
    fun inferGrids(gpu: Gpu, input: GpuImage): M9GridTextures {
        val shape = fitLowresShape(input.width, input.height)
        val data = inferGridData(gpu, input, shape)
        return uploadGrids(gpu, data)
    }

    /**
     * Bilinearly resizes [input] to [shape] on GPU and packs the 8-bit-rounded NCHW `[1, 3, H, W]`
     * network input tensor (matching iOS `CIImage.transformed(by:)` rendered to `.RGBA8`).
     */
    fun extractLowresNchw(
        gpu: Gpu,
        input: GpuImage,
        shape: M9ShapeKey = fitLowresShape(input.width, input.height)
    ): FloatArray {
        val rgba = extractLowresRgba(gpu, input, shape)
        return rgbaFloatsToNchw(rgba, shape.width, shape.height)
    }

    /**
     * Bilinearly downscales [input] on GPU and executes ORT synchronously, returning CPU-side
     * [M9GridData] suitable for uploading once and reusing across >16 MP horizontal strips.
     */
    fun inferGridData(
        gpu: Gpu,
        input: GpuImage,
        shape: M9ShapeKey = fitLowresShape(input.width, input.height)
    ): M9GridData {
        val nchw = extractLowresNchw(gpu, input, shape)
        return inferGridDataFromNchw(nchw, shape)
    }

    /** Uploads CPU-packed [M9GridData] to 4 `RGBA32F` textures on the active [Gpu] context. */
    fun uploadGrids(gpu: Gpu, data: M9GridData): M9GridTextures {
        var a0: GpuImage? = null
        var a1: GpuImage? = null
        var a2: GpuImage? = null
        var res: GpuImage? = null
        try {
            a0 = gpu.uploadFloats(data.midW, data.midH, data.a0, Fmt.RGBA32F, linear = true)
            a1 = gpu.uploadFloats(data.midW, data.midH, data.a1, Fmt.RGBA32F, linear = true)
            a2 = gpu.uploadFloats(data.midW, data.midH, data.a2, Fmt.RGBA32F, linear = true)
            res = gpu.uploadFloats(data.midW, data.midH, data.res, Fmt.RGBA32F, linear = true)
            return M9GridTextures(data.shape, a0, a1, a2, res)
        } catch (t: Throwable) {
            a0?.close()
            a1?.close()
            a2?.close()
            res?.close()
            throw t
        }
    }

    /**
     * Applies precomputed [grids] to [input] (whole image or horizontal strip) via
     * `leica_m9_apply_affine.comp`. Leaves [input] untouched and returns a newly acquired [GpuImage].
     */
    fun applyGrids(
        gpu: Gpu,
        input: GpuImage,
        grids: M9GridTextures,
        strip: StripRegion? = null
    ): GpuImage {
        val region = strip ?: StripRegion.full(input)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(
                shader = SHADER_M9_APPLY_AFFINE,
                out = listOf(out),
                inputs = listOf(input, grids.a0, grids.a1, grids.a2, grids.res)
            ) {
                vec2("uTileOrigin", region.tileOriginX.toFloat(), region.tileOriginY.toFloat())
                vec2("uFullSize", region.fullWidth.toFloat(), region.fullHeight.toFloat())
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /**
     * Full-resolution synchronous convenience wrapper (infer + apply).
     */
    fun applyStill(
        gpu: Gpu,
        input: GpuImage,
        strip: StripRegion? = null,
        precomputedGrids: M9GridTextures? = null
    ): GpuImage {
        if (input.width <= 8 || input.height <= 8) return CiOps.copy(gpu, input)
        if (precomputedGrids != null) {
            return applyGrids(gpu, input, precomputedGrids, strip)
        }
        if (!isModelReady) return CiOps.copy(gpu, input)
        return inferGrids(gpu, input).use { grids ->
            applyGrids(gpu, input, grids, strip)
        }
    }

    /**
     * Non-blocking live-preview path (~4.5 Hz async grid refresh).
     *
     * Never blocks the calling preview GL thread on ORT inference:
     * - Uploads any completed background grid on the GL thread (closing the previous textures).
     * - Schedules at most one background ORT inference on `Dispatchers.Default` when the cache is
     *   empty, the aspect shape changed, or [previewRefreshIntervalMs] (~220 ms) has elapsed.
     * - Immediately applies the latest uploaded grid, or returns a copy of [input] on the very
     *   first frame before background warm-up completes.
     */
    fun applyPreview(
        gpu: Gpu,
        input: GpuImage,
        strip: StripRegion? = null
    ): GpuImage {
        if (input.width <= 8 || input.height <= 8 || !isModelReady) {
            return CiOps.copy(gpu, input)
        }
        val region = strip ?: StripRegion.full(input)
        val shape = fitLowresShape(region.fullWidth, region.fullHeight)

        // 1. Promote any completed background grid to GPU textures on this GL thread.
        val uploadCandidate: Pair<PendingGrid, Long>? = synchronized(previewLock) {
            val p = pendingGrid
            if (p != null && p.generation > uploadedGeneration) p to previewEpoch else null
        }
        if (uploadCandidate != null) {
            val (toUpload, uploadEpoch) = uploadCandidate
            val newTex = uploadGrids(gpu, toUpload.data)
            val oldTex = synchronized(previewLock) {
                if (closed.get() || uploadEpoch != previewEpoch) {
                    newTex
                } else {
                    val prev = cachedTextures
                    cachedTextures = newTex
                    uploadedGeneration = toUpload.generation
                    if (pendingGrid === toUpload) pendingGrid = null
                    prev
                }
            }
            oldTex?.close()
        }

        // 2. Decide whether to kick off a single-flight async refresh (~4.5 Hz) for the current epoch.
        val nowMs = clockMs()
        val launchEpoch: Long = synchronized(previewLock) {
            val empty = (cachedTextures == null && pendingGrid == null)
            val shapeChanged = (lastRequestedShape != shape)
            val expired = (nowMs - lastRefreshTriggerMs) >= previewRefreshIntervalMs
            val busyInEpoch = (inFlightEpoch == previewEpoch)
            if (!closed.get() && !busyInEpoch && (empty || shapeChanged || expired)) {
                inFlightEpoch = previewEpoch
                lastRefreshTriggerMs = nowMs
                lastRequestedShape = shape
                previewEpoch
            } else {
                -1L
            }
        }

        if (launchEpoch >= 0L) {
            val rgba = try {
                extractLowresRgba(gpu, input, shape)
            } catch (t: Throwable) {
                synchronized(previewLock) {
                    if (inFlightEpoch == launchEpoch) inFlightEpoch = -1L
                }
                throw t
            }
            try {
                scope.launch {
                    try {
                        val nchw = rgbaFloatsToNchw(rgba, shape.width, shape.height)
                        val gridData = inferGridDataFromNchw(nchw, shape)
                        synchronized(previewLock) {
                            // Drop stale results if clearPreviewCache() or close() advanced the epoch.
                            if (!closed.get() && launchEpoch == previewEpoch) {
                                completedGeneration++
                                pendingGrid = PendingGrid(gridData, completedGeneration)
                            }
                        }
                    } catch (_: Throwable) {
                        // Keep previous cached preview grid alive on transient inference failure
                    } finally {
                        synchronized(previewLock) {
                            if (inFlightEpoch == launchEpoch) inFlightEpoch = -1L
                        }
                    }
                }
            } catch (_: Throwable) {
                synchronized(previewLock) {
                    if (inFlightEpoch == launchEpoch) inFlightEpoch = -1L
                }
            }
        }

        // 3. Immediately apply the latest uploaded preview grids without waiting.
        val activeGrids = synchronized(previewLock) { cachedTextures }
        return if (activeGrids != null && !activeGrids.isClosed) {
            applyGrids(gpu, input, activeGrids, strip)
        } else {
            CiOps.copy(gpu, input)
        }
    }

    /**
     * Releases cached preview GPU textures safely and advances the preview epoch so any
     * in-flight background inference from the previous scene is dropped on completion.
     */
    fun clearPreviewCache() {
        val old = synchronized(previewLock) {
            previewEpoch++
            inFlightEpoch = -1L
            val prev = cachedTextures
            cachedTextures = null
            pendingGrid = null
            uploadedGeneration = 0L
            lastRequestedShape = null
            lastRefreshTriggerMs = Long.MIN_VALUE / 4
            prev
        }
        old?.close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        clearPreviewCache()
        if (ownsScope) {
            scope.cancel()
        }
    }

    private fun extractLowresRgba(
        gpu: Gpu,
        input: GpuImage,
        shape: M9ShapeKey
    ): FloatArray {
        val dst = gpu.image(shape.width, shape.height, Fmt.RGBA16F, linear = false)
        return try {
            gpu.dispatch(SHADER_BILINEAR_RESIZE, listOf(dst), listOf(input))
            gpu.barrier()
            gpu.downloadFloats(dst)
        } finally {
            dst.close()
        }
    }

    companion object {
        const val INPUT_LOWRES = "lowres"
        const val OUTPUT_HEAD_GRID = "/head_grid/Conv_output_0"
        const val OUTPUT_DEC_RESIDUAL = "/dec/dec.6/Conv_output_0"
        val OUTPUT_NAMES: List<String> = listOf(OUTPUT_HEAD_GRID, OUTPUT_DEC_RESIDUAL)

        const val SHADER_M9_APPLY_AFFINE = "leica_m9_apply_affine.comp"
        private const val SHADER_BILINEAR_RESIZE = "ci_bilinear_resize.comp"

        /** 220 ms interval (~4.545 Hz), matching iOS `0.22` s refresh cadence. */
        const val DEFAULT_PREVIEW_REFRESH_MS: Long = 220L

        /**
         * Exact aspect-preserving `M9Distill.fit()` dimension calculator from `LeicaApkEngine.swift`:
         * long edge 256, both edges 16-aligned and clamped to `[64, 256]`.
         */
        fun fitLowresShape(width: Int, height: Int): M9ShapeKey {
            val w = max(1.0, width.toDouble())
            val h = max(1.0, height.toDouble())
            val scale = 256.0 / max(w, h)
            val rawW = w * scale
            val rawH = h * scale
            fun align16(value: Double): Int {
                val q = floor(value / 16.0 + 0.5).toInt() * 16
                return q.coerceIn(64, 256)
            }
            return M9ShapeKey(align16(rawW), align16(rawH))
        }

        /**
         * Converts top-left RGBA floats (`w * h * 4`) to NCHW `[1, 3, h, w]` RGB floats clamped to
         * `[0, 1]` and rounded to 8 bits (`round(v * 255) / 255`), matching iOS `prepareLowresNCHW`
         * (`CIContext.render(..., format: .RGBA8)` + `/ 255.0`).
         */
        fun rgbaFloatsToNchw(rgba: FloatArray, width: Int, height: Int): FloatArray {
            val plane = width * height
            require(rgba.size >= plane * 4) {
                "Expected at least ${plane * 4} RGBA floats, got ${rgba.size}"
            }
            val nchw = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val p = i * 4
                nchw[i] = LeicaSceneMetrics.quantize8Bit(rgba[p])
                nchw[plane + i] = LeicaSceneMetrics.quantize8Bit(rgba[p + 1])
                nchw[2 * plane + i] = LeicaSceneMetrics.quantize8Bit(rgba[p + 2])
            }
            return nchw
        }

        /**
         * Exact `half_pixel` bilinear resize of an NCHW float tensor (`[1, C, srcH, srcW]` ->
         * `[1, C, dstH, dstW]`), matching ONNX `Resize(mode=linear, coordinate_transformation_mode=half_pixel)`
         * and Apple `MPSGraph.resize(..., mode: .bilinear, centerResult: true, alignCorners: false)`.
         */
        fun bilinearResizeNchwHalfPixel(
            src: FloatArray,
            channels: Int,
            srcH: Int,
            srcW: Int,
            dstH: Int,
            dstW: Int
        ): FloatArray {
            val srcPlane = srcH * srcW
            val dstPlane = dstH * dstW
            require(src.size >= channels * srcPlane) {
                "Expected ${channels * srcPlane} floats, got ${src.size}"
            }
            val dst = FloatArray(channels * dstPlane)

            val scaleY = srcH.toFloat() / dstH.toFloat()
            val scaleX = srcW.toFloat() / dstW.toFloat()

            val y0Arr = IntArray(dstH)
            val y1Arr = IntArray(dstH)
            val wyArr = FloatArray(dstH)
            for (y in 0 until dstH) {
                val fy = (y + 0.5f) * scaleY - 0.5f
                val iy = floor(fy).toInt()
                y0Arr[y] = iy.coerceIn(0, srcH - 1)
                y1Arr[y] = (iy + 1).coerceIn(0, srcH - 1)
                wyArr[y] = fy - iy
            }

            val x0Arr = IntArray(dstW)
            val x1Arr = IntArray(dstW)
            val wxArr = FloatArray(dstW)
            for (x in 0 until dstW) {
                val fx = (x + 0.5f) * scaleX - 0.5f
                val ix = floor(fx).toInt()
                x0Arr[x] = ix.coerceIn(0, srcW - 1)
                x1Arr[x] = (ix + 1).coerceIn(0, srcW - 1)
                wxArr[x] = fx - ix
            }

            for (c in 0 until channels) {
                val srcBase = c * srcPlane
                val dstBase = c * dstPlane
                for (y in 0 until dstH) {
                    val row0 = srcBase + y0Arr[y] * srcW
                    val row1 = srcBase + y1Arr[y] * srcW
                    val wy = wyArr[y]
                    val invWy = 1.0f - wy
                    val outRow = dstBase + y * dstW
                    for (x in 0 until dstW) {
                        val x0 = x0Arr[x]
                        val x1 = x1Arr[x]
                        val wx = wxArr[x]
                        val invWx = 1.0f - wx
                        val top = src[row0 + x0] * invWx + src[row0 + x1] * wx
                        val bot = src[row1 + x0] * invWx + src[row1 + x1] * wx
                        dst[outRow + x] = top * invWy + bot * wy
                    }
                }
            }
            return dst
        }

        /**
         * Post-processes raw `m9_distill_lowres` outputs into packed RGBA32F arrays matching
         * iOS `LeicaApkEngine.swift:285-288, 809-838`:
         * - Stage-1 resize of `gridLow` (`[1, 12, lowH/16, lowW/16]` -> `[1, 12, lowH/4, lowW/4]`).
         * - Residual clipped to `[-16, 16]` at `[lowH/4, lowW/4]` before GPU upsampling.
         * - Channel packing: `a0=(0,1,2,9)`, `a1=(3,4,5,10)`, `a2=(6,7,8,11)`, `res=(r0,r1,r2,0)`.
         */
        fun postProcessOutputs(
            gridLow: FloatArray,
            resMid: FloatArray,
            shape: M9ShapeKey
        ): M9GridData {
            val gridMid = bilinearResizeNchwHalfPixel(
                src = gridLow,
                channels = 12,
                srcH = shape.gridLowH,
                srcW = shape.gridLowW,
                dstH = shape.midH,
                dstW = shape.midW
            )
            return packGridMidAndResidual(gridMid, resMid, shape)
        }

        /**
         * Packs Stage-1 resized `gridMid` (`[1, 12, midH, midW]`) and residual `resMid`
         * (`[1, 3, midH, midW]`) into four RGBA32F arrays with residual clipped to `[-16, 16]`.
         */
        fun packGridMidAndResidual(
            gridMid: FloatArray,
            resMid: FloatArray,
            shape: M9ShapeKey
        ): M9GridData {
            val midW = shape.midW
            val midH = shape.midH
            val plane = midW * midH
            require(gridMid.size >= 12 * plane) { "gridMid too small: ${gridMid.size} < ${12 * plane}" }
            require(resMid.size >= 3 * plane) { "resMid too small: ${resMid.size} < ${3 * plane}" }

            val a0 = FloatArray(plane * 4)
            val a1 = FloatArray(plane * 4)
            val a2 = FloatArray(plane * 4)
            val resRgba = FloatArray(plane * 4)

            for (i in 0 until plane) {
                val p = i * 4
                a0[p] = gridMid[0 * plane + i]
                a0[p + 1] = gridMid[1 * plane + i]
                a0[p + 2] = gridMid[2 * plane + i]
                a0[p + 3] = gridMid[9 * plane + i]

                a1[p] = gridMid[3 * plane + i]
                a1[p + 1] = gridMid[4 * plane + i]
                a1[p + 2] = gridMid[5 * plane + i]
                a1[p + 3] = gridMid[10 * plane + i]

                a2[p] = gridMid[6 * plane + i]
                a2[p + 1] = gridMid[7 * plane + i]
                a2[p + 2] = gridMid[8 * plane + i]
                a2[p + 3] = gridMid[11 * plane + i]

                resRgba[p] = resMid[0 * plane + i].coerceIn(-16.0f, 16.0f)
                resRgba[p + 1] = resMid[1 * plane + i].coerceIn(-16.0f, 16.0f)
                resRgba[p + 2] = resMid[2 * plane + i].coerceIn(-16.0f, 16.0f)
                resRgba[p + 3] = 0.0f
            }

            return M9GridData(shape, midW, midH, a0, a1, a2, resRgba)
        }
    }
}
