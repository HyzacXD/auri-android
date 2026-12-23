package com.auri.camera.raw

import android.opengl.GLES31
import android.util.Log
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Point2F
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Complete GPU RAW development and HDR+ burst pipeline (replaces iOS `CIRAWFilter` and Deep Fusion).
 *
 * Memory-bounded execution:
 * - Images above [DEFAULT_STRIP_THRESHOLD_PIXELS] (4 MP — memory-based strip limit keeping 12.6 MP
 *   `4096x3072` peak GPU memory well below 400 MB across all styles and burst sizes) run in
 *   32-row-aligned horizontal strips with a 96-row halo (aligned to Bayer 2x2, 5-level LTM pyramid
 *   16x, and 32x32 burst-alignment tiles for <= 1/255 strip-vs-whole-image parity).
 * - LTM packs `(yShort, yLong, wShort, wLong)` into a single `RGBA16F` luminance pyramid collapsed
 *   bottom-up on the fly; Detail+Sharpen packs all 3 luminance frequency bands into one `RGBA16F`.
 * - Intermediate textures are closed as soon as consumed, unused format caches are trimmed, and
 *   `glFinish()` flushes deleted strip allocations between strips.
 */
object RawDeveloper {

    private const val TAG = "AuriRaw"

    /**
     * Memory-based strip threshold: above 4 MP, horizontal strips keep peak GPU memory at 12.6 MP
     * (`4096x3072`) well below 400 MB in all styles and burst sizes (~210 MB total including output).
     */
    const val DEFAULT_STRIP_THRESHOLD_PIXELS: Long = 4_000_000L

    /** Strip interior height (multiple of 32 for Bayer + 5-level LTM + 32x32 align tile phase). */
    const val DEFAULT_STRIP_HEIGHT: Int = 768

    /** Strip overlap halo in rows (multiple of 32; covers 3-pass a-trous chroma, 5-level LTM & align). */
    const val STRIP_HALO_ROWS: Int = 96

    /**
     * Bench, noise in black: 1.00 to 0.45 levels at ISO 400, 1.33 to 0.61 at 800, 1.58 to 0.73 at 1600. Black cloth keeps
     * 96, 91 and 76 % of its contrast (99, 96, 90 before); with full strength in the later passes only 56 % at ISO 1600.
     */
    private const val ENLARGED_SHADOW_NR = 0.5f
    private const val ENLARGED_LATER_NR = 0.25f

    /**
     * Develops a single [RawFrame] on the active [Gpu] thread.
     *
     * @param exposureGain Optional linear exposure gain applied after Bayer unpack/merge (default `1.0f`;
     *   combined multiplicatively with `meta.baselineExposure` and `meta.postRawSensitivityBoost / 100`).
     */
    fun developSingle(
        gpu: Gpu,
        frame: RawFrame,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        styleParamsOverride: RawStyleParams? = null,
        exposureGain: Float = 1.0f,
        stripThresholdPixels: Long = DEFAULT_STRIP_THRESHOLD_PIXELS,
        stripHeight: Int = DEFAULT_STRIP_HEIGHT,
        printTiming: Boolean = true
    ): RawDevelopResult = developBurst(
        gpu = gpu,
        frames = listOf(frame),
        style = style,
        isoOverride = isoOverride,
        styleParamsOverride = styleParamsOverride,
        exposureGain = exposureGain,
        stripThresholdPixels = stripThresholdPixels,
        stripHeight = stripHeight,
        printTiming = printTiming
    )

    /**
     * Develops an HDR+ burst (or single frame) on the active [Gpu] thread.
     *
     * @param exposureGain Linear exposure gain applied after HDR+ Bayer merge to restore target
     *   brightness of an underexposed burst (e.g. pass `HdrBurstPlan.hdrRatio` from [RawCapturePolicy.planHdrBurst]).
     *   Combined multiplicatively with `2^baselineExposure` and `postRawSensitivityBoost / 100`.
     */
    fun developBurst(
        gpu: Gpu,
        frames: List<RawFrame>,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        styleParamsOverride: RawStyleParams? = null,
        preferredRefIndex: Int = -1,
        exposureGain: Float = 1.0f,
        stripThresholdPixels: Long = DEFAULT_STRIP_THRESHOLD_PIXELS,
        stripHeight: Int = DEFAULT_STRIP_HEIGHT,
        collectAlignmentStats: Boolean = false,
        printTiming: Boolean = true
    ): RawDevelopResult {
        require(frames.isNotEmpty()) { "developBurst requires at least one RawFrame" }
        val tStart = System.nanoTime()
        val fullW = frames[0].activeWidth
        val fullH = frames[0].activeHeight
        val useStrips = fullW.toLong() * fullH.toLong() > stripThresholdPixels

        val refIdx = when {
            frames.size == 1 -> 0
            preferredRefIndex in frames.indices -> preferredRefIndex
            useStrips -> RawHdrMerger.selectSharpestReference(gpu, frames)
            else -> -1
        }

        val statsFrame = frames[if (refIdx >= 0) refIdx else 0]
        val setup = setup(gpu, statsFrame, style, isoOverride, styleParamsOverride, exposureGain)
        val (styleParams, resolvedColor, postMergeGain, ltmPreGain, lscTex) = setup
        try {
            val result = if (!useStrips) {
                developWholeImage(
                    gpu = gpu,
                    frames = frames,
                    style = style,
                    styleParams = styleParams,
                    preferredRefIndex = refIdx,
                    resolvedColor = resolvedColor,
                    postMergeGain = postMergeGain,
                    lscTex = lscTex,
                    ltmPreGain = ltmPreGain,
                    collectAlignmentStats = collectAlignmentStats,
                    tStart = tStart
                )
            } else {
                developInStrips(
                    gpu = gpu,
                    frames = frames,
                    style = style,
                    styleParams = styleParams,
                    refIdx = if (refIdx >= 0) refIdx else 0,
                    resolvedColor = resolvedColor,
                    postMergeGain = postMergeGain,
                    lscTex = lscTex,
                    ltmPreGain = ltmPreGain,
                    stripHeight = max(64, (stripHeight + 31) and 31.inv()),
                    collectAlignmentStats = collectAlignmentStats,
                    tStart = tStart
                )
            }
            if (printTiming) {
                logTiming(result.timing)
            }
            return result
        } finally {
            lscTex.close()
        }
    }

