package com.auri.camera.gpu

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 2D point in float coordinates (used by [CiOps.toneCurve] and [CiOps.perspectiveTransform]).
 */
data class Point2F(val x: Float, val y: Float)

/**
 * Natural cubic spline solver for 5-point [CiOps.toneCurve] (`CIToneCurve`).
 *
 * Fits `S_i(t) = a_i + b_i*(t - x_i) + c_i*(t - x_i)^2 + d_i*(t - x_i)^3` with natural boundary
 * conditions `S''(x_0) = S''(x_4) = 0`, matching Core Image `CIToneCurve`'s 5-point cubic spline.
 */
object ToneCurveSpline {

    /**
     * @property x Sorted 5 knot X coordinates.
     * @property y Corresponding 5 knot Y coordinates.
     * @property coeffs 4 segments × 4 floats `(a, b, c, d)` packed for `uniform vec4 uCoeff[4]`.
     */
    class Spline5(
        val x: FloatArray,
        val y: FloatArray,
        val coeffs: FloatArray
    )

    fun solve(p0: Point2F, p1: Point2F, p2: Point2F, p3: Point2F, p4: Point2F): Spline5 {
        val pts = listOf(p0, p1, p2, p3, p4).sortedBy { it.x }
        val xs = DoubleArray(5) { pts[it].x.toDouble() }
        val ys = DoubleArray(5) { pts[it].y.toDouble() }

        // Enforce strictly increasing knots to avoid division by zero
        for (i in 1 until 5) {
            if (xs[i] <= xs[i - 1] + 1e-5) {
                xs[i] = xs[i - 1] + 1e-5
            }
        }

        val h = DoubleArray(4) { xs[it + 1] - xs[it] }

        // Solve 3x3 tridiagonal system for interior second derivatives m[1..3] (m[0] = m[4] = 0):
        //   h[i-1]*m[i-1] + 2*(h[i-1]+h[i])*m[i] + h[i]*m[i+1] = 6*((y[i+1]-y[i])/h[i] - (y[i]-y[i-1])/h[i-1])
        val aDiag = DoubleArray(3)
        val bDiag = DoubleArray(3)
        val cDiag = DoubleArray(3)
        val rhs = DoubleArray(3)
        for (k in 0 until 3) {
            val i = k + 1
            aDiag[k] = if (k > 0) h[i - 1] else 0.0
            bDiag[k] = 2.0 * (h[i - 1] + h[i])
            cDiag[k] = if (k < 2) h[i] else 0.0
            rhs[k] = 6.0 * ((ys[i + 1] - ys[i]) / h[i] - (ys[i] - ys[i - 1]) / h[i - 1])
        }

        // Thomas forward sweep
        for (k in 1 until 3) {
            val w = aDiag[k] / bDiag[k - 1]
            bDiag[k] -= w * cDiag[k - 1]
            rhs[k] -= w * rhs[k - 1]
        }
        val m = DoubleArray(5)
        m[3] = rhs[2] / bDiag[2]
        m[2] = (rhs[1] - cDiag[1] * m[3]) / bDiag[1]
        m[1] = (rhs[0] - cDiag[0] * m[2]) / bDiag[0]

        val coeffs = FloatArray(16)
        for (i in 0 until 4) {
            val ai = ys[i]
            val bi = (ys[i + 1] - ys[i]) / h[i] - h[i] * (2.0 * m[i] + m[i + 1]) / 6.0
            val ci = m[i] * 0.5
            val di = (m[i + 1] - m[i]) / (6.0 * h[i])
            coeffs[i * 4 + 0] = ai.toFloat()
            coeffs[i * 4 + 1] = bi.toFloat()
            coeffs[i * 4 + 2] = ci.toFloat()
            coeffs[i * 4 + 3] = di.toFloat()
        }

        return Spline5(
            x = FloatArray(5) { xs[it].toFloat() },
            y = FloatArray(5) { ys[it].toFloat() },
            coeffs = coeffs
        )
    }

    /** Evaluates [spline] at [v], clamping outside `[x[0], x[4]]` to `[y[0], y[4]]`. */
    fun evaluate(spline: Spline5, v: Float): Float {
        if (v <= spline.x[0]) return spline.y[0]
        if (v >= spline.x[4]) return spline.y[4]
        val seg = when {
            v < spline.x[1] -> 0
            v < spline.x[2] -> 1
            v < spline.x[3] -> 2
            else -> 3
        }
        val dt = v - spline.x[seg]
        val base = seg * 4
        val a = spline.coeffs[base]
        val b = spline.coeffs[base + 1]
        val c = spline.coeffs[base + 2]
        val d = spline.coeffs[base + 3]
        return a + dt * (b + dt * (c + dt * d))
    }
}

