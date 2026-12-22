package com.auri.camera.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Uniform parameters for Authentic Lighting (`NativeLightCore.swift`).
 */
data class NativeLightUniforms(
    val amount: Float = 0.0f,        // how much of the squeezed light range is given back
    val pivot: Float = -2.47f,       // log2 luminance that keeps its brightness
    val shadowLimit: Float = 2.0f,   // stops that shadows can approach but never reach
    val lightLimit: Float = 1.2f,
    val fieldWidth: Int = 1,
    val fieldHeight: Int = 1
)

/**
 * Brightness of the surroundings as a small grid of lines: `base = a * log2(luminance) + b`
 * (fast guided filter). Evaluating the line at full resolution follows edges and prevents halos.
 *
 * Pure Kotlin port of `NativeLightField` (`NativeLightCore.swift`).
 */
class NativeLightField(
    val uniforms: NativeLightUniforms,
    /** Interleaved `(a, b)` pairs: `coefficients[i * 2] = a`, `coefficients[i * 2 + 1] = b`. */
    val coefficients: FloatArray
) {
    init {
        require(coefficients.size == uniforms.fieldWidth * uniforms.fieldHeight * 2) {
            "Expected ${uniforms.fieldWidth * uniforms.fieldHeight * 2} floats, got ${coefficients.size}"
        }
    }

    companion object {
        const val LONG_EDGE = 192
        const val FLOOR_LUMA = 1.0f / 1024.0f
        private const val EDGE = 0.25f       // (stops^2) variation below this counts as texture
        private const val MAX_AMOUNT = 0.55f

        fun gridSize(width: Double, height: Double): Pair<Int, Int> {
            val k = LONG_EDGE.toDouble() / max(width, max(height, 1.0))
            return max(4, (width * k).roundToInt()) to max(4, (height * k).roundToInt())
        }

        /**
         * Builds a [NativeLightField] from sRGB RGBA8 bytes (top row first).
         * Returns `null` when dimensions are `< 4` or buffer is too small.
         */
        fun fromRgba(rgba: ByteArray, width: Int, height: Int): NativeLightField? {
            if (width < 4 || height < 4 || rgba.size < width * height * 4) return null
            val nPix = width * height
            val table = FloatArray(256) { linear(it / 255.0f) }
            val luma = FloatArray(nPix)
            for (i in 0 until nPix) {
                val p = i * 4
                val y = 0.2126f * table[rgba[p].toInt() and 0xFF] +
                    0.7152f * table[rgba[p + 1].toInt() and 0xFF] +
                    0.0722f * table[rgba[p + 2].toInt() and 0xFF]
                luma[i] = log2(max(y, FLOOR_LUMA))
            }

            val r = max(2, max(width, height) / 12)
            val mean = box(luma, width, height, r)
            val lumaSq = FloatArray(nPix) { luma[it] * luma[it] }
            val square = box(lumaSq, width, height, r)

            var a = FloatArray(nPix)
            var b = FloatArray(nPix)
            for (i in 0 until nPix) {
                val v = max(0.0f, square[i] - mean[i] * mean[i])
                a[i] = v / (v + EDGE)
                b[i] = mean[i] * (1.0f - a[i])
            }
            a = box(a, width, height, r)
            b = box(b, width, height, r)

            val coeffs = FloatArray(nPix * 2)
            var sum = 0.0
            var sum2 = 0.0
            for (i in 0 until nPix) {
                coeffs[i * 2] = a[i]
                coeffs[i * 2 + 1] = b[i]
                val base = (a[i] * luma[i] + b[i]).toDouble()
                sum += base
                sum2 += base * base
            }
            val n = nPix.toDouble()
            val avg = sum / n
            val spread = sqrt(max(0.0, sum2 / n - avg * avg)).toFloat()
            val uniforms = NativeLightUniforms(
                amount = amount(spread),
                pivot = pivot(avg.toFloat()),
                shadowLimit = 2.0f,
                lightLimit = 1.2f,
                fieldWidth = width,
                fieldHeight = height
            )
            return NativeLightField(uniforms, coeffs)
        }

        /**
         * A picture that already has a wide range of light (hard sun, RAW, global tone mapping)
         * needs little help.
         */
        fun amount(spread: Float): Float {
            val t = ((spread - 1.2f) / 1.4f).coerceIn(0.0f, 1.0f)
            return MAX_AMOUNT * (1.0f - 0.8f * t * t * (3.0f - 2.0f * t))
        }

        /**
         * The average keeps its brightness, leaning slightly to middle grey: night stays night and
         * snow stays bright.
         */
        fun pivot(mean: Float): Float =
            mean + ((log2(0.18f) - mean) * 0.25f).coerceIn(-0.3f, 0.3f)

        fun linear(v: Float): Float {
            val c = max(v, 0.0f)
            return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }

        fun srgb(v: Float): Float {
            val c = max(v, 0.0f)
            return if (c <= 0.0031308f) c * 12.92f else (1.055 * c.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
        }

        /**
         * Box mean whose window shrinks at the borders.
         */
        fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            val mid = FloatArray(w * h)
            val out = FloatArray(w * h)

            fun run(input: FloatArray, output: FloatArray, count: Int, length: Int, step: Int, stride: Int) {
                for (line in 0 until count) {
                    val o = line * stride
                    var sum = 0.0
                    val initEnd = min(r, length)
                    for (i in 0 until initEnd) {
                        sum += input[o + i * step].toDouble()
                    }
                    for (i in 0 until length) {
                        if (i + r < length) sum += input[o + (i + r) * step].toDouble()
                        if (i - r - 1 >= 0) sum -= input[o + (i - r - 1) * step].toDouble()
                        val win = min(length - 1, i + r) - max(0, i - r) + 1
                        output[o + i * step] = (sum / win.toDouble()).toFloat()
                    }
                }
            }

            run(src, mid, count = h, length = w, step = 1, stride = w)
            run(mid, out, count = w, length = h, step = w, stride = 1)
            return out
        }

        /**
         * Pure-Kotlin CPU reference matching `native_light` kernel pixel-for-pixel (used by unit
         * tests porting `scripts/native_light` and GPU-vs-CPU verification).
         */
        fun applyPixelCpu(
            rSrgb: Float,
            gSrgb: Float,
            bSrgb: Float,
            x: Int,
            y: Int,
            fullW: Int,
            fullH: Int,
            field: NativeLightField,
            outRgb: FloatArray = FloatArray(3)
        ): FloatArray {
            val u = field.uniforms
            val coeffs = field.coefficients
            val linR = linear(rSrgb)
            val linG = linear(gSrgb)
            val linB = linear(bSrgb)
            val luma = min(0.2126f * linR + 0.7152f * linG + 0.0722f * linB, 1.0f)

            val fw = u.fieldWidth
            val fh = u.fieldHeight
            val fx = (((x + 0.5f) / fullW.toFloat()) * fw.toFloat() - 0.5f).coerceIn(0.0f, (fw - 1).toFloat())
            val fy = (((y + 0.5f) / fullH.toFloat()) * fh.toFloat() - 0.5f).coerceIn(0.0f, (fh - 1).toFloat())
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = min(x0 + 1, fw - 1)
            val y1 = min(y0 + 1, fh - 1)
            val tx = fx - x0
            val ty = fy - y0

            val i00 = (y0 * fw + x0) * 2
            val i10 = (y0 * fw + x1) * 2
            val i01 = (y1 * fw + x0) * 2
            val i11 = (y1 * fw + x1) * 2

            val topA = coeffs[i00] * (1.0f - tx) + coeffs[i10] * tx
            val topB = coeffs[i00 + 1] * (1.0f - tx) + coeffs[i10 + 1] * tx
            val botA = coeffs[i01] * (1.0f - tx) + coeffs[i11] * tx
            val botB = coeffs[i01 + 1] * (1.0f - tx) + coeffs[i11 + 1] * tx

            val abA = topA * (1.0f - ty) + botA * ty
            val abB = topB * (1.0f - ty) + botB * ty
            val base = abA * log2(max(luma, FLOOR_LUMA)) + abB

            var stops = u.amount * (base - u.pivot)
            val limit = if (stops < 0.0f) u.shadowLimit else u.lightLimit
            stops /= (1.0f + abs(stops) / limit)

            val gain = exp(stops * 0.69314718f)
            val ratio = gain / (1.0f + (gain - 1.0f) * luma)
            var outR = linR * ratio
            var outG = linG * ratio
            var outB = linB * ratio

            val lumaOut = luma * ratio
            val top3 = max(outR, max(outG, outB))
            if (top3 > 1.0f) {
                val scale = (1.0f - lumaOut) / max(top3 - lumaOut, 1e-5f)
                outR = lumaOut + (outR - lumaOut) * scale
                outG = lumaOut + (outG - lumaOut) * scale
                outB = lumaOut + (outB - lumaOut) * scale
            }
            outRgb[0] = srgb(outR)
            outRgb[1] = srgb(outG)
            outRgb[2] = srgb(outB)
            return outRgb
        }
    }
}
