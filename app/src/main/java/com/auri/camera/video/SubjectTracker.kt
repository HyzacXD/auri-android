package com.auri.camera.video

import com.auri.camera.multiframe.GrayImage
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A place in the upright picture; everything 0..1 of its width and height. */
data class SubjectBox(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun contains(px: Float, py: Float) = px in x - width / 2..x + width / 2 && py in y - height / 2..y + height / 2
}

/**
 * Follows a subject through small grey pictures with a correlation filter (Bolme et al., "Visual Object Tracking using
 * Adaptive Correlation Filters"), which learns how the subject changes and knows when it has lost it. Not for several
 * threads at once.
 */
internal class SubjectTracker(first: GrayImage, start: SubjectBox) {
    private var x = start.x * first.width.toDouble()
    private var y = start.y * first.height.toDouble()
    private var w = max(12.0, start.width.toDouble() * first.width)
    private var h = max(12.0, start.height.toDouble() * first.height)
    private val aRe = DoubleArray(N * N)
    private val aIm = DoubleArray(N * N)
    private val b = DoubleArray(N * N)
    private var misses = 0

    /** Seconds would depend on the frame rate; a subject out of sight for this many frames is given up. */
    val isLost get() = misses > PATIENCE
    val isSure get() = misses == 0

    init {
        for (scale in listOf(1.0, 0.93, 1.07)) for (turn in listOf(0.0, -0.06, 0.06)) learn(first, 1.0 / 9, x, y, scale, turn)
    }

    fun box(p: GrayImage) = SubjectBox((x / p.width).toFloat(), (y / p.height).toFloat(), (w / p.width).toFloat(), (h / p.height).toFloat())

    /** Puts the frame around [to], which something surer than this has found, and learns it there. */
    fun correct(p: GrayImage, to: SubjectBox) {
        x = to.x.toDouble() * p.width
        y = to.y.toDouble() * p.height
        w = max(12.0, to.width.toDouble() * p.width)
        h = max(12.0, to.height.toDouble() * p.height)
        misses = 0
        for (i in b.indices) {
            aRe[i] = 0.0
            aIm[i] = 0.0
            b[i] = 0.0
        }
        for (scale in listOf(1.0, 0.95, 1.05)) learn(p, 1.0 / 3, x, y, scale, 0.0)
    }

    fun next(p: GrayImage): SubjectBox {
        var best = Hit(x, y, 1.0, -1.0)
        // Where it was; while it is out of sight also around that place
        val away = if (misses == 0) 0 else 1
        for (gy in -away..away) for (gx in -away..away) {
            for (scale in if (misses == 0) SCALES else ONE) {
                val hit = look(p, x + gx * w * 0.8, y + gy * h * 0.8, scale)
                if (hit.sure * (if (scale == 1.0) 1.0 else 0.97) > best.sure) best = hit
            }
        }
        if (best.sure < LEAST) {
            misses++
            return box(p)
        }
        // After a gap something merely similar must not count
        if (misses > 0 && best.sure < LEAST * 1.35) {
            misses++
            return box(p)
        }
        misses = 0
        x = best.x.coerceIn(0.0, p.width - 1.0)
        y = best.y.coerceIn(0.0, p.height - 1.0)
        val grow = 1 + (best.scale - 1) * 0.5
        if (min(w, h) * grow > 10 && w * grow < p.width * 0.9 && h * grow < p.height * 0.9) {
            w *= grow
            h *= grow
        }
        learn(p, RATE, x, y, 1.0, 0.0)
        return box(p)
    }

    private class Hit(val x: Double, val y: Double, val scale: Double, val sure: Double)

    private fun look(p: GrayImage, cx: Double, cy: Double, scale: Double): Hit {
        val re = patch(p, cx, cy, scale, 0.0)
        val im = DoubleArray(N * N)
        fft2(re, im, false)
        for (i in re.indices) {
            val d = b[i] + EPS
            val r = (aRe[i] * re[i] - aIm[i] * im[i]) / d
            im[i] = (aRe[i] * im[i] + aIm[i] * re[i]) / d
            re[i] = r
        }
        fft2(re, im, true)
        var top = 0
        for (i in re.indices) if (re[i] > re[top]) top = i
        val px = top % N
        val py = top / N
        var sum = 0.0
        var squares = 0.0
        var n = 0
        for (j in 0 until N) for (i in 0 until N) {
            if (kotlin.math.abs(i - px) <= 5 && kotlin.math.abs(j - py) <= 5) continue
            sum += re[j * N + i]
            squares += re[j * N + i] * re[j * N + i]
            n++
        }
        val mean = sum / n
        val sure = (re[top] - mean) / sqrt(max(1e-12, squares / n - mean * mean))
        fun between(a: Double, m: Double, c: Double) = (a - 2 * m + c).let { if (it > -1e-12) 0.0 else (0.5 * (a - c) / it).coerceIn(-0.5, 0.5) }
        val sx = if (px in 1 until N - 1) between(re[top - 1], re[top], re[top + 1]) else 0.0
        val sy = if (py in 1 until N - 1) between(re[top - N], re[top], re[top + N]) else 0.0
        val kx = w * PAD * scale / N
        val ky = h * PAD * scale / N
        return Hit(cx + (px + sx - N / 2) * kx, cy + (py + sy - N / 2) * ky, scale, sure)
    }

