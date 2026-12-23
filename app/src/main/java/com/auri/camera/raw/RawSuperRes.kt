package com.auri.camera.raw

import android.graphics.Bitmap
import android.opengl.GLES31
import android.util.Log
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.BurstMerger
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.MergedPhoto
import com.auri.camera.multiframe.StripWriter
import com.auri.camera.multiframe.SuperResGeometry
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Ultra Pixel from RAW frames: twice the width and height, from the light the sensor really measured.
 *
 * A pixel measures one colour, the other two are guessed from its neighbours. Hand shake moves each frame by a different
 * fraction of a pixel, so together the frames measure all three colours nearly everywhere, and between the pixels too. The
 * camera's own JPEGs have lost much of that to noise reduction and sharpening.
 *
 * Merges camera colours in linear light and then develops the large picture like any other RAW photo. Works in strips;
 * about 250 MB on the GPU at 4096 px width.
 */
object RawSuperRes {
    private const val TAG = "RawSuperRes"

    /** Rows of the finished photo developed at once, and merged at once. */
    private const val STRIP_ROWS = 512
    private const val MERGE_ROWS = 256
    /** Rows that smoothing, comparing and enlarging read beyond a strip. */
    private const val HALO = 5
    /** Rows at the size of the sensor that fit into one [MERGE_ROWS] with their neighbours. */
    private const val SMALL_ROWS = 124
    private const val DEMOSAIC_HALO = 8

    /** Whether twice the size of [area] is a size that the rest of the app can handle. */
    fun fits(area: RawRect): Boolean = max(area.width, area.height) * 2 <= BurstMerger.MAX_EDGE

    private class Aligned(val frame: RawFrame, val motion: HandShake, val exposure: Float)

    /**
     * [frames]: at most a few, taken with the same settings; the first is preferred as the one the photo shows.
     * [orientation]: EXIF orientation that turns the sensor picture upright.
     */
    @Throws(IOException::class)
    fun merge2x(
        gpu: Gpu, frames: List<RawFrame>, style: RawDevelopmentStyle, orientation: Int, cacheDir: File, stripRows: Int = STRIP_ROWS
    ): MergedPhoto {
        require(frames.isNotEmpty() && stripRows % 32 == 0)
        val started = System.nanoTime()
        val (first, others) = choose(gpu, frames)
        val noise = RawHdrMerger.NoiseOfBurst(first)
        val aligned = if (others.isEmpty()) emptyList() else align(gpu, first, others, noise)
        gpu.trimPool(0L)
        val alignedAt = System.nanoTime()

        val outW = first.activeWidth * 2
        val outH = first.activeHeight * 2
        val turned = orientation in 5..8
        val setup = RawDeveloper.setup(gpu, first, style)
        try {
            StripWriter(cacheDir, if (turned) outH else outW, if (turned) outW else outH).use { writer ->
                val flows = ArrayList<GpuImage>()
                try {
                    for (a in aligned) flows += upload(gpu, a.motion)
                    val still = upload(gpu, HandShake(1, 1, FloatArray(2))).also { flows += it }
                    Merge(gpu, first, aligned, flows, still, setup, noise.profile).use { merge ->
                        for (y0 in 0 until outH step stripRows) {
                            val y1 = min(outH, y0 + stripRows)
                            val part = strip(gpu, merge, first, setup, aligned.size + 1, y0, y1, orientation)
                            when (orientation) {
                                3, 4 -> writer.place(part, 0, outH - y1)
                                5, 8 -> writer.place(part, y0, 0)
                                6, 7 -> writer.place(part, outH - y1, 0)
                                else -> writer.place(part, 0, y0)
                            }
                        }
                    }
                } finally {
                    flows.forEach { it.close() }
                }
                Log.i(TAG, "%dx%d from %d of %d frames: aligned in %d ms, merged and developed in %d ms".format(
                    outW, outH, aligned.size + 1, frames.size, (alignedAt - started) / 1_000_000, (System.nanoTime() - alignedAt) / 1_000_000
                ))
                return writer.finish(aligned.size + 1, sharpness = 0.22f, radius = 1.3f)
            }
        } finally {
            setup.lscTex.close()
            gpu.trimPool(0L)
        }
    }

