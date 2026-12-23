package com.auri.camera.multiframe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.util.Log
import com.auri.camera.detail.Deblur
import com.auri.camera.engine.GradeSource
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuException
import com.auri.camera.gpu.GpuImage
import com.auri.camera.night.NightTiles
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A merged burst. Grading reads it in rows, lightly sharpened; [lab] is the ungraded, unsharpened copy for the photo
 * Lab, at most [BurstMerger.LAB_EDGE] long.
 */
class MergedPhoto internal constructor(
    val image: MappedImage,
    val lab: Bitmap,
    /** Frames that really contributed, the anchor included. */
    val alignedCount: Int,
    private val sharpness: Float,
    private val radius: Float
) : GradeSource, AutoCloseable {
    override val width get() = image.width
    override val height get() = image.height

    override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage {
        if (sharpness <= 0f) return image.rows(gpu, y0, y1 - y0)
        val top = max(0, y0 - HALO)
        val bottom = min(height, y1 + HALO)
        return image.rows(gpu, top, bottom - top).use { part ->
            val b = blur(gpu)
            (if (b != null) Deblur.apply(gpu, part, b) else CiOps.sharpenLuminance(gpu, part, sharpness, radius))
                .use { CiOps.crop(gpu, it, 0, y0 - top, width, y1 - y0) }
        }
    }

    private var measured = false
    private var found: Deblur.Blur? = null

    private fun blur(gpu: Gpu): Deblur.Blur? {
        if (!measured) {
            // An enlarged picture is as soft again as its size
            found = Deblur.measure(gpu, width, height, most = if (max(width, height) > 6000) 1.8f else 1.2f) { y, n -> image.rows(gpu, y, n) }
            measured = true
            Log.i("BurstMerger", "blur ${Deblur.describe(found)}")
        }
        return found
    }

    override fun close() = image.close()

    private companion object {
        const val HALO = Deblur.HALO
    }
}

/**
 * Multi-frame merge for HQ and Ultra Pixel (`mergeMultiFrameCI`): picks the anchor, aligns every frame to it and
 * fuses them strip by strip, at native size or as a true 2x super-resolution picture. At native size each tile finds its own
 * shift and the limits come from the noise of the burst ([NightTiles]); iOS has one shift and fixed limits.
 */
class BurstMerger(private val cacheDir: File) {

    /**
     * `null` for an empty burst. [frames] stay the caller's and must all be sRGB or all linear. Frames that are
     * blurred, turned or cannot be aligned are left out; in the worst case the result is the anchor alone.
     */
    @Throws(IOException::class)
    fun merge(gpu: Gpu, frames: List<BurstFrame>, upscale: Double = 1.0, iso: Float = 100f): MergedPhoto? {
        if (frames.isEmpty()) return null
        val linear = frames[0].linear
        require(frames.all { it.linear == linear }) { "mixed linear and sRGB frames" }

        // The shutter moment wins unless the press itself blurred it
        val sharp = frames.map { f -> f.rows(gpu, 0, f.height).use { FrameAligner.sharpness(gpu, it) } }
        val sharpest = max(sharp.max(), 1e-4f)
        val anchorIndex = if (sharp[0] >= sharpest * 0.78f) 0 else sharp.indexOf(sharp.max())
        val anchor = frames[anchorIndex]
        val w = anchor.width
        val h = anchor.height
        val others = frames.indices
            .filter { it != anchorIndex && abs(frames[it].width - w) <= 2 && abs(frames[it].height - h) <= 2 }
            .filter { sharp[it] >= sharpest * 0.65f }
            .sortedByDescending { sharp[it] }

        val scale = upscale * min(1.0, MAX_EDGE / max(1.0, max(w, h) * upscale))
        val superRes = upscale >= 1.5 && !linear && max(w, h) * 2 <= MAX_EDGE + 2

        val factor = if (abs(scale - 1) > 0.01) scale else 1.0

        val aligned = ArrayList<AlignedFrame>()
        try {
            if (others.isNotEmpty()) anchor.rows(gpu, 0, h).use { base ->
                val ev = FrameAligner.proxyEv(gpu, base)
                val useProxy = linear || ev > 0.1f
                fun view(image: GpuImage) = if (useProxy) AlignFrame(image, ev) else AlignFrame(image, rollOff = false)
                val reference = view(base)
                val baseMean = FrameAligner.meanLinearLuma(gpu, base)
                val tiles = if (factor == 1.0 && !superRes) NightTiles(gpu, base, SRMatrix.IDENTITY, w, h) else null
                tiles.use {
                    for (i in others) frames[i].rows(gpu, 0, frames[i].height).use { image ->
                        val found = FrameAligner.solve(gpu, reference, view(image), iso) ?: return@use
                        if (tiles != null) {
                            val match = tiles.match(image, found.anchorToMoving)
                            Log.d(TAG, "frame $i: quality %.2f, coverage %.2f, exposure %.2f".format(match.quality, match.coverage, match.gain))
                            // A blurred frame still helps on flat walls, but should not soften the detail of the others
                            if (match.isUseful) aligned += AlignedFrame(frames[i], found.anchorToMoving, match.gain, match.quality * match.quality, match)
                            else match.close()
                            return@use
                        }
                        val mean = FrameAligner.meanLinearLuma(gpu, image, found.anchorToMoving)
                        var gain = (baseMean / max(mean, 1e-4f)).coerceIn(0.84f, 1.20f)
                        if (abs(gain - 1f) < 0.025f) gain = 1f
                        val q = min(1f, sharp[i] / sharpest)
                        aligned += AlignedFrame(frames[i], found.anchorToMoving, gain, max(0.45f, q * q))
                    }
                }
            }

            if (superRes && aligned.isNotEmpty()) {
                try {
                    return SuperResEngine.merge2x(gpu, anchor, aligned, iso, cacheDir)
                } catch (e: GpuException) {
                    Log.w(TAG, "2x merge failed, using the resampling merge", e)
                }
            }
            return resampleMerge(gpu, anchor, aligned, factor, upscale, iso)
        } finally {
            aligned.forEach { it.match?.close() }
        }
    }

