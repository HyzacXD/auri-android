package com.auri.camera.engine

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.ceil

/**
 * Whole-image measurements that grading needs partway through its stages. [WholeImageStats] measures the picture it is
 * handed; [StripStats] measures it across several passes over the strips.
 */
internal interface GradeStats {
    /** `null` when the image being graded is the whole picture. */
    val strip: StripRegion?
    val fullWidth: Int
    val fullHeight: Int

    /** Grain seed shared by all strips of one picture. */
    val madridFrame: Float?

    fun sceneMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics
    /** `null` = let the neural engine measure its own input. */
    fun neuralMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics?
    fun chromaSigma(gpu: Gpu, image: GpuImage): Float?
    fun lightField(gpu: Gpu, image: GpuImage): NativeLightField?
    /** `null` = let the neural engine run the network itself. [filmInput] produces the network's input. */
    fun m9Grids(gpu: Gpu, filmInput: () -> GpuImage): M9GridTextures?
    /** Image that adaptive reference tone samples; never closed by the caller. */
    fun referenceSource(gpu: Gpu, image: GpuImage): GpuImage
    fun <R> withPersonMask(gpu: Gpu, image: GpuImage, block: (GpuImage?) -> R): R
    /**
     * Turns [source] into a wide glow with [blur]`(image, factor)`, where the image may be smaller by that factor.
     * [maxRadius] is the largest blur radius used. The result has the size of [source].
     */
    fun wideGlow(
        gpu: Gpu, kind: GlowKind, source: GpuImage, maxRadius: Float, blur: (GpuImage, factor: Int) -> GpuImage
    ): GpuImage
}

internal enum class GlowKind { HALATION, BLOOM }

internal class GradeEngines(
    val leica: LeicaApkEngine,
    val quality: LeicaQuality80Engine,
    val nativeLight: NativeLightEngine,
    val personMask: PersonMask
)

internal class WholeImageStats(
    private val engines: GradeEngines,
    image: GpuImage,
    private val iso: Float,
    private val exposureSec: Double,
    private val previewMetrics: PreviewMetricsCache?
) : GradeStats {
    override val strip: StripRegion? = null
    override val fullWidth = image.width
    override val fullHeight = image.height
    override val madridFrame: Float? = null

    override fun sceneMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics =
        previewMetrics?.scene?.get { measure(gpu, image) } ?: measure(gpu, image)

    override fun neuralMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics? =
        previewMetrics?.neural?.get { measure(gpu, image) }

    private fun measure(gpu: Gpu, image: GpuImage) = engines.leica.analyzeScene(gpu, image, iso, exposureSec, 1.8)

    override fun chromaSigma(gpu: Gpu, image: GpuImage): Float? = null
    override fun lightField(gpu: Gpu, image: GpuImage): NativeLightField? = engines.nativeLight.analyze(gpu, image)
    override fun m9Grids(gpu: Gpu, filmInput: () -> GpuImage): M9GridTextures? = null
    override fun referenceSource(gpu: Gpu, image: GpuImage): GpuImage = image
    override fun <R> withPersonMask(gpu: Gpu, image: GpuImage, block: (GpuImage?) -> R): R =
        engines.personMask.withPersonMask(gpu, image, isPreview = false, block = block)

    override fun wideGlow(
        gpu: Gpu, kind: GlowKind, source: GpuImage, maxRadius: Float, blur: (GpuImage, Int) -> GpuImage
    ): GpuImage = blur(source, 1)
}

/**
 * Viewfinder scene statistics, measured at most every [REFRESH_NS]. Measuring reads pixels back from the GPU, and doing
 * that on every frame would stall the viewfinder and allocate per frame.
 */
internal class PreviewMetricsCache(private val clockNanos: () -> Long = System::nanoTime) {
    inner class Slot {
        private var value: LeicaSceneMetrics? = null
        private var measuredAt = 0L
        fun get(measure: () -> LeicaSceneMetrics): LeicaSceneMetrics {
            val now = clockNanos()
            val old = value
            if (old != null && now - measuredAt < REFRESH_NS) return old
            return measure().also {
                value = it
                measuredAt = now
            }
        }
    }

