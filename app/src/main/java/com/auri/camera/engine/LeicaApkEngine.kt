package com.auri.camera.engine

import android.content.Context
import android.content.res.AssetManager
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Lut3D
import com.auri.camera.ml.InferenceEngine
import com.auri.camera.ml.InferenceEngines
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Scalar parameters computed by `LeicaDaylight.apply` (`classes13.dex` offsets 23..143)
 * and passed as uniforms to `leica_daylight_exact.comp`.
 */
data class LeicaDaylightParams(
    val redGain: Float,
    val blueGain: Float,
    val neutralWarmAmp: Float,
    val isDaylight: Boolean,
    val vibranceBoost: Float
) {
    companion object {
        fun from(metrics: LeicaSceneMetrics, isVibrant: Boolean): LeicaDaylightParams {
            val isDay = metrics.isDaylight
            val isInd = metrics.isIndoor
            val sceneK = metrics.estimatedCCT
            val delta: Float = when {
                isDay -> 0.008f
                isInd && sceneK >= 2000.0f && sceneK <= 12000.0f ->
                    max(-0.12f, min(0.12f, (200.0f - 1_000_000.0f / sceneK) * 0.0007f))
                else -> 0.0f
            }
            val redGain = exp(delta)
            val blueGain = exp(-delta)

            val neutralWarmAmp: Float = if (isDay) {
                val fadeVal = if (sceneK >= 2000.0f && sceneK <= 12000.0f) {
                    1.0f - LeicaSceneMetrics.smoothstep(3200.0f, 5200.0f, sceneK)
                } else {
                    0.55f
                }
                fadeVal * 8.0f
            } else {
                0.0f
            }

            return LeicaDaylightParams(
                redGain = redGain,
                blueGain = blueGain,
                neutralWarmAmp = neutralWarmAmp,
                isDaylight = isDay,
                vibranceBoost = if (isVibrant) 0.16f else 0.0f
            )
        }
    }
}

/**
 * Verbatim Android port of `LeicaApkEngine` (`LeicaApkEngine.swift`).
 *
 * Ports:
 * - `FilmInput` (`classes11.dex` GLSL + iOS guards + restored tile/strip coordinates)
 * - `m9_distill` (derived lowres-only ONNX via shared [InferenceEngine] + Stage-1 resize + GPU apply)
 * - `B43Tone` (17^3 signed-int8 delta LUT from `libb43tone.so` `.rodata`)
 * - `LeicaDaylight` (`classes13.dex` ramps + iOS `vibranceBoost`)
 * - `M3Mono` (`classes24.dex` orange-filter panchromatic mix + S-curve + bilinear silver grain)
 * - `PreviewTone` (`classes15.dex` `lmLook` modes 1..7 + iOS `strength`)
 * - `MadridShader` (`frag_madrid.c` 6-tap hash grain + optical density vignette + strip coords)
 */
