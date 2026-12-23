package com.auri.camera.longexp

import android.content.Context
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.LongExposureMode
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.FrameAligner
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
 * 128 MB. GPU memory per pixel: 12 bytes for Silky Water, otherwise 20; plus an aligned frame while it is added.
 * All calls must come from the same [Gpu]'s thread.
 */
class LongExposureAccumulator(
    private val context: Context, width: Int, height: Int, private val mode: LongExposureMode, iso: Float = 800f
) : AutoCloseable {
    val width = max(64, width)
    val height = max(64, height)
    private val iso = max(50f, iso)
    private val config = AmbilightConfig.of(mode, scenes(context))
    private val block = max(16, config.blockSize)
    private val columns = (this.width + block - 1) / block
    private val isCrowd = mode == LongExposureMode.MOVING_CROWD
    private val hasPeaks = !isCrowd && mode != LongExposureMode.SILKY_WATER

    private class Strip(val y0: Int, val rows: Int, val sum: GpuBuffer, val extra: GpuBuffer?, val blocks: GpuBuffer?) {
        val buffers get() = listOfNotNull(sum, extra, blocks)

        /** For shaders that declare all three: a binding they do not use must still hold a buffer. */
        val bindings get() = listOf(sum, extra ?: sum, blocks ?: sum)
    }

    private var strips: List<Strip> = emptyList()

    /** Small copy of the first frame. */
    private var reference: GpuImage? = null
    private var referenceFrame: AlignFrame? = null
    private var shift = SRMatrix.IDENTITY
    private var lastRegistration = -1

    private val fit = FrameFit()

    var frameCount = 0
        private set

    /** Adds an sRGB [frame], which stays the caller's. `false` when it was left out because it could not be lined up. */
    fun addFrame(gpu: Gpu, frame: GpuImage, isTripod: Boolean): Boolean {
        if (frameCount >= MAX_FRAMES || frame.width <= 16 || frame.height <= 16) return false
        if (strips.isEmpty()) strips = allocate(gpu)
        val map = if (isTripod) SRMatrix.IDENTITY else align(gpu, frame) ?: return false
        val toFrame = map * FrameAligner.fit(frame.width, frame.height, width, height)
        for (s in strips) {
            gpu.dispatch(if (isCrowd) "le_crowd.comp" else "le_add.comp", emptyList(), listOf(frame) + s.bindings, groups(width), groups(s.rows)) {
                mat3("uMap", toFrame.toFloats(), transpose = true)
                ivec2("uSize", width, s.rows)
                int("uY0", s.y0)
                bool("uFirst", frameCount == 0)
                if (isCrowd) {
                    int("uBlock", block)
                    int("uColumns", columns)
                    float("uThreshold", max(12f, config.motionThreshold * 255))
                } else {
                    bool("uPeaks", hasPeaks)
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
        frameCount++
        return true
    }

    private fun allocate(gpu: Gpu): List<Strip> {
        val made = ArrayList<Strip>()
        try {
            for (y0 in 0 until height step STRIP) {
                val rows = min(STRIP, height - y0)
                val n = width * rows
                val sum = gpu.buffer(n * 12)
                val extra = if (mode != LongExposureMode.SILKY_WATER) gpu.buffer(n * 8) else null
                val blocks = if (isCrowd) (columns * ((rows + block - 1) / block) * BLOCK_BYTES).let {
                    gpu.buffer(it, ByteBuffer.allocateDirect(it))
                } else null
                made.add(Strip(y0, rows, sum, extra, blocks))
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
    private fun align(gpu: Gpu, frame: GpuImage): SRMatrix? {
        val factor = max(1, ceil(max(frame.width, frame.height) / ALIGN_EDGE).toInt())
        val small = CiOps.reduceBlocks(gpu, frame, factor, pad = 0)
        val first = referenceFrame
        if (first == null) {
            reference = small
            referenceFrame = AlignFrame(small, rollOff = false)
            return SRMatrix.IDENTITY
        }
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
                if (sinceLast < 4 && error(shift) < 5f) shift
                else FrameAligner.translation(gpu, first, moving, maxShiftFraction = 0.04)?.also { lastRegistration = frameCount }
            }
            val map = found ?: shift
            if (!fit.accepts(FrameAligner.score(gpu, first, moving, map, evalEdge = 320))) return null
            shift = map
            return SRMatrix.pixelScale(factor.toDouble()) * map * SRMatrix.pixelScale(1.0 / factor)
        }
    }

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
        }
        gpu.barrier()
    }

    private fun releaseReference() {
        referenceFrame = null
        reference?.close()
        reference = null
    }

    override fun close() {
        releaseReference()
        strips.forEach { s -> s.buffers.forEach { it.close() } }
        strips = emptyList()
    }

    companion object {
        const val MAX_FRAMES = 600
        private const val ALIGN_EDGE = 1024.0
        /** A multiple of the block sizes, so that no block straddles strips. */
        private const val STRIP = 512
        private const val BLOCK_BYTES = 24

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
