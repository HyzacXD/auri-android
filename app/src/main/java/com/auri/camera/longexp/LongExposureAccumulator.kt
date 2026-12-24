package com.auri.camera.longexp

import android.content.Context
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Readback
import com.auri.camera.gpu.Uniforms
import com.auri.camera.model.LongExposureMode
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.GrayImage
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.multiframe.SRMatrix
import com.auri.camera.night.IroDenoiser
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Long exposure from viewfinder frames (`LongExposureAccumulator` in `LunaAiEngine.swift`), summed in linear light.
 *
 * Unlike on iOS the sums live in GPU buffers, split into strips of [STRIP] rows because one buffer may be limited to
 * 128 MB. GPU memory per pixel: 12 bytes for the sums, 8 for the brightest instants or the still background, 8 more to join
 * trails ([joinsTrails]) and 8 to know what moved ([takesSharpPhoto]).
 * Silky Water keeps two frames as well (8 bytes, [MotionFlow]).
 * All calls must come from the same [Gpu]'s thread.
 */
class LongExposureAccumulator(
    private val context: Context, width: Int, height: Int, private val mode: LongExposureMode, iso: Float = 800f,
    /** Brightens the result, for frames taken darker to keep highlights. */
    private val gain: Float = 1f
) : AutoCloseable {
    val width = max(64, width)
    val height = max(64, height)
    private val iso = max(50f, iso)
    private val config = AmbilightConfig.of(mode, scenes(context))
    private val block = max(16, config.blockSize)
    private val columns = (this.width + block - 1) / block
    private val isCrowd = mode == LongExposureMode.MOVING_CROWD
    private val hasPeaks = !isCrowd && mode != LongExposureMode.SILKY_WATER

    /** Pairs of numbers kept for the brightest instants of a pixel. */
    private val peakPairs = if (!hasPeaks) 0 else if (joinsTrails(mode)) 2 else 1
    private val watchesMotion = takesSharpPhoto(mode)

    private class Strip(
        val y0: Int, val rows: Int, val sum: GpuBuffer, val extra: GpuBuffer?, val blocks: GpuBuffer?, val motion: GpuBuffer?
    ) {
        val buffers get() = listOfNotNull(sum, extra, blocks, motion)

        /** For shaders that declare all: a binding they do not use must still hold a buffer. */
        val bindings get() = listOf(sum, extra ?: sum, blocks ?: sum, motion ?: sum)
    }

    private var strips: List<Strip> = emptyList()

    /** Small copy of the first frame. */
    private var reference: GpuImage? = null
    private var referenceFrame: AlignFrame? = null
    private var shift = SRMatrix.IDENTITY
    private var lastRegistration = -1

    private val fit = FrameFit()
    private var tracker: FrameTracker? = null

    private var noise = StreamNoise.USUAL
    private var noisePatches: FloatArray? = null

    private val flow = if (mode == LongExposureMode.SILKY_WATER) MotionFlow(this.width, this.height) else null

    /** Frames whose movement had to be searched for the slow way, for the log. */
    private var searched = 0

    var frameCount = 0
        private set

    /** Has the GPU begin with what lining up [frame] needs. Doing other work before [addFrame] saves the wait for it. */
    fun prepare(gpu: Gpu, frame: GpuImage, isTripod: Boolean): Prepared =
        Prepared(frame, isTripod, if (isTripod) null else CiOps.reduceBlocks(gpu, frame, trackingFactor(frame), pad = 0).use { SmallCopy(it.width, it.height, gpu.downloadLater(it)) })

    /** An sRGB [frame], which it owns, on its way into the exposure. */
    class Prepared internal constructor(internal val frame: GpuImage, internal val isTripod: Boolean, internal val small: SmallCopy?) : AutoCloseable {
        override fun close() {
            small?.close()
            frame.close()
        }
    }

    internal class SmallCopy(val width: Int, val height: Int, private val data: Readback) : AutoCloseable by data {
        fun gray() = gray(width, height, data.take())
    }

    /** Adds and closes [frame]; `false` as for the other. */
    fun addFrame(gpu: Gpu, frame: Prepared): Boolean = frame.use { add(gpu, it.frame, it.isTripod) { it.small?.gray() ?: gray(gpu, it.frame) } }

    /** Adds an sRGB [frame], which stays the caller's. `false` when it was left out because it could not be lined up. */
    fun addFrame(gpu: Gpu, frame: GpuImage, isTripod: Boolean): Boolean = add(gpu, frame, isTripod) { gray(gpu, frame) }

    private fun add(gpu: Gpu, frame: GpuImage, isTripod: Boolean, gray: () -> GrayImage): Boolean {
        if (frameCount >= MAX_FRAMES || frame.width <= 16 || frame.height <= 16) return false
        if (strips.isEmpty()) strips = allocate(gpu)
        val map = align(gpu, frame, isTripod, gray) ?: return false
        if (frameCount < 2) measureNoise(gpu, frame)
        val toFrame = map * FrameAligner.fit(frame.width, frame.height, width, height)
        val way = flow?.next(gpu, frame, toFrame)
        val pictures = if (isCrowd) listOf(frame) else listOf(frame, way?.before ?: frame, way?.after ?: frame, way?.flow ?: frame)
        way.use { for (s in strips) add(gpu, s, pictures, toFrame, way != null) }
        frameCount++
        return true
    }

    private fun add(gpu: Gpu, s: Strip, pictures: List<GpuImage>, toFrame: SRMatrix, smear: Boolean) {
        gpu.dispatch(if (isCrowd) "le_crowd.comp" else "le_add.comp", emptyList(), pictures + s.bindings, groups(width), groups(s.rows)) {
            mat3("uMap", toFrame.toFloats(), transpose = true)
            ivec2("uSize", width, s.rows)
            int("uY0", s.y0)
            bool("uFirst", frameCount == 0)
            float("uFrames", frameCount.toFloat())
            if (isCrowd) {
                int("uBlock", block)
                int("uColumns", columns)
                float("uThreshold", max(12f, config.motionThreshold * 255))
            } else {
                int("uPeaks", peakPairs)
                bool("uMotion", watchesMotion)
                bool("uSmear", smear)
            }
        }
        gpu.barrier()
        if (s.blocks != null) {
            val count = columns * ((s.rows + block - 1) / block)
            gpu.dispatch("le_blocks.comp", emptyList(), listOf(s.blocks), (count + 63) / 64, 1) {
                int("uCount", count)
                bool("uFirst", frameCount == 0)
            }
            gpu.barrier()
        }
    }

    private fun allocate(gpu: Gpu): List<Strip> {
        val made = ArrayList<Strip>()
        try {
            for (y0 in 0 until height step STRIP) {
                val rows = min(STRIP, height - y0)
                val n = width * rows
                val sum = gpu.buffer(n * 12)
                val extra = if (isCrowd) gpu.buffer(n * 8) else if (hasPeaks) gpu.buffer(n * 8 * peakPairs) else null
                val blocks = if (isCrowd) (columns * ((rows + block - 1) / block) * BLOCK_BYTES).let {
                    gpu.buffer(it, ByteBuffer.allocateDirect(it))
                } else null
                made.add(Strip(y0, rows, sum, extra, blocks, if (watchesMotion) gpu.buffer(n * 8) else null))
            }
            return made
        } catch (e: Throwable) {
            made.forEach { s -> s.buffers.forEach { it.close() } }
            throw e
        }
    }

    /**
     * Place in [frame] of each pixel of the first frame. Where none can be found the last good one is tried, and `null`
     * means that the frame does not fit; iOS adds it unmoved, which doubles every edge.
     */
    private fun align(gpu: Gpu, frame: GpuImage, isTripod: Boolean, gray: () -> GrayImage): SRMatrix? {
        val quick = trackingFactor(frame)
        if (frameCount == 0) tracker = FrameTracker(gray())
        else if (isTripod) return SRMatrix.IDENTITY
        // The second frame goes the slow way once, to learn how well frames of this scene fit
        if (frameCount > 1) {
            val up = SRMatrix.pixelScale(quick.toDouble())
            val down = SRMatrix.pixelScale(1.0 / quick)
            tracker?.find(gray(), down * shift * up)?.let { found ->
                shift = up * found * down
                return shift
            }
        }
        return search(gpu, frame)
    }

    private fun measureNoise(gpu: Gpu, frame: GpuImage) {
        val now = StreamNoise.patches(gpu, frame) ?: return
        noise = noisePatches?.let { StreamNoise.measure(it, now) } ?: StreamNoise.USUAL
        noisePatches = if (noisePatches == null) now else null
    }

    private fun search(gpu: Gpu, frame: GpuImage): SRMatrix? {
        val factor = max(1, ceil(max(frame.width, frame.height) / ALIGN_EDGE).toInt())
        val small = CiOps.reduceBlocks(gpu, frame, factor, pad = 0)
        val first = referenceFrame
        if (first == null) {
            reference = small
            referenceFrame = AlignFrame(small, rollOff = false)
            return SRMatrix.IDENTITY
        }
        searched++
        val up = SRMatrix.pixelScale(factor.toDouble())
        val down = SRMatrix.pixelScale(1.0 / factor)
        val last = down * shift * up
        small.use {
            if (small.width != first.width || small.height != first.height) return null
            val moving = AlignFrame(small, rollOff = false)
            val sinceLast = if (lastRegistration < 0) Int.MAX_VALUE else frameCount - lastRegistration
            fun error(map: SRMatrix) = FrameAligner.residual(gpu, first, moving, map, evalEdge = 160)
            val found = if (mode.requiresHomography) {
                if (sinceLast < 3 && error(SRMatrix.IDENTITY) < 3.5f) SRMatrix.IDENTITY
                else FrameAligner.solve(
                    gpu, first, moving, maxCornerShiftFraction = 0.05, maxAcceptedMad = 18f, refineSubPixel = false
                )?.anchorToMoving?.also { lastRegistration = frameCount }
            } else {
                // Keep the last shift while it still fits
                if (sinceLast < 4 && error(last) < 5f) last
                else FrameAligner.translation(gpu, first, moving, maxShiftFraction = 0.04)?.also { lastRegistration = frameCount }
            }
            val map = found ?: last
            if (!fit.accepts(FrameAligner.score(gpu, first, moving, map, evalEdge = 320))) return null
            shift = up * map * down
            return shift
        }
    }

    /** Pixel of the exposure -> pixel of [photo], a picture of the same view in any size, or `null` when it does not fit. */
    fun place(gpu: Gpu, photo: GpuImage): SRMatrix? {
        val first = referenceFrame ?: return null
        val patches = tracker ?: return null
        // In the size of the frames' small copies, first roughly and then by the patches, which also tell whether it is true
        val rough = CiOps.lanczosScale(gpu, photo, outputWidth = first.width, outputHeight = first.height).use {
            val ev = FrameAligner.exposureMatchEv(gpu, first.image, it)
            FrameAligner.guess(gpu, first, AlignFrame(it, ev, rollOff = false), maxCornerShiftFraction = 0.06)
        }
        val w = patches.width
        val h = patches.height
        val toFirst = FrameAligner.fit(first.width, first.height, w, h)
        val seen = CiOps.lanczosScale(gpu, photo, outputWidth = w, outputHeight = h).use { gray(gpu, it, 1) }
        val found = patches.find(patches.asBrightAs(seen), toFirst.inverse!! * rough * toFirst) ?: return null
        return FrameAligner.fit(photo.width, photo.height, w, h) * found * FrameAligner.fit(w, h, width, height)
    }

    /** What stood still, at half size; `null` where [takesSharpPhoto] is `false`, or too few frames can tell. */
    fun steady(gpu: Gpu): GpuImage? {
        if (!watchesMotion || frameCount < 4) return null
        val out = gpu.image((width + 1) / 2, (height + 1) / 2)
        for (s in strips) {
            gpu.dispatch("le_steady.comp", listOf(out), listOf(s.motion!!)) {
                ivec2("uSize", width, s.rows)
                int("uY0", s.y0)
                float("uFrames", frameCount.toFloat())
                noise()
            }
            gpu.barrier()
        }
        return out
    }

    private fun Uniforms.noise() {
        val k = noise.knots
        vec4("uNoise0", k[0], k[1], k[2], k[3])
        vec4("uNoise1", k[4], k[5], k[6], k[7])
    }

    fun describe() = "$frameCount frames, $searched searched, noise ${noise.knots.joinToString { "%.4f".format(it) }}"

    /** The exposure so far, sampled down to about [maxEdge]; the caller closes it. */
    fun preview(gpu: Gpu, maxEdge: Int = 720): GpuImage? {
        if (frameCount == 0) return null
        val stride = max(1, max(width, height) / maxEdge)
        val out = gpu.image(max(1, width / stride), max(1, height / stride))
        for (s in strips) develop(gpu, s, out, stride, 0)
        return out
    }

    /** The denoised photo in full size, or `null` without frames. */
    fun finish(gpu: Gpu): MappedImage? {
        if (frameCount == 0) return null
        releaseReference()
        MappedImage.create(context.cacheDir, width, height).use { image ->
            for (s in strips) gpu.image(width, s.rows).use { out ->
                develop(gpu, s, out, 1, s.y0)
                val part = gpu.download(out)
                image.write(part, s.y0)
                part.recycle()
            }
            close()
            val soft = mode == LongExposureMode.SILKY_WATER || isCrowd
            return IroDenoiser.denoise(
                gpu, image, context.cacheDir,
                IroDenoiser.Profile(
                    iso, frameCount, isLongExposure = true, preserveStars = mode.requiresHomography, strength = if (soft) 0.90f else 1.10f
                )
            )
        }
    }

    /** Draws the pixels of [out] that lie in strip [s]; row 0 of [out] is photo row [top]. */
    private fun develop(gpu: Gpu, s: Strip, out: GpuImage, stride: Int, top: Int) {
        // Phone frames are white-balanced already, so only a trace of the original sensor gains is kept
        val mean = max(0.5f, (config.gainR + config.gainG + config.gainB) / 3)
        gpu.dispatch("le_develop.comp", listOf(out), s.bindings) {
            ivec2("uSize", width, s.rows)
            int("uY0", s.y0)
            int("uTop", top)
            int("uStride", stride)
            int("uFullHeight", height)
            int("uMode", mode.rawValue)
            float("uFrames", frameCount.toFloat())
            int("uBlock", block)
            int("uColumns", columns)
            float("uGainR", 1 + (config.gainR / mean - 1) * 0.12f)
            float("uGainB", 1 + (config.gainB / mean - 1) * 0.12f)
            float("uGain", gain)
            int("uPeaks", max(1, peakPairs))
            noise()
        }
        gpu.barrier()
    }

    private fun releaseReference() {
        referenceFrame = null
        tracker = null
        noisePatches = null
        flow?.close()
        reference?.close()
        reference = null
    }

    override fun close() {
        releaseReference()
        strips.forEach { s -> s.buffers.forEach { it.close() } }
        strips = emptyList()
    }

    companion object {
        /** A minute of 60 frames a second. */
        const val MAX_FRAMES = 4000
        private const val ALIGN_EDGE = 1024.0
        /** A multiple of the block sizes, so that no block straddles strips. */
        private const val STRIP = 512
        private const val BLOCK_BYTES = 24

        /** Brightness 0..1 of a copy small enough for [FrameTracker]. */
        fun gray(gpu: Gpu, frame: GpuImage) = gray(gpu, frame, trackingFactor(frame))

        private fun trackingFactor(frame: GpuImage) = ceil(max(frame.width, frame.height) / FrameTracker.EDGE).toInt().coerceAtLeast(1)

        private fun gray(gpu: Gpu, frame: GpuImage, factor: Int): GrayImage = CiOps.reduceBlocks(gpu, frame, factor, pad = 0).use { small ->
            gray(small.width, small.height, gpu.downloadFloats(small))
        }

        private fun gray(width: Int, height: Int, v: FloatArray) =
            GrayImage(width, height, FloatArray(width * height) { 0.299f * v[it * 4] + 0.587f * v[it * 4 + 1] + 0.114f * v[it * 4 + 2] })

        /** Modes whose lights move so fast that a trail would be cut where one frame ends and the next begins. */
        private fun joinsTrails(mode: LongExposureMode) = mode == LongExposureMode.NEON_TRAILS || mode == LongExposureMode.LIGHT_PAINTING

        /** Modes for scenes with still things worth a sharp photo ([SharpLayer]). */
        fun takesSharpPhoto(mode: LongExposureMode) =
            mode == LongExposureMode.NEON_TRAILS || mode == LongExposureMode.SILKY_WATER || mode == LongExposureMode.MOVING_CROWD

        /** Long side of the frames to ask the camera for: no more pixels than this phone can add up without missing a frame. */
        fun frameEdge(context: Context, mode: LongExposureMode) = pace(context).edge(mode, config(context, mode).let { max(it.maxWidth, it.maxHeight) })

        fun pace(context: Context) = FramePace(context.getSharedPreferences("auri_long_exposure", Context.MODE_PRIVATE))

        @Volatile
        private var cached: Map<Int, AmbilightConfig>? = null

        private fun scenes(context: Context): Map<Int, AmbilightConfig> = cached
            ?: AmbilightConfig.parse(context.assets.open("leica_engine/ambilight_parameter.xml").use { it.readBytes().decodeToString() })
                .also { cached = it }

        /** The scene of [mode]; its largest size limits the frames to accumulate. */
        fun config(context: Context, mode: LongExposureMode): AmbilightConfig = AmbilightConfig.of(mode, scenes(context))

        private fun groups(pixels: Int) = (pixels + 15) / 16
    }
}