    /** The frame the photo shows, and those that can add to it. */
    private fun choose(gpu: Gpu, frames: List<RawFrame>): Pair<RawFrame, List<RawFrame>> {
        val sharp = if (frames.size > 1) frames.map { RawHdrMerger.sharpness(gpu, it) } else listOf(1.0)
        val able = RawHdrMerger.darkest(frames)
        val top = able.maxOf { sharp[it] }
        // Energies, so these are the squares of the limits for JPEG bursts
        val best = if (0 in able && sharp[0] >= top * 0.61) 0 else able.first { sharp[it] == top }
        val first = frames[best]
        return first to frames.indices
            .filter { it != best && frames[it].activeWidth == first.activeWidth && frames[it].activeHeight == first.activeHeight }
            .filter { sharp[it] >= top * 0.42 }.map { frames[it] }
    }

    /**
     * The same merge at the size of the sensor, developed in full: every pixel gets all three colours from what the frames measured
     * instead of a guess from its neighbours (Wronski et al. 2019, Google's way in Night Sight). [exposureGain] as in
     * [RawDeveloper.developBurst]; the result lies as the sensor does.
     */
    fun develop(gpu: Gpu, frames: List<RawFrame>, style: RawDevelopmentStyle, exposureGain: Float = 1f, stripRows: Int = STRIP_ROWS): GpuImage {
        require(frames.isNotEmpty() && stripRows % 32 == 0)
        val started = System.nanoTime()
        val (first, others) = choose(gpu, frames)
        val noise = RawHdrMerger.NoiseOfBurst(first)
        val aligned = if (others.isEmpty()) emptyList() else align(gpu, first, others, noise)
        gpu.trimPool(0L)
        val w = first.activeWidth
        val h = first.activeHeight
        val setup = RawDeveloper.setup(gpu, first, style, exposureGain = exposureGain)
        val flows = ArrayList<GpuImage>()
        var out: GpuImage? = null
        try {
            for (a in aligned) flows += upload(gpu, a.motion)
            val still = upload(gpu, HandShake(1, 1, FloatArray(2))).also { flows += it }
            val whole = gpu.image(w, h, Fmt.RGBA16F, linear = setup.styleParams.outputLinear).also { out = it }
            Merge(gpu, first, aligned, flows, still, setup, noise.profile).use { merge ->
                for (y0 in 0 until h step stripRows) {
                    val y1 = min(h, y0 + stripRows)
                    val top = max(0, y0 - RawDeveloper.STRIP_HALO_ROWS) and 31.inv()
                    val bottom = min(h, (y1 + RawDeveloper.STRIP_HALO_ROWS + 31) and 31.inv())
                    smallStrip(gpu, merge, first, setup, aligned.size + 1, top, bottom).use { part ->
                        gpu.dispatch("raw_blit_strip.comp", listOf(whole), listOf(part), (w + 15) / 16, (y1 - y0 + 15) / 16) {
                            ivec2("uSrcOffset", 0, y0 - top)
                            ivec2("uDstOffset", 0, y0)
                            ivec2("uCopySize", w, y1 - y0)
                        }
                        gpu.barrier()
                    }
                    gpu.trimPool(0L)
                    GLES31.glFinish()
                }
            }
            Log.i(TAG, "%dx%d without demosaicing from %d of %d frames in %d ms".format(
                w, h, aligned.size + 1, frames.size, (System.nanoTime() - started) / 1_000_000
            ))
            return whole
        } catch (t: Throwable) {
            out?.close()
            throw t
        } finally {
            flows.forEach { it.close() }
            setup.lscTex.close()
        }
    }