    val scene = Slot()
    val neural = Slot()

    companion object {
        const val REFRESH_NS = 100_000_000L
    }
}

/** Thrown inside a strip pass when a whole-image measurement is still missing; the strip has contributed its part to it. */
internal object NeedsAnotherPass : Throwable(null, null, false, false) {
    private fun readResolve(): Any = NeedsAnotherPass
}

/**
 * Measures a picture that is only ever on the GPU as strips. The first pass runs until grading asks for a measurement;
 * every strip then adds its rows to a small probe image and stops. [finishPass] evaluates the probe, and the next pass
 * gets past that point. The probes hold the same samples that the whole image would give.
 */
internal class StripStats(
    private val engines: GradeEngines,
    override val fullWidth: Int,
    override val fullHeight: Int,
    private val iso: Float,
    private val exposureSec: Double
) : GradeStats, AutoCloseable {

    private enum class Kind { SCENE, NEURAL, CHROMA, LIGHT, M9, REFERENCE, MASK, HALATION, BLOOM }

    private var stripY = 0
    private var coreY0 = 0
    private var coreY1 = 0
    private var region = StripRegion(0, 0, fullWidth, fullHeight)
    override val strip: StripRegion get() = region
    override val madridFrame: Float = engines.leica.nextMadridFrameNumber()

    private val done = HashSet<Kind>()
    private var collecting: Kind? = null
    private var probe: GpuImage? = null
    private var evaluate: ((Gpu, GpuImage) -> Unit)? = null

    private var scene: LeicaSceneMetrics? = null
    private var neural: LeicaSceneMetrics? = null
    private var chroma = 0f
    private var light: NativeLightField? = null
    private var grids: M9GridTextures? = null
    private var reference: GpuImage? = null
    private var mask: GpuImage? = null
    private val glows = HashMap<GlowKind, GpuImage>()

    /** Number of passes that ended with a measurement still missing. */
    var measuringPasses = 0
        private set

    fun beginStrip(stripY: Int, coreY0: Int, coreY1: Int) {
        this.stripY = stripY
        this.coreY0 = coreY0
        this.coreY1 = coreY1
        region = StripRegion(0, stripY, fullWidth, fullHeight)
    }

    fun finishPass(gpu: Gpu) {
        val kind = checkNotNull(collecting) { "a strip pass stopped without asking for a measurement" }
        val image = checkNotNull(probe)
        probe = null
        collecting = null
        measuringPasses++
        image.use { checkNotNull(evaluate)(gpu, it) }
        evaluate = null
        done += kind
    }

    private fun collect(
        kind: Kind, gpu: Gpu, image: GpuImage, w: Int, h: Int, eval: (Gpu, GpuImage) -> Unit, add: (GpuImage) -> Unit
    ): Nothing {
        check(collecting == null || collecting == kind) { "strips asked for $collecting and $kind in one pass" }
        add(
            probe ?: gpu.image(w, h, Fmt.RGBA16F, linear = image.linear).also {
                probe = it
                collecting = kind
                evaluate = eval
            }
        )
        throw NeedsAnotherPass
    }

    /** Point samples, exactly as taken from the whole image. */
    private fun sample(kind: Kind, gpu: Gpu, image: GpuImage, w: Int, h: Int, eval: (Gpu, GpuImage) -> Unit): Nothing =
        collect(kind, gpu, image, w, h, eval) { target ->
            gpu.dispatch(SHADER_PROBE, listOf(target), listOf(image)) {
                ivec2("uFullSize", fullWidth, fullHeight)
                int("uStripY", stripY)
                int("uCoreY0", coreY0)
                int("uCoreY1", coreY1)
            }
            gpu.barrier()
        }

    /** The whole picture, [factor] times smaller. */
    private fun reduce(
        kind: Kind, gpu: Gpu, image: GpuImage, factor: Int, pad: Int = 0, eval: (Gpu, GpuImage) -> Unit
    ): Nothing = collect(
        kind, gpu, image, (fullWidth + factor - 1) / factor + 2 * pad, (fullHeight + factor - 1) / factor + 2 * pad, eval
    ) { CiOps.reduceBlocks(gpu, image, it, factor, pad, fullWidth, fullHeight, stripY, coreY0, coreY1) }

    override fun sceneMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics =
        scene ?: sample(Kind.SCENE, gpu, image, 64, 64) { g, p ->
            scene = engines.leica.analyzeScene(g, p, iso, exposureSec, 1.8)
        }

    override fun neuralMetrics(gpu: Gpu, image: GpuImage): LeicaSceneMetrics =
        neural ?: sample(Kind.NEURAL, gpu, image, 64, 64) { g, p ->
            neural = engines.leica.analyzeScene(g, p, iso, exposureSec, 1.8)
        }

    override fun chromaSigma(gpu: Gpu, image: GpuImage): Float {
        if (Kind.CHROMA in done) return chroma
        sample(Kind.CHROMA, gpu, image, 64, 64) { g, p -> chroma = engines.quality.estimateChromaNoise(g, p) }
    }

    override fun lightField(gpu: Gpu, image: GpuImage): NativeLightField? {
        if (Kind.LIGHT in done) return light
        reduce(Kind.LIGHT, gpu, image, SOURCE_FACTOR) { g, p -> light = engines.nativeLight.analyze(g, p) }
    }

    override fun m9Grids(gpu: Gpu, filmInput: () -> GpuImage): M9GridTextures? {
        if (Kind.M9 in done) return grids
        if (!engines.leica.isNeuralModelReady) return null
        val shape = M9Distill.fitLowresShape(fullWidth, fullHeight)
        filmInput().use { film ->
            sample(Kind.M9, gpu, film, shape.width, shape.height) { g, p ->
                val net = engines.leica.m9Distill
                grids = net.uploadGrids(g, net.inferGridData(g, p, shape))
            }
        }
    }

    override fun referenceSource(gpu: Gpu, image: GpuImage): GpuImage =
        reference ?: sample(Kind.REFERENCE, gpu, image, 32, 32) { g, p -> reference = CiOps.copy(g, p) }

    override fun <R> withPersonMask(gpu: Gpu, image: GpuImage, block: (GpuImage?) -> R): R {
        if (Kind.MASK in done) return block(mask)
        reduce(Kind.MASK, gpu, image, SOURCE_FACTOR) { g, p -> mask = engines.personMask.generateFullResMask(g, p) }
    }

    override fun wideGlow(
        gpu: Gpu, kind: GlowKind, source: GpuImage, maxRadius: Float, blur: (GpuImage, Int) -> GpuImage
    ): GpuImage {
        val pad = ceil(3f * maxRadius / GLOW_FACTOR).toInt() + 1
        val small = glows[kind] ?: reduce(
            if (kind == GlowKind.HALATION) Kind.HALATION else Kind.BLOOM, gpu, source, GLOW_FACTOR, pad
        ) { _, p -> glows[kind] = blur(p, GLOW_FACTOR) }
        return CiOps.expandBlocks(gpu, small, source.width, source.height, GLOW_FACTOR, pad, stripY)
    }

    override fun close() {
        probe?.close()
        grids?.close()
        reference?.close()
        mask?.close()
        glows.values.forEach { it.close() }
        glows.clear()
    }

    companion object {
        /** Rows added above and below every strip: film input 4, chroma 2, detail 1, sharpening 4, probe 1. */
        const val HALO = 16
        /** Strip cores start on multiples of this, so that [GLOW_FACTOR] blocks never cross a border. */
        const val ROW_ALIGN = 16
        /** Glow radii are at least 48 px on pictures that need strips, so 1/8 size loses nothing visible. */
        const val GLOW_FACTOR = 8
        private const val SOURCE_FACTOR = NativeLightEngine.SOURCE_FACTOR
        private const val SHADER_PROBE = "strip_probe_bilinear.comp"
    }
}
