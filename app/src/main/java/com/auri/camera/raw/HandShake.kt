package com.auri.camera.raw

import com.auri.camera.multiframe.SRMatrix
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * How one RAW frame of a burst lies on another: the shift of each tile, smooth over the whole picture.
 *
 * Tiles on their own cannot be trusted: plain ones have nothing to hold on to, and on stripes or tiles of a floor one
 * period further looks the same. But hand shake moves everything together, so each tile only refines the transform of the
 * whole frame, and a smooth surface through those refinements is what counts. It follows turns, the slight bend of a
 * rolling shutter and the lens; things that move by themselves do not pull it along.
 */
internal class HandShake(val columns: Int, val rows: Int, /** x and y of each tile, in quads of 2x2 pixels. */ val shifts: FloatArray) {
    init {
        require(shifts.size == columns * rows * 2)
    }

    /** Four values per tile, as the shaders read them. */
    fun texels(): FloatArray = FloatArray(columns * rows * 4) { if (it and 3 < 2) shifts[(it shr 2) * 2 + (it and 3)] else 0f }

    /** Rows of the moving frame that rows [of] the first one need, in pixels; `null` when they lie outside. */
    fun movingRows(of: IntRange, height: Int, margin: Int): IntRange? {
        val size = 2f * RawHdrMerger.TILE_STEP_QUAD
        val a = floor((of.first + 0.5f) / size - 0.5f).toInt().coerceIn(0, rows - 1)
        val b = (floor((of.last + 0.5f) / size - 0.5f).toInt() + 1).coerceIn(0, rows - 1)
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        for (i in a * columns until (b + 1) * columns) {
            lo = min(lo, shifts[i * 2 + 1] * 2)
            hi = max(hi, shifts[i * 2 + 1] * 2)
        }
        if (!lo.isFinite() || !hi.isFinite()) return null
        val first = max(0, floor(of.first + lo).toInt() - margin)
        val end = min(height, floor(of.last + hi).toInt() + margin + 2)
        return if (first < end) first until end else null
    }

    /**
     * The surface through [refined], the tiles' own shifts that started at this one: `(x, y, error, 1 if the tile has
     * detail)` each. Without enough tiles with detail this stays as it is.
     */
    fun smoothed(refined: FloatArray): HandShake {
        require(refined.size == columns * rows * 4)
        val tiles = (0 until columns * rows).filter { refined[it * 4 + 3] > 0.5f && refined[it * 4].isFinite() && refined[it * 4 + 1].isFinite() }
        if (tiles.size < 12) return this
        val dx = DoubleArray(tiles.size) { (refined[tiles[it] * 4] - shifts[tiles[it] * 2]).toDouble() }
        val dy = DoubleArray(tiles.size) { (refined[tiles[it] * 4 + 1] - shifts[tiles[it] * 2 + 1]).toDouble() }
        val terms = if (tiles.size >= 200) 6 else 3
        val basis = Array(tiles.size) { basis(tiles[it], terms) }
        val mx = median(dx)
        val my = median(dy)
        val w = DoubleArray(tiles.size) { if (max(abs(dx[it] - mx), abs(dy[it] - my)) < 1.5) 1.0 else 0.0 }
        var cx = DoubleArray(terms).also { it[0] = mx }
        var cy = DoubleArray(terms).also { it[0] = my }
        val r = DoubleArray(tiles.size)
        repeat(8) {
            cx = solve(basis, dx, w) ?: return@repeat
            cy = solve(basis, dy, w) ?: return@repeat
            for (i in r.indices) r[i] = hypot(dx[i] - dot(cx, basis[i]), dy[i] - dot(cy, basis[i]))
            val spread = max(0.015, 1.48 * median(r))
            for (i in w.indices) w[i] = (1 / (1 + (r[i] / (2 * spread)) * (r[i] / (2 * spread)))).let { it * it }
        }
        return HandShake(columns, rows, FloatArray(shifts.size) {
            shifts[it] + dot(if (it and 1 == 0) cx else cy, basis(it / 2, terms)).toFloat()
        })
    }

    private fun basis(tile: Int, terms: Int): DoubleArray {
        val u = (tile % columns + 0.5) / columns * 2 - 1
        val v = (tile / columns + 0.5) / rows * 2 - 1
        return if (terms == 3) doubleArrayOf(1.0, u, v) else doubleArrayOf(1.0, u, v, u * v, u * u, v * v)
    }

    companion object {
        /** From the transform of the whole frame, in quads. */
        fun of(map: SRMatrix, columns: Int, rows: Int): HandShake {
            val out = FloatArray(columns * rows * 2)
            for (r in 0 until rows) for (c in 0 until columns) {
                val x = (c + 0.5) * RawHdrMerger.TILE_STEP_QUAD - 0.5
                val y = (r + 0.5) * RawHdrMerger.TILE_STEP_QUAD - 0.5
                out[(r * columns + c) * 2] = (map.x(x, y) - x).toFloat()
                out[(r * columns + c) * 2 + 1] = (map.y(x, y) - y).toFloat()
            }
            return HandShake(columns, rows, out)
        }

        private fun dot(a: DoubleArray, b: DoubleArray): Double {
            var s = 0.0
            for (i in a.indices) s += a[i] * b[i]
            return s
        }

        private fun median(v: DoubleArray): Double = v.sortedArray()[v.size / 2]

        /** Weighted least squares. The bends are held back a little, for pictures with detail in one corner only. */
        private fun solve(basis: Array<DoubleArray>, values: DoubleArray, weights: DoubleArray): DoubleArray? {
            val n = basis[0].size
            val a = Array(n) { DoubleArray(n + 1) }
            var total = 0.0
            for (i in basis.indices) {
                val b = basis[i]
                val w = weights[i]
                total += w
                for (r in 0 until n) {
                    for (c in 0 until n) a[r][c] += w * b[r] * b[c]
                    a[r][n] += w * b[r] * values[i]
                }
            }
            if (total < 4) return null
            for (k in 0 until n) a[k][k] += total * if (k >= 3) 2e-3 else 1e-6
            for (k in 0 until n) {
                val p = (k until n).maxBy { abs(a[it][k]) }
                if (abs(a[p][k]) < 1e-12) return null
                a[k] = a[p].also { a[p] = a[k] }
                for (r in 0 until n) if (r != k) {
                    val f = a[r][k] / a[k][k]
                    for (c in k..n) a[r][c] -= f * a[k][c]
                }
            }
            return DoubleArray(n) { a[it][n] / a[it][it] }.takeIf { it.all(Double::isFinite) }
        }
    }
}
