package com.auri.camera.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.Build
import com.auri.camera.aperture.ApertureEngine
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.frame.FrameRenderer
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Lut3D
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FilterEntry
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier
import com.auri.camera.model.XPanFilterMath
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Plug-in point for a replacement neural look (`NeuralStyleEngineProtocol` on iOS, unused there as well). */
interface NeuralStyleEngine {
    val displayName: String
    val isLoaded: Boolean
    /** Returns a new image owned by the caller; [input] stays untouched. */
    fun apply(gpu: Gpu, input: GpuImage, strength: Double, iso: Float, isPreview: Boolean): GpuImage
}

/** Simulated aperture, applied "in the lens" before any color. Returns a new image or `null` for no change; the input stays untouched. */
fun interface ApertureHook {
    fun apply(gpu: Gpu, input: GpuImage, params: RenderParams, iso: Float, isPreview: Boolean): GpuImage?

    /** Same effect on a photo too large for one texture, readable in rows; `null` = nothing to do. */
    fun lens(gpu: Gpu, source: GradeSource, params: RenderParams, iso: Float): LensSource? = null
}

/** A photo with the lens effect, composed row by row. Close it when the photo is done. */
interface LensSource : GradeSource, AutoCloseable

/** A picture to grade, readable as horizontal strips. */
interface GradeSource {
    val width: Int
    val height: Int
    /** Rows `[y0, y1)` as a new image. */
    fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage
}

internal class GpuImageSource(private val image: GpuImage, private val crop: Rect) : GradeSource {
    override val width = crop.width()
    override val height = crop.height()
    override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage =
        CiOps.crop(gpu, image, crop.left, crop.top + y0, width, y1 - y0)
}

internal class CroppedSource(private val source: GradeSource, private val crop: Rect) : GradeSource {
    override val width = crop.width()
    override val height = crop.height()
    override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage {
        val part = source.rows(gpu, crop.top + y0, crop.top + y1)
        if (width == source.width) return part
        return part.use { CiOps.crop(gpu, it, crop.left, 0, width, y1 - y0) }
    }
}

internal class BitmapSource(private val bitmap: Bitmap, private val crop: Rect) : GradeSource {
    override val width = crop.width()
    override val height = crop.height()
    override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage {
        val part = Bitmap.createBitmap(bitmap, crop.left, crop.top + y0, width, y1 - y0)
        try {
            return gpu.upload(part)
        } finally {
            if (part !== bitmap) part.recycle()
        }
    }
}

/**
 * Grading, full-resolution rendering and double exposure (`ImagePipeline.swift`).
 *
 * Every call with `isPreview = true` must run on [GpuContext.preview]: the viewfinder caches of the engines are not
 * shared between GPU threads.
 */