    /** Warps every frame onto the anchor's grid, enlarges it if asked, and averages what matches. */
    private fun resampleMerge(
        gpu: Gpu, anchor: BurstFrame, frames: List<AlignedFrame>, scale: Double, upscale: Double, iso: Float
    ): MergedPhoto {
        val outW = if (scale == 1.0) anchor.width else max(64, (anchor.width * scale).roundToInt())
        val outH = if (scale == 1.0) anchor.height else max(64, (anchor.height * scale).roundToInt())
        // Tolerance grows with ISO, but little: moving subjects must never blend
        val isoBoost = sqrt(max(100f, iso) / 100f).coerceIn(1f, 1.5f)
        val patchThreshold = (if (upscale > 1.1) 11f else 10f) * isoBoost

        /** Output rows `[y0, y1)` of one frame on the anchor's grid. */
        fun aligned(frame: BurstFrame, map: SRMatrix, y0: Int, y1: Int): GpuImage? {
            val support = if (scale == 1.0) 0 else ceil(3 / min(1.0, scale)).toInt() + 1
            val a0 = max(0, floor((y0 + 0.5) / scale - 0.5).toInt() - support)
            val a1 = min(anchor.height, ceil((y1 - 0.5) / scale - 0.5).toInt() + support + 1)
            val rows = SuperResGeometry.movingRows(map, a0 until a1, anchor.width, frame.height) ?: return null
            val quantize = !frame.linear
            val warped = frame.rows(gpu, rows.first, rows.count()).use {
                FrameAligner.warpRows(
                    gpu, it, rows.first, frame.height, map, anchor.width, a1 - a0, a0, encode = false,
                    quantize = quantize && scale == 1.0
                )
            }
            if (scale == 1.0) return warped
            return warped.use {
                val out = gpu.image(outW, y1 - y0, linear = it.linear)
                gpu.dispatch("mf_scale.comp", listOf(out), listOf(it)) {
                    ivec2("uSrcSize", anchor.width, anchor.height)
                    int("uSrcY0", a0)
                    int("uOutY0", y0)
                    float("uScale", scale.toFloat())
                    bool("uQuantize", quantize)
                }
                gpu.barrier()
                out
            }
        }

        /** Adds output rows `[y0, y0 + count)` of a frame whose tiles were matched. */
        fun addMatched(f: AlignedFrame, match: NightTiles.Match, y0: Int, count: Int, acc: GpuBuffer) {
            val map = f.anchorToMoving
            val rows = SuperResGeometry.movingRows(map, y0 until y0 + count, anchor.width, f.frame.height, NightTiles.REACH) ?: return
            f.frame.rows(gpu, rows.first, rows.count()).use { source ->
                gpu.image(outW, count, linear = true).use { moved ->
                    gpu.dispatch("night_merge.comp", listOf(moved), listOf(source, match.flow, match.trust, match.gains)) {
                        mat3("uMap", map.toFloats(), transpose = true)
                        int("uOutY0", y0)
                        bool("uDecode", !f.frame.linear)
                        float("uGain", f.gain)
                        int("uSrcY0", rows.first)
                        int("uSrcHeight", f.frame.height)
                    }
                    gpu.barrier()
                    gpu.dispatch("mf_add.comp", emptyList(), listOf(moved, acc), (outW + 15) / 16, (count + 15) / 16) { float("uWeight", f.sharpness) }
                    gpu.barrier()
                }
            }
        }

        StripWriter(cacheDir, outW, outH).use { writer ->
            gpu.buffer(outW * STRIP_ROWS * 16).use { acc ->
                for (y0 in 0 until outH step STRIP_ROWS) {
                    val y1 = min(outH, y0 + STRIP_ROWS)
                    val top = max(0, y0 - 1)
                    val bottom = min(outH, y1 + 1)
                    fun fuse(base: GpuImage, mov: GpuImage, frame: AlignedFrame?) {
                        gpu.dispatch("mf_fuse.comp", emptyList(), listOf(base, mov, acc), (outW + 15) / 16, (y1 - y0 + 15) / 16) {
                            ivec2("uSize", outW, y1 - y0)
                            int("uPadTop", y0 - top)
                            bool("uAnchorPass", frame == null)
                            bool("uLinear", anchor.linear)
                            float("uGain", frame?.gain ?: 1f)
                            float("uSharp", frame?.sharpness ?: 1f)
                            float("uPatchThr", patchThreshold)
                        }
                        gpu.barrier()
                    }
                    checkNotNull(aligned(anchor, SRMatrix.IDENTITY, top, bottom)).use { base ->
                        fuse(base, base, null)
                        for (f in frames) {
                            if (f.match != null) addMatched(f, f.match, y0, y1 - y0, acc)
                            else aligned(f.frame, f.anchorToMoving, top, bottom)?.use { fuse(base, it, f) }
                        }
                    }
                    gpu.image(outW, y1 - y0).use { out ->
                        gpu.dispatch("mf_finalize.comp", listOf(out), listOf(acc)) { bool("uRollOff", anchor.linear) }
                        gpu.barrier()
                        writer.append(gpu.download(out))
                    }
                }
            }
            val enlarged = upscale > 1.15
            return writer.finish(
                frames.size + 1,
                sharpness = if (frames.isEmpty()) 0f else if (enlarged) 0.34f else 0.18f,
                radius = if (enlarged) 1.3f else 1f
            )
        }
    }