    /** Rows `[top, bottom)` at the size of the sensor, developed. */
    private fun smallStrip(gpu: Gpu, merge: Merge, first: RawFrame, setup: RawDeveloper.Setup, count: Int, top: Int, bottom: Int): GpuImage {
        val w = first.activeWidth
        val h = first.activeHeight
        val colours = gpu.image(w, bottom - top, Fmt.RGBA16F, linear = true)
        var counts: GpuImage? = null
        try {
            val quads = gpu.image((w + 1) / 2, (bottom - top + 1) / 2, Fmt.RGBA16F, linear = true).also { counts = it }
            for (y in top until bottom step SMALL_ROWS) {
                val rows = min(SMALL_ROWS, bottom - y)
                val from = max(0, 2 * y - 2)
                merge.rows(from, min(2 * h, 2 * (y + rows) + 2) - from, keepCount = true).use { part ->
                    gpu.dispatch("sr_shrink.comp", listOf(colours), listOf(part), (w + 15) / 16, (rows + 15) / 16) {
                        int("uSrcY0", from)
                        int("uY0", y)
                        int("uOutY0", y - top)
                        int("uRows", rows)
                    }
                    gpu.dispatch("sr_counts.comp", listOf(quads), listOf(part), (quads.width + 15) / 16, ((rows + 1) / 2 + 15) / 16) {
                        int("uSrcY0", from)
                        int("uY0", y / 2)
                        int("uOutY0", (y - top) / 2)
                        int("uRows", (rows + 1) / 2)
                    }
                    gpu.barrier()
                }
            }
            return RawDeveloper.developCameraRgb(
                gpu, colours, first, w, h, top, 1f / sqrt(count.toFloat()), setup.color, setup.postMergeGain, setup.lscTex, setup.styleParams,
                setup.ltmPreGain, counts = quads
            ).first
        } catch (t: Throwable) {
            if (!colours.isClosed) colours.close()
            throw t
        } finally {
            counts?.close()
        }
    }

    private fun upload(gpu: Gpu, motion: HandShake) = gpu.uploadFloats(motion.columns, motion.rows, motion.texels(), Fmt.RGBA32F, linear = true)

    private fun align(gpu: Gpu, first: RawFrame, others: List<RawFrame>, noise: RawHdrMerger.NoiseOfBurst): List<Aligned> {
        val out = ArrayList<Aligned>()
        val (planes, luma) = RawHdrMerger.unpackToPlanes(gpu, first)
        planes.use {
            luma.use {
                val columns = (planes.width + RawHdrMerger.TILE_STEP_QUAD - 1) / RawHdrMerger.TILE_STEP_QUAD
                val rows = (planes.height + RawHdrMerger.TILE_STEP_QUAD - 1) / RawHdrMerger.TILE_STEP_QUAD
                val ev = FrameAligner.proxyEv(gpu, luma)
                val reference = AlignFrame(luma, ev)
                for (f in others) {
                    val exposure = RawHdrMerger.exposureScale(first.meta.exposureProduct(), f.meta.exposureProduct())
                    val (movingPlanes, movingLuma) = RawHdrMerger.unpackToPlanes(gpu, f, evScale = exposure)
                    movingPlanes.use {
                        val whole = movingLuma.use { FrameAligner.solve(gpu, reference, AlignFrame(it, ev), first.meta.iso) }
                        if (whole != null) {
                            val start = HandShake.of(whole.anchorToMoving, columns, rows)
                            val refined = upload(gpu, start).use { s ->
                                noise.learn(gpu, f, planes, movingPlanes, exposure) { noiseS, noiseO ->
                                    RawHdrMerger.refineTiles(gpu, planes, movingPlanes, s, exposure, noiseS, noiseO)
                                }.use { gpu.downloadFloats(it) }
                            }
                            out += Aligned(f, start.smoothed(refined), exposure)
                        }
                    }
                }
            }
        }
        return out
    }