class ImagePipeline internal constructor(
    private val catalog: LutCatalog,
    private val leica: LookEngine,
    private val shading: LeicaParamsShadingEngine,
    private val reference: SceneColorTransferAndReferenceEngine,
    private val ipe: LeicaIpeAeEngine,
    private val previewLook: CameraLookToneEngine,
    private val stillLook: CameraLookToneEngine,
    private val frames: FrameRenderer,
    private val quality: LeicaQuality80Engine = LeicaQuality80Engine.shared,
    nativeLight: NativeLightEngine = NativeLightEngine.shared,
    personMask: PersonMask = PersonMask.shared
) {
    private val engines = GradeEngines(leica, quality, nativeLight, personMask)
    private val previewMetrics = PreviewMetricsCache()
    private val activeStats = ThreadLocal<GradeStats?>()
    private val previewLuts = GpuLutCache()
    private val stillLuts = GpuLutCache()

    @Volatile
    var customNeuralStyleEngine: NeuralStyleEngine? = null

    @Volatile
    var apertureHook: ApertureHook? = null

    init {
        leica.adaptiveReferenceToneHook = { gpu, input, metrics, strength ->
            reference.applyAdaptiveReferenceTone(
                gpu, input, metrics, strength,
                statsSource = activeStats.get()?.referenceSource(gpu, input) ?: input
            )
        }
    }

    // MARK: - Grading

    /** Grades [ungraded] as one image. The result is new and owned by the caller; [ungraded] stays untouched. */
    fun applyGrading(
        gpu: Gpu,
        ungraded: GpuImage,
        params: RenderParams,
        iso: Float = 100f,
        isPreview: Boolean = false
    ): GpuImage {
        val aperture = apertureImage(gpu, ungraded, params, iso, isPreview)
        try {
            val stats = WholeImageStats(
                engines, ungraded, iso, params.exposureSec, if (isPreview) previewMetrics else null
            )
            return grade(gpu, aperture ?: ungraded, params, iso, isPreview, stats)
        } finally {
            aperture?.close()
        }
    }

    private fun apertureImage(gpu: Gpu, input: GpuImage, params: RenderParams, iso: Float, isPreview: Boolean): GpuImage? =
        if (params.aperture.enabled) apertureHook?.apply(gpu, input, params, iso, isPreview) else null

    /** Grades [source] in horizontal strips; matches [applyGrading] on the whole picture. */
    internal fun gradeInStrips(
        gpu: Gpu,
        source: GradeSource,
        params: RenderParams,
        iso: Float,
        coreRows: Int = stripRows(source.width),
        onMeasured: (passes: Int) -> Unit = {}
    ): Bitmap {
        require(coreRows > 0 && coreRows % StripStats.ROW_ALIGN == 0) { "strip height $coreRows" }
        val w = source.width
        val h = source.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val replace = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        try {
            StripStats(engines, w, h, iso, params.exposureSec).use { stats ->
                while (true) {
                    var complete = true
                    var y0 = 0
                    while (y0 < h) {
                        val y1 = min(h, y0 + coreRows)
                        val top = max(0, y0 - StripStats.HALO)
                        val bottom = min(h, y1 + StripStats.HALO)
                        stats.beginStrip(top, y0, y1)
                        try {
                            source.rows(gpu, top, bottom).use { rows ->
                                grade(gpu, rows, params, iso, isPreview = false, stats).use { graded ->
                                    val part = CiOps.dither(gpu, graded, top).use { gpu.download(it) }
                                    canvas.drawBitmap(
                                        part, Rect(0, y0 - top, w, y1 - top), Rect(0, y0, w, y1), replace
                                    )
                                    part.recycle()
                                }
                            }
                        } catch (_: NeedsAnotherPass) {
                            complete = false
                        }
                        y0 = y1
                    }
                    if (complete) break
                    stats.finishPass(gpu)
                }
                onMeasured(stats.measuringPasses)
            }
            return out
        } catch (t: Throwable) {
            out.recycle()
            throw t
        }
    }

    /** The image being graded, and which of its predecessors still need closing. */
    private inner class Work(val gpu: Gpu, start: GpuImage) : AutoCloseable {
        var image: GpuImage = start
            private set
        private var owned = false
        private val kept = ArrayList<GpuImage>(2)

        fun set(next: GpuImage) {
            if (owned) image.close()
            image = next
            owned = true
        }

        /** The current image, kept open until the end of grading. */
        fun keep(): GpuImage {
            if (owned) kept += image
            owned = false
            return image
        }

        /** `blend(original:filtered:amount:)`: takes ownership of [filtered]. */
        fun blendTo(filtered: GpuImage, amount: Double) {
            when {
                amount >= 0.998 -> set(filtered)
                amount <= 0.002 -> filtered.close()
                else -> set(filtered.use { CiOps.dissolve(gpu, image, it, amount.toFloat()) })
            }
        }

        fun cube(lut: Lut3D?, strength: Double) {
            if (lut == null || strength <= 0.002) return
            set(CiOps.colorCube(gpu, image, lut, if (strength >= 0.998) 1f else strength.toFloat()))
        }

        fun take(): GpuImage {
            val result = if (owned) image else CiOps.copy(gpu, image)
            owned = false
            return result
        }

        override fun close() {
            if (owned) image.close()
            owned = false
            kept.forEach { it.close() }
            kept.clear()
        }
    }

    private fun grade(
        gpu: Gpu,
        start: GpuImage,
        params: RenderParams,
        iso: Float,
        isPreview: Boolean,
        stats: GradeStats
    ): GpuImage {
        activeStats.set(stats)
        try {
            return Work(gpu, start).use { work ->
                gradeStages(gpu, work, params, iso, isPreview, stats)
                work.take()
            }
        } finally {
            activeStats.set(null)
        }
    }

    /** `applyGrading` after the aperture, stage by stage in the iOS order. */
    private fun gradeStages(
        gpu: Gpu,
        work: Work,
        params: RenderParams,
        iso: Float,
        isPreview: Boolean,
        stats: GradeStats
    ) {
        val strip = stats.strip
        val fullW = stats.fullWidth
        val fullH = stats.fullHeight
        val offsetY = strip?.tileOriginY ?: 0
        val luts = if (isPreview) previewLuts else stillLuts

        // After the aperture, so changing the exposure never changes which spots count as lamps
        if (abs(params.exposureEV) > 0.005) work.set(applyExposure(gpu, work.image, params.exposureEV))

        if (!params.isNightStack && params.filterKey == "original" && params.leicaStyle == LeicaGlobalStyle.OFF &&
            !params.authenticLighting && params.palette.isNeutral && params.adjust.isZero
        ) {
            return
        }

        // Saved recipe
        var filterStrength = params.filterStrength
        var style = params.leicaStyle
        var palette: PaletteSelection = params.palette
        var adjust: ColorAdjust = params.adjust
        var entry = catalog.byKey(params.filterKey)
        entry.savedPreset?.let { saved ->
            filterStrength = saved.filterStrength * params.filterStrength
            if (style == LeicaGlobalStyle.OFF) {
                style = LeicaGlobalStyle.fromRawValue(saved.leicaStyle) ?: LeicaGlobalStyle.OFF
            }
            if (palette.isNeutral) palette = saved.palette
            if (adjust.isZero) adjust = saved.adjust
            entry = catalog.byKey(saved.baseFilterKey)
        }

        val scaledStrength = (filterStrength * palette.colorCharacter).coerceIn(0.0, 1.8)
        val unitStrength = min(1.0, scaledStrength)
        val isLowLight = params.sceneTier == SceneTier.DIM || params.sceneTier == SceneTier.DARK || iso >= 640f
        val pipeline = LeicaFilterPipeline.resolve(entry, isLowLight)

        val measured = work.keep()
        var metricsOrNull: LeicaSceneMetrics? = null
        // The viewfinder needs these for few filters only
        fun metrics(): LeicaSceneMetrics = metricsOrNull ?: stats.sceneMetrics(gpu, measured).also { metricsOrNull = it }
        if (!isPreview) metrics()

        // 0. Quality80 head, once
        if (!isPreview && pipeline != LeicaFilterPipeline.LogProfile && pipeline != LeicaFilterPipeline.CustomUserCube) {
            val night = params.isNightStack
            if (night || iso >= 360f || isLowLight) {
                val m = metrics()
                val sigma = if (iso >= 320f || m.p50 < 0.28f) stats.chromaSigma(gpu, work.image) else null
                work.set(
                    if (night) {
                        quality.applyQualityFinish(gpu, work.image, iso, m, recoverDetail = true, precomputedChromaSigma = sigma)
                    } else {
                        quality.applyChromaAndLowLightPass(gpu, work.image, iso, m, precomputedChromaSigma = sigma)
                    }
                )
            }
        }
        // 0B. Authentic Lighting before any look. The metrics were measured before it on purpose.
        if (params.authenticLighting) {
            val field = stats.lightField(gpu, work.image)
            if (field != null) {
                work.set(engines.nativeLight.apply(gpu, work.image, field, fullW, fullH, 0, offsetY))
            }
        }
        val needsLit = !isPreview && (params.isNightStack || pipeline == LeicaFilterPipeline.PortraitLeica)
        val litInput = if (needsLit) work.keep() else measured

        // 1. Primary filter
        var ranNightShoulder = false
        var ranLeicaStyleCore = false

        fun entryCube() = work.cube(entryLut(gpu, luts, entry), unitStrength)
        fun m9Params(scene: String, lut: Double, shade: Double) {
            work.set(
                shading.applyAdaptiveLookupAndShading(
                    gpu, work.image, LeicaParamsShadingEngine.ParamProfile.M9, metrics(), params.zoomRatio, scene,
                    applyShading = true, lutStrength = lut.toFloat(), shadingStrength = shade.toFloat(), strip = strip
                )
            )
        }
        fun authentic(isVibrant: Boolean, strength: Double) {
            if (isPreview) {
                // Viewfinder stand-in: cv_bixi table, exact daylight, optional punch
                val name = if (isLowLight) "cv_bixi_night.png" else "cv_bixi_common.png"
                work.cube(
                    luts.get(gpu, name) { catalog.loadBundledCube(name) },
                    if (isVibrant) strength * 0.55 else strength
                )
                work.blendTo(
                    leica.applyLeicaDaylight(gpu, work.image, metrics(), isVibrant),
                    if (isVibrant) strength * 0.55 else strength * 0.45
                )
                if (isVibrant) {
                    work.set(leica.applyPreviewLmLook(gpu, work.image, mode = 3, strength = (strength * 0.35).toFloat()))
                }
                return
            }
            work.blendTo(leica.applyFilmInput(gpu, work.image, metrics(), iso, mono = false, strip = strip), strength * 0.85)
            work.cube(luts.get(gpu, "b43") { leica.b43Cube }, strength * (if (isVibrant) 0.65 else 0.85))
            work.blendTo(
                leica.applyLeicaDaylight(gpu, work.image, metrics(), isVibrant, strip),
                strength * (if (isVibrant) 0.85 else 0.78)
            )
            m9Params(
                if (isLowLight) "night" else "common",
                (if (isVibrant) 0.18 else 0.25) * strength, (if (isVibrant) 0.35 else 0.55) * strength
            )
            work.set(ipe.applyIpeColorAndGamma(gpu, work.image, metrics(), params.zoomRatio, (0.22 * strength).toFloat()))
        }

        if (scaledStrength > 0.002) {
            when (pipeline) {
                LeicaFilterPipeline.Original -> Unit

                LeicaFilterPipeline.M9Legendary, LeicaFilterPipeline.M9Vibrant, LeicaFilterPipeline.M3Monopan -> {
                    ranLeicaStyleCore = true
                    val custom = customNeuralStyleEngine
                    if (custom != null && custom.isLoaded) {
                        work.set(custom.apply(gpu, work.image, unitStrength, iso, isPreview))
                    } else {
                        val mode = when (pipeline) {
                            LeicaFilterPipeline.M3Monopan -> LookEngine.MODE_M3_MONOPAN
                            LeicaFilterPipeline.M9Vibrant -> LookEngine.MODE_M9_VIBRANT
                            else -> LookEngine.MODE_M9_LEGENDARY
                        }
                        val lit = work.image
                        val neuralMetrics = stats.neuralMetrics(gpu, lit)
                        val grids = if (mode == LookEngine.MODE_M3_MONOPAN || neuralMetrics == null || isPreview) {
                            null
                        } else {
                            stats.m9Grids(gpu) {
                                leica.applyFilmInput(gpu, lit, neuralMetrics, iso, mono = false, strip = strip)
                            }
                        }
                        work.set(
                            leica.applyLeicaNeuralLook(
                                gpu, lit, mode, unitStrength, iso, params.exposureSec, 1.8, params.zoomRatio, isPreview,
                                applyInternalMadrid = false, precomputedMetrics = neuralMetrics,
                                precomputedM9Grids = grids, strip = strip
                            )
                        )
                    }
                }

                LeicaFilterPipeline.LeicaAuthentic, LeicaFilterPipeline.LeicaVibrant -> {
                    ranLeicaStyleCore = true
                    authentic(pipeline == LeicaFilterPipeline.LeicaVibrant, unitStrength)
                }

                LeicaFilterPipeline.LeicaM9CCD -> work.cube(
                    entryLut(gpu, luts, entry)
                        ?: luts.get(gpu, "m9_ccd_classic.png") { catalog.loadBundledCube("m9_ccd_classic.png") },
                    unitStrength
                )

                is LeicaFilterPipeline.LeicaColorV3 -> if (isPreview) {
                    entryCube()
                } else {
                    work.set(
                        reference.applyAdaptiveReferenceTone(
                            gpu, work.image, metrics(), unitStrength, isPreview = false, forcedProfile = pipeline.mode,
                            statsSource = stats.referenceSource(gpu, work.image)
                        )
                    )
                }

                LeicaFilterPipeline.LeicaColorM9Bin -> {
                    entryCube()
                    if (!isPreview) {
                        m9Params(
                            if (isLowLight) "night" else "common",
                            0.18 * unitStrength, 0.35 * unitStrength
                        )
                    }
                }

                LeicaFilterPipeline.LeicaCvBixi -> {
                    ranLeicaStyleCore = true
                    entryCube()
                    work.blendTo(
                        leica.applyLeicaDaylight(gpu, work.image, metrics(), isVibrant = false, strip = strip),
                        0.45 * unitStrength
                    )
                    if (!isPreview) {
                        m9Params(
                            
                            if (entry.key == "cv_bixi_night" || isLowLight) "night" else "common",
                            0.25 * unitStrength, 0.55 * unitStrength
                        )
                        work.set(
                            ipe.applyIpeColorAndGamma(
                                gpu, work.image, metrics(), params.zoomRatio, (0.22 * unitStrength).toFloat()
                            )
                        )
                    }
                }

                LeicaFilterPipeline.LeicaPreset -> {
                    val lut = entryLut(gpu, luts, entry)
                    if (lut != null) work.cube(lut, unitStrength) else applyPreset(gpu, work, entry.preset, unitStrength)
                }

                LeicaFilterPipeline.MonochromeCube, LeicaFilterPipeline.CustomUserCube, LeicaFilterPipeline.LogProfile,
                LeicaFilterPipeline.ProPaletteDetent -> entryCube()

                LeicaFilterPipeline.XPanMono -> {
                    work.cube(xpanLut(gpu, luts, entry) ?: entryLut(gpu, luts, entry), unitStrength)
                    if (!isPreview) {
                        work.blendTo(
                            leica.applyM3Mono(gpu, work.image, (0.45 * unitStrength).toFloat(), strip), unitStrength
                        )
                    }
                }

                LeicaFilterPipeline.CameraLookCLU1 -> {
                    val look = if (isPreview) previewLook else stillLook
                    val hasTable = look.loadCLU1Table(entry.key) != null
                    if (!hasTable) entryCube()
                    work.set(
                        look.applyCameraLookTone(
                            gpu, work.image, entry.key, unitStrength, isPreview, useBundledCLU1 = hasTable,
                            fullWidth = fullW, fullHeight = fullH, offsetX = 0, offsetY = offsetY
                        )
                    )
                }

                LeicaFilterPipeline.PortraitLeica -> {
                    work.cube(entryLut(gpu, luts, entry) ?: xpanLut(gpu, luts, entry), unitStrength)
                    if (!isPreview) {
                        work.set(
                            stats.withPersonMask(gpu, litInput) { mask ->
                                quality.applyPersonMaskedFinishWithMask(
                                    gpu, litInput, work.image, mask, (0.08 * unitStrength).toFloat(),
                                    (0.32 * unitStrength).toFloat(), fullW, fullH, 0, offsetY
                                )
                            }
                        )
                    }
                }

                is LeicaFilterPipeline.AiSceneLeica -> {
                    entryCube()
                    if (!isPreview) {
                        m9Params(
                            pipeline.scene,
                            0.18 * unitStrength, 0.35 * unitStrength
                        )
                    }
                }

                LeicaFilterPipeline.CubeMadrid -> {
                    work.cube(entryLut(gpu, luts, entry) ?: xpanLut(gpu, luts, entry), unitStrength)
                    if (!isPreview && entry.key == "hdr_flower") {
                        work.set(stillLook.applyNightHighlightsShoulder(gpu, work.image, metrics(), force = true))
                        ranNightShoulder = true
                    }
                }

                LeicaFilterPipeline.HdrToneIpe -> {
                    entryCube()
                    if (!isPreview) {
                        work.set(
                            ipe.applyIpeColorAndGamma(
                                gpu, work.image, metrics(), params.zoomRatio, (0.35 * unitStrength).toFloat()
                            )
                        )
                    }
                }
            }
        }

        // 2. Global Leica style, unless the filter already ran a core Leica look
        if (style != LeicaGlobalStyle.OFF && !ranLeicaStyleCore) {
            authentic(isVibrant = style == LeicaGlobalStyle.VIBRANT, strength = 0.90)
        }

        // 2C. Night highlight shoulder, at most once
        if (!isPreview && !ranNightShoulder && pipeline != LeicaFilterPipeline.LogProfile &&
            pipeline != LeicaFilterPipeline.CustomUserCube &&
            (pipeline != LeicaFilterPipeline.Original || params.isNightStack)
        ) {
            work.set(stillLook.applyNightHighlightsShoulder(gpu, work.image, metrics()))
        }

        // 2D. Dynamic range for night stacks, against the picture before the look
        if (!isPreview && params.isNightStack && pipeline != LeicaFilterPipeline.LogProfile) {
            work.set(quality.applyLeicaDynamicRange(gpu, work.image, litInput, 0.85f))
        }

        // 3. Tone and color palette
        if (!palette.isNeutral) {
            val tone = palette.tone / 100.0
            val color = palette.color / 100.0
            if (abs(tone) > 0.005) work.set(CiOps.gammaAdjust(gpu, work.image, 2.0.pow(-0.5 * tone).toFloat()))
            if (abs(color) > 0.005) work.set(CiOps.vibrance(gpu, work.image, (color * 0.65).toFloat()))
        }

        // 4. Manual color
        if (abs(adjust.contrast) > 0.5 || abs(adjust.saturation) > 0.5 ||
            abs(adjust.temperature) > 0.5 || abs(adjust.tint) > 0.5
        ) {
            work.set(
                quality.applyPaletteValues(
                    gpu, work.image, adjust.saturation.toFloat(), adjust.contrast.toFloat(),
                    adjust.temperature.toFloat(), adjust.tint.toFloat(),
                    fullWidth = fullW, fullHeight = fullH, offsetX = 0, offsetY = offsetY
                )
            )
        }

        // 5. Film effects and one Madrid finish
        val finish = FinishAmounts.of(entry, pipeline, style, adjust, scaledStrength, isPreview)
        if (!isPreview) {
            val longEdge = max(fullW, fullH).toDouble()
            if (finish.halation > 0.01) applyHalation(gpu, work, stats, finish.halation, entry.haloColor, longEdge)
            if (finish.softGlow > 0.01) {
                val radius = (longEdge * 0.014).toFloat()
                val blurred = stats.wideGlow(gpu, GlowKind.BLOOM, work.image, radius) { image, factor ->
                    CiOps.gaussianBlur(gpu, image, radius / factor)
                }
                blurred.use { work.set(CiOps.bloomWithBlur(gpu, work.image, it, (finish.softGlow * 0.65).toFloat())) }
            }
            if (finish.sharpness > 0.01) {
                work.set(CiOps.sharpenLuminance(gpu, work.image, (finish.sharpness * 1.1).toFloat()))
            }
        }
        var noise = (finish.grain * 0.16).toFloat()
        // The viewfinder keeps the simple noise: it moves, and nobody sees its grains
        val grain = if (isPreview) 0f else noise.also { noise = 0f }
        val frame = if (finish.vignette > 0.01 || noise > 0.002f || grain > 0.002f) stats.madridFrame ?: leica.nextMadridFrameNumber() else 0f
        if (finish.vignette > 0.01 || noise > 0.002f) {
            work.set(
                leica.applyMadridFinish(
                    gpu, work.image, finish.vignette.toFloat(), noise, strip, frameNumberOverride = frame
                )
            )
        }
        if (grain > 0.002f) work.set(filmGrain(gpu, work.image, grain * 0.2f, max(fullW, fullH), offsetY, frame))
    }

    /** True photographic stops: the gain is applied to linear light. */
    private fun applyExposure(gpu: Gpu, input: GpuImage, ev: Double): GpuImage =
        CiOps.srgbToLinear(gpu, input).use { linear ->
            CiOps.exposureAdjust(gpu, linear, ev.toFloat()).use { CiOps.linearToSrgb(gpu, it) }
        }

    /** `applyLeicaPreset` for the three presets that reach it; the others have their own route. */
    private fun applyPreset(gpu: Gpu, work: Work, preset: String?, strength: Double) {
        val t = strength.coerceIn(0.0, 1.0).toFloat()
        fun mix(v: Float) = 1f + (v - 1f) * t
        when (preset) {
            "leica_sepia" -> {
                work.set(CiOps.sepiaTone(gpu, work.image, 0.78f * t))
                work.set(CiOps.colorControls(gpu, work.image, contrast = mix(1.16f)))
            }
            "leica_blue" -> {
                work.set(CiOps.colorControls(gpu, work.image, saturation = mix(0.28f), contrast = mix(1.16f)))
                work.set(
                    CiOps.temperatureAndTint(
                        gpu, work.image, neutralTemp = 6500f, neutralTint = 0f,
                        targetNeutralTemp = 6500f + 2800f * t, targetNeutralTint = 0f
                    )
                )
            }
            "leica_90_soft" -> work.set(
                CiOps.colorControls(
                    gpu, work.image, saturation = mix(0.92f), brightness = 0.02f * t, contrast = mix(1.02f)
                )
            )
        }
    }

    /** Two-radius colored highlight halation, screened over the picture. */
    private fun applyHalation(
        gpu: Gpu,
        work: Work,
        stats: GradeStats,
        strength: Double,
        rgb: Triple<Float, Float, Float>,
        longEdge: Double
    ) {
        val (r, g, b) = rgb
        val radius = max(4.0, longEdge * 0.012).toFloat()
        val s = (min(1.0, strength) * 0.42).toFloat()
        val scale = floatArrayOf(s, 0f, 0f, 0f)
        val light = gpu.image(work.image.width, work.image.height, Fmt.RGBA16F, linear = true)
        val glow = light.use { bright ->
            gpu.dispatch("halation_light.comp", listOf(bright), listOf(work.image)) { vec3("uColour", r, g, b) }
            gpu.barrier()
            stats.wideGlow(gpu, GlowKind.HALATION, bright, radius * 2.8f) { image, factor ->
                // A narrow and a wide one together fall off like scattered light: steep first, then slowly
                CiOps.gaussianBlur(gpu, image, radius * 0.6f / factor).use { near ->
                    CiOps.gaussianBlur(gpu, image, radius * 2.8f / factor).use { far ->
                        CiOps.addition(gpu, near, far).use { sum ->
                            CiOps.colorMatrix(
                                gpu, sum, rVector = scale, gVector = floatArrayOf(0f, s, 0f, 0f), bVector = floatArrayOf(0f, 0f, s, 0f)
                            )
                        }
                    }
                }
            }
        }
        glow.use {
            val out = gpu.image(work.image.width, work.image.height, Fmt.RGBA16F)
            gpu.dispatch("halation_add.comp", listOf(out), listOf(work.image, it))
            gpu.barrier()
            work.set(out)
        }
    }

    /** Grain of film for a finished photo, of the same size in the picture at every resolution. */
    private fun filmGrain(gpu: Gpu, input: GpuImage, amount: Float, longEdge: Int, offsetY: Int, seed: Float): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F)
        gpu.dispatch("film_grain.comp", listOf(out), listOf(input)) {
            int("uY0", offsetY)
            float("uGrain", max(1f, longEdge / 2700f))
            float("uAmount", amount)
            int("uSeed", seed.toInt())
        }
        gpu.barrier()
        return out
    }

    private fun entryLut(gpu: Gpu, luts: GpuLutCache, entry: FilterEntry): Lut3D? =
        if (entry.lut == null && entry.customPath == null) null else luts.get(gpu, entry.key) { catalog.loadCube(entry) }

    private fun xpanLut(gpu: Gpu, luts: GpuLutCache, entry: FilterEntry): Lut3D? =
        entry.xpan?.let { math -> luts.get(gpu, entry.key) { buildXPanCube(math) } }

    // MARK: - Full-resolution rendering

    /** Crop, grade, badge and frame a developed photo. [image] stays open and untouched. */
    fun renderFull(
        gpu: Gpu,
        image: GpuImage,
        params: RenderParams,
        exif: ExifMetadata,
        applyCrop: Boolean = true,
        applyFrame: Boolean = true
    ): Bitmap {
        val crop = if (applyCrop) cropToBody(image.width, image.height, params.body) else Rect(0, 0, image.width, image.height)
        return finishPhoto(gradePhoto(gpu, GpuImageSource(image, crop), params, exif), params, exif, applyFrame)
    }

    /** The same for a decoded upright picture. Large pictures are uploaded strip by strip. */
    fun renderFull(
        gpu: Gpu,
        image: Bitmap,
        params: RenderParams,
        exif: ExifMetadata,
        applyCrop: Boolean = true,
        applyFrame: Boolean = true
    ): Bitmap {
        val crop = if (applyCrop) cropToBody(image.width, image.height, params.body) else Rect(0, 0, image.width, image.height)
        return finishPhoto(gradePhoto(gpu, BitmapSource(image, crop), params, exif), params, exif, applyFrame)
    }

    /** [renderFull] for a picture that can be read in rows, such as a merged burst. */
    fun renderFull(
        gpu: Gpu,
        image: GradeSource,
        params: RenderParams,
        exif: ExifMetadata,
        applyCrop: Boolean = true,
        applyFrame: Boolean = true
    ): Bitmap {
        val crop = if (applyCrop) cropToBody(image.width, image.height, params.body) else Rect(0, 0, image.width, image.height)
        return finishPhoto(gradePhoto(gpu, CroppedSource(image, crop), params, exif), params, exif, applyFrame)
    }

    private fun gradePhoto(gpu: Gpu, source: GradeSource, params: RenderParams, exif: ExifMetadata): Bitmap {
        val effective = effectiveParams(params, exif)
        val iso = (exif.iso ?: 100).toFloat()
        val large = source.width.toLong() * source.height > MAX_WHOLE_PIXELS
        if (!large) {
            return source.rows(gpu, 0, source.height).use { whole ->
                applyGrading(gpu, whole, effective, iso).use { g -> CiOps.dither(gpu, g).use { gpu.download(it) } }
            }
        }
        if (effective.aperture.enabled) {
            apertureHook?.lens(gpu, source, effective, iso)?.use { return gradeInStrips(gpu, it, effective, iso) }
        }
        return gradeInStrips(gpu, source, effective, iso)
    }

    private fun finishPhoto(graded: Bitmap, params: RenderParams, exif: ExifMetadata, applyFrame: Boolean): Bitmap {
        val shine = if (params.ultraHdr && Build.VERSION.SDK_INT >= 34) UltraHdr.highlights(graded) else null
        var place = Rect(0, 0, graded.width, graded.height)
        var out = graded
        if (params.showLunaBadge) out = frames.drawLunaCornerBadge(out, params.lunaBadgeText)
        if (applyFrame && params.frameStyle != FrameStyle.NONE) {
            val framed = frames.applyFrame(
                photo = out,
                style = params.frameStyle,
                exif = exif,
                customDeviceName = params.customDeviceName,
                customSubtitle = params.customSubtitle,
                masterLensName = params.masterLensName,
                onPlaced = { place = it }
            )
            if (framed !== out) out.recycle()
            out = framed
        }
        if (shine != null && Build.VERSION.SDK_INT >= 34) out.gainmap = UltraHdr.gainmap(shine, out.width, out.height, place)
        return out
    }

    /** Small filter preview. Runs the viewfinder path, so it must be called on [GpuContext.preview]. */
    fun renderThumbnail(gpu: Gpu, base: GpuImage, entry: FilterEntry): Bitmap =
        applyGrading(gpu, base, RenderParams(filterKey = entry.key), isPreview = true).use { gpu.download(it) }

    companion object {
        /** Above this a photo is graded in strips (ARCHITECTURE.md). */
        const val MAX_WHOLE_PIXELS = 16_000_000L
        private const val STRIP_PIXELS = 4_000_000

        internal fun stripRows(width: Int): Int =
            max(4, STRIP_PIXELS / max(1, width) / StripStats.ROW_ALIGN) * StripStats.ROW_ALIGN

        /** The parameters the photo itself decides: exposure time, lens, depth and focus mirroring. */
        internal fun effectiveParams(params: RenderParams, exif: ExifMetadata): RenderParams {
            val exposure = exif.exposureTime
            val lens = exif.fNumber
            var aperture = params.aperture.copy(metricDepth = exif.metricDepth, depthZoom = exif.depthZoom)
            if (exif.focusMirrored) aperture = aperture.mirroredFocus()
            return params.copy(
                exposureSec = if (exposure != null && exposure > 0) exposure else params.exposureSec,
                lensAperture = if (lens != null && lens > 0) lens else params.lensAperture,
                aperture = aperture
            )
        }

        /** Centered crop along the long edge of the photo. iOS rounds the vertical position from the bottom edge. */
        fun cropToBody(width: Int, height: Int, body: CaptureBody): Rect {
            val ratio = body.aspectRatio.toDouble()
            val target = when {
                body == CaptureBody.RATIO_11 -> 1.0
                height > width -> 1.0 / ratio
                else -> ratio
            }
            var cw = width.toDouble()
            var ch = cw / target
            if (ch > height) {
                ch = height.toDouble()
                cw = ch * target
            }
            val w = roundHalfUp(cw).coerceIn(1, max(1, width))
            val h = roundHalfUp(ch).coerceIn(1, max(1, height))
            val x = roundHalfUp((width - w) / 2.0).coerceIn(0, width - w)
            val fromBottom = roundHalfUp((height - h) / 2.0).coerceIn(0, height - h)
            val y = height - h - fromBottom
            return Rect(x, y, x + w, y + h)
        }

        internal fun roundHalfUp(v: Double): Int = floor(v + 0.5).toInt()

        /** The XPan film formula as a 17-point table: contrast curve, lift, gains, saturation or mono, split tone. */
        internal fun buildXPanCube(m: XPanFilterMath): CubePayload {
            val contrast = m.c ?: 1f
            val lift = m.l ?: 0f
            val sat = m.s ?: 1f
            val temp = m.t ?: 0f
            val tint = m.i ?: 0f
            val er = (m.r ?: 1f) * (1f + 0.14f * temp) * (1f + 0.05f * tint)
            val eg = (m.g ?: 1f) * (1f - 0.10f * tint)
            val eb = (m.b ?: 1f) * (1f - 0.14f * temp) * (1f + 0.05f * tint)
            val mono = m.m ?: false
            val sr = (m.sr ?: 0f) / 255f
            val sg = (m.sg ?: 0f) / 255f
            val sb = (m.sb ?: 0f) / 255f
            val hr = (m.hr ?: 0f) / 255f
            val hg = (m.hg ?: 0f) / 255f
            val hb = (m.hb ?: 0f) / 255f
            val a = ((contrast - 1f) * 2.5f).coerceIn(-1f, 1f)
            val protect = m.hk ?: false

            fun curve(v: Float, gain: Float): Float {
                var x = (v * gain).coerceIn(0f, 1f)
                val s = x * x * (3f - 2f * x)
                if (protect && a > 0f && x > 0.72f) {
                    val u = ((x - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    x += (s - x) * (a * (1f - 0.55f * u * u))
                } else {
                    x = x * (1f - a) + s * a
                }
                return (lift + x * (1f - lift)).coerceIn(0f, 1f)
            }

            val dim = 17
            val out = FloatArray(dim * dim * dim * 4)
            var p = 0
            for (bi in 0 until dim) for (gi in 0 until dim) for (ri in 0 until dim) {
                var r = curve(ri / 16f, er)
                var g = curve(gi / 16f, eg)
                var b = curve(bi / 16f, eb)
                val l = 0.2113f * r + 0.7148f * g + 0.0742f * b
                if (mono) {
                    r = l
                    g = l
                    b = l
                } else if (abs(sat - 1f) > 0.001f) {
                    r = (l + (r - l) * sat).coerceIn(0f, 1f)
                    g = (l + (g - l) * sat).coerceIn(0f, 1f)
                    b = (l + (b - l) * sat).coerceIn(0f, 1f)
                }
                val ws = (1f - l) * (1f - l)
                val wh = l * l
                out[p++] = (r + ws * sr + wh * hr).coerceIn(0f, 1f)
                out[p++] = (g + ws * sg + wh * hg).coerceIn(0f, 1f)
                out[p++] = (b + ws * sb + wh * hb).coerceIn(0f, 1f)
                out[p++] = 1f
            }
            return CubePayload(dim, out)
        }

        @Volatile
        private var instance: ImagePipeline? = null

        fun getInstance(context: Context): ImagePipeline = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context): ImagePipeline {
            GpuContext.init(context)
            LookEngine.init(context)
            return ImagePipeline(
                catalog = LutCatalog.getInstance(context),
                leica = LookEngine.shared,
                shading = LeicaParamsShadingEngine.shared,
                reference = SceneColorTransferAndReferenceEngine.getInstance(context),
                ipe = LeicaIpeAeEngine.getInstance(context),
                // Two instances: each drops its GPU tables when it has too many, on its own GPU thread
                previewLook = CameraLookToneEngine.fromAssets(context.assets),
                stillLook = CameraLookToneEngine.fromAssets(context.assets),
                frames = FrameRenderer.getInstance(context)
            ).apply { apertureHook = ApertureEngine.shared }
        }
    }
}

