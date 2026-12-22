package com.auri.camera.engine

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Port of `LeicaQuality80Engine` (`LeicaReferenceAndTone.swift` lines 1365-2109):
 * `ChromaPass` + Y-gated `LowLightPass`, `SpatialPass.detail`, `LeicaDynamicRange`,
 * `PaletteValues.pixel`, `Lm9Stats` bucket balance, and person-masked subject lighting finish.
 */
class LeicaQuality80Engine {

    /**
     * Exact `QualityPass.finish` (ChromaPass + Y-gated LowLightPass + optional SpatialPass.detail).
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyQualityFinish(
        gpu: Gpu,
        input: GpuImage,
        iso: Float,
        metrics: LeicaSceneMetrics,
        recoverDetail: Boolean = true,
        precomputedChromaSigma: Float? = null
    ): GpuImage {
        val denoised = applyChromaAndLowLightPass(
            gpu = gpu,
            input = input,
            iso = iso,
            metrics = metrics,
            precomputedChromaSigma = precomputedChromaSigma
        )
        if (!recoverDetail) return denoised
        return denoised.use { d ->
            applySpatialDetailRecover(gpu = gpu, input = d, iso = iso, metrics = metrics)
        }
    }

    /**
     * Exact `SpatialPass.detail` edge-tiered noise-gated unsharp micro-detail recovery.
     * Halo: [SPATIAL_DETAIL_HALO] (1 row) for >16 MP horizontal strip processing.
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applySpatialDetailRecover(
        gpu: Gpu,
        input: GpuImage,
        iso: Float,
        @Suppress("UNUSED_PARAMETER") metrics: LeicaSceneMetrics = LeicaSceneMetrics(),
        strength: Float = 0.55f
    ): GpuImage {
        if (strength <= 0.01f || input.width <= 16 || input.height <= 16) {
            return CiOps.copy(gpu, input)
        }
        val isoDamp = 1.0f - LeicaSceneMetrics.smoothstep(600.0f, 3200.0f, iso) * 0.45f
        val gain = 1.65f * strength * isoDamp
        val maxDelta = 16.0f / 255.0f
        val noiseFloor = (2.5f + LeicaSceneMetrics.smoothstep(400.0f, 2400.0f, iso) * 4.5f) / 255.0f

        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        try {
            gpu.dispatch(SHADER_SPATIAL_DETAIL, listOf(out), listOf(input)) {
                float("uGain", gain)
                float("uMaxDelta", maxDelta)
                float("uNoiseFloor", noiseFloor)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /**
     * Exact `LeicaDynamicRange.apply` tonal refinement (`classes11.dex`):
     * shadow fill around `yH = 0.14` + highlight recovery above `0.65`, luma-preserving.
     *
     * Leaves [graded] and [reference] untouched and returns a newly owned [GpuImage].
     */
    fun applyLeicaDynamicRange(
        gpu: Gpu,
        graded: GpuImage,
        reference: GpuImage,
        strength: Float = 1.0f
    ): GpuImage {
        if (strength <= 0.01f || graded.width <= 16 || graded.height <= 16) {
            return CiOps.copy(gpu, graded)
        }
        val out = gpu.image(graded.width, graded.height, Fmt.RGBA16F, linear = graded.linear)
        try {
            gpu.dispatch(SHADER_DYNAMIC_RANGE, listOf(out), listOf(graded, reference)) {
                float("uStrength", strength.coerceIn(0.0f, 1.0f))
                float("uShadowWeight", 0.35f)
                float("uHighlightWeight", 0.50f)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /**
     * Exact `PaletteValues.pixel` (`classes25.dex`):
     * `Y = 0.213R + 0.715G + 0.072B`, saturation, contrast about 128, temp/tint shifts,
     * radial vignette, and deterministic hash grain.
     *
     * Pass [fullWidth], [fullHeight], [offsetX], [offsetY] when rendering >16 MP horizontal strips.
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyPaletteValues(
        gpu: Gpu,
        input: GpuImage,
        saturation: Float = 0f,
        contrast: Float = 0f,
        temperature: Float = 0f,
        tint: Float = 0f,
        vignette: Float = 0f,
        grain: Float = 0f,
        fullWidth: Int = input.width,
        fullHeight: Int = input.height,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): GpuImage {
        val active = abs(saturation) > 0.5f || abs(contrast) > 0.5f ||
            abs(temperature) > 0.5f || abs(tint) > 0.5f ||
            vignette > 0.5f || grain > 0.5f
        if (!active || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        try {
            gpu.dispatch(SHADER_PALETTE_PIXEL, listOf(out), listOf(input)) {
                float("uSaturation", saturation)
                float("uContrast", contrast)
                float("uTemperature", temperature)
                float("uTint", tint)
                float("uVignette", vignette)
                float("uGrain", grain)
                int("uFullWidth", fullWidth)
                int("uFullHeight", fullHeight)
                int("uOffsetX", offsetX)
                int("uOffsetY", offsetY)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /**
     * Exact `ChromaPass` Co/Cg noise estimation (`0.7413 * median`) + Y-gated `LowLightPass`
     * edge-preserving bilateral denoise.
     * Halo: [CHROMA_LOWLIGHT_HALO] (2 rows) for >16 MP horizontal strip processing.
     *
     * Pass [precomputedChromaSigma] when measuring statistics once on the whole image before strips.
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyChromaAndLowLightPass(
        gpu: Gpu,
        input: GpuImage,
        iso: Float,
        metrics: LeicaSceneMetrics,
        precomputedChromaSigma: Float? = null
    ): GpuImage {
        if ((iso < 320.0f && metrics.p50 >= 0.28f) || input.width <= 16 || input.height <= 16) {
            return CiOps.copy(gpu, input)
        }

        val chromaSigma = precomputedChromaSigma ?: estimateChromaNoise(gpu, input)
        val isoNorm = ((iso - 320.0f) / 1600.0f).coerceIn(0.0f, 1.0f)
        // Hard ChromaPass gate: sigma < 3.0 -> no-op even at high ISO
        val chromaMix = if (chromaSigma >= 3.0f) {
            min(0.85f, max(0.25f, (chromaSigma - 2.0f) / 16.0f + isoNorm * 0.25f))
        } else {
            0.0f
        }
        val lumaMix = if (metrics.p50 < 0.32f || iso >= 800.0f) {
            min(0.45f, isoNorm * 0.45f)
        } else {
            0.0f
        }
        if (chromaMix <= 0.001f && lumaMix <= 0.001f) {
            return CiOps.copy(gpu, input)
        }

        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        try {
            gpu.dispatch(SHADER_CHROMA_LOWLIGHT, listOf(out), listOf(input)) {
                float("uChromaSigma", max(7.0f, chromaSigma * 2.8f) / 255.0f)
                float("uLumaSigma", max(5.0f, (3.0f + isoNorm * 10.0f) * 2.4f) / 255.0f)
                float("uChromaMix", chromaMix)
                float("uLumaMix", lumaMix)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /**
     * Estimates Co/Cg chroma noise sigma on a 64x64 probe (`ChromaPass.estimate: 0.7413 * median`).
     */
    fun estimateChromaNoise(gpu: Gpu, input: GpuImage): Float {
        if (input.width <= 4 || input.height <= 4) return 0.0f
        val rgba = downloadSmallRgba(gpu, input, 64, 64)
        return estimateChromaNoiseFromRgba(rgba, 64, 64)
    }

    /**
     * Exact `Lm9Stats` bucket classification (`plain`/`sky`/`veg` + brightness band `A`/`B`)
     * with normalized channel balance applied via `CiOps.colorMatrix`.
     *
     * Pass [precomputedBucketGains] (`floatArrayOf(r, g, b)`) when measuring once on the whole
     * image before >16 MP horizontal strip processing.
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyLm9StatsBalance(
        gpu: Gpu,
        input: GpuImage,
        strength: Double = 0.18,
        precomputedBucketGains: FloatArray? = null
    ): GpuImage {
        if (strength <= 0.005 || input.width <= 4 || input.height <= 4) {
            return CiOps.copy(gpu, input)
        }
        val gains = precomputedBucketGains ?: run {
            val rgba = downloadSmallRgba(gpu, input, 64, 48)
            val bucket = classifyLm9Bucket(rgba, 64, 48)
            lm9BucketGains[bucket] ?: return CiOps.copy(gpu, input)
        }
        val avg = (gains[0] + gains[1] + gains[2]) / 3.0f
        val s = strength.toFloat()
        val nr = 1.0f + ((gains[0] / avg) - 1.0f) * s
        val ng = 1.0f + ((gains[1] / avg) - 1.0f) * s
        val nb = 1.0f + ((gains[2] / avg) - 1.0f) * s
        return CiOps.colorMatrix(
            gpu = gpu,
            input = input,
            rVector = floatArrayOf(nr, 0f, 0f, 0f),
            gVector = floatArrayOf(0f, ng, 0f, 0f),
            bVector = floatArrayOf(0f, 0f, nb, 0f)
        )
    }

    /**
     * `LeicaQuality` person-masked finish powered by bundled ML Kit Selfie Segmentation.
     * When no person is detected (`mask == null`), returns an unmodified copy of [graded],
     * matching iOS's exact "no mask" branch.
     *
     * Leaves [original] and [graded] untouched and returns a newly owned [GpuImage].
     */
    fun applyPersonMaskedFinish(
        gpu: Gpu,
        original: GpuImage,
        graded: GpuImage,
        subjectLightLift: Float = 0.08f,
        skinProtectStrength: Float = 0.32f,
        isPreview: Boolean,
        personMask: PersonMask = PersonMask.shared
    ): GpuImage {
        if (graded.width <= 16 || graded.height <= 16) {
            return CiOps.copy(gpu, graded)
        }
        return personMask.withPersonMask(gpu, original, isPreview) { mask ->
            applyPersonMaskedFinishWithMask(
                gpu = gpu,
                original = original,
                graded = graded,
                mask = mask,
                subjectLightLift = subjectLightLift,
                skinProtectStrength = skinProtectStrength
            )
        }
    }

    /**
     * Applies `person_quality_finish.comp` with an explicit precomputed [mask] (or returns an
     * unmodified copy of [graded] when [mask] is `null`). Supports >16 MP horizontal strips via
     * [fullWidth], [fullHeight], [offsetX], [offsetY].
     */
    fun applyPersonMaskedFinishWithMask(
        gpu: Gpu,
        original: GpuImage,
        graded: GpuImage,
        mask: GpuImage?,
        subjectLightLift: Float = 0.08f,
        skinProtectStrength: Float = 0.32f,
        fullWidth: Int = 0,
        fullHeight: Int = 0,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): GpuImage {
        if (mask == null || graded.width <= 16 || graded.height <= 16 || mask.width <= 2 || mask.height <= 2) {
            return CiOps.copy(gpu, graded)
        }
        val out = gpu.image(graded.width, graded.height, Fmt.RGBA16F, linear = graded.linear)
        try {
            gpu.dispatch(SHADER_PERSON_FINISH, listOf(out), listOf(original, graded, mask)) {
                float("uSubjectLift", subjectLightLift)
                float("uSkinProtect", skinProtectStrength)
                float("uBgDepth", 0.06f)
                int("uFullWidth", fullWidth)
                int("uFullHeight", fullHeight)
                int("uOffsetX", offsetX)
                int("uOffsetY", offsetY)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    private fun downloadSmallRgba(gpu: Gpu, input: GpuImage, sw: Int, sh: Int): ByteArray =
        probeBilinearToRgbaBytes(gpu, input, sw, sh)

    companion object {
        const val SHADER_CHROMA_LOWLIGHT = "quality80_chroma_lowlight.comp"
        const val SHADER_SPATIAL_DETAIL = "quality80_spatial_detail.comp"
        const val SHADER_DYNAMIC_RANGE = "quality80_dynamic_range.comp"
        const val SHADER_PALETTE_PIXEL = "palette_values_pixel.comp"
        const val SHADER_PERSON_FINISH = "person_quality_finish.comp"
        const val SHADER_PROBE_BILINEAR = "quality80_probe_bilinear.comp"

        const val CHROMA_LOWLIGHT_HALO = 2
        const val SPATIAL_DETAIL_HALO = 1

        /** Exact `Lm9Stats` bucket calibration gains from classes24.dex payloads [0..5]. */
        val lm9BucketGains: Map<String, FloatArray> = mapOf(
            "plainA" to floatArrayOf(0.919f, 0.953f, 0.959f),
            "plainB" to floatArrayOf(0.700f, 0.740f, 0.700f),
            "skyA" to floatArrayOf(0.720f, 0.740f, 0.760f),
            "skyB" to floatArrayOf(1.062f, 1.028f, 1.000f),
            "vegA" to floatArrayOf(0.870f, 0.953f, 0.858f),
            "vegB" to floatArrayOf(0.892f, 0.859f, 0.864f)
        )

        val shared: LeicaQuality80Engine by lazy { LeicaQuality80Engine() }

        /**
         * Pure-CPU `ChromaPass.estimate` (`0.7413 * median` of 2x2 second-order Co/Cg differences).
         */
        fun estimateChromaNoiseFromRgba(rgba: ByteArray, sw: Int, sh: Int): Float {
            if (sw < 2 || sh < 2 || rgba.size < sw * sh * 4) return 0.0f
            val hist = IntArray(512)
            var total = 0

            fun co(idx: Int): Float =
                (rgba[idx].toInt() and 0xFF).toFloat() - (rgba[idx + 2].toInt() and 0xFF).toFloat()

            fun cg(idx: Int): Float =
                (rgba[idx + 1].toInt() and 0xFF).toFloat() -
                    0.5f * ((rgba[idx].toInt() and 0xFF).toFloat() + (rgba[idx + 2].toInt() and 0xFF).toFloat())

            for (y in 0 until (sh - 1)) {
                for (x in 0 until (sw - 1)) {
                    val i00 = (y * sw + x) * 4
                    val i10 = (y * sw + x + 1) * 4
                    val i01 = ((y + 1) * sw + x) * 4
                    val i11 = ((y + 1) * sw + x + 1) * 4
                    val dCo = min(511, abs(co(i00) - co(i10) - co(i01) + co(i11)).roundToInt())
                    val dCg = min(511, abs(cg(i00) - cg(i10) - cg(i01) + cg(i11)).roundToInt())
                    hist[dCo]++
                    hist[dCg]++
                    total += 2
                }
            }
            val half = total / 2
            var acc = 0
            for (v in 0 until 512) {
                acc += hist[v]
                if (acc >= half) {
                    return min(24.0f, v.toFloat() * 0.7413f)
                }
            }
            return 0.0f
        }

        /**
         * Pure-CPU `Lm9Stats` bucket classifier (`plainA/B`, `skyA/B`, `vegA/B`).
         */
        fun classifyLm9Bucket(rgba: ByteArray, width: Int, height: Int): String {
            val n = width * height
            if (n <= 0 || rgba.size < n * 4) return "plainB"
            var skyCnt = 0
            var vegCnt = 0
            var sumY = 0.0
            for (i in 0 until n) {
                val p = i * 4
                val r = rgba[p].toInt() and 0xFF
                val g = rgba[p + 1].toInt() and 0xFF
                val b = rgba[p + 2].toInt() and 0xFF
                val y = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
                sumY += y
                if (b > g + 10 && b > r + 20 && y > 0.35) skyCnt++
                if (g > r + 8 && g > b + 8) vegCnt++
            }
            val meanY = sumY / n.toDouble()
            val skyFrac = skyCnt.toDouble() / n.toDouble()
            val vegFrac = vegCnt.toDouble() / n.toDouble()
            val label = when {
                skyFrac > 0.12 -> "sky"
                vegFrac > 0.14 -> "veg"
                else -> "plain"
            }
            val band = if (meanY >= 0.45) "A" else "B"
            return label + band
        }

        /**
         * Exact `LowLightPass.Stats.sigma(y)` piecewise falloff (highlights >= 176 -> 0.0).
         */
        fun lowLightYGate(y255: Float): Float = when {
            y255 <= 56.0f -> 1.0f
            y255 < 104.0f -> 1.0f + (0.72f - 1.0f) * ((y255 - 56.0f) / 48.0f)
            y255 < 144.0f -> 0.72f
            y255 < 176.0f -> 0.72f * (176.0f - y255) / 32.0f
            else -> 0.0f
        }
    }
}

/**
 * Plain single-tap bilinear point-sampling probe without prefilter (`uv = (i + 0.5) / outSize`,
 * clamped edges), matching Core Image `CIImage.transformed(by: scale)` used by iOS statistics
 * probes so high-frequency chroma noise is preserved instead of averaged away.
 *
 * Caller owns and must close the returned [GpuImage].
 */
internal fun probeBilinearImage(
    gpu: Gpu,
    input: GpuImage,
    dstW: Int,
    dstH: Int
): GpuImage {
    val out = gpu.image(dstW, dstH, Fmt.RGBA16F, linear = input.linear)
    try {
        gpu.dispatch(LeicaQuality80Engine.SHADER_PROBE_BILINEAR, listOf(out), listOf(input))
        gpu.barrier()
        return out
    } catch (t: Throwable) {
        out.close()
        throw t
    }
}

/**
 * Samples [input] to `[dstW] x [dstH]` via plain bilinear point sampling (no prefilter) and
 * downloads tightly packed sRGB RGBA8 bytes into [dstRgba].
 */
internal fun probeBilinearToRgbaBytes(
    gpu: Gpu,
    input: GpuImage,
    dstW: Int,
    dstH: Int,
    dstRgba: ByteArray = ByteArray(dstW * dstH * 4),
    pixelScratch: IntArray = IntArray(dstW * dstH)
): ByteArray {
    val bmp = probeBilinearImage(gpu, input, dstW, dstH).use { small ->
        gpu.download(small)
    }
    try {
        bmp.getPixels(pixelScratch, 0, dstW, 0, 0, dstW, dstH)
        var dst = 0
        for (i in 0 until dstW * dstH) {
            val argb = pixelScratch[i]
            dstRgba[dst] = ((argb ushr 16) and 0xFF).toByte()
            dstRgba[dst + 1] = ((argb ushr 8) and 0xFF).toByte()
            dstRgba[dst + 2] = (argb and 0xFF).toByte()
            dstRgba[dst + 3] = ((argb ushr 24) and 0xFF).toByte()
            dst += 4
        }
        return dstRgba
    } finally {
        bmp.recycle()
    }
}
