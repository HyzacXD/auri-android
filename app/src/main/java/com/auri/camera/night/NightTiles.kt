package com.auri.camera.night

import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Lines up a night frame with the anchor tile by tile and says how far each spot of it may be trusted. The transform of
 * the whole frame is only the start; every tile of 32 photo pixels then finds its own shift (the matcher of RAW HDR+).
 *
 * What counts as a difference is measured on the burst itself: two frames of the same thing differ by their noise and
 * nothing else, so the calmest tiles of each brightness tell how much noise there is. No fixed limit, no noise profile.
 *
 * GPU memory: about 5 B/px for the anchor and as much again for the frame being added.
 */
internal class NightTiles(private val gpu: Gpu, anchor: GpuImage, toAnchor: SRMatrix, private val width: Int, private val height: Int) : AutoCloseable {
    private val halfW = (width + 1) / 2
    private val halfH = (height + 1) / 2
    val columns = (halfW + TILE - 1) / TILE
    val rows = (halfH + TILE - 1) / TILE
    private val brightening = brightening(anchor, toAnchor)
    private val reference = View(anchor, toAnchor, 1f)
    private var bestDetail = 0f

    /** [flow]: shift of each tile in half-size pixels; [trust]: 0..1 per half-size pixel; [gains]: lamp flicker. */
    class Match(
        val flow: GpuImage, val trust: GpuImage, val gains: GpuImage,
        /** Exposure against the anchor. */
        val gain: Float,
        /** Share of the anchor's detail found in this frame, 0..1: low for blurred frames and other scenes. */
        val quality: Float,
        /** Mean of [trust]. */
        val coverage: Float
    ) : AutoCloseable {
        val isUseful get() = quality >= MIN_QUALITY && coverage >= MIN_COVERAGE

        override fun close() = listOf(flow, trust, gains).forEach { it.close() }
    }

    private inner class View(source: GpuImage, map: SRMatrix, gain: Float) : AutoCloseable {
        val luma = gpu.image(halfW, halfH, linear = true)
        val colour = gpu.image(halfW, halfH, linear = true)
        val pyramid = ArrayList<GpuImage>().apply { add(luma) }

        init {
            gpu.dispatch("night_match.comp", listOf(luma, colour), listOf(source)) {
                mat3("uMap", map.toFloats(), transpose = true)
                bool("uDecode", !source.linear)
                float("uGain", gain * brightening)
            }
            gpu.barrier()
        }

        fun buildPyramid() {
            while (pyramid.size < LEVELS) {
                val from = pyramid.last()
                val to = gpu.image(max(4, (from.width + 1) / 2), max(4, (from.height + 1) / 2), linear = true)
                gpu.dispatch("raw_pyramid_down.comp", listOf(to), listOf(from)) {
                    ivec2("uSrcSize", from.width, from.height)
                    ivec2("uDstSize", to.width, to.height)
                }
                gpu.barrier()
                pyramid += to
            }
        }

        override fun close() {
            pyramid.forEach { it.close() }
            colour.close()
        }
    }

    init {
        reference.buildPyramid()
    }

    /** [map]: pixel of the finished photo -> pixel of [frame], as good as it is known. */
    fun match(frame: GpuImage, map: SRMatrix): Match {
        val still = table(FloatArray(columns * rows * 4), columns, rows)
        var gain = 1f
        var view = View(frame, map, gain)
        val held = ArrayList<GpuImage>()
        try {
            var stats = stats(view, still)
            NightTileMath.exposure(stats).let {
                if (it != 1f) {
                    gain = it
                    view.close()
                    view = View(frame, map, gain)
                    stats = stats(view, still)
                }
            }
            view.buildPyramid()
            val noise = NightTileMath.noiseCurve(stats).at(stats.medianBrightness()) / 2
            val found = search(view, noise)
            held += found
            val flow = table(NightTileMath.settle(gpu.downloadFloats(found), columns, rows), columns, rows)
            held += flow
            stats = stats(view, flow)
            val curve = NightTileMath.noiseCurve(stats)
            val quality = quality(stats, curve)
            val gains = table(NightTileMath.flicker(stats, curve, columns, rows), max(columns, rows), 2)
            held += gains
            val trust = gpu.image(halfW, halfH, Fmt.R32F, linear = true)
            held += trust
            gpu.uploadFloats(NightTileMath.BINS, 1, curve.texels(), linear = true).use { texture ->
                gpu.dispatch(
                    "night_weight.comp", listOf(trust),
                    listOf(reference.luma, view.luma, reference.colour, view.colour, flow, texture, gains)
                ) { float("uCurveMax", NightTileMath.BRIGHTEST) }
                gpu.barrier()
            }
            // Read back as four values a pixel, whatever the image holds
            val coverage = gpu.downloadFloats(trust).let { t ->
                var sum = 0.0
                for (i in t.indices step 4) sum += t[i]
                (sum * 4 / t.size).toFloat()
            }
            held -= listOf(flow, gains, trust).toSet()
            return Match(flow, trust, gains, gain, quality, coverage)
        } finally {
            held.forEach { it.close() }
            still.close()
            view.close()
        }
    }

