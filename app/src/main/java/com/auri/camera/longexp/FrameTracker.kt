package com.auri.camera.longexp

import com.auri.camera.multiframe.GrayImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Follows the first frame of a long exposure through the next ones, fast enough for every frame of the viewfinder. A
 * grid of patches is found again near its last place (Lucas-Kanade), and the movement most of them agree on, with
 * rotation and shear, is that of the phone. Patches on cars, water and people disagree and are ignored.
 */
internal class FrameTracker(private val first: GrayImage) {
    private class Patch(val x: Int, val y: Int, val gx: FloatArray, val gy: FloatArray, val v: FloatArray, val a: Double, val b: Double, val c: Double, val contrast: Double)

    val width get() = first.width
    val height get() = first.height
    private val patches = ArrayList<Patch>()

    /** [other] with the brightness and contrast of the first frame, for a picture that was exposed differently. */
    fun asBrightAs(other: GrayImage): GrayImage {
        fun spread(v: FloatArray, mean: Double) = sqrt(v.sumOf { (it - mean) * (it - mean) } / v.size)
        val a = first.data.average()
        val b = other.data.average()
        val k = (spread(first.data, a) / max(1e-4, spread(other.data, b))).coerceIn(0.25, 4.0)
        return GrayImage(other.width, other.height, FloatArray(other.data.size) { ((other.data[it] - b) * k + a).toFloat() })
    }

    init {
        val w = first.width
        val h = first.height
        val columns = if (w >= h) LONG else SHORT
        val rows = if (w >= h) SHORT else LONG
        for (r in 0 until rows) for (c in 0 until columns) patch(((c + .5) * w / columns).roundToInt(), ((r + .5) * h / rows).roundToInt())?.let { patches += it }
    }

    /** `null` where there is nothing to hold on to, such as sky, or an edge that could slide along itself. */
    private fun patch(cx: Int, cy: Int): Patch? {
        if (cx - R < 1 || cy - R < 1 || cx + R > first.width - 2 || cy + R > first.height - 2) return null
        val gx = FloatArray(N * N)
        val gy = FloatArray(N * N)
        val v = FloatArray(N * N)
        var a = 0.0
        var b = 0.0
        var c = 0.0
        val p = first.data
        val w = first.width
        for (j in 0 until N) for (i in 0 until N) {
            val at = (cy - R + j) * w + cx - R + i
            val k = j * N + i
            v[k] = p[at]
            gx[k] = (p[at + 1] - p[at - 1]) / 2
            gy[k] = (p[at + w] - p[at - w]) / 2
            a += gx[k] * gx[k]
            b += gx[k] * gy[k]
            c += gy[k] * gy[k]
        }
        val least = (a + c) / 2 - sqrt((a - c) * (a - c) / 4 + b * b)
        if (least < LEAST_DETAIL * N * N) return null
        val mean = v.average()
        return Patch(cx, cy, gx, gy, v, a, b, c, sqrt(v.sumOf { (it - mean) * (it - mean) } / v.size))
    }

    /** Place in [moving] of each pixel of the first frame, searched near [start]; `null` when too few patches agree. */
    fun find(moving: GrayImage, start: SRMatrix): SRMatrix? = look(moving, start)?.map

    /** [map] as for [find]; [apart]: how far those of the [patches] that move by themselves are from where they should be. */
    class Look(val map: SRMatrix, val patches: Int, val apart: List<Double>)

    fun look(moving: GrayImage, start: SRMatrix): Look? {
        if (moving.width != first.width || moving.height != first.height || patches.size < LEAST_PATCHES) return null
        val found = patches.mapNotNull { p -> follow(p, moving, start) }
        if (found.size < max(LEAST_PATCHES, (patches.size * AGREE).toInt())) return null
        // Averaging would let water in the lower half tilt the whole picture, so the movement with the most followers wins
        var map = agreed(found)
        repeat(3) {
            val near = found.filter { off(map, it) < CLOSE * 1.3 }
            if (near.size < LEAST_PATCHES) return null
            map = affine(near) ?: return null
        }
        val held = found.count { off(map, it) < NEAR }
        if (held < max(LEAST_PATCHES.toDouble(), patches.size * AGREE) || !isSmall(map)) return null
        return Look(map, patches.size, found.map { off(map, it) }.filter { it > NEAR })
    }

    /** Patches that follow [map], the closer the more: those of a still thing agree to a tenth of a pixel. */
    private fun agreement(map: SRMatrix, found: List<DoubleArray>) = found.sumOf { p -> (off(map, p) / CLOSE).let { max(0.0, 1 - it * it) } }

    /** Tries the movements of many sets of three patches, and the shift most of them share. */
    private fun agreed(found: List<DoubleArray>): SRMatrix {
        val mx = found.map { it[2] - it[0] }.sorted()[found.size / 2]
        val my = found.map { it[3] - it[1] }.sorted()[found.size / 2]
        var best = SRMatrix.translation(mx, my)
        var most = agreement(best, found)
        val random = Random(found.size)
        repeat(150) {
            val (a, b, c) = List(3) { found[random.nextInt(found.size)] }
            val map = through(a, b, c) ?: return@repeat
            val followers = agreement(map, found)
            if (followers > most && isSmall(map)) {
                most = followers
                best = map
            }
        }
        return best
    }