    /** What all strips of a photo share. Owns [lscTex]. */
    internal data class Setup(
        val styleParams: RawStyleParams, val color: RawColorScience.ResolvedColor, val postMergeGain: Float, val ltmPreGain: Float,
        val lscTex: GpuImage
    )

    internal fun setup(
        gpu: Gpu, frame: RawFrame, style: RawDevelopmentStyle, isoOverride: Float? = null, styleParamsOverride: RawStyleParams? = null,
        exposureGain: Float = 1f
    ): Setup {
        // ISO-dependent noise reduction uses effective ISO (sensorIso * postRawSensitivityBoost / 100)
        val effectiveIso = isoOverride ?: frame.meta.effectiveIso()
        val styleParams = styleParamsOverride ?: RawStyleParams.fromStyle(style, effectiveIso)
        val resolvedColor = RawColorScience.resolveColor(frame.meta)

        val postMergeGain = RawExposureMath.totalPostMergeLinearGain(
            baselineExposureEv = frame.meta.baselineExposure,
            postRawSensitivityBoost = frame.meta.postRawSensitivityBoost,
            burstExposureGain = exposureGain
        )

        // Whole-image scene statistics measured ONCE (never per strip!) for LTM synthetic gain
        val ltmPreGain = if (!styleParams.outputLinear && styleParams.localToneMapAmount > 1e-5f) {
            computeWholeImageLtmGain(frame, resolvedColor, styleParams.localToneMapAmount, postMergeGain)
        } else {
            1.0f
        }

        return Setup(styleParams, resolvedColor, postMergeGain, ltmPreGain, uploadLscTexture(gpu, frame.meta))
    }

    /** Develops a DNG file from storage (for Auri Lab and offline tests) on the active [Gpu] thread. */
    fun developDng(
        gpu: Gpu,
        file: File,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        styleParamsOverride: RawStyleParams? = null,
        exposureGain: Float = 1.0f,
        applyDefaultCrop: Boolean = true,
        applyOrientation: Boolean = true,
        stripThresholdPixels: Long = DEFAULT_STRIP_THRESHOLD_PIXELS,
        printTiming: Boolean = true
    ): RawDevelopResult = DngReader.read(file).use { frame ->
        developDngFrame(
            gpu = gpu,
            frame = frame,
            style = style,
            isoOverride = isoOverride,
            styleParamsOverride = styleParamsOverride,
            exposureGain = exposureGain,
            applyDefaultCrop = applyDefaultCrop,
            applyOrientation = applyOrientation,
            stripThresholdPixels = stripThresholdPixels,
            printTiming = printTiming
        )
    }

    /** Develops in-memory DNG bytes (e.g. from Lab / Library) on the active [Gpu] thread. */
    fun developDng(
        gpu: Gpu,
        dngBytes: ByteArray,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        styleParamsOverride: RawStyleParams? = null,
        exposureGain: Float = 1.0f,
        applyDefaultCrop: Boolean = true,
        applyOrientation: Boolean = true,
        stripThresholdPixels: Long = DEFAULT_STRIP_THRESHOLD_PIXELS,
        printTiming: Boolean = true
    ): RawDevelopResult = DngReader.read(dngBytes).use { frame ->
        developDngFrame(
            gpu = gpu,
            frame = frame,
            style = style,
            isoOverride = isoOverride,
            styleParamsOverride = styleParamsOverride,
            exposureGain = exposureGain,
            applyDefaultCrop = applyDefaultCrop,
            applyOrientation = applyOrientation,
            stripThresholdPixels = stripThresholdPixels,
            printTiming = printTiming
        )
    }

    /** Coroutine helper developing a single frame on [GpuContext.stills]. */
    suspend fun developSingleAsync(
        frame: RawFrame,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        exposureGain: Float = 1.0f,
        context: GpuContext = GpuContext.stills
    ): RawDevelopResult = context.submit {
        developSingle(this, frame, style, isoOverride, exposureGain = exposureGain)
    }

    /** Coroutine helper developing an HDR+ burst on [GpuContext.stills]. */
    suspend fun developBurstAsync(
        frames: List<RawFrame>,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        exposureGain: Float = 1.0f,
        context: GpuContext = GpuContext.stills
    ): RawDevelopResult = context.submit {
        developBurst(this, frames, style, isoOverride, exposureGain = exposureGain)
    }

    /** Coroutine helper developing a DNG file from storage on [GpuContext.stills]. */
    suspend fun developDngAsync(
        file: File,
        style: RawDevelopmentStyle,
        isoOverride: Float? = null,
        exposureGain: Float = 1.0f,
        context: GpuContext = GpuContext.stills
    ): RawDevelopResult = context.submit {
        developDng(this, file, style, isoOverride, exposureGain = exposureGain)
    }

