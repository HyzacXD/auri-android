package com.auri.camera.raw

import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * How much noise a RAW burst has, measured on the burst itself: two frames of the same thing differ by their noise and nothing else.
 *
 * Phones describe their noise too ([RawMeta.noiseProfile]), but not always truly. A vivo X300 Pro promises half the noise it has, and in
 * the dark a tenth. A merge that believes it takes noise for movement and throws most frames away.
 */
internal object BurstNoise {
    /** Tiles of one colour below which nothing is measured. */
    private const val LEAST_TILES = 48
    private const val CALM = 0.3f

    /** For bursts that cannot be measured: the phone's numbers with a reserve. Order as in [RawHdrMerger.shiftedNoiseProfile]. */
    fun promised(frame: RawFrame): FloatArray {
        val told = RawHdrMerger.shiftedNoiseProfile(frame.meta.effectiveNoiseProfile(), frame.activeArray.left, frame.activeArray.top)
        return FloatArray(told.size) { told[it] * 1.5f }
    }

    /** Whether the noise of both follows the same numbers. */
    fun comparable(a: RawFrame, b: RawFrame) = abs(a.meta.iso - b.meta.iso) <= 0.03f * max(a.meta.iso, b.meta.iso)

    /**
     * `[S0, O0, S1, O1, ...]` for the planes in their order, or `null` where the picture gives no answer. [flow]: shift of each tile in
     * quads; [exposure]: factor that gives [alt] the brightness of [ref].
     */
    fun measure(gpu: Gpu, ref: GpuImage, alt: GpuImage, flow: GpuImage, exposure: Float): FloatArray? {
        val out = ArrayList<GpuImage>()
        try {
            repeat(3) { out += gpu.image(flow.width, flow.height, Fmt.RGBA32F, linear = true) }
            gpu.dispatch("raw_noise_stats.comp", out, listOf(ref, alt, flow)) { float("uEvScale", exposure) }
            gpu.barrier()
            return fit(gpu.downloadFloats(out[0]), gpu.downloadFloats(out[1]), gpu.downloadFloats(out[2]), exposure)
        } finally {
            out.forEach { it.close() }
        }
    }

    /** Four values a tile, one for each plane: brightness, variance of the difference (negative: no use), variance of the frame itself. */
    fun fit(mean: FloatArray, difference: FloatArray, own: FloatArray, exposure: Float): FloatArray? {
        val profile = FloatArray(8)
        for (plane in 0..3) {
            val tiles = (plane until mean.size step 4).filter { difference[it] >= 0 }.sortedBy { mean[it] }
            if (tiles.size < LEAST_TILES) return null
            val groups = min(12, tiles.size / 24)
            val light = DoubleArray(groups)
            val noise = DoubleArray(groups)
            // Variance of the difference = S * light * (1 + e) + O * (1 + e * e)
            val both = 1 + exposure * exposure
            for (g in 0 until groups) {
                val part = tiles.subList(tiles.size * g / groups, tiles.size * (g + 1) / groups)
                light[g] = max(0f, mean[part[part.size / 2]]) * (1.0 + exposure) / both
                // Calm tiles hold noise and nothing else, even when much of the picture moves. Where everything moved, the frame's own
                // roughness is the limit. The factors lead from the quantile of so many samples back to their mean.
                val apart = calm(part, difference) * 1.05 / both
                noise[g] = max(1e-9, min(apart, calm(part, own) * 1.10 * max(1.0, (1.0 + exposure) / both)))
            }
            val (s, o) = line(light, noise)
            profile[plane * 2] = s.toFloat()
            profile[plane * 2 + 1] = o.toFloat()
        }
        return profile
    }

    private fun calm(tiles: List<Int>, v: FloatArray): Float {
        val sorted = FloatArray(tiles.size) { v[tiles[it]] }
        sorted.sort()
        return sorted[((sorted.size - 1) * CALM).toInt()]
    }

    /** `y = s * x + o`, neither below 0, by relative error. What lies above the line is texture and counts little. */
    private fun line(x: DoubleArray, y: DoubleArray): Pair<Double, Double> {
        var s = 0.0
        var o = 0.0
        val weight = DoubleArray(x.size) { 1 / y[it] }
        repeat(6) {
            var ww = 0.0
            var wx = 0.0
            var wxx = 0.0
            var wy = 0.0
            var wxy = 0.0
            for (i in x.indices) {
                val w = weight[i] * weight[i]
                ww += w
                wx += w * x[i]
                wxx += w * x[i] * x[i]
                wy += w * y[i]
                wxy += w * x[i] * y[i]
            }
            val det = ww * wxx - wx * wx
            // All tiles equally bright: any split between the two explains them
            s = if (det > 1e-6 * ww * wxx) (ww * wxy - wx * wy) / det else 0.0
            o = (wy - s * wx) / ww
            if (s < 0) {
                s = 0.0
                o = wy / ww
            } else if (o < 0) {
                o = 0.0
                s = wxy / wxx
            }
            for (i in x.indices) {
                val line = max(1e-12, s * x[i] + o)
                val above = y[i] / line
                weight[i] = (if (above > 1) 1 / max(1.0, (above - 1) * 8) else 1.0) / line
            }
        }
        return s to o
    }
}