class LeicaApkEngine(
    b43RawBytes: ByteArray?,
    val m9Distill: M9Distill,
    private val paramsShadingProvider: () -> LeicaParamsShadingEngine? = {
        if (LeicaParamsShadingEngine.isInitialized) LeicaParamsShadingEngine.shared else null
    }
) : AutoCloseable {

    constructor(
        assets: AssetManager,
        inferenceEngine: InferenceEngine,
        paramsShadingEngine: LeicaParamsShadingEngine? = null
    ) : this(
        b43RawBytes = loadAssetBytes(assets, ASSET_B43_LUT17),
        m9Distill = M9Distill(inferenceEngine),
        paramsShadingProvider = {
            paramsShadingEngine
                ?: if (LeicaParamsShadingEngine.isInitialized) LeicaParamsShadingEngine.shared else null
        }
    )

    /** Exact B43Tone 17^3 3D LUT loaded from `b43tone_lut17.bin` (libb43tone.so `.rodata`). */
    val b43Cube: CubePayload? = b43RawBytes?.let { parseB43ToneCube(it) }

    /**
     * Cross-lane hook for Lane 2's `SceneColorTransferAndReferenceEngine.applyAdaptiveReferenceTone`,
     * called during full-resolution M9 Legendary/Vibrant in [applyLeicaNeuralLook].
     *
     * Ownership contract: if the hook returns a new `GpuImage` (`result !== input`), `LeicaApkEngine`
     * closes the previous intermediate and takes ownership of `result`.
     */
    @Volatile
    var adaptiveReferenceToneHook: (
        (gpu: Gpu, input: GpuImage, metrics: LeicaSceneMetrics, strength: Double) -> GpuImage
    )? = null

    private val b43LutLock = Any()
    @Volatile
    private var cachedB43Lut: Lut3D? = null

    private val frameCounter = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    val isNeuralModelReady: Boolean get() = m9Distill.isModelReady

    /** Pre-warms the `m9_distill_lowres` ORT session off the preview thread. */
    fun warmUpModel() {
        m9Distill.warmUp()
    }

    // MARK: - Scene Metrics Analyzer

    /**
     * Bilinearly samples [image] to `64x64` and rounds clamped RGB channels to 8 bits,
     * matching iOS `CIImage.transformed(by:)` rendered to `.RGBA8` in `analyzeScene`.
     */
    internal fun sampleSceneRgba64x64(gpu: Gpu, image: GpuImage): FloatArray {
        val sw = 64
        val sh = 64
        val dst = gpu.image(sw, sh, Fmt.RGBA16F, linear = false)
        val rgba = try {
            gpu.dispatch(SHADER_BILINEAR_RESIZE, listOf(dst), listOf(image))
            gpu.barrier()
            gpu.downloadFloats(dst)
        } finally {
            dst.close()
        }
        val count = sw * sh
        for (i in 0 until count) {
            val p = i * 4
            rgba[p] = LeicaSceneMetrics.quantize8Bit(rgba[p])
            rgba[p + 1] = LeicaSceneMetrics.quantize8Bit(rgba[p + 1])
            rgba[p + 2] = LeicaSceneMetrics.quantize8Bit(rgba[p + 2])
        }
        return rgba
    }

    /**
     * Analyzes a `64x64` bilinear downscale of [image] (rounded to 8 bits) for histogram
     * percentiles, neutral CCT, WB gains, EV100 lux estimate, and exact `LeicaDaylight` flags.
     */
    fun analyzeScene(
        gpu: Gpu,
        image: GpuImage,
        iso: Float,
        exposureSec: Double = 1.0 / 120.0,
        aperture: Double = 1.8
    ): LeicaSceneMetrics {
        if (image.width <= 4 || image.height <= 4) return LeicaSceneMetrics()
        val rgba = sampleSceneRgba64x64(gpu, image)
        return LeicaSceneMetrics.analyzeRgbaFloats(
            rgba = rgba,
            pixelCount = 64 * 64,
            iso = iso,
            exposureSec = exposureSec,
            aperture = aperture
        )
    }

    /** Swift-signature convenience overload running on the active/stills [GpuContext]. */
    fun analyzeScene(
        image: GpuImage,
        iso: Float,
        exposureSec: Double = 1.0 / 120.0,
        aperture: Double = 1.8
    ): LeicaSceneMetrics = activeGpuContext(preferPreview = false).run {
        analyzeScene(this, image, iso, exposureSec, aperture)
    }

    // MARK: - Full Legendary Post-Processing Chain

    /**
     * Executes the authentic `leica.apk` Legendary pipeline on [gpu]:
     * - Mode 1 ([MODE_M9_LEGENDARY]): FilmInput -> m9_distill -> B43Tone -> LeicaDaylight -> ReferenceTone -> StockShading
     * - Mode 2 ([MODE_M9_VIBRANT]):   FilmInput -> m9_distill -> B43Tone -> LeicaDaylight (vibrant) -> ReferenceTone -> StockShading
     * - Mode 3 ([MODE_M3_MONOPAN]):   FilmInput (full-res) -> leica_filter_param_m3.bin -> M3Mono.convert
     *
     * Leaves [input] untouched and returns a newly acquired [GpuImage] owned by the caller.
     * For >16 MP horizontal strips, pass [precomputedMetrics], [precomputedM9Grids], and [strip].
     */
    fun applyLeicaNeuralLook(
        gpu: Gpu,
        input: GpuImage,
        mode: Int,
        strength: Double,
        iso: Float,
        exposureSec: Double = 1.0 / 120.0,
        aperture: Double = 1.8,
        zoomRatio: Float = 1.0f,
        isPreview: Boolean,
        applyInternalMadrid: Boolean = false,
        precomputedMetrics: LeicaSceneMetrics? = null,
        precomputedM9Grids: M9GridTextures? = null,
        strip: StripRegion? = null
    ): GpuImage {
        val s = strength.coerceIn(0.0, 1.0)
        if (s <= 0.002 || input.width <= 16 || input.height <= 16) {
            return CiOps.copy(gpu, input)
        }

        val isMono = (mode == MODE_M3_MONOPAN)
        val isVibrant = (mode == MODE_M9_VIBRANT)
        val metrics = precomputedMetrics ?: analyzeScene(gpu, input, iso, exposureSec, aperture)
        val paramsShading = paramsShadingProvider()

        var working = input
        var ownsWorking = false

        fun replaceWorking(next: GpuImage) {
            if (next === working) return
            if (ownsWorking) working.close()
            working = next
            ownsWorking = true
        }

        try {
            // M3 Monopan pipeline
            if (isMono) {
                if (!isPreview) {
                    // mono=false preserves R/G/B weights for the 0.54R+0.40G+0.06B orange filter
                    replaceWorking(applyFilmInput(gpu, working, metrics, iso, mono = false, strip = strip))
                }
                if (paramsShading != null) {
                    replaceWorking(
                        paramsShading.applyAdaptiveLookupAndShading(
                            gpu = gpu,
                            input = working,
                            useM3 = true,
                            metrics = metrics,
                            zoomRatio = zoomRatio,
                            sceneName = "common",
                            applyShading = !isPreview,
                            strip = strip
                        )
                    )
                }
                replaceWorking(applyM3Mono(gpu, working, grainScale = if (isPreview) 0.55f else 1.0f, strip = strip))
                if (applyInternalMadrid) {
                    replaceWorking(
                        applyMadridFinish(
                            gpu = gpu,
                            input = working,
                            vignetteStrength = 0.72f,
                            noiseDensity = if (isPreview) 0.0f else 0.025f,
                            strip = strip
                        )
                    )
                }
                if (s >= 0.998 && ownsWorking) return working
                val blended = blend(gpu, input, working, s)
                if (ownsWorking) working.close()
                return blended
            }

            // M9 Legendary / Vibrant pipeline
            // 1. FilmInput pre-grade (full-res only)
            if (!isPreview) {
                replaceWorking(applyFilmInput(gpu, working, metrics, iso, mono = false, strip = strip))
            }

            // 2. m9_distill neural affine grid + residual
            if (isNeuralModelReady || precomputedM9Grids != null) {
                val neuralOut = if (isPreview) {
                    m9Distill.applyPreview(gpu, working, strip)
                } else {
                    m9Distill.applyStill(gpu, working, strip, precomputedM9Grids)
                }
                replaceWorking(neuralOut)
            }

            // 3. B43Tone 17^3 delta 3D LUT
            if (b43Cube != null) {
                replaceWorking(applyB43Tone(gpu, working, strength = 1.0f))
            }

            // 4. Verbatim LeicaDaylight (runs on both preview and full-res)
            replaceWorking(applyLeicaDaylight(gpu, working, metrics, isVibrant = isVibrant, strip = strip))

            // 5. Full-res adaptive ReferenceTone + StockShading (.bin), or preview Vibrant punch
            if (!isPreview) {
                val refHook = adaptiveReferenceToneHook
                if (refHook != null) {
                    replaceWorking(refHook.invoke(gpu, working, metrics, if (isVibrant) 0.42 else 0.55))
                }
                if (paramsShading != null) {
                    replaceWorking(
                        paramsShading.applyAdaptiveLookupAndShading(
                            gpu = gpu,
                            input = working,
                            useM3 = false,
                            metrics = metrics,
                            zoomRatio = zoomRatio,
                            sceneName = "common",
                            applyShading = true,
                            lutStrength = 0.28f,
                            shadingStrength = 0.72f,
                            strip = strip
                        )
                    )
                }
            } else if (isVibrant) {
                replaceWorking(applyPreviewLmLook(gpu, working, mode = 3, strength = 0.45f, strip = strip))
            }

            if (applyInternalMadrid) {
                val vigStrength = if (isVibrant) 0.42f else 0.72f
                val grainDensity = if (isPreview) 0.0f else 0.042f
                replaceWorking(applyMadridFinish(gpu, working, vigStrength, grainDensity, strip = strip))
            }

            if (s >= 0.998 && ownsWorking) return working
            val blended = blend(gpu, input, working, s)
            if (ownsWorking) working.close()
            return blended
        } catch (t: Throwable) {
            if (ownsWorking) working.close()
            throw t
        }
    }

    /** Swift-signature convenience overload running on `preview` or `stills` [GpuContext]. */
    fun applyLeicaNeuralLook(
        input: GpuImage,
        mode: Int,
        strength: Double,
        iso: Float,
        exposureSec: Double = 1.0 / 120.0,
        aperture: Double = 1.8,
        zoomRatio: Float = 1.0f,
        isPreview: Boolean,
        applyInternalMadrid: Boolean = false
    ): GpuImage = activeGpuContext(preferPreview = isPreview).run {
        applyLeicaNeuralLook(
            gpu = this,
            input = input,
            mode = mode,
            strength = strength,
            iso = iso,
            exposureSec = exposureSec,
            aperture = aperture,
            zoomRatio = zoomRatio,
            isPreview = isPreview,
            applyInternalMadrid = applyInternalMadrid
        )
    }

    // MARK: - Public Standalone Building Blocks

    /** Exact verbatim `FilmInput` shader (`classes11.dex`), with halo = [FILM_INPUT_HALO] rows. */
    fun applyFilmInput(
        gpu: Gpu,
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        iso: Float,
        mono: Boolean = false,
        strip: StripRegion? = null
    ): GpuImage {
        if (input.width <= 8 || input.height <= 8) return CiOps.copy(gpu, input)
        val region = strip ?: StripRegion.full(input)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_FILM_INPUT, listOf(out), listOf(input)) {
                vec3("uWeights", 0.2126f, 0.7152f, 0.0722f)
                vec3("uWb", metrics.wbGainR, metrics.wbGainG, metrics.wbGainB)
                float("uWarmInput", if (metrics.estimatedCCT < 3600.0f) 1.0f else 0.0f)
                float("uGamma", LeicaSceneMetrics.filmGamma(metrics.p50, iso))
                float("uWhitePoint", LeicaSceneMetrics.filmWhitePoint(metrics.p10, metrics.p998))
                float("uDetailStrength", LeicaSceneMetrics.filmDetailStrength(metrics.p50, iso))
                float("uDenoise", LeicaSceneMetrics.filmDenoise(iso))
                float("uMono", if (mono) 1.0f else 0.0f)
                vec2("uTileOrigin", region.tileOriginX.toFloat(), region.tileOriginY.toFloat())
                vec2("uTileSize", input.width.toFloat(), input.height.toFloat())
                vec2("uFullSize", region.fullWidth.toFloat(), region.fullHeight.toFloat())
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /** Swift-signature convenience overload. */
    fun applyFilmInput(
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        iso: Float,
        mono: Boolean = false
    ): GpuImage = activeGpuContext(preferPreview = false).run {
        applyFilmInput(this, input, metrics, iso, mono)
    }

    /** Exact verbatim `LeicaDaylight.apply` (`classes13.dex`) + iOS `vibranceBoost`. */
    fun applyLeicaDaylight(
        gpu: Gpu,
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        isVibrant: Boolean = false,
        strip: StripRegion? = null
    ): GpuImage {
        if (input.width <= 8 || input.height <= 8) return CiOps.copy(gpu, input)
        val region = strip ?: StripRegion.full(input)
        val params = LeicaDaylightParams.from(metrics, isVibrant)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_DAYLIGHT_EXACT, listOf(out), listOf(input)) {
                float("uRedGain", params.redGain)
                float("uBlueGain", params.blueGain)
                float("uNeutralWarmAmp", params.neutralWarmAmp)
                float("uIsDaylight", if (params.isDaylight) 1.0f else 0.0f)
                float("uVibranceBoost", params.vibranceBoost)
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

    /** Swift-signature convenience overload. */
    fun applyLeicaDaylight(
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        isVibrant: Boolean = false
    ): GpuImage = activeGpuContext(preferPreview = false).run {
        applyLeicaDaylight(this, input, metrics, isVibrant)
    }

    /** Exact verbatim `M3Mono.convert` (`classes24.dex`). */
    fun applyM3Mono(
        gpu: Gpu,
        input: GpuImage,
        grainScale: Float = 1.0f,
        strip: StripRegion? = null
    ): GpuImage {
        if (input.width <= 8 || input.height <= 8) return CiOps.copy(gpu, input)
        val region = strip ?: StripRegion.full(input)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_M3_MONO_CONVERT, listOf(out), listOf(input)) {
                float("uCellScale", max(1.0f, region.fullWidth.toFloat() / 1400.0f))
                float("uGrainStrength", grainScale.coerceIn(0.0f, 1.5f))
                uint("uSeed", M3_GRAIN_SEED)
                vec2("uTileOrigin", region.tileOriginX.toFloat(), region.tileOriginY.toFloat())
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /** Swift-signature convenience overload. */
    fun applyM3Mono(
        input: GpuImage,
        grainScale: Float = 1.0f
    ): GpuImage = activeGpuContext(preferPreview = false).run {
        applyM3Mono(this, input, grainScale)
    }

    /** Exact verbatim `PreviewTone` `lmLook(c, uv, mode)` (`classes15.dex`, modes 1..7). */
    fun applyPreviewLmLook(
        gpu: Gpu,
        input: GpuImage,
        mode: Int,
        strength: Float = 1.0f,
        strip: StripRegion? = null
    ): GpuImage {
        if (mode !in 1..7 || strength <= 0.002f || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }
        val region = strip ?: StripRegion.full(input)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_PREVIEW_LM_LOOK, listOf(out), listOf(input)) {
                int("uMode", mode)
                float("uStrength", strength.coerceIn(0.0f, 1.0f))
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

    /** Swift-signature convenience overload. */
    fun applyPreviewLmLook(
        input: GpuImage,
        mode: Int,
        strength: Float = 1.0f
    ): GpuImage = activeGpuContext(preferPreview = true).run {
        applyPreviewLmLook(this, input, mode, strength)
    }

    /**
     * Exact verbatim `assets/shading_script/frag_madrid.c` optical density vignette & 6-tap hash
     * grain with iOS continuous `vignetteStrength`, `[0, 1]` clamp, and strip coordinates.
     *
     * Pass [frameNumberOverride] across strips of a single >16 MP capture so every strip shares the
     * same `frameNumberCount` seed as a whole-image render.
     */
    fun applyMadridFinish(
        gpu: Gpu,
        input: GpuImage,
        vignetteStrength: Float,
        noiseDensity: Float,
        strip: StripRegion? = null,
        frameNumberOverride: Float? = null,
        blockCount: Float = 0.0f,
        blockOffset: Float = 0.0f
    ): GpuImage {
        if ((vignetteStrength <= 0.005f && noiseDensity <= 0.002f) || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }
        val region = strip ?: StripRegion.full(input)
        val frameNum = frameNumberOverride ?: nextMadridFrameNumber()
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_MADRID_FINISH, listOf(out), listOf(input)) {
                float("uVignetteStrength", vignetteStrength.coerceIn(0.0f, 1.5f))
                float("uNoiseDensity", noiseDensity.coerceIn(0.0f, 0.5f))
                float("uFrameNumberCount", frameNum)
                vec2("uTileOrigin", region.tileOriginX.toFloat(), region.tileOriginY.toFloat())
                vec2("uFullSize", region.fullWidth.toFloat(), region.fullHeight.toFloat())
                float("uBlockCount", blockCount)
                float("uBlockOffset", blockOffset)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /** Swift-signature convenience overload. */
    fun applyMadridFinish(
        input: GpuImage,
        vignetteStrength: Float,
        noiseDensity: Float
    ): GpuImage = activeGpuContext(preferPreview = false).run {
        applyMadridFinish(this, input, vignetteStrength, noiseDensity)
    }

    /** Allocates the next Madrid frame seed (`1..9999, 0`), shareable across all strips of one capture. */
    fun nextMadridFrameNumber(): Float =
        frameCounter.updateAndGet { (it + 1) % 10000 }.toFloat()

    /** Applies the exact `B43Tone` 17^3 delta 3D LUT at [strength]. */
    fun applyB43Tone(
        gpu: Gpu,
        input: GpuImage,
        strength: Float = 1.0f
    ): GpuImage {
        val lut = getOrUploadB43Lut(gpu) ?: return CiOps.copy(gpu, input)
        return CiOps.colorCube(gpu, input, lut, strength = strength.coerceIn(0.0f, 1.0f))
    }

    /** Linearly blends [original] and [filtered] by [amount], matching Swift `blendCI`. */
    fun blend(
        gpu: Gpu,
        original: GpuImage,
        filtered: GpuImage,
        amount: Double
    ): GpuImage {
        if (amount >= 0.998) return CiOps.copy(gpu, filtered)
        if (amount <= 0.002) return CiOps.copy(gpu, original)
        return CiOps.dissolve(gpu, original, filtered, time = amount.toFloat())
    }

    /** Swift-signature alias matching `blendCI(original:filtered:amount:)`. */
    fun blendCI(
        original: GpuImage,
        filtered: GpuImage,
        amount: Double
    ): GpuImage = activeGpuContext(preferPreview = false).run {
        blend(this, original, filtered, amount)
    }

    fun clearPreviewCache() {
        m9Distill.clearPreviewCache()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        m9Distill.close()
        val lut = synchronized(b43LutLock) {
            val prev = cachedB43Lut
            cachedB43Lut = null
            prev
        }
        lut?.close()
    }

    private fun getOrUploadB43Lut(gpu: Gpu): Lut3D? {
        cachedB43Lut?.let { if (!it.isClosed) return it }
        val payload = b43Cube ?: return null
        synchronized(b43LutLock) {
            cachedB43Lut?.let { if (!it.isClosed) return it }
            if (closed.get()) return null
            val lut = gpu.lut3d(payload.dimension, payload.toDirectByteBuffer())
            cachedB43Lut = lut
            return lut
        }
    }

    private fun activeGpuContext(preferPreview: Boolean): GpuContext {
        val name = Thread.currentThread().name
        if (name == "Auri-GPU-preview") return GpuContext.preview
        if (name == "Auri-GPU-stills") return GpuContext.stills
        return if (preferPreview) GpuContext.preview else GpuContext.stills
    }

    companion object {
        const val MODE_M9_LEGENDARY = 1
        const val MODE_M9_VIBRANT = 2
        const val MODE_M3_MONOPAN = 3

        /** Required vertical halo in rows for >16 MP horizontal strip execution of FilmInput (9x9 bilateral). */
        const val FILM_INPUT_HALO = 4

        const val ASSET_B43_LUT17 = "leica_engine/b43tone_lut17.bin"
        const val SHADER_FILM_INPUT = "leica_film_input.comp"
        const val SHADER_DAYLIGHT_EXACT = "leica_daylight_exact.comp"
        const val SHADER_M3_MONO_CONVERT = "leica_m3_mono_convert.comp"
        const val SHADER_MADRID_FINISH = "leica_madrid_finish.comp"
        const val SHADER_PREVIEW_LM_LOOK = "leica_preview_lm_look.comp"
        private const val SHADER_BILINEAR_RESIZE = "ci_bilinear_resize.comp"

        /** Unsigned 0x9e3779b9 passed to GLSL `uint uSeed`. */
        const val M3_GRAIN_SEED: Int = 0x9e3779b9.toInt()

        private val lock = Any()

        @Volatile
        private var instance: LeicaApkEngine? = null

        /**
         * Initializes the shared [LeicaApkEngine], along with [InferenceEngines] and
         * [LeicaParamsShadingEngine] if not yet initialized.
         */
        fun init(context: Context) {
            InferenceEngines.init(context)
            LeicaParamsShadingEngine.init(context)
            if (instance != null) return
            synchronized(lock) {
                if (instance == null) {
                    instance = LeicaApkEngine(
                        assets = context.applicationContext.assets,
                        inferenceEngine = InferenceEngines.shared,
                        paramsShadingEngine = LeicaParamsShadingEngine.shared
                    )
                }
            }
        }

        val isInitialized: Boolean get() = instance != null

        val shared: LeicaApkEngine
            get() = instance
                ?: error("LeicaApkEngine.init(context) must be called before accessing LeicaApkEngine.shared")

        internal fun resetForTest() {
            val old = synchronized(lock) {
                val prev = instance
                instance = null
                prev
            }
            old?.close()
        }

        /**
         * Exact `loadB43ToneCube()` parser from `LeicaApkEngine.swift:165-202`:
         * expands `17^3 * 3` signed `Int8` deltas into B-slowest, G-middle, R-fastest RGBA floats.
         */
        fun parseB43ToneCube(raw: ByteArray): CubePayload? {
            val dim = 17
            if (raw.size != dim * dim * dim * 3) return null
            val floats = FloatArray(dim * dim * dim * 4)
            val inv16 = 1.0f / 16.0f
            val inv255 = 1.0f / 255.0f

            var dst = 0
            for (bi in 0 until dim) {
                val b0 = bi.toFloat() * inv16
                for (gi in 0 until dim) {
                    val g0 = gi.toFloat() * inv16
                    for (ri in 0 until dim) {
                        val r0 = ri.toFloat() * inv16
                        val src = ((ri * dim + gi) * dim + bi) * 3
                        val dr = raw[src].toFloat() * inv255
                        val dg = raw[src + 1].toFloat() * inv255
                        val db = raw[src + 2].toFloat() * inv255
                        floats[dst] = max(0.0f, min(1.0f, r0 + dr))
                        floats[dst + 1] = max(0.0f, min(1.0f, g0 + dg))
                        floats[dst + 2] = max(0.0f, min(1.0f, b0 + db))
                        floats[dst + 3] = 1.0f
                        dst += 4
                    }
                }
            }
            return CubePayload(dim, floats)
        }

        private fun loadAssetBytes(assets: AssetManager, path: String): ByteArray? {
            return try {
                assets.open(path).use { it.readBytes() }
            } catch (_: IOException) {
                null
            }
        }
    }
}