/**
 * Chromatic adaptation math for [CiOps.temperatureAndTint] (`CITemperatureAndTint`).
 *
 * Uses Kang et al. (2002) Planckian locus CIE 1931 xy polynomial + CIE 1960 UCS perpendicular
 * Duv shift for tint + Bradford LMS chromatic adaptation in linear sRGB (IEC 61966-2-1 D65).
 *
 * Direction matches Apple Core Image `CITemperatureAndTint` (verified against `ImagePipeline.swift`
 * `leica_blue`: `neutral = (6500, 0)` -> `targetNeutral = (9300, 0)` shifts cool/blue;
 * `targetNeutral < neutral` shifts warm/amber).
 */
object TemperatureTintMath {

    // Linear sRGB -> CIE XYZ (D65), row-major
    private val SRGB_TO_XYZ = doubleArrayOf(
        0.4124564, 0.3575761, 0.1804375,
        0.2126729, 0.7151522, 0.0721750,
        0.0193339, 0.1191920, 0.9503041
    )

    // CIE XYZ (D65) -> Linear sRGB, row-major
    private val XYZ_TO_SRGB = doubleArrayOf(
         3.2404542, -1.5371385, -0.4985314,
        -0.9692660,  1.8760108,  0.0415560,
         0.0556434, -0.2040259,  1.0572252
    )

    // Bradford cone response matrix M_B, row-major
    private val BRADFORD = doubleArrayOf(
         0.8951000,  0.2664000, -0.1614000,
        -0.7502000,  1.7135000,  0.0367000,
         0.0389000, -0.0685000,  1.0296000
    )

    // Inverse Bradford matrix M_B^-1, row-major
    private val BRADFORD_INV = doubleArrayOf(
         0.9869929, -0.1470543,  0.1599627,
         0.4323053,  0.5183603,  0.0492912,
        -0.0085287,  0.0400428,  0.9684867
    )

    /**
     * Converts `(kelvin, tint)` to CIE XYZ (normalized to `Y = 1.0`).
     */
    fun tempTintToXyz(kelvin: Double, tint: Double): DoubleArray {
        val t = kelvin.coerceIn(1667.0, 25000.0)
        val t2 = t * t
        val t3 = t2 * t

        val xc = if (t <= 4000.0) {
            -0.2661239e9 / t3 - 0.2343589e6 / t2 + 0.8776956e3 / t + 0.179910
        } else {
            -3.0258469e9 / t3 + 2.1070379e6 / t2 + 0.2226347e3 / t + 0.240390
        }
        val xc2 = xc * xc
        val xc3 = xc2 * xc
        val yc = when {
            t <= 2222.0 -> -1.1063814 * xc3 - 1.34811020 * xc2 + 2.18555832 * xc - 0.20219683
            t <= 4000.0 -> -0.9549476 * xc3 - 1.37418593 * xc2 + 2.09137015 * xc - 0.16748867
            else -> 3.0817580 * xc3 - 5.87338670 * xc2 + 3.75112997 * xc - 0.37001483
        }

        // Apply tint in CIE 1960 UCS (u, v): positive tint = magenta (-v), negative = green (+v)
        val denom = (-2.0 * xc + 12.0 * yc + 3.0).coerceAtLeast(1e-6)
        val u = 4.0 * xc / denom
        val v = (6.0 * yc / denom - tint.coerceIn(-200.0, 200.0) * 0.0005).coerceIn(0.05, 0.55)

        val xyDenom = (2.0 * u - 8.0 * v + 4.0).coerceAtLeast(1e-6)
        val x = (3.0 * u / xyDenom).coerceIn(0.05, 0.75)
        val y = (2.0 * v / xyDenom).coerceIn(0.05, 0.85)
        return doubleArrayOf(x / y, 1.0, (1.0 - x - y) / y)
    }

    /**
     * Computes a **column-major** 3×3 linear-sRGB adaptation matrix (`FloatArray(9)`) adapting
     * white point `(neutralTemp, neutralTint)` to `(targetNeutralTemp, targetNeutralTint)`.
     */
    fun adaptationMatrixColumnMajor(
        neutralTemp: Float,
        neutralTint: Float,
        targetNeutralTemp: Float,
        targetNeutralTint: Float
    ): FloatArray {
        if (abs(neutralTemp - targetNeutralTemp) < 1e-3f &&
            abs(neutralTint - targetNeutralTint) < 1e-3f
        ) {
            return floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            )
        }

        val srcXyz = tempTintToXyz(neutralTemp.toDouble(), neutralTint.toDouble())
        val dstXyz = tempTintToXyz(targetNeutralTemp.toDouble(), targetNeutralTint.toDouble())

        val srcLms = mulVec(BRADFORD, srcXyz)
        val dstLms = mulVec(BRADFORD, dstXyz)

