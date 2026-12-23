package com.auri.camera.night

import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Tone mapping of the merged night stack (second half of `LunaNightAccumulator.finalize`): black point, partial white
 * balance, local exposure lift from a bilateral 1/8 grid, highlight knee, shadow desaturation and an S-curve.
 */
internal object NightToneMapper {
    private const val BINS = 2048
    private const val LN2 = 0.6931472f
    private const val RADIUS = 4

    private fun lumaOf(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun encode(x: Float): Byte {
        val c = x.coerceIn(0f, 1f)
        val s = if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1 / 2.4f) - 0.055f
        return (s * 255 + 0.5f).toInt().coerceIn(0, 255).toByte()
    }

    private fun bell(d: Float) = exp(-d * d / 1.125f) + 0.002f

    private class Histogram {
        val y = IntArray(BINS)
        val r = IntArray(BINS)
        val g = IntArray(BINS)
        val b = IntArray(BINS)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var mid = 0

        fun add(red: Float, green: Float, blue: Float) {
            val l = lumaOf(red, green, blue)
            y[bin(l)]++
            r[bin(red)]++
            g[bin(green)]++
            b[bin(blue)]++
            if (l > 0.04f && l < 0.60f) {
                sumR += red
                sumG += green
                sumB += blue
                mid++
            }
        }

        fun add(o: Histogram) {
            for (i in 0 until BINS) {
                y[i] += o.y[i]
                r[i] += o.r[i]
                g[i] += o.g[i]
                b[i] += o.b[i]
            }
            sumR += o.sumR
            sumG += o.sumG
            sumB += o.sumB
            mid += o.mid
        }

        private fun bin(v: Float) = (sqrt(v.coerceIn(0f, 1f)) * (BINS - 1)).toInt()
    }

    /** How much a dark scene is lifted: light to this power. [median] and [p20]: percentiles of the light above black. */
    fun exponent(median: Float, p20: Float): Float {
        val key = 0.175f
        val base = if (median < key) (ln(key) / ln(median)).coerceIn(0.42f, 0.92f) else 0.92f
        val shadowExtra = if (p20 < 0.045f) ((0.045f - p20) * 4.2f).coerceIn(0f, 0.18f) else 0f
        return max(0.38f, base - shadowExtra)
    }