/** Uploaded color tables of one GPU thread. */
internal class GpuLutCache(private val capacity: Int = 8) {
    private val luts = LinkedHashMap<String, Lut3D>(16, 0.75f, true)

    fun get(gpu: Gpu, key: String, load: () -> CubePayload?): Lut3D? {
        luts[key]?.let { if (!it.isClosed) return it }
        val lut = load()?.uploadLut3D(gpu) ?: return null
        luts.put(key, lut)
        while (luts.size > capacity) {
            val oldest = luts.entries.iterator()
            oldest.next().value.close()
            oldest.remove()
        }
        return lut
    }
}

/** Strengths of the stage 5 effects. Vignettes and grain of the filter, neural look and style never add up. */
internal data class FinishAmounts(
    val halation: Double,
    val softGlow: Double,
    val sharpness: Double,
    val vignette: Double,
    val grain: Double
) {
    companion object {
        fun of(
            entry: FilterEntry,
            pipeline: LeicaFilterPipeline,
            style: LeicaGlobalStyle,
            adjust: ColorAdjust,
            scaledStrength: Double,
            isPreview: Boolean
        ): FinishAmounts {
            val unit = min(1.0, scaledStrength)
            val neuralVignette = when (entry.aiMode) {
                LookEngine.MODE_M9_LEGENDARY, LookEngine.MODE_M3_MONOPAN -> 0.72 * unit
                LookEngine.MODE_M9_VIBRANT -> 0.42 * unit
                else -> 0.0
            }
            val styleVignette = when (style) {
                LeicaGlobalStyle.AUTHENTIC -> 0.62
                LeicaGlobalStyle.VIBRANT -> 0.24
                LeicaGlobalStyle.OFF -> 0.0
            }
            // Camera looks draw their own vignette and grain
            val catalogVignette =
                if (pipeline == LeicaFilterPipeline.CameraLookCLU1) 0.0 else entry.defaultVignette * unit * 1.4
            val neuralGrain = when (entry.aiMode) {
                LookEngine.MODE_M9_LEGENDARY, LookEngine.MODE_M9_VIBRANT -> 0.26 * unit
                else -> 0.0
            }
            val grain = if (entry.key.startsWith("cl_")) 0.0 else max(neuralGrain, entry.defaultGrain * unit)
            return FinishAmounts(
                halation = min(1.0, entry.defaultHalo * unit + adjust.halationBoost / 100.0),
                softGlow = min(1.0, entry.defaultSoftGlow * unit),
                sharpness = min(1.0, (entry.xpan?.sh ?: 0f).toDouble() + adjust.sharpness / 100.0),
                vignette = min(1.0, maxOf(neuralVignette, catalogVignette, styleVignette) + adjust.vignetteBoost / 100.0),
                grain = if (isPreview) 0.0 else min(1.0, grain + adjust.grainBoost / 100.0)
            )
        }
    }
}