    /** [sharpness]: how much the frame counts. */
    internal class AlignedFrame(
        val frame: BurstFrame, val anchorToMoving: SRMatrix, val gain: Float, val sharpness: Float, val match: NightTiles.Match? = null
    )

    companion object {
        private const val TAG = "BurstMerger"
        /** Twice a 4096 px sensor. iOS stops at 8064, its native 48 MP width. */
        const val MAX_EDGE = 8192.0
        const val LAB_EDGE = 4096
        internal const val STRIP_ROWS = 256
    }
}

/** Collects finished strips in a mapped file and draws the small Lab copy along the way. */
internal class StripWriter(directory: File, private val width: Int, private val height: Int) : AutoCloseable {
    private var image: MappedImage? = MappedImage.create(directory, width, height)
    private val lab: Bitmap
    private val canvas: Canvas
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    private var y = 0
    private var filled = 0L

    init {
        val k = min(1.0, BurstMerger.LAB_EDGE.toDouble() / max(width, height))
        lab = Bitmap.createBitmap(
            max(1, (width * k).roundToInt()), max(1, (height * k).roundToInt()), Bitmap.Config.ARGB_8888
        )
        canvas = Canvas(lab)
    }

    /** Takes over [part], the next rows. */
    fun append(part: Bitmap) {
        val rows = part.height
        place(part, 0, y)
        y += rows
    }

    /** Takes over [part], whose top left corner belongs at ([x], [y]). The parts must cover the picture without overlap. */
    fun place(part: Bitmap, x: Int, y: Int) {
        checkNotNull(image).write(part, x, y)
        fun small(v: Int, full: Int, to: Int) = (v.toDouble() * to / full).roundToInt()
        val left = small(x, width, lab.width)
        val top = small(y, height, lab.height)
        val right = max(left + 1, small(x + part.width, width, lab.width))
        canvas.drawBitmap(part, null, Rect(left, top, right, max(top + 1, small(y + part.height, height, lab.height))), paint)
        filled += part.width.toLong() * part.height
        part.recycle()
    }

    fun finish(alignedCount: Int, sharpness: Float, radius: Float): MergedPhoto {
        check(filled == width.toLong() * height) { "$filled pixels of ${width}x$height" }
        return MergedPhoto(checkNotNull(image), lab, alignedCount, sharpness, radius).also { image = null }
    }

    /** Drops everything unless [finish] handed it over. */
    override fun close() {
        image?.let {
            it.close()
            lab.recycle()
        }
        image = null
    }
}