    /** Linear light in [r], [g], [b]; writes RGBA8 to [out] from its start. */
    fun render(r: FloatBuffer, g: FloatBuffer, b: FloatBuffer, width: Int, height: Int, out: ByteBuffer) {
        val n = width * height
        val total = Histogram()
        val parts = 16
        parallelRows(parts) { p ->
            val h = Histogram()
            for (i in (n.toLong() * p / parts).toInt() until (n.toLong() * (p + 1) / parts).toInt()) h.add(r[i], g[i], b[i])
            synchronized(total) { total.add(h) }
        }
        fun percentile(hist: IntArray, p: Float, count: Int = n): Float {
            val target = (count * p).toInt()
            var c = 0
            for (i in 0 until BINS) {
                c += hist[i]
                if (c >= target) return (i / (BINS - 1f)).let { it * it }
            }
            return 1f
        }

        // Black points per channel, held near the luma one: clipping red and blue first would leave dark corners green.
        // From means of 8x8 pixels: the darkest single pixels are noise, and with a black point down there a very dark
        // photo would turn out the brighter and flatter the noisier it is
        val dark = blocks(r, g, b, width, height)
        val darkCount = dark.y.sum()
        val bp = min(percentile(dark.y, 0.002f, darkCount) * 0.85f, 0.005f)
        fun raw(hist: IntArray) = min(percentile(hist, 0.002f, darkCount) * 0.9f, 0.006f)
        val bpR = bp + (raw(dark.r) - bp) * 0.45f
        val bpB = bp + (raw(dark.b) - bp) * 0.45f
        val bpG = max(bp + (raw(dark.g) - bp) * 0.55f, min(bpR, bpB))
        val invR = 1 / max(1e-4f, 1 - bpR)
        val invG = 1 / max(1e-4f, 1 - bpG)
        val invB = 1 / max(1e-4f, 1 - bpB)
        val invBp = 1 / max(1e-4f, 1 - bp)

        // Lift dark scenes, more so when the shadows are deep
        val median = max((percentile(total.y, 0.50f) - bp) * invBp, 1e-4f)
        val p20 = max((percentile(total.y, 0.20f) - bp) * invBp, 1e-4f)
        val exponent = exponent(median, p20)

        // A quarter of the way to grey-world
        var wR = 1f
        var wG = 1f
        var wB = 1f
        if (total.mid > n / 50 && total.sumR > 0 && total.sumB > 0) {
            val mr = (total.sumR / total.mid).toFloat()
            val mg = (total.sumG / total.mid).toFloat()
            val mb = (total.sumB / total.mid).toFloat()
            wR = (mg / max(mr, 1e-4f)).pow(0.25f).coerceIn(0.85f, 1.18f)
            wB = (mg / max(mb, 1e-4f)).pow(0.25f).coerceIn(0.85f, 1.18f)
            val norm = lumaOf(wR, wG, wB)
            wR /= norm
            wG /= norm
            wB /= norm
        }

        val gw = max(1, width / 8)
        val gh = max(1, height / 8)
        val means = FloatArray(gw * gh)
        val smooth = illumination(r, g, b, width, height, gw, gh, bp, invBp, means)

        val lnA1 = (exponent - 1) * LN2
        val lnKappa = ln(1.25f)
        val lnMaxGain = ln(8f)
        parallelRows(height) { y ->
            val gyf = ((y + 0.5f) / 8 - 0.5f).coerceIn(0f, gh - 1f)
            val gy0 = gyf.toInt()
            val fy = gyf - gy0
            val rowA = gy0 * gw
            val rowB = min(gy0 + 1, gh - 1) * gw
            for (x in 0 until width) {
                val i = y * width + x
                var cr = max(0f, r[i] - bpR) * invR
                var cg = max(0f, g[i] - bpG) * invG
                var cb = max(0f, b[i] - bpB) * invB
                val yp = max(1e-5f, lumaOf(cr, cg, cb))
                val lnY = ln(max(yp, 1e-4f))
                val stops = lnY / LN2

                val gxf = ((x + 0.5f) / 8 - 0.5f).coerceIn(0f, gw - 1f)
                val gx0 = gxf.toInt()
                val gx1 = min(gx0 + 1, gw - 1)
                val fx = gxf - gx0
                val q0 = (1 - fx) * (1 - fy) * bell(stops - means[rowA + gx0])
                val q1 = fx * (1 - fy) * bell(stops - means[rowA + gx1])
                val q2 = (1 - fx) * fy * bell(stops - means[rowB + gx0])
                val q3 = fx * fy * bell(stops - means[rowB + gx1])
                val base = (smooth[rowA + gx0] * q0 + smooth[rowA + gx1] * q1 + smooth[rowB + gx0] * q2 +
                    smooth[rowB + gx1] * q3) / (q0 + q1 + q2 + q3)

                var lift = max(0f, min(lnA1 * base, lnKappa + (exponent - 1) * lnY))
                lift *= (1 - smoothstep(0.25f, 0.70f, yp)) * smoothstep(0.0002f, 0.002f, yp)
                val gain = exp(min(lift, lnMaxGain))
                cr *= gain * wR
                cg *= gain * wG
                cb *= gain * wB

                // Neon signs and street lights roll off instead of clipping
                var yo = max(1e-5f, lumaOf(cr, cg, cb))
                if (yo > 0.80f) {
                    val yc = 0.80f + 0.20f * tanh((yo - 0.80f) / 0.20f)
                    val k = yc / yo
                    cr *= k
                    cg *= k
                    cb *= k
                    yo = yc
                }
                // Colour means nothing in the deepest shadows
                val trust = smoothstep(0.0008f, 0.014f, yp)
                cr = yo + (cr - yo) * trust
                cg = yo + (cg - yo) * trust
                cb = yo + (cb - yo) * trust

                // S-curve, slightly warm highlights and cool shadows
                val yl = max(1e-5f, lumaOf(cr, cg, cb))
                val v = sqrt(min(yl, 1f))
                val v2 = max(0f, v + 0.20f * (v * v * (3 - 2 * v) - v))
                val curve = v2 * v2 / yl
                val shadow = 1 - smoothstep(0f, 0.55f, v2)
                val light = smoothstep(0.50f, 1f, v2)
                out.put(i * 4, encode(cr * curve * (1 - 0.010f * shadow + 0.016f * light)))
                out.put(i * 4 + 1, encode(cg * curve))
                out.put(i * 4 + 2, encode(cb * curve * (1 + 0.014f * shadow - 0.022f * light)))
                out.put(i * 4 + 3, -1)
            }
        }
    }

