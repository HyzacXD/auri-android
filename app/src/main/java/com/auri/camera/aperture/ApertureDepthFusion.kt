package com.auri.camera.aperture

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A depth camera knows true distances but is coarse and short-ranged; the neural map has fine edges and unlimited
 * range but no scale. Fitting one to the other gives a metric map with the neural map's edges.
 */
object ApertureDepthFusion {
    /** Output units are dioptres / 1.2, so a 0.6 dioptre defocus gives full blur with the shared `fullAt` = 0.5. */
    const val DIOPTRES_PER_UNIT = 1.2f
    private const val GW = 64
    private const val GH = 48
    private const val N = GW * GH

    private class Fit(val scale: Float, val offset: Float, val quality: Float)

    /**
     * [neural]: raw model output. [measured]: disparity in 1/m, NaN or <= 0 where unknown. Both cover the same frame.
     * Returns null when they disagree (misaligned, too few returns), so callers fall back to neural only.
     */
    fun fuse(neural: ApertureDepthMap, measured: ApertureDepthMap): ApertureDepthMap? {
        var best: Fit? = null
        var bestD = FloatArray(0)
        val n = grid(neural)
        // Always try both ways up: a wrong one can still correlate. The nominal rotation wins unless the other is clearly better
        for (turns in intArrayOf(0, 2)) {
            val d = grid(measured.rotated(turns))
            for (i in d.indices) if (!(d[i].isFinite() && d[i] > 0.15f && d[i] < 12f)) d[i] = 0f
            val f = fit(n, d) ?: continue
            if (f.quality > (best?.quality ?: 0f) + (if (turns == 0) 0f else 0.15f)) {
                best = f
                bestD = d
            }
        }
        val b = best?.takeIf { it.quality >= 0.6f } ?: return null

        // Low-frequency correction toward the measured distances
        val res = FloatArray(N)
        val wgt = FloatArray(N)
        for (i in 0 until N) if (bestD[i] > 0) {
            val e = bestD[i] - (b.scale * n[i] + b.offset)
            wgt[i] = 1 / (1 + (e / 0.25f) * (e / 0.25f))
            res[i] = e.coerceIn(-0.5f, 0.5f) * wgt[i]
        }
        val kernel = Array(7) { j -> FloatArray(7) { i -> exp(-((i - 3) * (i - 3) + (j - 3) * (j - 3)) / 5f) } }
        val field = FloatArray(N)
        for (y in 0 until GH) for (x in 0 until GW) {
            var s = 0f
            var w = 0f
            for (j in max(0, y - 3)..min(GH - 1, y + 3)) for (i in max(0, x - 3)..min(GW - 1, x + 3)) {
                val g = kernel[j - y + 3][i - x + 3]
                s += res[j * GW + i] * g
                w += wgt[j * GW + i] * g
            }
            field[y * GW + x] = s / (w + 1.5f) // fades out where nothing was measured
        }
        val out = FloatArray(neural.values.size)
        for (y in 0 until neural.height) {
            val fy = ((y + 0.5f) / neural.height * GH - 0.5f).coerceIn(0f, GH - 1f)
            val y0 = fy.toInt()
            val y1 = min(GH - 1, y0 + 1)
            val ty = fy - y0
            for (x in 0 until neural.width) {
                val fx = ((x + 0.5f) / neural.width * GW - 0.5f).coerceIn(0f, GW - 1f)
                val x0 = fx.toInt()
                val x1 = min(GW - 1, x0 + 1)
                val tx = fx - x0
                val top = field[y0 * GW + x0] * (1 - tx) + field[y0 * GW + x1] * tx
                val bot = field[y1 * GW + x0] * (1 - tx) + field[y1 * GW + x1] * tx
                val i = y * neural.width + x
                val m = b.scale * neural.values[i] + b.offset + top * (1 - ty) + bot * ty
                out[i] = if (m.isFinite()) m.coerceIn(0f, 12f) / DIOPTRES_PER_UNIT else 0f
            }
        }
        return ApertureDepthMap(neural.width, neural.height, out)
    }

    private fun grid(m: ApertureDepthMap) = FloatArray(N) {
        val u = (it % GW + 0.5) / GW
        val v = (it / GW + 0.5) / GH
        m.values[(v * m.height).toInt() * m.width + (u * m.width).toInt()]
    }

    /** Robust line fit d = scale * n + offset; quality is the weighted correlation. */
    private fun fit(n: FloatArray, d: FloatArray): Fit? {
        val idx = d.indices.filter { d[it] > 0 && n[it].isFinite() }.toIntArray()
        if (idx.size <= d.size / 8) return null
        val sorted = FloatArray(idx.size) { d[idx[it]] }.apply { sort() }
        val spread = sorted[sorted.size * 19 / 20] - sorted[sorted.size / 20]
        // A flat wall has no relief to correlate; the measurement alone is then the better answer
        if (spread < 0.10f && idx.size > d.size * 3 / 4) return Fit(0f, sorted[sorted.size / 2], 1f)
        val w = FloatArray(idx.size) { 1f }
        var f = Fit(0f, 0f, 0f)
        repeat(10) {
            var sw = 0.0
            var sn = 0.0
            var sd = 0.0
            for (k in idx.indices) {
                sw += w[k]
                sn += w[k] * n[idx[k]]
                sd += w[k] * d[idx[k]]
            }
            val mn = sn / sw
            val md = sd / sw
            var nn = 0.0
            var nd = 0.0
            var dd = 0.0
            for (k in idx.indices) {
                val a = n[idx[k]] - mn
                val b = d[idx[k]] - md
                nn += w[k] * a * a
                nd += w[k] * a * b
                dd += w[k] * b * b
            }
            if (nn <= 1e-9 || dd <= 1e-9) return null
            val scale = nd / nn
            f = Fit(scale.toFloat(), (md - scale * mn).toFloat(), (nd / sqrt(nn * dd)).toFloat())
            val err = FloatArray(idx.size) { abs(d[idx[it]] - f.scale * n[idx[it]] - f.offset) }
            val sigma = max(0.02f, err.sortedArray()[err.size / 2] * 2)
            for (k in err.indices) w[k] = 1 / (1 + (err[k] / sigma) * (err[k] / sigma))
        }
        // Down-weighting must not hide a disagreement: most returns have to support the line
        val inliers = idx.count { abs(d[it] - f.scale * n[it] - f.offset) < max(0.12f, 0.15f * d[it]) }
        return f.takeIf { it.scale > 0 && inliers * 2 > idx.size }
    }
}