    private fun quality(s: TileStats, curve: NoiseCurve): Float {
        var common = 0.0
        var own = 0.0
        var noise = 0.0
        for (i in 0 until s.count) {
            if (s.inside(i) < 0.5f) continue
            common += s.sharedDetail(i)
            own += s.ownDetail(i)
            // Four differences of two pixels each hold twice the noise that two frames differ by
            noise += 2.0 * curve.at(s.anchorMean(i))
        }
        val detail = max(0.0, own - noise)
        // A blank wall: nothing to judge by, and nothing to blur either
        if (detail < 0.03 * noise) return 1f
        bestDetail = max(bestDetail, common.toFloat())
        return (common / max(bestDetail.toDouble(), 0.5 * detail)).coerceIn(0.0, 1.0).toFloat()
    }

    private fun stats(view: View, flow: GpuImage): TileStats {
        val a = gpu.image(columns, rows, Fmt.RGBA32F, linear = true)
        val b = gpu.image(columns, rows, Fmt.RGBA32F, linear = true)
        return a.use {
            b.use {
                gpu.dispatch("night_stats.comp", listOf(a, b), listOf(reference.luma, view.luma, view.colour, flow))
                gpu.barrier()
                TileStats(gpu.downloadFloats(a), gpu.downloadFloats(b))
            }
        }
    }

    /** From the smallest pyramid level to the largest, then to fractions of a pixel. [noise]: variance of one frame. */
    private fun search(view: View, noise: Float): GpuImage {
        var coarse: GpuImage? = null
        try {
            for (level in LEVELS - 1 downTo 0) {
                val r = reference.pyramid[level]
                val out = gpu.image(columns, rows, Fmt.RGBA32F, linear = true)
                gpu.dispatch("raw_align_tile.comp", listOf(out), listOf(r, view.pyramid[level], coarse ?: r)) {
                    ivec2("uGridSize", columns, rows)
                    ivec2("uLevelSize", r.width, r.height)
                    int("uTileStepQ", TILE)
                    int("uPatchRad", if (level == 0) 8 else 6)
                    int("uSearchRad", 2)
                    int("uStepPx", 1)
                    bool("uHasPrev", coarse != null)
                    bool("uUseL1", level == 0)
                    float("uLevelScale", r.width.toFloat() / halfW)
                    float("uPrevToCurScale", 2f)
                    float("uClip", 1e6f)
                    float("uNoiseS", 0f)
                    // The shader expects the noise of one of four averaged planes
                    float("uNoiseO", noise * 4)
                }
                gpu.barrier()
                coarse?.close()
                coarse = out
            }
            val fine = gpu.image(columns, rows, Fmt.RGBA32F, linear = true)
            gpu.dispatch("raw_align_subpix.comp", listOf(fine), listOf(reference.luma, view.luma, coarse!!)) {
                ivec2("uGridSize", columns, rows)
                ivec2("uQuadSize", halfW, halfH)
                int("uTileStepQ", TILE)
                float("uEvScale", 1f)
                float("uNoiseS", 0f)
                float("uNoiseO", noise)
            }
            gpu.barrier()
            return fine
        } finally {
            coarse?.close()
        }
    }

    private fun table(data: FloatArray, w: Int, h: Int) = gpu.uploadFloats(w, h, data, Fmt.RGBA32F, linear = true)