    /** Finished rows `[y0, y1)`, turned upright. */
    private fun strip(
        gpu: Gpu, merge: Merge, first: RawFrame, setup: RawDeveloper.Setup, count: Int, y0: Int, y1: Int, orientation: Int
    ): Bitmap {
        val outW = first.activeWidth * 2
        val outH = first.activeHeight * 2
        // As in RawDeveloper: the pyramid of the tone mapping must fall on the same rows in every strip
        val top = max(0, y0 - RawDeveloper.STRIP_HALO_ROWS) and 31.inv()
        val bottom = min(outH, (y1 + RawDeveloper.STRIP_HALO_ROWS + 31) and 31.inv())
        val merged = gpu.image(outW, bottom - top, Fmt.RGBA16F, linear = true)
        try {
            for (y in top until bottom step MERGE_ROWS) {
                val rows = min(MERGE_ROWS, bottom - y)
                merge.rows(y, rows).use { part ->
                    gpu.dispatch("raw_blit_strip.comp", listOf(merged), listOf(part), (outW + 15) / 16, (rows + 15) / 16) {
                        ivec2("uSrcOffset", 0, 0)
                        ivec2("uDstOffset", 0, y - top)
                        ivec2("uCopySize", outW, rows)
                    }
                    gpu.barrier()
                }
            }
        } catch (t: Throwable) {
            merged.close()
            throw t
        }
        // An output pixel sees about half of the pixels that fell near it
        val noise = 1f / sqrt(max(1f, count * 0.5f))
        val (developed, _) = RawDeveloper.developCameraRgb(
            gpu, merged, first, outW, outH, top, noise, setup.color, setup.postMergeGain, setup.lscTex, setup.styleParams, setup.ltmPreGain,
            enlarged = true
        )
        val bitmap = developed.use { CiOps.crop(gpu, it, 0, y0 - top, outW, y1 - y0) }.use {
            if (orientation in 2..8) RawDeveloper.applyOrientationShader(gpu, it, orientation).use { t -> gpu.download(t) } else gpu.download(it)
        }
        gpu.trimPool(0L)
        return bitmap
    }