    /** The affine movement of three patches, unless they lie too close together to tell. */
    private fun through(a: DoubleArray, b: DoubleArray, c: DoubleArray): SRMatrix? {
        val x1 = b[0] - a[0]
        val y1 = b[1] - a[1]
        val x2 = c[0] - a[0]
        val y2 = c[1] - a[1]
        val det = x1 * y2 - x2 * y1
        if (abs(det) < first.width * first.height * 0.04) return null
        fun row(k: Int): DoubleArray {
            val u1 = b[k] - a[k]
            val u2 = c[k] - a[k]
            val p = (u1 * y2 - u2 * y1) / det
            val q = (u2 * x1 - u1 * x2) / det
            return doubleArrayOf(p, q, a[k] - p * a[0] - q * a[1])
        }
        return SRMatrix(row(2) + row(3) + doubleArrayOf(0.0, 0.0, 1.0))
    }

    private fun off(map: SRMatrix, p: DoubleArray) = hypot(map.x(p[0], p[1]) - p[2], map.y(p[0], p[1]) - p[3])

    private fun isSmall(map: SRMatrix) =
        abs(map.m[0] - 1) < .05 && abs(map.m[4] - 1) < .05 && abs(map.m[1]) < .1 && abs(map.m[3]) < .1 &&
            map.maxCornerShift(first.width, first.height) < max(first.width, first.height) * .12

    /** x, y in the first frame and in [moving], or `null` when the patch is not there. */
    private fun follow(p: Patch, moving: GrayImage, start: SRMatrix): DoubleArray? {
        val x0 = start.x(p.x.toDouble(), p.y.toDouble())
        val y0 = start.y(p.x.toDouble(), p.y.toDouble())
        var x = x0
        var y = y0
        val m = start.m
        val seen = FloatArray(N * N)
        var rest = Double.MAX_VALUE
        for (step in 0 until 8) {
            if (x < R + 2 || y < R + 2 || x > moving.width - R - 3 || y > moving.height - R - 3) return null
            var sum = 0.0
            for (j in -R..R) for (i in -R..R) {
                val k = (j + R) * N + i + R
                seen[k] = moving.at(x + m[0] * i + m[1] * j, y + m[3] * i + m[4] * j)
                sum += seen[k] - p.v[k]
            }
            val mean = (sum / seen.size).toFloat()
            var dx = 0.0
            var dy = 0.0
            var e = 0.0
            for (k in seen.indices) {
                val d = p.v[k] - seen[k] + mean
                dx += d * p.gx[k]
                dy += d * p.gy[k]
                e += d * d
            }
            rest = sqrt(e / seen.size)
            val det = p.a * p.c - p.b * p.b
            val sx = (p.c * dx - p.b * dy) / det
            val sy = (p.a * dy - p.b * dx) / det
            x += sx
            y += sy
            if (hypot(x - x0, y - y0) > REACH) return null
            if (hypot(sx, sy) < 0.01) break
        }
        return if (rest < max(0.012, p.contrast * 0.6)) doubleArrayOf(p.x.toDouble(), p.y.toDouble(), x, y) else null
    }

    private fun GrayImage.at(x: Double, y: Double): Float {
        val i = floor(x).toInt().coerceIn(0, width - 2)
        val j = floor(y).toInt().coerceIn(0, height - 2)
        val fx = (x - i).toFloat()
        val fy = (y - j).toFloat()
        val k = j * width + i
        return (data[k] * (1 - fx) + data[k + 1] * fx) * (1 - fy) + (data[k + width] * (1 - fx) + data[k + width + 1] * fx) * fy
    }

    /** Least squares; only a shift when the patches lie too close to a line to tell more. */
    private fun affine(p: List<DoubleArray>): SRMatrix? {
        val n = p.size
        val cx = p.sumOf { it[0] } / n
        val cy = p.sumOf { it[1] } / n
        val tx = p.sumOf { it[2] } / n
        val ty = p.sumOf { it[3] } / n
        var a = 0.0
        var b = 0.0
        var c = 0.0
        val s = DoubleArray(4)
        for (q in p) {
            val x = q[0] - cx
            val y = q[1] - cy
            a += x * x
            b += x * y
            c += y * y
            s[0] += x * (q[2] - tx)
            s[1] += y * (q[2] - tx)
            s[2] += x * (q[3] - ty)
            s[3] += y * (q[3] - ty)
        }
        val spread = (a + c) / 2 - sqrt((a - c) * (a - c) / 4 + b * b)
        if (n < 8 || spread / n < min(first.width, first.height).let { it * .12 * it * .12 }) return SRMatrix.translation(tx - cx, ty - cy)
        val det = a * c - b * b
        val m0 = (c * s[0] - b * s[1]) / det
        val m1 = (a * s[1] - b * s[0]) / det
        val m3 = (c * s[2] - b * s[3]) / det
        val m4 = (a * s[3] - b * s[2]) / det
        val out = doubleArrayOf(m0, m1, tx - m0 * cx - m1 * cy, m3, m4, ty - m3 * cx - m4 * cy, 0.0, 0.0, 1.0)
        return SRMatrix(out).takeIf { out.all(Double::isFinite) }
    }

    companion object {
        /** The long side of the pictures this is made for. */
        const val EDGE = 512.0
        private const val LONG = 10
        private const val SHORT = 8
        private const val R = 11
        private const val N = 2 * R + 1
        private const val REACH = 9.0
        private const val NEAR = 0.6
        private const val CLOSE = 0.3
        private const val LEAST_PATCHES = 6
        private const val AGREE = 0.4
        private const val LEAST_DETAIL = 2e-5
    }
}