        val scaleDiag = doubleArrayOf(
            dstLms[0] / srcLms[0].coerceAtLeast(1e-6), 0.0, 0.0,
            0.0, dstLms[1] / srcLms[1].coerceAtLeast(1e-6), 0.0,
            0.0, 0.0, dstLms[2] / srcLms[2].coerceAtLeast(1e-6)
        )

        val adaptXyz = mulMat(BRADFORD_INV, mulMat(scaleDiag, BRADFORD))
        val rowMajorRgb = mulMat(XYZ_TO_SRGB, mulMat(adaptXyz, SRGB_TO_XYZ))

        // Transpose row-major -> column-major for GLSL mat3
        return floatArrayOf(
            rowMajorRgb[0].toFloat(), rowMajorRgb[3].toFloat(), rowMajorRgb[6].toFloat(),
            rowMajorRgb[1].toFloat(), rowMajorRgb[4].toFloat(), rowMajorRgb[7].toFloat(),
            rowMajorRgb[2].toFloat(), rowMajorRgb[5].toFloat(), rowMajorRgb[8].toFloat()
        )
    }

    fun applyLinearRgb(colMajorMat: FloatArray, r: Float, g: Float, b: Float): FloatArray {
        val lr = srgbToLinear(r)
        val lg = srgbToLinear(g)
        val lb = srgbToLinear(b)
        val or = colMajorMat[0] * lr + colMajorMat[3] * lg + colMajorMat[6] * lb
        val og = colMajorMat[1] * lr + colMajorMat[4] * lg + colMajorMat[7] * lb
        val ob = colMajorMat[2] * lr + colMajorMat[5] * lg + colMajorMat[8] * lb
        return floatArrayOf(linearToSrgb(or), linearToSrgb(og), linearToSrgb(ob))
    }

    fun srgbToLinear(c: Float): Float {
        val a = abs(c)
        val mag = if (a <= 0.04045f) a / 12.92f else ((a + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        return if (c < 0f) -mag else mag
    }

    fun linearToSrgb(c: Float): Float {
        val a = abs(c)
        val mag = if (a <= 0.0031308f) a * 12.92f else (1.055 * a.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
        return if (c < 0f) -mag else mag
    }

    private fun mulVec(m: DoubleArray, v: DoubleArray): DoubleArray = doubleArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    private fun mulMat(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }
}

/**
 * Closed-form projective homography math for [CiOps.perspectiveTransform] (`CIPerspectiveTransform`).
 *
 * Uses top-left pixel coordinates matching [GpuImage]: `(0, 0)` = top-left, `(w, h)` = bottom-right.
 */
object PerspectiveHomography {

    /**
     * Computes the **column-major** 3×3 inverse projective matrix (`FloatArray(9)`) mapping a
     * destination pixel `(x, y)` inside the quadrilateral `(topLeft, topRight, bottomLeft,
     * bottomRight)` back to normalized source texture coordinates `(u, v) in [0, 1] × [0, 1]`.
     *
     * Based on Heckbert (1989) unit-square-to-quadrilateral closed form + exact cofactor inverse.
     */
    fun inverseQuadToUnitSquareColumnMajor(
        topLeft: Point2F,
        topRight: Point2F,
        bottomLeft: Point2F,
        bottomRight: Point2F
    ): FloatArray {
        val x0 = topLeft.x.toDouble();     val y0 = topLeft.y.toDouble()
        val x1 = topRight.x.toDouble();    val y1 = topRight.y.toDouble()
        val x2 = bottomRight.x.toDouble(); val y2 = bottomRight.y.toDouble()
        val x3 = bottomLeft.x.toDouble();  val y3 = bottomLeft.y.toDouble()

        val dx1 = x1 - x2; val dy1 = y1 - y2
        val dx2 = x3 - x2; val dy2 = y3 - y2
        val sx = x0 - x1 + x2 - x3
        val sy = y0 - y1 + y2 - y3

        val det = dx1 * dy2 - dx2 * dy1
        require(abs(det) > 1e-9) { "Degenerate perspective quadrilateral (det=$det)" }

        val g = (sx * dy2 - sy * dx2) / det
        val h = (dx1 * sy - dy1 * sx) / det

        val a = x1 - x0 + g * x1
        val b = x3 - x0 + h * x3
        val c = x0
        val d = y1 - y0 + g * y1
        val e = y3 - y0 + h * y3
        val f = y0

        // Exact 3x3 cofactor inverse of H_fwd = [[a,b,c],[d,e,f],[g,h,1]]
        val c00 = e * 1.0 - f * h
        val c01 = -(d * 1.0 - f * g)
        val c02 = d * h - e * g
        val c10 = -(b * 1.0 - c * h)
        val c11 = a * 1.0 - c * g
        val c12 = -(a * h - b * g)
        val c20 = b * f - c * e
        val c21 = -(a * f - c * d)
        val c22 = a * e - b * d

        val detH = a * c00 + b * c01 + c * c02
        require(abs(detH) > 1e-12) { "Singular perspective homography (detH=$detH)" }
        val invDet = 1.0 / detH

        // H_inv (row-major) = transpose(cofactor) * invDet:
        // row 0: (c00, c10, c20) * invDet
        // row 1: (c01, c11, c21) * invDet
        // row 2: (c02, c12, c22) * invDet
        // GLSL mat3 is column-major, so columns are directly (c00,c01,c02), (c10,c11,c12), (c20,c21,c22)!
        return floatArrayOf(
            (c00 * invDet).toFloat(), (c01 * invDet).toFloat(), (c02 * invDet).toFloat(),
            (c10 * invDet).toFloat(), (c11 * invDet).toFloat(), (c12 * invDet).toFloat(),
            (c20 * invDet).toFloat(), (c21 * invDet).toFloat(), (c22 * invDet).toFloat()
        )
    }

    /** Projects `(x, y)` through column-major 3×3 matrix [m] and returns `(u, v)`. */
    fun project(m: FloatArray, x: Float, y: Float): Point2F {
        val px = m[0] * x + m[3] * y + m[6]
        val py = m[1] * x + m[4] * y + m[7]
        val pz = m[2] * x + m[5] * y + m[8]
        return Point2F(px / pz, py / pz)
    }
}

/**
 * Pure uint32 PCG3D hash (Jarzynski & Olano, JCGT 2020) matching `ci_random_noise.comp` bit-for-bit
 * across Adreno, Mali, SwiftShader, and JVM.
 */
object PcgRandom {
    fun hashRgb(x: Int, y: Int, seed: Int): FloatArray {
        var vx = x.toUInt() * 1664525u + 1013904223u
        var vy = y.toUInt() * 1664525u + 1013904223u
        var vz = seed.toUInt() * 1664525u + 1013904223u

        vx += vy * vz
        vy += vz * vx
        vz += vx * vy

        vx = vx xor (vx shr 16)
        vy = vy xor (vy shr 16)
        vz = vz xor (vz shr 16)

        vx += vy * vz
        vy += vz * vx
        vz += vx * vy

        val inv = 1.0f / 16777216.0f
        return floatArrayOf(
            (vx shr 8).toFloat() * inv,
            (vy shr 8).toFloat() * inv,
            (vz shr 8).toFloat() * inv
        )
    }
}

/**
 * 1D Gaussian kernel weight generator used by [CiOps.gaussianBlur] and unit tests.
 */
object GaussianKernel {

    const val MAX_TAPS = 40 // half-taps including center (covers sigma up to ~13 px directly)

    data class LinearTaps(
        val count: Int,
        val offsets: FloatArray,
        val weights: FloatArray
    )

    /**
     * Generates discrete normalized Gaussian weights `w[0..radius]` where `w[0] + 2*sum(w[1..r]) = 1`.
     */
    fun discreteWeights(sigma: Float): FloatArray {
        if (sigma <= 0f) return floatArrayOf(1f)
        val halfRadius = min(MAX_TAPS * 2 - 2, max(1, ceil(sigma * 3.0).toInt()))
        val raw = DoubleArray(halfRadius + 1)
        val inv2s2 = 1.0 / (2.0 * sigma.toDouble() * sigma.toDouble())
        raw[0] = 1.0
        var sum = 1.0
        for (i in 1..halfRadius) {
            val w = exp(-(i * i) * inv2s2)
            raw[i] = w
            sum += 2.0 * w
        }
        return FloatArray(halfRadius + 1) { (raw[it] / sum).toFloat() }
    }

    /**
     * Packs discrete symmetric Gaussian taps into half as many bilinear GPU texture fetches with
     * identical analytical weights.
     */
    fun linearTaps(sigma: Float): LinearTaps {
        val w = discreteWeights(sigma)
        val offsets = FloatArray(MAX_TAPS)
        val weights = FloatArray(MAX_TAPS)
        offsets[0] = 0f
        weights[0] = w[0]
        var count = 1
        var i = 1
        while (i < w.size && count < MAX_TAPS) {
            if (i + 1 < w.size) {
                val w0 = w[i]
                val w1 = w[i + 1]
                val combined = w0 + w1
                if (combined > 1e-7f) {
                    offsets[count] = (i * w0 + (i + 1) * w1) / combined
                    weights[count] = combined
                    count++
                }
                i += 2
            } else {
                offsets[count] = i.toFloat()
                weights[count] = w[i]
                count++
                i++
            }
        }
        return LinearTaps(count, offsets, weights)
    }
}