    private fun developDngFrame(
        gpu: Gpu,
        frame: RawFrame,
        style: RawDevelopmentStyle,
        isoOverride: Float?,
        styleParamsOverride: RawStyleParams?,
        exposureGain: Float,
        applyDefaultCrop: Boolean,
        applyOrientation: Boolean,
        stripThresholdPixels: Long,
        printTiming: Boolean
    ): RawDevelopResult {
        val base = developSingle(
            gpu = gpu,
            frame = frame,
            style = style,
            isoOverride = isoOverride,
            styleParamsOverride = styleParamsOverride,
            exposureGain = exposureGain,
            stripThresholdPixels = stripThresholdPixels,
            printTiming = false
        )
        var current = base.image
        try {
            if (applyDefaultCrop) {
                val dc = frame.meta.defaultCrop
                if (dc != null && dc.isValid && dc.right <= current.width && dc.bottom <= current.height &&
                    (dc.left > 0 || dc.top > 0 || dc.width < current.width || dc.height < current.height)
                ) {
                    val cropped = CiOps.crop(gpu, current, dc.left, dc.top, dc.width, dc.height)
                    current.close()
                    current = cropped
                }
            }
            if (applyOrientation) {
                val orient = frame.meta.normalizedOrientation()
                if (orient in 2..8) {
                    val oriented = applyOrientationShader(gpu, current, orient)
                    current.close()
                    current = oriented
                }
            }
            val timing = base.timing.copy(width = current.width, height = current.height)
            if (printTiming) logTiming(timing)
            return base.copy(image = current, timing = timing)
        } catch (t: Throwable) {
            current.close()
            throw t
        }
    }

    private fun developWholeImage(
        gpu: Gpu,
        frames: List<RawFrame>,
        style: RawDevelopmentStyle,
        styleParams: RawStyleParams,
        preferredRefIndex: Int,
        resolvedColor: RawColorScience.ResolvedColor,
        postMergeGain: Float,
        lscTex: GpuImage,
        ltmPreGain: Float,
        collectAlignmentStats: Boolean,
        tStart: Long
    ): RawDevelopResult {
        val mergeOut = RawHdrMerger.mergeBurst(
            gpu = gpu,
            frames = frames,
            preferredRefIndex = preferredRefIndex,
            collectAlignmentStats = collectAlignmentStats
        )
        val refFrame = frames[mergeOut.referenceFrameIndex]
        val activeColor = if (mergeOut.referenceFrameIndex == 0) resolvedColor else RawColorScience.resolveColor(refFrame.meta)

        val developed: Pair<GpuImage, Triple<Double, Double, Double>> = mergeOut.use { merged ->
            developBayerStrip(
                gpu = gpu,
                bayerR32f = merged.bayerR32f,
                refFrame = refFrame,
                fullW = refFrame.activeWidth,
                fullH = refFrame.activeHeight,
                stripYOffset = 0,
                mergedCount = merged.mergedFrames,
                counts = merged.counts,
                color = activeColor,
                postMergeGain = postMergeGain,
                lscTex = lscTex,
                styleParams = styleParams,
                ltmPreGain = ltmPreGain
            )
        }

        val totalMs = (System.nanoTime() - tStart) / 1e6
        val timing = RawTiming(
            width = developed.first.width,
            height = developed.first.height,
            frameCount = frames.size,
            style = style,
            usedStrips = false,
            unpackMs = mergeOut.unpackMs,
            alignMs = mergeOut.alignMs,
            mergeMs = mergeOut.mergeMs,
            correctDemosaicColorMs = developed.second.first,
            denoiseToneSharpenMs = developed.second.second,
            postOpMs = developed.second.third,
            totalMs = totalMs
        )
        return RawDevelopResult(
            image = developed.first,
            timing = timing,
            referenceFrameIndex = mergeOut.referenceFrameIndex,
            mergedFrames = mergeOut.mergedFrames,
            usedStrips = false,
            alignmentStats = mergeOut.alignmentStats
        )
    }

    private fun developInStrips(
        gpu: Gpu,
        frames: List<RawFrame>,
        style: RawDevelopmentStyle,
        styleParams: RawStyleParams,
        refIdx: Int,
        resolvedColor: RawColorScience.ResolvedColor,
        postMergeGain: Float,
        lscTex: GpuImage,
        ltmPreGain: Float,
        stripHeight: Int,
        collectAlignmentStats: Boolean,
        tStart: Long
    ): RawDevelopResult {
        val refFrame = frames[refIdx]
        val fullW = refFrame.activeWidth
        val fullH = refFrame.activeHeight
        val outFull = gpu.image(fullW, fullH, Fmt.RGBA16F, linear = styleParams.outputLinear)

        var unpackMs = 0.0
        var alignMs = 0.0
        var mergeMs = 0.0
        var cdcMs = 0.0
        var styleMs = 0.0
        var postMs = 0.0
        var flows: RawHdrMerger.BurstFlows? = null

        try {
            if (frames.size > 1) {
                flows = RawHdrMerger.alignBurst(gpu, frames, refIdx, collectAlignmentStats)
                unpackMs += flows.unpackMs
                alignMs += flows.alignMs
            }
            var y0 = 0
            while (y0 < fullH) {
                val y1 = min(fullH, y0 + stripHeight)
                // Align padTop to multiple of 32 so Bayer 2x2, 5-level LTM pyramid (16x), AND
                // 32x32 HDR+ alignment tiles keep identical grid phase to whole-image execution!
                val padTop = ((y0 - STRIP_HALO_ROWS).coerceAtLeast(0)) and 31.inv()
                val padBot = if (y1 + STRIP_HALO_ROWS >= fullH) {
                    fullH and 1.inv()
                } else {
                    min(fullH and 1.inv(), (y1 + STRIP_HALO_ROWS + 31) and 31.inv())
                }
                val padH = padBot - padTop

                val mergeOut = RawHdrMerger.mergeBurst(
                    gpu = gpu,
                    frames = frames,
                    preferredRefIndex = refIdx,
                    sliceActiveRowStart = padTop,
                    sliceActiveRows = padH,
                    flows = flows
                )
                unpackMs += mergeOut.unpackMs
                alignMs += mergeOut.alignMs
                mergeMs += mergeOut.mergeMs

                val (stripImg, stripTimes) = mergeOut.use { merged ->
                    developBayerStrip(
                        gpu = gpu,
                        bayerR32f = merged.bayerR32f,
                        refFrame = refFrame,
                        fullW = fullW,
                        fullH = fullH,
                        stripYOffset = padTop,
                        mergedCount = merged.mergedFrames,
                        counts = merged.counts,
                        color = resolvedColor,
                        postMergeGain = postMergeGain,
                        lscTex = lscTex,
                        styleParams = styleParams,
                        ltmPreGain = ltmPreGain
                    )
                }
                cdcMs += stripTimes.first
                styleMs += stripTimes.second
                postMs += stripTimes.third

                stripImg.use { s ->
                    val copyH = y1 - y0
                    gpu.dispatch(
                        shader = "raw_blit_strip.comp",
                        out = listOf(outFull),
                        inputs = listOf(s),
                        groupsX = (fullW + 15) / 16,
                        groupsY = (copyH + 15) / 16
                    ) {
                        ivec2("uSrcOffset", 0, y0 - padTop)
                        ivec2("uDstOffset", 0, y0)
                        ivec2("uCopySize", fullW, copyH)
                    }
                    gpu.barrier()
                }

                // Force driver/SwiftShader to actually reclaim deleted strip textures before next strip
                gpu.trimPool(0L)
                GLES31.glFinish()
                y0 = y1
            }

            val totalMs = (System.nanoTime() - tStart) / 1e6
            val timing = RawTiming(
                width = fullW,
                height = fullH,
                frameCount = frames.size,
                style = style,
                usedStrips = true,
                unpackMs = unpackMs,
                alignMs = alignMs,
                mergeMs = mergeMs,
                correctDemosaicColorMs = cdcMs,
                denoiseToneSharpenMs = styleMs,
                postOpMs = postMs,
                totalMs = totalMs
            )
            return RawDevelopResult(
                image = outFull,
                timing = timing,
                referenceFrameIndex = refIdx,
                mergedFrames = frames.size,
                usedStrips = true,
                alignmentStats = flows?.alignmentStats ?: emptyList()
            )
        } catch (t: Throwable) {
            outFull.close()
            throw t
        } finally {
            flows?.close()
        }
    }