    private fun learn(p: GrayImage, rate: Double, cx: Double, cy: Double, scale: Double, turn: Double) {
        val re = patch(p, cx, cy, scale, turn)
        val im = DoubleArray(N * N)
        fft2(re, im, false)
        val keep = if (rate == RATE) 1 - rate else 1.0
        for (i in re.indices) {
            // Wanted answer times the conjugate of what is seen
            aRe[i] = aRe[i] * keep + rate * (GOAL.first[i] * re[i] + GOAL.second[i] * im[i])
            aIm[i] = aIm[i] * keep + rate * (GOAL.second[i] * re[i] - GOAL.first[i] * im[i])
            b[i] = b[i] * keep + rate * (re[i] * re[i] + im[i] * im[i])
        }
    }

    /** The surroundings of a place, [PAD] times as large as the subject, with even contrast and fading to the edge. */
    private fun patch(p: GrayImage, cx: Double, cy: Double, scale: Double, turn: Double): DoubleArray {
        val out = DoubleArray(N * N)
        val kx = w * PAD * scale / N
        val ky = h * PAD * scale / N
        val c = cos(turn)
        val s = sin(turn)
        var sum = 0.0
        for (j in 0 until N) for (i in 0 until N) {
            val u = (i - N / 2) * kx
            val v = (j - N / 2) * ky
            val value = ln(0.02 + p.at(cx + c * u - s * v, cy + s * u + c * v))
            out[j * N + i] = value
            sum += value
        }
        val mean = sum / out.size
        val spread = sqrt(out.sumOf { (it - mean) * (it - mean) } / out.size) + 1e-3
        for (i in out.indices) out[i] = (out[i] - mean) / spread * HANN[i % N] * HANN[i / N]
        return out
    }

    private fun GrayImage.at(px: Double, py: Double): Double {
        val x = px.coerceIn(0.0, width - 1.001)
        val y = py.coerceIn(0.0, height - 1.001)
        val i = floor(x).toInt()
        val j = floor(y).toInt()
        val fx = x - i
        val fy = y - j
        val k = j * width + i
        return ((data[k] * (1 - fx) + data[k + 1] * fx) * (1 - fy) + (data[k + width] * (1 - fx) + data[k + width + 1] * fx) * fy).coerceAtLeast(0.0)
    }

    companion object {
        private const val N = 64
        private const val PAD = 2.0
        private const val RATE = 0.06
        private const val EPS = 1e-2 * N * N
        /** How far the answer has to stand out from the rest, in standard deviations. */
        private const val LEAST = 7.0
        private const val PATIENCE = 45
        private val SCALES = doubleArrayOf(1.0, 0.95, 1.05)
        private val ONE = doubleArrayOf(1.0)
        private val HANN = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / N) }

        private val COS = DoubleArray(N / 2) { cos(2 * PI * it / N) }
        private val SIN = DoubleArray(N / 2) { sin(2 * PI * it / N) }

        private val GOAL: Pair<DoubleArray, DoubleArray> = run {
            val re = DoubleArray(N * N) { exp(-0.5 * hypot((it % N - N / 2).toDouble(), (it / N - N / 2).toDouble()).let { d -> d * d } / 4) }
            val im = DoubleArray(N * N)
            fft2(re, im, false)
            re to im
        }

        /** In place, both directions of a picture of N x N. */
        internal fun fft2(re: DoubleArray, im: DoubleArray, back: Boolean) {
            for (r in 0 until N) fft(re, im, r * N, 1, back)
            for (c in 0 until N) fft(re, im, c, N, back)
            if (back) for (i in re.indices) {
                re[i] /= (N * N).toDouble()
                im[i] /= (N * N).toDouble()
            }
        }

        private fun fft(re: DoubleArray, im: DoubleArray, at: Int, step: Int, back: Boolean) {
            var j = 0
            for (i in 1 until N) {
                var bit = N shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val a = at + i * step
                    val b = at + j * step
                    re[a] = re[b].also { re[b] = re[a] }
                    im[a] = im[b].also { im[b] = im[a] }
                }
            }
            var len = 2
            while (len <= N) {
                val half = len / 2
                val turn = N / len
                for (s in 0 until N step len) for (k in 0 until half) {
                    val c = COS[k * turn]
                    val d = if (back) SIN[k * turn] else -SIN[k * turn]
                    val a = at + (s + k) * step
                    val b = at + (s + k + half) * step
                    val xr = re[b] * c - im[b] * d
                    val xi = re[b] * d + im[b] * c
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                len *= 2
            }
        }
    }
}
