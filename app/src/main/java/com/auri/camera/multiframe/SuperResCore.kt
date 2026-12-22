package com.auri.camera.multiframe

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Row-major 3x3 projective transform in double precision (float loses sub-pixel accuracy while chaining at 4000 px).
 * Everywhere in this package pixels are counted from the top left with their centres at whole numbers.
 */
class SRMatrix(val m: DoubleArray) {
    init {
        require(m.size == 9)
    }

    operator fun times(b: SRMatrix): SRMatrix {
        val out = DoubleArray(9)
        for (r in 0..2) for (c in 0..2) for (k in 0..2) out[r * 3 + c] += m[r * 3 + k] * b.m[k * 3 + c]
        return SRMatrix(out)
    }

    val inverse: SRMatrix?
        get() {
            val (a, b, c, d, e) = m
            val f = m[5]
            val g = m[6]
            val h = m[7]
            val i = m[8]
            val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
            if (!det.isFinite() || abs(det) <= 1e-12) return null
            val adj = doubleArrayOf(
                e * i - f * h, c * h - b * i, b * f - c * e,
                f * g - d * i, a * i - c * g, c * d - a * f,
                d * h - e * g, b * g - a * h, a * e - b * d
            )
            return SRMatrix(DoubleArray(9) { adj[it] / det })
        }

    /** The same mapping with the last element 1, or `null` when that is impossible. */
    fun normalized(): SRMatrix? {
        if (abs(m[8]) <= 1e-9) return null
        val out = SRMatrix(DoubleArray(9) { m[it] / m[8] })
        return out.takeIf { it.m.all(Double::isFinite) }
    }

    fun x(px: Double, py: Double): Double = (m[0] * px + m[1] * py + m[2]) / (m[6] * px + m[7] * py + m[8])
    fun y(px: Double, py: Double): Double = (m[3] * px + m[4] * py + m[5]) / (m[6] * px + m[7] * py + m[8])

    fun toFloats(): FloatArray = FloatArray(9) { m[it].toFloat() }

    /** Largest distance a corner of a [width] x [height] picture moves. */
    fun maxCornerShift(width: Int, height: Int): Double {
        var worst = 0.0
        for (cx in doubleArrayOf(0.0, width - 1.0)) for (cy in doubleArrayOf(0.0, height - 1.0)) {
            val d = hypot(x(cx, cy) - cx, y(cx, cy) - cy)
            worst = if (d.isFinite()) max(worst, d) else return Double.POSITIVE_INFINITY
        }
        return worst
    }

    override fun equals(other: Any?): Boolean = other is SRMatrix && m.contentEquals(other.m)
    override fun hashCode(): Int = m.contentHashCode()
    override fun toString(): String = m.joinToString(prefix = "SRMatrix(", postfix = ")")

    companion object {
        val IDENTITY = SRMatrix(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        fun translation(x: Double, y: Double) = SRMatrix(doubleArrayOf(1.0, 0.0, x, 0.0, 1.0, y, 0.0, 0.0, 1.0))

        /** Pixel positions of a picture enlarged by [s]; centres lie at whole numbers, so it is not a plain factor. */
        fun pixelScale(sx: Double, sy: Double = sx) =
            SRMatrix(doubleArrayOf(sx, 0.0, 0.5 * sx - 0.5, 0.0, sy, 0.5 * sy - 0.5, 0.0, 0.0, 1.0))
    }
}

/** Strip geometry of the 2x shift-and-add (`SuperResGeometry` in `SuperResCore.swift`). */
object SuperResGeometry {
    /** Anchor rows read for output rows `[y0, y1)`, including the neighbours needed for interpolation. */
    fun anchorRows(y0: Int, y1: Int, height: Int): IntRange {
        val a = floor(y0 * 0.5 - 0.25).toInt()
        val b = floor((y1 - 1) * 0.5 - 0.25).toInt() + 2
        return max(0, a) until min(height, b)
    }

    /**
     * Moving-frame rows covering [anchorRows]; `null` when that part of the frame lies outside the picture.
     * A projective map takes its extremes over a rectangle at the corners.
     */
    fun movingRows(h: SRMatrix, anchorRows: IntRange, width: Int, height: Int, margin: Int = 4): IntRange? {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (x in doubleArrayOf(0.0, width - 1.0)) for (y in intArrayOf(anchorRows.first - 1, anchorRows.last + 1)) {
            val v = h.y(x, y.toDouble())
            if (!v.isFinite()) return null
            lo = min(lo, v)
            hi = max(hi, v)
        }
        val a = max(0, floor(max(-1e6, lo)).toInt() - margin)
        val b = min(height, ceil(min(1e6, hi)).toInt() + margin + 1)
        return if (a < b) a until b else null
    }
}
