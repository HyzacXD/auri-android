package com.auri.camera.video

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** Red, green and blue of a camera's colour space as CIE xy; the white is D65 in all of them. */
class Gamut(private val rx: Double, private val ry: Double, private val gx: Double, private val gy: Double, private val bx: Double, private val by: Double) {
    /** Row by row. */
    val toXyz: DoubleArray by lazy {
        val m = doubleArrayOf(rx / ry, gx / gy, bx / by, 1.0, 1.0, 1.0, (1 - rx - ry) / ry, (1 - gx - gy) / gy, (1 - bx - by) / by)
        val white = doubleArrayOf(WX / WY, 1.0, (1 - WX - WY) / WY)
        val s = times(inverse(m), white)
        DoubleArray(9) { m[it] * s[it % 3] }
    }

    /** From linear light here to linear light in [to], row by row. */
    fun matrixTo(to: Gamut): DoubleArray {
        val a = inverse(to.toXyz)
        val b = toXyz
        return DoubleArray(9) { i -> (0..2).sumOf { k -> a[i / 3 * 3 + k] * b[k * 3 + i % 3] } }
    }

    companion object {
        private const val WX = 0.3127
        private const val WY = 0.3290

        val REC709 = Gamut(0.64, 0.33, 0.30, 0.60, 0.15, 0.06)
        val REC2020 = Gamut(0.708, 0.292, 0.170, 0.797, 0.131, 0.046)
        val S_GAMUT3_CINE = Gamut(0.766, 0.275, 0.225, 0.800, 0.089, -0.087)
        val V_GAMUT = Gamut(0.730, 0.280, 0.165, 0.840, 0.100, -0.030)
        val ALEXA_WIDE = Gamut(0.684, 0.313, 0.221, 0.848, 0.0861, -0.102)

        internal fun times(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { r -> (0..2).sumOf { m[r * 3 + it] * v[it] } }

        internal fun inverse(m: DoubleArray): DoubleArray {
            val a = m[4] * m[8] - m[5] * m[7]
            val b = m[5] * m[6] - m[3] * m[8]
            val c = m[3] * m[7] - m[4] * m[6]
            val det = m[0] * a + m[1] * b + m[2] * c
            return doubleArrayOf(
                a, m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4], b, m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
                c, m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3]
            ).also { for (i in it.indices) it[i] /= det }
        }
    }
}

/**
 * What the colours of a recording mean. The formulas are those the makers published; `vd_colour.comp` holds the same ones
 * under the number of [ordinal]. Scene light: 0.18 is middle grey.
 */
enum class VideoCurve(val label: String, val short: String, val gamut: Gamut, val note: String) {
    STANDARD("Standard", "REC.709", Gamut.REC709, "Finished colours with your look"),
    HLG("HLG · HDR", "HLG", Gamut.REC2020, "Brighter highlights on HDR screens, without a look"),
    S_LOG3("S-Log3 · S-Gamut3.Cine", "S-LOG3", Gamut.S_GAMUT3_CINE, "Sony; works with every S-Log3 LUT"),
    V_LOG("V-Log · V-Gamut", "V-LOG", Gamut.V_GAMUT, "Panasonic"),
    APPLE_LOG("Apple Log · Rec.2020", "A-LOG", Gamut.REC2020, "As from an iPhone Pro"),
    LOG_C3("LogC3 · ARRI Wide Gamut 3", "LOGC3", Gamut.ALEXA_WIDE, "ARRI, EI 800");

    val isLog get() = this != STANDARD && this != HLG

    /** Scene light to signal 0..1. */
    fun encode(x: Double): Double = when (this) {
        STANDARD -> if (x <= 0.0031308) x * 12.92 else 1.055 * x.pow(1 / 2.4) - 0.055
        HLG -> hlg(x / HLG_SCALE)
        S_LOG3 -> if (x >= 0.01125) (420 + log10((x + 0.01) / 0.19) * 261.5) / 1023 else (x * 76.2102946929 / 0.01125 + 95) / 1023
        V_LOG -> if (x < 0.01) 5.6 * x + 0.125 else 0.241514 * log10(x + 0.00873) + 0.598206
        APPLE_LOG -> if (x >= 0.01) 0.08550479 * log2(x + 0.00964052) + 0.69336945 else if (x >= -0.05641088) 47.28711236 * (x + 0.05641088).pow(2) else 0.0
        LOG_C3 -> if (x > 0.010591) 0.247190 * log10(5.555556 * x + 0.052272) + 0.385537 else 5.367655 * x + 0.092809
    }

    fun decode(y: Double): Double = when (this) {
        STANDARD -> if (y <= 0.04045) y / 12.92 else ((y + 0.055) / 1.055).pow(2.4)
        HLG -> hlgToLight(y) * HLG_SCALE
        S_LOG3 -> if (y >= 171.2102946929 / 1023) 10.0.pow((y * 1023 - 420) / 261.5) * 0.19 - 0.01 else (y * 1023 - 95) * 0.01125 / 76.2102946929
        V_LOG -> if (y < 0.181) (y - 0.125) / 5.6 else 10.0.pow((y - 0.598206) / 0.241514) - 0.00873
        APPLE_LOG -> if (y >= 47.28711236 * 0.06641088.pow(2)) 2.0.pow((y - 0.69336945) / 0.08550479) - 0.00964052 else sqrt(y.coerceAtLeast(0.0) / 47.28711236) - 0.05641088
        LOG_C3 -> if (y > 5.367655 * 0.010591 + 0.092809) (10.0.pow((y - 0.385537) / 0.247190) - 0.052272) / 5.555556 else (y - 0.092809) / 5.367655
    }

    companion object {
        /** Middle grey sits at a signal of 0.38, as BT.2408 recommends; the brightest light is then 3.75. */
        const val HLG_SCALE = 3.75
        private const val A = 0.17883277
        private const val B = 0.28466892
        private const val C = 0.55991073

        private fun hlg(e: Double) = if (e <= 1.0 / 12) sqrt(3 * e.coerceAtLeast(0.0)) else A * ln(12 * e.coerceAtMost(1.0) - B) + C
        private fun hlgToLight(y: Double) = if (y <= 0.5) y * y / 3 else (exp((y - C) / A) + B) / 12
    }
}

/** How the camera's picture is turned back into scene light. The numbers are known to the shader. */
enum class LightSource {
    /** The usual picture, taken for sRGB: the maker's own contrast stays in it. */
    APPROXIMATE,
    /** The camera was given [Carrier] as its tone curve. */
    CARRIER,
    /** The camera's 10-bit HLG stream. */
    HLG
}

/** A tone curve for the camera that spends the 8 bits evenly on all brightness steps and can be undone exactly. */
object Carrier {
    const val STEEPNESS = 80.0

    fun encode(x: Double) = ln(1 + STEEPNESS * x) / ln(1 + STEEPNESS)
    fun decode(y: Double) = ((1 + STEEPNESS).pow(y) - 1) / STEEPNESS

    /** In, out, in, out ... for `TonemapCurve`; closer together in the dark, where the curve bends. */
    fun points(count: Int): FloatArray = FloatArray(count * 2) {
        val x = decode((it / 2).toDouble() / (count - 1)).coerceIn(0.0, 1.0)
        (if (it % 2 == 0) x else encode(x)).toFloat()
    }
}
