package com.auri.camera.multiframe

import android.util.Log
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A picture as alignment sees it: brightened by [evLift] and with compressed highlights, so that dark scenes and
 * highlights above 1.0 still show their edges in 8 bits. [image] stays the caller's and must outlive this object.
 */
class AlignFrame(val image: GpuImage, val evLift: Float = 0f, rollOff: Boolean? = null) {
    val width get() = image.width
    val height get() = image.height
    internal val rollHighlights = rollOff ?: (image.linear || evLift > 0.5f)
    private var prepared: Registrar.Prepared? = null

    /** Pyramid for the registrar, made once per frame. */
    internal fun prepared(gpu: Gpu): Registrar.Prepared = prepared ?: run {
        val factor = factor()
        CiOps.reduceBlocks(gpu, image, factor, pad = 0).use { small ->
            val shown = if (small.linear) CiOps.linearToSrgb(gpu, small) else CiOps.copy(gpu, small)
            shown.use {
                val v = gpu.downloadFloats(it)
                Registrar.prepare(GrayImage(it.width, it.height, FloatArray(it.width * it.height) { i ->
                    (0.299f * v[i * 4] + 0.587f * v[i * 4 + 1] + 0.114f * v[i * 4 + 2]).coerceIn(0f, 1.5f)
                }))
            }
        }
    }.also { prepared = it }

    private var small: GrayImage? = null

    /** Roots of light on a very small copy, for [CoarseShift]. */
    internal fun small(gpu: Gpu): GrayImage = small ?: CiOps.reduceBlocks(gpu, image, smallFactor(), pad = 0).use { p ->
        val v = gpu.downloadFloats(p)
        val y = FloatArray(p.width * p.height) { i ->
            val light = 0.2126f * v[i * 4] + 0.7152f * v[i * 4 + 1] + 0.0722f * v[i * 4 + 2]
            if (image.linear) max(0f, light) else max(0f, light).pow(2.2f)
        }
        val k = 0.18f / max(y.average().toFloat(), 1e-5f)
        // Lamps must not outweigh the rest of a dark room
        GrayImage(p.width, p.height, FloatArray(y.size) { sqrt(min(y[it] * k, 1f) + 0.002f) })
    }.also { small = it }

    internal fun smallFactor(): Int = max(1, ceil(max(width, height) / SMALL_EDGE).toInt())

    internal fun factor(): Int = max(1, ceil(max(width, height) / REGISTER_EDGE).toInt())

    private companion object {
        const val REGISTER_EDGE = 1024.0
        const val SMALL_EDGE = 420.0
    }
}

/** Alignment of a moving frame: [anchorToMoving] gives the place in the moving frame of each reference pixel. */
class Alignment(val anchorToMoving: SRMatrix, val inliers: Float)

/**
 * Verified alignment of two frames (`solveAlignment` and its helpers in `ImagePipeline.swift`): registration, then a
 * comparison of the pictures that decides between the full transform, a pure shift, no movement and rejection.
 */
object FrameAligner {
    /** Shared brightening for a whole burst, measured on its anchor: identical gain for all frames. */
    fun proxyEv(gpu: Gpu, image: GpuImage): Float {
        val mean = meanPerceptualLuma(gpu, image)
        if (mean >= 0.24f) return 0f
        val ratio = max(1.0, 0.30 / max(mean.toDouble(), 0.02))
        return log2(ratio.pow(2.2)).coerceIn(0.0, 3.5).toFloat()
    }

    /** Stops that bring [candidate] to the brightness of [reference]. */
    fun exposureMatchEv(gpu: Gpu, reference: GpuImage, candidate: GpuImage): Float {
        val ref = meanPerceptualLuma(gpu, reference).toDouble()
        val cand = meanPerceptualLuma(gpu, candidate).toDouble()
        val ratio = (ref / max(cand, 0.015)).coerceIn(0.25, 6.0)
        return log2(ratio.pow(2.2)).coerceIn(-2.5, 4.0).toFloat()
    }

    fun meanPerceptualLuma(gpu: Gpu, image: GpuImage): Float {
        if (image.width <= 16 || image.height <= 16) return 0.30f
        val v = sample(gpu, image, 32, 32, fit(image.width, image.height, 32, 32), encode = false).use { gpu.downloadFloats(it) }
        var sum = 0.0
        for (i in 0 until 32 * 32) {
            val r = v[i * 4].toDouble()
            val g = v[i * 4 + 1].toDouble()
            val b = v[i * 4 + 2].toDouble()
            // Lamps are capped, so a single street light does not hide a dark scene
            sum += if (image.linear) sqrt(min(2.0, max(0.0, 0.2126 * r + 0.7152 * g + 0.0722 * b)))
            else min(1.5, max(0.0, 0.299 * r + 0.587 * g + 0.114 * b))
        }
        return (sum / (32 * 32)).toFloat()
    }

