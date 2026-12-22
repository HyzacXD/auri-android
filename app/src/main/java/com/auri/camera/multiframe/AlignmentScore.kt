package com.auri.camera.multiframe

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Photometric agreement of two aligned pictures:
 * - [unclampedMad]: edge-weighted error, for comparing candidate warps.
 * - [robustMad]: the same with capped outliers, so a moving subject does not reject a well aligned frame.
 * - [inliers], [edgeInliers], [edges]: shares of matching pixels, of matching edge pixels, and of edge pixels.
 */
class AlignmentScore(
    val unclampedMad: Float, val robustMad: Float, val inliers: Float, val edgeInliers: Float, val edges: Float
) {
    companion object {
        val NONE = AlignmentScore(Float.MAX_VALUE, Float.MAX_VALUE, 0f, 0f, 0f)

        /** Scores the central 80 % of two [w] x [h] ARGB pictures; transparent candidate pixels do not count. */
        fun of(ref: IntArray, cand: IntArray, w: Int, h: Int, inlierThreshold: Float): AlignmentScore {
            val x0 = w / 10
            val x1 = w - w / 10
            val y0 = h / 10
            val y1 = h - h / 10
            var raw = 0.0
            var clamped = 0.0
            var sumW = 0.0
            var valid = 0
            var inlier = 0
            var edge = 0
            var edgeInlier = 0
            val limit = inlierThreshold.toDouble()
            val cap = max(34.0, limit * 2.0)
            for (y in y0 until y1) for (x in x0 until x1) {
                val i = y * w + x
                val c = cand[i]
                if (c ushr 24 < 240) continue
                val r = ref[i]
                val green = r shr 8 and 255
                val grad = abs(green - (ref[y * w + min(w - 1, x + 1)] shr 8 and 255)) +
                    abs(green - (ref[min(h - 1, y + 1) * w + x] shr 8 and 255))
                val weight = 1.0 + min(60, grad) * 0.05
                val err = (abs((r shr 16 and 255) - (c shr 16 and 255)) + abs(green - (c shr 8 and 255)) * 2 +
                    abs((r and 255) - (c and 255))) * 0.25
                if (err <= limit) inlier++
                if (grad >= 16) {
                    edge++
                    if (err <= limit * 1.15) edgeInlier++
                }
                raw += err * weight
                clamped += min(err, cap) * weight
                sumW += weight
                valid++
            }
            if (valid <= max(1, (x1 - x0) * (y1 - y0)) / 2 || sumW <= 1.0) return NONE
            val inliers = inlier.toFloat() / valid
            return AlignmentScore(
                (raw / sumW).toFloat(), (clamped / sumW).toFloat(), inliers,
                if (edge > 0) edgeInlier.toFloat() / edge else inliers, edge.toFloat() / valid
            )
        }
    }
}

/**
 * Finds the last fraction of a pixel on a 1:1 crop from the middle: steps of 1, 0.5 and 0.25 px as on iOS, then least squares. (iOS
 * fits a parabola to the absolute error instead; that error has a sharp minimum, so the fit is up to 0.1 px off.)
 *
 * Both crops are smoothed first. Shifting by half a pixel averages neighbours and thereby removes noise, so on raw
 * pixels a noisy picture always seems to fit best half a pixel off.
 */
internal object SubPixelRefiner {
    /** Border of the crops beyond [size], enough for the largest shift. */
    const val MARGIN = 8