    /** One brightening for the whole burst, so that dark scenes use the range where roots of light have even noise. */
    private fun brightening(anchor: GpuImage, toAnchor: SRMatrix): Float {
        val n = 96
        val px = gpu.image(n, n, linear = true).use {
            gpu.dispatch("night_strip.comp", listOf(it), listOf(anchor)) {
                mat3("uMap", (toAnchor * SRMatrix.pixelScale(width.toDouble() / n, height.toDouble() / n)).toFloats(), transpose = true)
                int("uOutY0", 0)
                bool("uDecode", !anchor.linear)
            }
            gpu.barrier()
            gpu.downloadFloats(it)
        }
        val light = FloatArray(n * n) { 0.2126f * px[it * 4] + 0.7152f * px[it * 4 + 1] + 0.0722f * px[it * 4 + 2] }
        light.sort()
        return min(64f, 0.25f / max(light[light.size * 9 / 10], 1e-4f))
    }

    override fun close() = reference.close()

    companion object {
        /** Half-size pixels. */
        const val TILE = 16
        /** Frames below these are another scene or blurred beyond use. */
        private const val MIN_QUALITY = 0.2f
        private const val MIN_COVERAGE = 0.08f
        /** Furthest shift of a tile in photo pixels, and the reach of the interpolation. */
        const val REACH = 68
        private const val LEVELS = 4
    }
}

/** What `night_stats.comp` measures for each tile. */
internal class TileStats(private val noise: FloatArray, private val detail: FloatArray) {
    val count get() = noise.size / 4
    fun anchorMean(i: Int) = noise[i * 4]
    fun frameMean(i: Int) = noise[i * 4 + 1]
    /** Variance of the difference of the frames: single pixels. */
    fun pixelVariance(i: Int) = noise[i * 4 + 2]
    /** The same of 4x4 means. */
    fun blockVariance(i: Int) = noise[i * 4 + 3]
    fun sharedDetail(i: Int) = detail[i * 4]
    fun ownDetail(i: Int) = detail[i * 4 + 1]
    /** Fine noise and texture of the anchor alone. */
    fun anchorVariance(i: Int) = detail[i * 4 + 2]
    fun inside(i: Int) = detail[i * 4 + 3]

    fun medianBrightness(): Float = median(FloatArray(count) { anchorMean(it) })
}

/** Variance of the difference of two frames by brightness, for single pixels and for 4x4 means. */
internal class NoiseCurve(private val pixel: FloatArray, private val block: FloatArray) {
    fun at(brightness: Float): Float {
        val x = (brightness / NightTileMath.BRIGHTEST).coerceIn(0f, 1f) * (pixel.size - 1)
        val i = min(x.toInt(), pixel.size - 2)
        return pixel[i] + (pixel[i + 1] - pixel[i]) * (x - i)
    }

    fun blockAt(bin: Int) = block[bin]

    fun texels() = FloatArray(pixel.size * 4) { if (it % 4 == 0) pixel[it / 4] else if (it % 4 == 1) block[it / 4] else 0f }
}

/** Median of the first values of [v], which is reordered. */
internal fun median(v: FloatArray, count: Int = v.size): Float {
    if (count == 0) return 0f
    v.sort(0, count)
    return v[count / 2]
}

internal object NightTileMath {
    const val BINS = 16
    const val BRIGHTEST = 1.4f

    /** Factor that gives the frame the anchor's brightness, 1 when they are about equal. */
    fun exposure(s: TileStats): Float {
        val use = (0 until s.count).filter { s.inside(it) > 0.9f }
        if (use.size < 8) return 1f
        val a = median(FloatArray(use.size) { s.anchorMean(use[it]) })
        val b = median(FloatArray(use.size) { s.frameMean(use[it]) })
        val g = (a / max(b, 1e-3f)).let { it * it }.coerceIn(0.5f, 2f)
        return if (abs(g - 1) < 0.025f) 1f else g
    }