    /**
     * Runs Stages 1 (hot pixel, LSC, WB), 2 (edge-directed demosaic), 3 (smooth highlight recovery,
     * CCM + post-merge gain), and 5 (propagated-noise multi-scale chroma NR, luma NR, gamut map,
     * global tone + packed luminance LTM, packed 3-band detail/sharpen, post curve) on one Bayer strip.
     */
    private fun developBayerStrip(
        gpu: Gpu,
        bayerR32f: GpuImage,
        refFrame: RawFrame,
        fullW: Int,
        fullH: Int,
        stripYOffset: Int,
        mergedCount: Int,
        counts: GpuImage?,
        color: RawColorScience.ResolvedColor,
        postMergeGain: Float,
        lscTex: GpuImage,
        styleParams: RawStyleParams,
        ltmPreGain: Float
    ): Pair<GpuImage, Triple<Double, Double, Double>> {
        val invSqrtN = 1.0f / sqrt(max(1, mergedCount).toFloat())
        val t0 = System.nanoTime()
        val camRgb = demosaicStrip(gpu, bayerR32f, refFrame, fullW, fullH, stripYOffset, invSqrtN, color, lscTex, styleParams.despeckleAmount)
        val t1 = System.nanoTime()
        val (image, times) = developCameraRgb(
            gpu, camRgb, refFrame, fullW, fullH, stripYOffset, invSqrtN, color, postMergeGain, lscTex, styleParams, ltmPreGain, counts = counts
        )
        return image to Triple((t1 - t0) / 1e6 + times.first, times.second, times.third)
    }