    /**
     * [ref] and [warped]: RGBA floats of size ([w] + 2 MARGIN) x ([h] + 2 MARGIN), encoded 0..1. Returns how far the
     * content of [warped] must move, in pixels.
     */
    fun refine(ref: FloatArray, warped: FloatArray, w: Int, h: Int): Pair<Double, Double> {
        val fw = w + 2 * MARGIN
        val fh = h + 2 * MARGIN
        val r = Array(3) { c -> Registrar.binomial(FloatArray(fw * fh) { ref[it * 4 + c] * 255f }, fw, fh) }
        val m = Array(3) { c -> Registrar.binomial(FloatArray(fw * fh) { warped[it * 4 + c] * 255f }, fw, fh) }
        val weight = FloatArray(fw * fh)
        for (y in MARGIN until fh - MARGIN) for (x in MARGIN until fw - MARGIN) {
            val i = (y * fw + x) * 4
            var g = 0f
            for (c in 0..2) g = max(g, (abs(ref[i + c] - ref[i + 4 + c]) + abs(ref[i + c] - ref[i + fw * 4 + c])) * 255f)
            weight[y * fw + x] = 1f + min(60f, g) * 0.08f
        }

        fun error(dx: Double, dy: Double): Double {
            val sx = -dx
            val sy = -dy
            val ix = floor(sx).toInt()
            val iy = floor(sy).toInt()
            val fx = (sx - ix).toFloat()
            val fy = (sy - iy).toFloat()
            var sum = 0.0
            var sumW = 0.0
            var valid = 0
            for (y in MARGIN until fh - MARGIN) for (x in MARGIN until fw - MARGIN) {
                val i = y * fw + x
                val j = i + iy * fw + ix
                if (warped[j * 4 + 3] < 0.96f || warped[(j + fw + 1) * 4 + 3] < 0.96f) continue
                var e = 0f
                for (c in 0..2) {
                    val v = m[c]
                    val a = v[j] + (v[j + 1] - v[j]) * fx
                    val b = v[j + fw] + (v[j + fw + 1] - v[j + fw]) * fx
                    e += abs(r[c][i] - (a + (b - a) * fy)) * (if (c == 1) 2f else 1f)
                }
                sum += (e * 0.25f * weight[i]).toDouble()
                sumW += weight[i]
                valid++
            }
            return if (valid > w * h / 2) sum / sumW else Double.POSITIVE_INFINITY
        }

        var bx = 0.0
        var by = 0.0
        var best = error(0.0, 0.0)
        if (!best.isFinite()) return 0.0 to 0.0
        for (step in doubleArrayOf(1.0, 0.5, 0.25)) {
            for (round in 0 until 3) {
                var improved = false
                for ((ox, oy) in DIRECTIONS) {
                    val e = error(bx + ox * step, by + oy * step)
                    if (e + 0.03 < best) {
                        best = e
                        bx += ox * step
                        by += oy * step
                        improved = true
                    }
                }
                if (!improved) break
            }
        }
        repeat(4) {
            val (sx, sy) = leastSquares(r, m, warped, bx, by, fw, fh)
            // Never further than the neighbours that the search already ruled out
            bx += sx.coerceIn(-0.15, 0.15)
            by += sy.coerceIn(-0.15, 0.15)
        }
        return bx to by
    }

    /** One robust Gauss-Newton step for the shift at ([dx], [dy]). */
    private fun leastSquares(
        r: Array<FloatArray>, m: Array<FloatArray>, warped: FloatArray, dx: Double, dy: Double, fw: Int, fh: Int
    ): Pair<Double, Double> {
        val ix = floor(-dx).toInt()
        val iy = floor(-dy).toInt()
        val fx = (-dx - ix).toFloat()
        val fy = (-dy - iy).toFloat()
        var xx = 0.0
        var xy = 0.0
        var yy = 0.0
        var xe = 0.0
        var ye = 0.0
        for (y in MARGIN until fh - MARGIN) for (x in MARGIN until fw - MARGIN) {
            val i = y * fw + x
            val j = i + iy * fw + ix
            if (warped[j * 4 + 3] < 0.96f || warped[(j + fw + 1) * 4 + 3] < 0.96f) continue
            for (c in 0..2) {
                val v = m[c]
                val a = v[j] + (v[j + 1] - v[j]) * fx
                val b = v[j + fw] + (v[j + fw + 1] - v[j + fw]) * fx
                val e = a + (b - a) * fy - r[c][i]
                val gx = 0.5f * (r[c][i + 1] - r[c][i - 1])
                val gy = 0.5f * (r[c][i + fw] - r[c][i - fw])
                val k = e / 12f
                val w = 1f / ((1f + k * k) * (1f + k * k))
                xx += (w * gx * gx).toDouble()
                xy += (w * gx * gy).toDouble()
                yy += (w * gy * gy).toDouble()
                xe += (w * gx * e).toDouble()
                ye += (w * gy * e).toDouble()
            }
        }
        val det = xx * yy - xy * xy
        // Detail in one direction only: leave the other alone
        if (det <= 1e-3 * (xx + yy) * (xx + yy)) return 0.0 to 0.0
        return (yy * xe - xy * ye) / det to (xx * ye - xy * xe) / det
    }

    private val DIRECTIONS = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)
}