    /** Histogram of the means of 8x8 pixels. */
    private fun blocks(r: FloatBuffer, g: FloatBuffer, b: FloatBuffer, width: Int, height: Int): Histogram {
        val total = Histogram()
        val columns = max(1, width / 8)
        parallelRows(max(1, height / 8)) { by ->
            val h = Histogram()
            for (bx in 0 until columns) {
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (y in 0..7) for (x in 0..7) {
                    val i = min(by * 8 + y, height - 1) * width + min(bx * 8 + x, width - 1)
                    sr += r[i]
                    sg += g[i]
                    sb += b[i]
                }
                h.add(sr / 64, sg / 64, sb / 64)
            }
            synchronized(total) { total.add(h) }
        }
        return total
    }

    /** Illumination in stops on a 1/8 grid: the darkest quarter of each cell, smoothed without crossing edges. */
    private fun illumination(
        r: FloatBuffer, g: FloatBuffer, b: FloatBuffer, width: Int, height: Int, gw: Int, gh: Int, bp: Float, invBp: Float,
        means: FloatArray
    ): FloatArray {
        val n = width * height
        val grid = FloatArray(gw * gh)
        fun stops(v: Float) = ln(max(max(0f, v - bp) * invBp, 1e-4f)) / LN2
        parallelRows(gh) { gy ->
            for (gx in 0 until gw) {
                var darkest = Float.MAX_VALUE
                var sum = 0f
                for (sy in 0..1) for (sx in 0..1) {
                    var s = 0f
                    for (j in 0..3) {
                        val row = min(gy * 8 + sy * 4 + j, height - 1) * width + gx * 8 + sx * 4
                        for (i in 0..3) min(row + i, n - 1).let { s += lumaOf(r[it], g[it], b[it]) }
                    }
                    sum += s / 16
                    darkest = min(darkest, s / 16)
                }
                grid[gy * gw + gx] = stops(darkest)
                means[gy * gw + gx] = stops(sum / 4)
            }
        }
        val side = 2 * RADIUS + 1
        val near = FloatArray(side * side) {
            val dy = it / side - RADIUS
            val dx = it % side - RADIUS
            exp(-(dx * dx + dy * dy) / 18f)
        }
        val smooth = FloatArray(gw * gh)
        parallelRows(gh) { gy ->
            for (gx in 0 until gw) {
                val centre = grid[gy * gw + gx]
                var s = 0f
                var ws = 0f
                for (dy in -RADIUS..RADIUS) for (dx in -RADIUS..RADIUS) {
                    val v = grid[(gy + dy).coerceIn(0, gh - 1) * gw + (gx + dx).coerceIn(0, gw - 1)]
                    val d = v - centre
                    val w = near[(dy + RADIUS) * side + dx + RADIUS] * exp(-d * d / 1.62f)
                    s += v * w
                    ws += w
                }
                smooth[gy * gw + gx] = min(0f, s / max(ws, 1e-5f))
            }
        }
        return smooth
    }
}