    /** The merge itself, still in white balanced camera colours. */
    private class Merge(
        private val gpu: Gpu, private val first: RawFrame, private val frames: List<Aligned>, private val flows: List<GpuImage>,
        private val still: GpuImage, private val setup: RawDeveloper.Setup,
        /** See [BurstNoise]. */
        profile: FloatArray
    ) : AutoCloseable {
        private val w = first.activeWidth
        private val h = first.activeHeight
        private val sums: GpuBuffer = gpu.buffer(w * 2 * MERGE_ROWS * 16)
        private val weights: GpuBuffer = try {
            gpu.buffer(w * 2 * MERGE_ROWS * 16)
        } catch (t: Throwable) {
            sums.close()
            throw t
        }
        private val shading = first.meta.lensShading.takeIf { !first.meta.lensShadingApplied }
        private val noiseS = FloatArray(3)
        private val noiseO = FloatArray(3)
        private val lift: Float
        private val flat: Float

        init {
            val wb = setup.color.wbGainsRggb
            for (pos in 0..3) {
                val ch = first.effectiveCfa.rggbChannelAt(pos)
                val c = (ch + 1) / 2
                val share = if (c == 1) 0.5f else 1f
                noiseS[c] += share * profile[pos * 2] * wb[ch]
                noiseO[c] += share * profile[pos * 2 + 1] * wb[ch] * wb[ch]
            }
            lift = 4 * noiseO[1] + 1e-5f
            val boost = (first.meta.iso / 100f).coerceIn(1f, 2.25f)
            flat = 0.0004f * boost
        }

        /** Colours of [frame] around [rows]; the second value is the row they begin at. */
        private fun colours(frame: RawFrame, rows: IntRange): Pair<GpuImage, Int> {
            val a = max(0, rows.first - DEMOSAIC_HALO) and 1.inv()
            val b = min(h, (rows.last + 1 + DEMOSAIC_HALO + 1) and 1.inv())
            val bayer = RawHdrMerger.mergeBurst(gpu, listOf(frame), sliceActiveRowStart = a, sliceActiveRows = b - a).bayerR32f
            return RawDeveloper.demosaicStrip(gpu, bayer, frame, w, h, a, 1f, setup.color, setup.lscTex, 0f) to a
        }

        private fun guide(image: GpuImage, gain: Float): GpuImage = made(image.width, image.height) { out ->
            gpu.dispatch("sr_raw_guide.comp", listOf(out), listOf(image)) {
                float("uGain", gain)
                float("uLift", lift)
            }
        }

        private inline fun made(width: Int, height: Int, draw: (GpuImage) -> Unit): GpuImage {
            val out = gpu.image(width, height, Fmt.RGBA16F, linear = true)
            try {
                draw(out)
                gpu.barrier()
                return out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        }

        fun rows(y0: Int, count: Int, keepCount: Boolean = false): GpuImage {
            val need = SuperResGeometry.anchorRows(y0, y0 + count, h)
            val firstRows = max(0, need.first - HALO)..min(h - 1, need.last + HALO)
            val (base, baseY) = colours(first, firstRows)
            base.use {
                val baseRows = baseY until baseY + base.height
                val tensor = CiOps.linearToSrgb(gpu, base).use { shown ->
                    made(w, base.height) { out ->
                        gpu.dispatch("sr_tensor_strip.comp", listOf(out), listOf(shown)) {
                            int("uAnchorY0", baseY)
                            int("uAnchorTexY0", baseY)
                            int("uAnchorHeight", h)
                        }
                    }
                }
                tensor.use {
                    fun splat(image: GpuImage, imageY: Int, trust: GpuImage, flow: GpuImage, gain: Float, isFirst: Boolean) {
                        // The light of a longer frame has less noise for the same brightness
                        val weight = if (gain < 0.8f) min(1 / gain, 8f) else 1f
                        gpu.dispatch(
                            "sr_raw_splat.comp", emptyList(), listOf(image, trust, tensor, flow, sums, weights), (w * 2 + 15) / 16, (count + 15) / 16
                        ) {
                            int("uTileStepQ", RawHdrMerger.TILE_STEP_QUAD)
                            ivec2("uSize", w * 2, count)
                            int("uOutY0", y0)
                            int("uFirstY0", baseY)
                            int("uFrameY0", imageY)
                            int("uCfa", first.effectiveCfa.camera2Code)
                            float("uGain", gain)
                            float("uNoise", flat)
                            int("uIsFirst", if (isFirst) 1 else 0)
                            float("uWeight", weight)
                        }
                        gpu.barrier()
                    }
                    splat(base, baseY, tensor, still, 1f, true)
                    if (frames.isNotEmpty()) guide(base, 1f).use { baseGuide ->
                        for ((i, f) in frames.withIndex()) {
                            val rows = f.motion.movingRows(baseRows, h, margin = 4) ?: continue
                            val (image, imageY) = colours(f.frame, rows)
                            image.use {
                                trust(baseGuide, baseY, image, imageY, f, flows[i]).use { splat(image, imageY, it, flows[i], f.exposure, false) }
                            }
                        }
                    }
                }
                return made(w * 2, count) { out ->
                    gpu.dispatch("sr_raw_finish.comp", listOf(out), listOf(base, sums, weights)) {
                        int("uOutY0", y0)
                        int("uFirstY0", baseY)
                        int("uKeepCount", if (keepCount) 1 else 0)
                    }
                }
            }
        }

        private fun trust(baseGuide: GpuImage, baseY: Int, image: GpuImage, imageY: Int, f: Aligned, flow: GpuImage): GpuImage {
            // Brightened frames bring more noise
            val k = (1 + f.exposure) / 2
            val each = guide(image, f.exposure).use { other ->
                made(w, baseGuide.height) { out ->
                    gpu.dispatch("sr_raw_trust.comp", listOf(out), listOf(baseGuide, other, flow, setup.lscTex)) {
                        int("uTileStepQ", RawHdrMerger.TILE_STEP_QUAD)
                        int("uFirstY0", baseY)
                        int("uOtherY0", imageY)
                        int("uHeight", h)
                        float("uLift", lift)
                        vec3("uNoiseS", noiseS[0] * k, noiseS[1] * k, noiseS[2] * k)
                        vec3("uNoiseO", noiseO[0] * k, noiseO[1] * k, noiseO[2] * k)
                        val wb = setup.color.wbGainsRggb
                        val most = if (f.exposure < 0.8f) 0.9f * f.exposure else 1e6f
                        vec3("uMost", most * wb[0], most * wb[1], most * wb[3])
                        int("uHasLsc", if (shading != null) 1 else 0)
                        ivec2("uLscSize", shading?.cols ?: 2, shading?.rows ?: 2)
                        vec2("uLscOrigin", shading?.originU ?: 0f, shading?.originV ?: 0f)
                        vec2("uLscSpacing", shading?.spacingU ?: 1f, shading?.spacingV ?: 1f)
                    }
                }
            }
            return each.use { made(w, baseGuide.height) { out -> gpu.dispatch("sr_raw_trust_min.comp", listOf(out), listOf(it)) {} } }
        }

        override fun close() {
            sums.close()
            weights.close()
        }
    }
}