    /**
     * The calmer third of the tiles of each brightness holds noise and nothing else, even when much of the picture moves.
     * Where everything moved, the anchor's own noise is the upper limit.
     */
    fun noiseCurve(s: TileStats): NoiseCurve {
        val pixel = FloatArray(BINS) { Float.NaN }
        val block = FloatArray(BINS)
        for (bin in 0 until BINS) {
            val use = (0 until s.count).filter { s.inside(it) > 0.9f && abs(s.anchorMean(it) / BRIGHTEST * (BINS - 1) - bin) <= 0.75f }
            if (use.size < 12) continue
            // The factors lead from the 30 % quantile of so many samples back to their mean
            fun calm(f: (Int) -> Float) = FloatArray(use.size) { f(use[it]) }.also { it.sort() }.let { it[((it.size - 1) * 0.3f).toInt()] }
            val alone = 2 * calm(s::anchorVariance) * 1.07f
            pixel[bin] = min(calm(s::pixelVariance) * 1.07f, 2.2f * alone)
            block[bin] = (calm(s::blockVariance) * 1.25f).coerceIn(pixel[bin] / 16, pixel[bin] / 3)
        }
        val known = (0 until BINS).filter { !pixel[it].isNaN() }
        if (known.isEmpty()) return NoiseCurve(FloatArray(BINS) { 1e-4f }, FloatArray(BINS) { 3e-5f })
        fun filled(v: FloatArray, floor: Float) = FloatArray(BINS) { i ->
            val a = known.lastOrNull { it <= i } ?: known.first()
            val b = known.firstOrNull { it >= i } ?: known.last()
            max(floor, if (a == b) v[a] else v[a] + (v[b] - v[a]) * (i - a) / (b - a))
        }
        return NoiseCurve(filled(pixel, 4e-6f), filled(block, 1e-6f))
    }

    /**
     * Mains-powered lamps flicker while the sensor is read row by row: stripes, along rows or columns depending on how the
     * phone was held. Two rows of RGBA texels: a factor per tile row, then per tile column, for roots of light.
     */
    fun flicker(s: TileStats, curve: NoiseCurve, columns: Int, rows: Int): FloatArray {
        val ratio = FloatArray(columns * rows) { i ->
            val still = s.inside(i) > 0.9f && s.frameMean(i) > 0.06f && s.pixelVariance(i) < 2.5f * curve.at(s.anchorMean(i))
            if (still) s.anchorMean(i) / s.frameMean(i) else Float.NaN
        }
        val scratch = FloatArray(3 * max(columns, rows))
        fun line(lines: Int, length: Int, at: (Int, Int) -> Float) = FloatArray(lines) { line ->
            var n = 0
            for (l in max(0, line - 1)..min(lines - 1, line + 1)) for (k in 0 until length) at(l, k).let { if (!it.isNaN()) scratch[n++] = it }
            if (n >= 8) median(scratch, n).coerceIn(0.85f, 1.18f) else 1f
        }
        val byRow = line(rows, columns) { y, x -> ratio[y * columns + x] }
        val byColumn = line(columns, rows) { x, y -> ratio[y * columns + x] / byRow[y] }
        val n = max(columns, rows)
        return FloatArray(n * 2 * 4) { i ->
            val k = i / 4 % n
            if (i / 4 < n) byRow.getOrElse(k) { 1f } else byColumn.getOrElse(k) { 1f }
        }
    }

    /**
     * Tiles without detail cannot know their shift and take that of the nearest ones that do; a tile that contradicts all
     * of its neighbours is a mistake. [flow]: x, y, error, 1 when the shift was measured.
     */
    fun settle(flow: FloatArray, columns: Int, rows: Int): FloatArray {
        val out = flow.copyOf()
        val xs = FloatArray(81)
        val ys = FloatArray(81)
        for (y in 0 until rows) for (x in 0 until columns) {
            val i = (y * columns + x) * 4
            fun collect(reach: Int): Int {
                var n = 0
                for (yy in max(0, y - reach)..min(rows - 1, y + reach)) for (xx in max(0, x - reach)..min(columns - 1, x + reach)) {
                    val j = (yy * columns + xx) * 4
                    if (flow[j + 3] > 0.5f) {
                        xs[n] = flow[j]
                        ys[n++] = flow[j + 1]
                    }
                }
                return n
            }
            if (flow[i + 3] > 0.5f) {
                val n = collect(1)
                if (n < 4) continue
                val agree = (0 until n).count { hypot(xs[it] - flow[i], ys[it] - flow[i + 1]) < 1 }
                val mx = median(xs, n)
                val my = median(ys, n)
                if (agree <= 2 && hypot(flow[i] - mx, flow[i + 1] - my) > 1.5f) {
                    out[i] = mx
                    out[i + 1] = my
                }
            } else {
                val n = listOf(1, 2, 4).firstNotNullOfOrNull { r -> collect(r).takeIf { it >= 2 } } ?: 0
                out[i] = median(xs, n)
                out[i + 1] = median(ys, n)
            }
        }
        return out
    }
}