    /** Stages 1 and 2: white balanced camera colours of one Bayer strip, signed and linear. Closes [bayerR32f]. */
    internal fun demosaicStrip(
        gpu: Gpu, bayerR32f: GpuImage, refFrame: RawFrame, fullW: Int, fullH: Int, stripYOffset: Int, invSqrtN: Float,
        color: RawColorScience.ResolvedColor, lscTex: GpuImage, despeckle: Float
    ): GpuImage {
        val w = bayerR32f.width
        val h = bayerR32f.height
        val meta = refFrame.meta
        val effCfa = refFrame.effectiveCfa
        val noiseProf = RawHdrMerger.shiftedNoiseProfile(meta.effectiveNoiseProfile(), refFrame.activeArray.left, refFrame.activeArray.top)
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null

        val badMask = buildBadPixelMaskIfNeeded(gpu, refFrame, stripYOffset, w, h)

        // Stage 1: Hot pixel + LSC + WB gains (signed values preserved!)
        val correctedBayer = gpu.image(w, h, Fmt.R32F, linear = true)
        try {
            gpu.dispatch(
                shader = "raw_correct.comp",
                out = listOf(correctedBayer),
                inputs = listOf(bayerR32f, lscTex, badMask ?: bayerR32f)
            ) {
                ivec2("uSize", w, h)
                ivec2("uFullSize", fullW, fullH)
                int("uStripYOffset", stripYOffset)
                int("uCfa", effCfa.camera2Code)
                int("uHasLsc", if (lsc != null) 1 else 0)
                ivec2("uLscSize", lsc?.cols ?: 2, lsc?.rows ?: 2)
                vec2("uLscOrigin", lsc?.originU ?: 0f, lsc?.originV ?: 0f)
                vec2("uLscSpacing", lsc?.spacingU ?: 1f, lsc?.spacingV ?: 1f)
                vec4("uWbGains", color.wbGainsRggb)
                vec4("uNoiseS", noiseProf[0], noiseProf[2], noiseProf[4], noiseProf[6])
                vec4("uNoiseO", noiseProf[1], noiseProf[3], noiseProf[5], noiseProf[7])
                float("uInvSqrtN", invSqrtN)
                float("uDespeckle", despeckle)
                int("uHasBadMask", if (badMask != null) 1 else 0)
                int("uEnableHotPixel", 1)
            }
            gpu.barrier()
        } catch (t: Throwable) {
            correctedBayer.close()
            throw t
        } finally {
            badMask?.close()
        }
        // Release input Bayer immediately before allocating RGBA16F camRgb
        bayerR32f.close()
        gpu.trimPool(0L)

        // Stage 2: Edge-directed demosaic (signed values preserved!)
        return correctedBayer.use { cb ->
            val out = gpu.image(w, h, Fmt.RGBA16F, linear = true)
            try {
                gpu.dispatch(
                    shader = "raw_demosaic.comp",
                    out = listOf(out),
                    inputs = listOf(cb)
                ) {
                    ivec2("uSize", w, h)
                    int("uCfa", effCfa.camera2Code)
                    int("uStripYOffset", stripYOffset)
                }
                gpu.barrier()
                out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        }
    }

    /**
     * Stages 1b, 3 and 5: finished colours of a strip of [camRgb], which it closes. [fullW], [fullH] and [stripYOffset]
     * count pixels of [camRgb], which may be larger than the frame's own. [enlarged]: twice the size, merged from single
     * measurements; see `sr_raw_colour` and [runMultiScaleDenoise].
     */
    internal fun developCameraRgb(
        gpu: Gpu, camRgb: GpuImage, refFrame: RawFrame, fullW: Int, fullH: Int, stripYOffset: Int, invSqrtN: Float,
        color: RawColorScience.ResolvedColor, postMergeGain: Float, lscTex: GpuImage, styleParams: RawStyleParams, ltmPreGain: Float,
        enlarged: Boolean = false,
        /** [RawHdrMerger.MergeResult.counts] of the same rows. */
        counts: GpuImage? = null
    ): Pair<GpuImage, Triple<Double, Double, Double>> {
        val w = camRgb.width
        val h = camRgb.height
        val meta = refFrame.meta
        val effCfa = refFrame.effectiveCfa
        val noiseProf = RawHdrMerger.shiftedNoiseProfile(meta.effectiveNoiseProfile(), refFrame.activeArray.left, refFrame.activeArray.top)
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null
        val t0 = System.nanoTime()
        gpu.trimPool(0L) // drop R32F correctedBayer before allocating RGBA16F linSrgb

        // Stage 1b + 3: Smooth highlight recovery + CCM * postMergeGain (signed values preserved!)
        var linSrgb = camRgb.use { rgb ->
            val out = gpu.image(w, h, Fmt.RGBA16F, linear = true)
            try {
                gpu.dispatch(
                    shader = "raw_color_highlight.comp",
                    out = listOf(out),
                    inputs = listOf(rgb, lscTex)
                ) {
                    ivec2("uSize", w, h)
                    ivec2("uFullSize", fullW, fullH)
                    int("uStripYOffset", stripYOffset)
                    int("uHasLsc", if (lsc != null) 1 else 0)
                    ivec2("uLscSize", lsc?.cols ?: 2, lsc?.rows ?: 2)
                    vec2("uLscOrigin", lsc?.originU ?: 0f, lsc?.originV ?: 0f)
                    vec2("uLscSpacing", lsc?.spacingU ?: 1f, lsc?.spacingV ?: 1f)
                    vec4("uWbGains", color.wbGainsRggb)
                    mat3("uCcm", color.cameraWbToLinearSrgbColMajor)
                    float("uBaselineGain", postMergeGain)
                    int("uHighlightRecover", 1)
                }
                gpu.barrier()
                out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        }
        if (enlarged) linSrgb = linSrgb.use { src ->
            gpu.image(w, h, Fmt.RGBA16F, linear = true).also {
                gpu.dispatch("sr_raw_colour.comp", listOf(it), listOf(src)) {}
                gpu.barrier()
            }
        }
        val t1 = System.nanoTime()

        // Stage 5a: Propagated-noise multi-scale a-trous Chroma NR + Moire + ISO Luma NR
        val propNoise = RawColorScience.propagateNoiseToYCoCg(noiseProf, effCfa, color, postMergeGain)
        val needDenoise = styleParams.moireReductionAmount > 1e-5f ||
            styleParams.colorNoiseReductionAmount > 1e-5f ||
            styleParams.luminanceNoiseReductionAmount > 1e-5f

        var cur = if (needDenoise) {
            runMultiScaleDenoise(
                gpu = gpu,
                src = linSrgb,
                lscTex = lscTex,
                lsc = lsc,
                fullW = fullW,
                fullH = fullH,
                stripYOffset = stripYOffset,
                styleParams = styleParams,
                propNoise = propNoise,
                invSqrtN = invSqrtN,
                enlarged = enlarged,
                counts = counts
            )
        } else {
            linSrgb
        }

        // NIGHT_RAW exits here in signed linear light (linear = true, unbiased shadows!)
        if (styleParams.outputLinear) {
            gpu.trimPool(0L)
            val t2 = System.nanoTime()
            return cur to Triple((t1 - t0) / 1e6, (t2 - t1) / 1e6, 0.0)
        }

        // Stage 5b & 5c: Gamut map + clamp + Global Tone + packed Luminance-only LTM + sRGB transfer
        val noiseFloor = sqrt(max(propNoise.oY, 1e-7f)) * invSqrtN
        val doLtm = styleParams.localToneMapAmount > 1e-5f && ltmPreGain > 1.02f
        cur = runGlobalToneAndOptionalLtm(
            gpu = gpu,
            linRgb = cur,
            styleParams = styleParams,
            noiseFloor = noiseFloor,
            doLtm = doLtm,
            ltmPreGain = ltmPreGain
        )

        // Stage 5d: Contrast + packed 3-band Luminance Detail & Sharpness (24 B/px peak!)
        if (styleParams.hasAnyDetailOrContrast) {
            val coring = (sqrt(max(propNoise.sY * 0.18f + propNoise.oY, 1e-7f)) * invSqrtN * 1.8f).coerceIn(0.004f, 0.045f)
            val next = try {
                runDetailAndSharpen(gpu, cur, styleParams, coring)
            } finally {
                cur.close()
                gpu.trimPool(0L)
            }
            cur = next
        }
        val t2 = System.nanoTime()

        // Stage 5e: Exact iOS post tone curves
        cur = when (styleParams.postToneOp) {
            RawPostToneOp.NONE -> cur
            RawPostToneOp.PROCESS_ZERO_CURVE -> cur.use { src ->
                CiOps.toneCurve(
                    gpu = gpu,
                    input = src,
                    p0 = Point2F(0.0f, 0.0f),
                    p1 = Point2F(0.25f, 0.245f),
                    p2 = Point2F(0.50f, 0.51f),
                    p3 = Point2F(0.78f, 0.79f),
                    p4 = Point2F(1.0f, 0.99f)
                )
            }
            RawPostToneOp.RAW_HDR_HIGHLIGHT_SHADOW -> cur.use { src ->
                CiOps.highlightShadowAdjust(
                    gpu = gpu,
                    input = src,
                    shadowAmount = 0.18f,
                    highlightAmount = 0.86f
                )
            }
        }
        gpu.trimPool(0L)
        val t3 = System.nanoTime()

        return cur to Triple((t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6)
    }

    /**
     * Multi-scale a-trous chroma denoiser (ping-ponging 2 RGBA16F buffers = 16 B/px peak):
     * - `chromaNr >= 0.30` (`RAW_HDR`, `NATIVE_LIGHT`): 3 passes at steps `1, 2, 4` (17x17 support)
     * - `chromaNr in (0, 0.30)` (`PROCESS_ZERO`, `NIGHT_RAW`): 2 passes at steps `1, 2` (9x9 support)
     * - Luma NR & moire run ONLY on pass 0 (`step == 1`), so luminance is strictly untouched on
     *   chroma-only passes and whenever `luminanceNoiseReductionAmount == 0`.
     * - [enlarged]: the picture has twice the frame's width and height, so its grain is wider than step 1 reaches. Luma NR
     *   then runs on every pass, and more strongly in dark areas, whose noise the tone mapping lifts.
     */
    private fun runMultiScaleDenoise(
        gpu: Gpu,
        src: GpuImage,
        lscTex: GpuImage,
        lsc: LensShadingData?,
        fullW: Int,
        fullH: Int,
        stripYOffset: Int,
        styleParams: RawStyleParams,
        propNoise: RawColorScience.PropagatedYCoCgNoise,
        invSqrtN: Float,
        enlarged: Boolean,
        counts: GpuImage?
    ): GpuImage {
        val cNr = styleParams.colorNoiseReductionAmount
        val steps: IntArray
        val mixes: FloatArray
        when {
            cNr >= 0.30f -> {
                steps = intArrayOf(1, 2, 4)
                val m = min(1.0f, 0.82f + 0.30f * cNr)
                mixes = floatArrayOf(m, m, m * 0.92f)
            }
            cNr > 1e-5f -> {
                steps = intArrayOf(1, 2)
                val m = (0.35f + 2.2f * cNr).coerceIn(0.45f, 0.85f)
                mixes = floatArrayOf(m, m * 0.85f)
            }
            else -> {
                steps = intArrayOf(1)
                mixes = floatArrayOf(0f)
            }
        }

        var cur = src
        try {
            for (pass in steps.indices) {
                val out = gpu.image(cur.width, cur.height, Fmt.RGBA16F, linear = true)
                try {
                    gpu.dispatch(
                        shader = "raw_denoise_moire.comp",
                        out = listOf(out),
                        inputs = listOf(cur, lscTex, counts ?: lscTex)
                    ) {
                        bool("uHasCounts", counts != null)
                        ivec2("uSize", cur.width, cur.height)
                        ivec2("uFullSize", fullW, fullH)
                        int("uStripYOffset", stripYOffset)
                        int("uHasLsc", if (lsc != null) 1 else 0)
                        ivec2("uLscSize", lsc?.cols ?: 2, lsc?.rows ?: 2)
                        vec2("uLscOrigin", lsc?.originU ?: 0f, lsc?.originV ?: 0f)
                        vec2("uLscSpacing", lsc?.spacingU ?: 1f, lsc?.spacingV ?: 1f)
                        int("uStep", steps[pass])
                        float("uMoireAmount", if (pass == 0) styleParams.moireReductionAmount else 0f)
                        float("uChromaNr", cNr)
                        float("uChromaMix", mixes[pass])
                        float("uLumaNr", styleParams.luminanceNoiseReductionAmount * (if (pass == 0) 1f else if (enlarged) ENLARGED_LATER_NR else 0f))
                        float("uShadowNr", if (enlarged) ENLARGED_SHADOW_NR else 0f)
                        vec3("uNoiseS", propNoise.sY, propNoise.sCo, propNoise.sCg)
                        vec3("uNoiseO", propNoise.oY, propNoise.oCo, propNoise.oCg)
                        float("uInvSqrtN", invSqrtN)
                    }
                    gpu.barrier()
                } catch (t: Throwable) {
                    out.close()
                    throw t
                }
                cur.close()
                cur = out
            }
            return cur
        } catch (t: Throwable) {
            if (!cur.isClosed) cur.close()
            throw t
        }
    }

    /**
     * Runs `raw_tone_global.comp` (gamut map + clamp + global tone + sRGB OETF) and, when `doLtm`
     * is true, simultaneously emits packed `(yShort, yLong, wShort, wLong)` into one `RGBA16F`
     * pyramid, collapsing bottom-up on the fly so peak LTM memory stays <= 28 B/px.
     * Consumes and closes [linRgb].
     */
    private fun runGlobalToneAndOptionalLtm(
        gpu: Gpu,
        linRgb: GpuImage,
        styleParams: RawStyleParams,
        noiseFloor: Float,
        doLtm: Boolean,
        ltmPreGain: Float
    ): GpuImage {
        val w = linRgb.width
        val h = linRgb.height
        val shortSrgb = gpu.image(w, h, Fmt.RGBA16F, linear = false)
        val ltm0 = if (doLtm) gpu.image(w, h, Fmt.RGBA16F, linear = true) else gpu.image(1, 1, Fmt.RGBA16F, linear = true)
        try {
            gpu.dispatch(
                shader = "raw_tone_global.comp",
                out = listOf(shortSrgb, ltm0),
                inputs = listOf(linRgb)
            ) {
                ivec2("uSize", w, h)
                int("uGamutMap", if (styleParams.gamutMappingEnabled) 1 else 0)
                float("uBoost", styleParams.boostAmount)
                float("uBoostShadow", styleParams.boostShadowAmount)
                float("uShadowBias", styleParams.shadowBias)
                float("uEdr", styleParams.extendedDynamicRangeAmount)
                float("uNoiseFloor", noiseFloor)
                int("uEmitLtm", if (doLtm) 1 else 0)
                float("uLtmPreGain", ltmPreGain)
            }
            gpu.barrier()
        } catch (t: Throwable) {
            shortSrgb.close()
            ltm0.close()
            linRgb.close()
            throw t
        }
        // Drop linRgb immediately before building LTM pyramid
        linRgb.close()

        if (!doLtm) {
            ltm0.close()
            gpu.trimPool(0L)
            return shortSrgb
        }

        // Trim cached linRgb before allocating pyramid levels so poolCached stays 0!
        gpu.trimPool(0L)

        val numLevels = computeLtmLevelCount(w, h)
        val ltmPyr = arrayOfNulls<GpuImage>(numLevels)
        ltmPyr[0] = ltm0
        var curY: GpuImage? = null
        try {
            for (lvl in 1 until numLevels) {
                val prev = ltmPyr[lvl - 1]!!
                val nw = max(2, (prev.width + 1) / 2)
                val nh = max(2, (prev.height + 1) / 2)
                ltmPyr[lvl] = downsampleRgba16f(gpu, prev, nw, nh)
            }

            // Initialize coarsest luminance base level
            val basePyr = ltmPyr[numLevels - 1]!!
            curY = gpu.image(basePyr.width, basePyr.height, Fmt.RGBA16F, linear = true)
            gpu.dispatch("raw_ltm_laplacian.comp", listOf(curY), listOf(basePyr)) {
                ivec2("uSize", basePyr.width, basePyr.height)
            }
            gpu.barrier()

            // Bottom-up on-the-fly collapse, closing each consumed coarse level immediately!
            for (lvl in numLevels - 2 downTo 0) {
                val fine = ltmPyr[lvl]!!
                val coarse = ltmPyr[lvl + 1]!!
                val isFinal = (lvl == 0)
                val out = gpu.image(fine.width, fine.height, Fmt.RGBA16F, linear = !isFinal)
                try {
                    gpu.dispatch(
                        shader = "raw_ltm_collapse.comp",
                        out = listOf(out),
                        inputs = listOf(curY!!, fine, coarse, if (isFinal) shortSrgb else fine)
                    ) {
                        ivec2("uSize", fine.width, fine.height)
                        int("uIsFinal", if (isFinal) 1 else 0)
                        float("uMixAmount", styleParams.localToneMapAmount)
                    }
                    gpu.barrier()
                } catch (t: Throwable) {
                    out.close()
                    throw t
                }
                curY.close()
                coarse.close()
                ltmPyr[lvl + 1] = null
                if (isFinal) {
                    fine.close()
                    ltmPyr[0] = null
                    shortSrgb.close()
                    gpu.trimPool(0L)
                    return out
                } else {
                    curY = out
                    gpu.trimPool(0L)
                }
            }
            return shortSrgb
        } catch (t: Throwable) {
            curY?.let { if (!it.isClosed) it.close() }
            for (i in ltmPyr.indices) {
                ltmPyr[i]?.let { if (!it.isClosed) it.close() }
            }
            if (!shortSrgb.isClosed) shortSrgb.close()
            throw t
        }
    }

    /**
     * Packed 3-band separable luminance blur + contrast/detail/sharpen (peak 24 B/px instead of 48 B/px!).
     */
    private fun runDetailAndSharpen(
        gpu: Gpu,
        srcSrgb: GpuImage,
        styleParams: RawStyleParams,
        coringThresh: Float
    ): GpuImage {
        val w = srcSrgb.width
        val h = srcSrgb.height
        val needBands = styleParams.detailAmount > 1e-5f || styleParams.sharpnessAmount > 1e-5f
        val lumaBands: GpuImage? = if (needBands) {
            val tmpH = gpu.image(w, h, Fmt.RGBA16F, linear = true)
            try {
                gpu.dispatch("raw_luma_blur_1d.comp", listOf(tmpH), listOf(srcSrgb)) {
                    ivec2("uSize", w, h)
                    int("uAxis", 0)
                }
                gpu.barrier()
                val bands = gpu.image(w, h, Fmt.RGBA16F, linear = true)
                try {
                    gpu.dispatch("raw_luma_blur_1d.comp", listOf(bands), listOf(tmpH)) {
                        ivec2("uSize", w, h)
                        int("uAxis", 1)
                    }
                    gpu.barrier()
                    bands
                } catch (t: Throwable) {
                    bands.close()
                    throw t
                }
            } finally {
                tmpH.close() // immediately recycled as `out` below!
            }
        } else {
            null
        }

        try {
            val out = gpu.image(w, h, Fmt.RGBA16F, linear = false)
            try {
                gpu.dispatch(
                    shader = "raw_detail_sharpen.comp",
                    out = listOf(out),
                    inputs = listOf(srcSrgb, lumaBands ?: srcSrgb)
                ) {
                    ivec2("uSize", w, h)
                    float("uContrast", styleParams.contrastAmount)
                    float("uDetail", styleParams.detailAmount)
                    float("uSharpness", styleParams.sharpnessAmount)
                    float("uCoringThresh", coringThresh)
                }
                gpu.barrier()
                return out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        } finally {
            lumaBands?.close()
        }
    }

    private fun downsampleRgba16f(gpu: Gpu, src: GpuImage, dstW: Int, dstH: Int): GpuImage {
        val out = gpu.image(dstW, dstH, Fmt.RGBA16F, linear = src.linear)
        try {
            gpu.dispatch("raw_pyramid_down.comp", listOf(out), listOf(src)) {
                ivec2("uSrcSize", src.width, src.height)
                ivec2("uDstSize", dstW, dstH)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    private fun computeLtmLevelCount(w: Int, h: Int): Int {
        var levels = 1
        var cw = w
        var ch = h
        while (levels < 5 && cw >= 8 && ch >= 8) {
            cw = (cw + 1) / 2
            ch = (ch + 1) / 2
            levels++
        }
        return levels
    }

    /**
     * Samples the whole frame sparsely (~12K quads max, < 0.5 ms on CPU) to compute a single
     * whole-image synthetic LTM exposure gain `G` used identically across all strips.
     */
    internal fun computeWholeImageLtmGain(
        frame: RawFrame,
        color: RawColorScience.ResolvedColor,
        ltmAmount: Float,
        postMergeGain: Float = 1.0f
    ): Float {
        val w = frame.activeWidth
        val h = frame.activeHeight
        val step = max(2, (max(w, h) / 128) and 1.inv())
        val bl = RawHdrMerger.shiftedBlackLevel(frame.meta.blackLevel, frame.activeArray.left, frame.activeArray.top)
        val inv = FloatArray(4) { 1f / max(1f, frame.meta.whiteLevel - bl[it]) }
        val cfa = frame.effectiveCfa
        val wb = color.wbGainsRggb

        var sumY = 0.0
        var cnt = 0
        var y = 0
        while (y < h - 1) {
            var x = 0
            while (x < w - 1) {
                var r = 0f; var g = 0f; var b = 0f
                for (pos in 0 until 4) {
                    val px = frame.activeArray.left + x + (pos and 1)
                    val py = frame.activeArray.top + y + (pos shr 1)
                    val dn = frame.readRawDn(px, py).toFloat()
                    val ch = cfa.rggbChannelAt(pos)
                    val v = max(0f, (dn - bl[pos]) * inv[pos]) * wb[ch] * postMergeGain
                    when (ch) {
                        0 -> r = v
                        3 -> b = v
                        else -> g += 0.5f * v
                    }
                }
                sumY += 0.2126 * r + 0.7152 * g + 0.0722 * b
                cnt++
                x += step
            }
            y += step
        }

        val meanY = if (cnt > 0) (sumY / cnt).toFloat() else 0.18f
        val baseGain = 1.0f + 3.0f * ltmAmount.coerceIn(0f, 1f)
        return when {
            meanY < 0.14f -> min(4.2f, baseGain * (0.14f / max(meanY, 0.03f)).pow(0.45f))
            meanY > 0.35f -> 1.0f + 0.55f * (baseGain - 1.0f)
            else -> baseGain
        }
    }

    private fun uploadLscTexture(gpu: Gpu, meta: RawMeta): GpuImage {
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null
        if (lsc == null) {
            val ones = floatArrayOf(
                1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
                1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f
            )
            return gpu.uploadFloats(2, 2, ones, Fmt.RGBA16F, linear = true)
        }
        val planeSize = lsc.cols * lsc.rows
        val packed = FloatArray(planeSize * 4)
        for (i in 0 until planeSize) {
            packed[i * 4 + 0] = lsc.gains[0 * planeSize + i]
            packed[i * 4 + 1] = lsc.gains[1 * planeSize + i]
            packed[i * 4 + 2] = lsc.gains[2 * planeSize + i]
            packed[i * 4 + 3] = lsc.gains[3 * planeSize + i]
        }
        return gpu.uploadFloats(lsc.cols, lsc.rows, packed, Fmt.RGBA16F, linear = true)
    }

    private fun buildBadPixelMaskIfNeeded(
        gpu: Gpu,
        frame: RawFrame,
        stripYOffset: Int,
        stripW: Int,
        stripH: Int
    ): GpuImage? {
        val hp = frame.meta.hotPixels
        val badConst = frame.meta.badPixelConstant
        val hasList = hp != null && hp.size >= 2
        val hasConst = badConst >= 0
        if (!hasList && !hasConst) return null

        val buf = ByteBuffer.allocateDirect(stripW * stripH * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        var anyMarked = false
        if (hasConst) {
            val aLeft = frame.activeArray.left
            val aTop = frame.activeArray.top + stripYOffset
            for (y in 0 until stripH) {
                for (x in 0 until stripW) {
                    if (frame.readRawDn(aLeft + x, aTop + y) == badConst) {
                        fb.put(y * stripW + x, 1.0f)
                        anyMarked = true
                    }
                }
            }
        }
        if (hp != null && hp.size >= 2) {
            var i = 0
            while (i + 1 < hp.size) {
                val x = hp[i]
                val y = hp[i + 1] - stripYOffset
                if (x in 0 until stripW && y in 0 until stripH) {
                    fb.put(y * stripW + x, 1.0f)
                    anyMarked = true
                }
                i += 2
            }
        }
        if (!anyMarked) return null
        buf.rewind()
        return gpu.upload(stripW, stripH, Fmt.R32F, buf, linear = true)
    }

    /** [src] turned and mirrored as EXIF [orientation] says. */
    internal fun applyOrientationShader(gpu: Gpu, src: GpuImage, orientation: Int): GpuImage {
        val swap = orientation in 5..8
        val dstW = if (swap) src.height else src.width
        val dstH = if (swap) src.width else src.height
        val out = gpu.image(dstW, dstH, Fmt.RGBA16F, linear = src.linear)
        try {
            gpu.dispatch("raw_orient.comp", listOf(out), listOf(src)) {
                ivec2("uSrcSize", src.width, src.height)
                ivec2("uDstSize", dstW, dstH)
                int("uOrientation", orientation)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    private fun logTiming(timing: RawTiming) {
        val msg = timing.format()
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
            println("[$TAG] $msg")
        }
    }
}