    /** Mean linear luminance of the pixels that [map] finds inside [image]. */
    fun meanLinearLuma(gpu: Gpu, image: GpuImage, map: SRMatrix = SRMatrix.IDENTITY): Float {
        if (image.width <= 8 || image.height <= 8) return 0.2f
        val v = sample(gpu, image, 64, 64, map * fit(image.width, image.height, 64, 64), encode = false)
            .use { gpu.downloadFloats(it) }
        var sum = 0.0
        var count = 0
        fun light(c: Float): Double {
            val s = max(0f, c).toDouble()
            return if (image.linear) s else if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        for (i in 0 until 64 * 64) {
            if (v[i * 4 + 3] < 0.96f) continue
            sum += 0.2126 * light(v[i * 4]) + 0.7152 * light(v[i * 4 + 1]) + 0.0722 * light(v[i * 4 + 2])
            count++
        }
        return (sum / max(1, count)).toFloat()
    }

    /** Fine detail on a 240 px grid (`LunaNightAccumulator.sharpnessScore`). */
    fun sharpness(gpu: Gpu, image: GpuImage): Float {
        if (image.width <= 16 || image.height <= 16) return 0f
        val n = 240
        val frame = if (image.linear) AlignFrame(image, proxyEv(gpu, image)) else AlignFrame(image, rollOff = false)
        val px = pixels(gpu, frame, n, n, fit(image.width, image.height, n, n))
        var sum = 0f
        var count = 0
        for (y in 36 until 204 step 2) for (x in 36 until 204 step 2) {
            val g = px[y * n + x] shr 8 and 255
            sum += abs(g - (px[y * n + x + 1] shr 8 and 255)) + abs(g - (px[(y + 1) * n + x] shr 8 and 255))
            count++
        }
        return sum / count
    }

    /**
     * Detail of a dark frame without its noise, which [sharpness] would count as detail: brightness differences over 8
     * pixels, less what the calmest third of the picture shows.
     */
    fun steadySharpness(gpu: Gpu, image: GpuImage): Float {
        if (image.width < 256 || image.height < 256) return sharpness(gpu, image)
        val small = CiOps.reduceBlocks(gpu, image, 4, pad = 0)
        val w = small.width
        val h = small.height
        val v = small.use { gpu.downloadFloats(it) }
        fun light(c: Float) = if (image.linear) c else max(0f, c).pow(2.2f)
        val y = FloatArray(w * h) { 0.2126f * light(v[it * 4]) + 0.7152f * light(v[it * 4 + 1]) + 0.0722f * light(v[it * 4 + 2]) }
        val k = 0.18f / max(y.average().toFloat(), 1e-4f)
        for (i in y.indices) y[i] = sqrt((y[i] * k).coerceIn(0f, 4f) + 0.002f)
        val blocks = ArrayList<Float>()
        var sum = 0.0
        for (by in 2 until h - 18 step 16) for (bx in 2 until w - 18 step 16) {
            var e = 0f
            for (yy in by until by + 16) for (xx in bx until bx + 16) {
                val i = yy * w + xx
                val gx = y[i + 1] - y[i - 1]
                val gy = y[i + w] - y[i - w]
                e += gx * gx + gy * gy
            }
            blocks += e / 256
            sum += e / 256
        }
        if (blocks.size < 9) return 0f
        blocks.sort()
        return sqrt(max(0.0, sum / blocks.size - blocks[blocks.size / 3])).toFloat()
    }

    /** Agreement of [reference] with [moving] seen through [map], on a small copy. */
    fun score(
        gpu: Gpu, reference: AlignFrame, moving: AlignFrame, map: SRMatrix, evalEdge: Int = 256, inlierThreshold: Float = 18f
    ): AlignmentScore {
        if (reference.width <= 32 || reference.height <= 32) return AlignmentScore.NONE
        val k = min(1.0, evalEdge.toDouble() / max(reference.width, reference.height))
        val w = max(32, (reference.width * k).roundToInt())
        val h = max(32, (reference.height * k).roundToInt())
        val toFull = fit(reference.width, reference.height, w, h)
        return AlignmentScore.of(
            pixels(gpu, reference, w, h, toFull), pixels(gpu, moving, w, h, map * toFull), w, h, inlierThreshold
        )
    }

    fun residual(gpu: Gpu, reference: AlignFrame, moving: AlignFrame, map: SRMatrix = SRMatrix.IDENTITY, evalEdge: Int = 256): Float =
        score(gpu, reference, moving, map, evalEdge, 20f).robustMad

    /** The pure shift of [moving], checked against no shift; `null` when none can be found. */
    fun translation(gpu: Gpu, reference: AlignFrame, moving: AlignFrame, maxShiftFraction: Double = 0.06): SRMatrix? {
        if (reference.width <= 64 || reference.height <= 64) return SRMatrix.IDENTITY
        val shift = register(gpu, reference, moving, Registrar.Model.TRANSLATION, maxShiftFraction) ?: return null
        val limit = max(reference.width, reference.height) * maxShiftFraction
        if (abs(shift.m[2]) > limit || abs(shift.m[5]) > limit) return null
        val still = residual(gpu, reference, moving)
        return if (residual(gpu, reference, moving, shift) <= still * 1.01f) shift else SRMatrix.IDENTITY
    }

    /**
     * Movement of the whole frame: the best of none, a shift and a full transform from the most detailed points, and a
     * shift from the whole picture for frames so noisy that no points can be found. Does not judge whether that is good
     * enough, for merges that decide this pixel by pixel, as at night. Noise makes every fit look worse by the same amount,
     * so the best one is still the right one.
     */
    fun guess(gpu: Gpu, reference: AlignFrame, moving: AlignFrame, maxCornerShiftFraction: Double): SRMatrix {
        val limit = max(reference.width, reference.height) * maxCornerShiftFraction
        val full = register(gpu, reference, moving, Registrar.Model.HOMOGRAPHY, maxCornerShiftFraction)
            ?.takeIf { isPlausible(it, reference.width, reference.height, maxCornerShiftFraction) }
        val shift = register(gpu, reference, moving, Registrar.Model.TRANSLATION, maxCornerShiftFraction)
            ?.takeIf { abs(it.m[2]) <= limit && abs(it.m[5]) <= limit }
        val f = reference.smallFactor()
        val coarse = CoarseShift.find(reference.small(gpu), moving.small(gpu), maxCornerShiftFraction)
            .let { (x, y) -> SRMatrix.translation((x * f).toDouble(), (y * f).toDouble()) }
        val rated = listOfNotNull(SRMatrix.IDENTITY, shift, full, coarse).map { it to score(gpu, reference, moving, it, 320).unclampedMad }
        Log.d("AuriNight", "start: " + rated.joinToString(" | ") { (m, mad) -> "%.2f at %s".format(mad, m.m.joinToString(",") { "%.4g".format(it) }) })
        return rated.minBy { it.second }.first
    }

    /** `null` when no alignment is good enough to blend the frames. Both frames must have (nearly) the same size. */
    fun solve(
        gpu: Gpu,
        reference: AlignFrame,
        moving: AlignFrame,
        iso: Float = 100f,
        maxCornerShiftFraction: Double = 0.085,
        maxAcceptedMad: Float = 16f,
        minInliers: Float = 0.72f,
        refineSubPixel: Boolean = true
    ): Alignment? {
        val w = reference.width
        val h = reference.height
        if (w <= 64 || h <= 64) return null
        if (abs(moving.width - w) > 2 || abs(moving.height - h) > 2) return null
        val allowance = (1.0 + max(0.0, iso - 200.0) / 2000.0).coerceIn(1.0, 1.85).toFloat()
        val inlierThreshold = 18f * allowance
        fun rate(map: SRMatrix) = score(gpu, reference, moving, map, 320, inlierThreshold)

        val still = rate(SRMatrix.IDENTITY)
        var best = still
        var map = SRMatrix.IDENTITY
        val homography = register(gpu, reference, moving, Registrar.Model.HOMOGRAPHY, maxCornerShiftFraction)
        if (homography != null && isPlausible(homography, w, h, maxCornerShiftFraction)) {
            val s = rate(homography)
            if (s.unclampedMad < best.unclampedMad) {
                best = s
                map = homography
            }
        }
        // A pure shift can win when the scene has too little detail for a full transform
        translation(gpu, reference, moving, maxCornerShiftFraction)?.let { shift ->
            val s = rate(shift)
            if (s.unclampedMad < best.unclampedMad) {
                best = s
                map = if (abs(shift.m[2]) > 0.01 || abs(shift.m[5]) > 0.01) shift else SRMatrix.IDENTITY
            }
        }

        if (best.robustMad > maxAcceptedMad * allowance || best.inliers < minInliers) return null
        // Doubled edges show up in the edge pixels alone
        if (best.edges >= 0.03f && best.edgeInliers < max(0.60f, minInliers - 0.04f)) return null
        // A frame that disagreed as it was must have been improved by a real transform
        if (still.unclampedMad > 16f * allowance && (map === SRMatrix.IDENTITY || best.unclampedMad > still.unclampedMad * 0.92f)) {
            return null
        }
        if (refineSubPixel) map = refine(gpu, reference, moving, map)
        return Alignment(map, best.inliers)
    }

    /** [source] as seen from the reference; uncovered pixels are transparent. */
    fun warp(gpu: Gpu, source: GpuImage, anchorToSource: SRMatrix, width: Int, height: Int): GpuImage =
        sample(gpu, source, width, height, anchorToSource, encode = false)

    // MARK: - Helpers

    private fun register(gpu: Gpu, reference: AlignFrame, moving: AlignFrame, model: Registrar.Model, maxShift: Double): SRMatrix? {
        if (reference.factor() != moving.factor()) return null
        val found = Registrar.register(reference.prepared(gpu), moving.prepared(gpu), model, maxShift) ?: return null
        val f = reference.factor().toDouble()
        return (SRMatrix.pixelScale(f) * found.refToMoving * SRMatrix.pixelScale(1 / f)).normalized()
    }

    /** Corners may move a little, and the picture must stay an upright, unfolded quadrilateral. */
    private fun isPlausible(map: SRMatrix, w: Int, h: Int, maxCornerShiftFraction: Double): Boolean {
        val back = map.inverse ?: return false
        if (back.maxCornerShift(w, h) > max(w, h) * maxCornerShiftFraction) return false
        val r = w - 1.0
        val b = h - 1.0
        return back.x(r, 0.0) - back.x(0.0, 0.0) > w * 0.7 && back.x(r, b) - back.x(0.0, b) > w * 0.7 &&
            back.y(0.0, b) - back.y(0.0, 0.0) > h * 0.7 && back.y(r, b) - back.y(r, 0.0) > h * 0.7
    }

    private fun refine(gpu: Gpu, reference: AlignFrame, moving: AlignFrame, map: SRMatrix): SRMatrix {
        val w = min(384.0, reference.width * 0.6).toInt()
        val h = min(384.0, reference.height * 0.6).toInt()
        if (w < 64 || h < 64) return map
        val m = SubPixelRefiner.MARGIN
        val place = SRMatrix.translation(((reference.width - w) / 2 - m).toDouble(), ((reference.height - h) / 2 - m).toDouble())
        fun crop(frame: AlignFrame, to: SRMatrix) =
            proxy(gpu, frame, w + 2 * m, h + 2 * m, to).use { gpu.downloadFloats(it) }
        val (dx, dy) = SubPixelRefiner.refine(crop(reference, place), crop(moving, map * place), w, h)
        return if (dx == 0.0 && dy == 0.0) map else map * SRMatrix.translation(-dx, -dy)
    }

    /** Pixel of a [toW] x [toH] copy -> pixel of the full picture. */
    internal fun fit(width: Int, height: Int, toW: Int, toH: Int): SRMatrix =
        SRMatrix.pixelScale(width.toDouble() / toW, height.toDouble() / toH)

    private fun proxy(gpu: Gpu, frame: AlignFrame, w: Int, h: Int, map: SRMatrix): GpuImage {
        var image = sample(gpu, frame.image, w, h, map, encode = frame.image.linear)
        if (abs(frame.evLift) > 0.05f) image = image.use { CiOps.exposureAdjust(gpu, it, frame.evLift) }
        if (frame.rollHighlights) {
            image = image.use { CiOps.highlightShadowAdjust(gpu, it, shadowAmount = 0f, highlightAmount = 0.55f) }
        }
        return image
    }

    private fun pixels(gpu: Gpu, frame: AlignFrame, w: Int, h: Int, map: SRMatrix): IntArray {
        val bitmap = proxy(gpu, frame, w, h, map).use { gpu.download(it) }
        return IntArray(w * h).also {
            bitmap.getPixels(it, 0, w, 0, 0, w, h)
            bitmap.recycle()
        }
    }

    internal fun sample(gpu: Gpu, source: GpuImage, w: Int, h: Int, map: SRMatrix, encode: Boolean): GpuImage =
        warpRows(gpu, source, 0, source.height, map, w, h, 0, encode, quantize = false)

    /** Output rows from [outY0] on, read from [rows], which holds a [fullHeight] picture from row [srcY0] on. */
    internal fun warpRows(
        gpu: Gpu, rows: GpuImage, srcY0: Int, fullHeight: Int, map: SRMatrix, w: Int, h: Int, outY0: Int,
        encode: Boolean, quantize: Boolean
    ): GpuImage {
        val out = gpu.image(w, h, linear = rows.linear && !encode)
        gpu.dispatch("mf_warp.comp", listOf(out), listOf(rows)) {
            mat3("uMap", map.toFloats(), transpose = true)
            ivec2("uSrcSize", rows.width, fullHeight)
            int("uSrcY0", srcY0)
            int("uOutY0", outY0)
            bool("uEncode", encode)
            bool("uQuantize", quantize)
        }
        gpu.barrier()
        return out
    }
}
