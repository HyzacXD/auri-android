package com.auri.camera.multiframe

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The shift between two pictures from all of their pixels at once. Coarse, but it still works where noise hides every
 * single detail and [Registrar] finds no points: over a whole picture the noise averages out.
 */
internal object CoarseShift {
    /** Long side in pixels at which every shift is tried. */
    private const val EDGE = 90

    /**
     * Place in [b] of a pixel of [a], in pixels; at most [maxFraction] of the long side. Both have the same size and
     * exposure and should be small, with noise averaged down.
     */
    fun find(a: GrayImage, b: GrayImage, maxFraction: Double): Pair<Int, Int> {
        val levels = ArrayList<Pair<GrayImage, GrayImage>>()
        levels += a to b
        while (max(levels.last().first.width, levels.last().first.height) > EDGE * 3 / 2) levels += levels.last().let { halved(it.first) to halved(it.second) }
        var x = 0
        var y = 0
        for ((i, level) in levels.withIndex().reversed()) {
            val (p, q) = level
            val first = i == levels.lastIndex
            val limit = max(1, (max(p.width, p.height) * maxFraction).roundToInt())
            val reach = if (first) limit else 2
            if (!first) {
                x *= 2
                y *= 2
            }
            var best = Float.MAX_VALUE
            var found = x to y
            for (dy in y - reach..y + reach) for (dx in x - reach..x + reach) {
                if (abs(dx) > limit || abs(dy) > limit) continue
                val d = difference(p, q, dx, dy)
                if (d < best) {
                    best = d
                    found = dx to dy
                }
            }
            x = found.first
            y = found.second
        }
        return x to y
    }

    /** Variance of the difference over the common area: a brightness offset does not count. */
    private fun difference(a: GrayImage, b: GrayImage, dx: Int, dy: Int): Float {
        val x0 = max(0, -dx)
        val x1 = min(a.width, a.width - dx)
        val y0 = max(0, -dy)
        val y1 = min(a.height, a.height - dy)
        val n = (x1 - x0) * (y1 - y0)
        if (x1 - x0 < a.width / 2 || y1 - y0 < a.height / 2) return Float.MAX_VALUE
        var sum = 0.0
        var squares = 0.0
        for (y in y0 until y1) {
            var i = y * a.width + x0
            var j = (y + dy) * a.width + x0 + dx
            for (x in x0 until x1) {
                val d = a.data[i++] - b.data[j++]
                sum += d
                squares += d * d
            }
        }
        return (squares / n - (sum / n) * (sum / n)).toFloat()
    }

    private fun halved(p: GrayImage): GrayImage {
        val w = p.width / 2
        val h = p.height / 2
        return GrayImage(w, h, FloatArray(w * h) { i ->
            val k = i / w * 2 * p.width + i % w * 2
            (p.data[k] + p.data[k + 1] + p.data[k + p.width] + p.data[k + p.width + 1]) / 4
        })
    }
}
