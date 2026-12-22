package com.auri.camera.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CiMathTest {

    @Test
    fun toneCurveIdentityAndIosShoulderKnots() {
        val id = ToneCurveSpline.solve(
            Point2F(0f, 0f),
            Point2F(0.25f, 0.25f),
            Point2F(0.5f, 0.5f),
            Point2F(0.75f, 0.75f),
            Point2F(1f, 1f)
        )
        for (i in 0..100) {
            val x = i / 100f
            assertEquals(x, ToneCurveSpline.evaluate(id, x), 1e-5f)
        }

        // Exact iOS Process Zero shoulder curve from ImagePipeline.swift:268
        val pts = listOf(
            Point2F(0.0f, 0.0f),
            Point2F(0.25f, 0.245f),
            Point2F(0.50f, 0.51f),
            Point2F(0.78f, 0.79f),
            Point2F(1.0f, 0.992f)
        )
        val curve = ToneCurveSpline.solve(pts[0], pts[1], pts[2], pts[3], pts[4])
        for (p in pts) {
            assertEquals(p.y, ToneCurveSpline.evaluate(curve, p.x), 1e-5f)
        }
        // Monotonically increasing across [0, 1]
        var prev = -1f
        for (i in 0..100) {
            val v = ToneCurveSpline.evaluate(curve, i / 100f)
            assertTrue("Expected monotonic curve at i=$i: $v >= $prev", v >= prev - 1e-6f)
            prev = v
        }
    }

    @Test
    fun temperatureTintIdentityAndLeicaBlueDirection() {
        val id = TemperatureTintMath.adaptationMatrixColumnMajor(6500f, 0f, 6500f, 0f)
        val expectedId = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        for (i in 0 until 9) assertEquals(expectedId[i], id[i], 1e-6f)

        // leica_blue (ImagePipeline.swift:2716): neutral=(6500,0) -> targetNeutral=(9300,0) MUST shift cooler (more blue, less red)
        val coolMat = TemperatureTintMath.adaptationMatrixColumnMajor(6500f, 0f, 9300f, 0f)
        val coolGrey = TemperatureTintMath.applyLinearRgb(coolMat, 0.5f, 0.5f, 0.5f)
        assertTrue("Cool target 9300K should boost blue > red: ${coolGrey.toList()}", coolGrey[2] > coolGrey[0] + 0.05f)

        // Warm target (3500K) MUST shift warmer (more red, less blue)
        val warmMat = TemperatureTintMath.adaptationMatrixColumnMajor(6500f, 0f, 3500f, 0f)
        val warmGrey = TemperatureTintMath.applyLinearRgb(warmMat, 0.5f, 0.5f, 0.5f)
        assertTrue("Warm target 3500K should boost red > blue: ${warmGrey.toList()}", warmGrey[0] > warmGrey[2] + 0.1f)

        // Positive target tint shifts toward magenta (reduces green relative to R/B)
        val magMat = TemperatureTintMath.adaptationMatrixColumnMajor(6500f, 0f, 6500f, 50f)
        val magGrey = TemperatureTintMath.applyLinearRgb(magMat, 0.5f, 0.5f, 0.5f)
        assertTrue("Positive tint should shift toward magenta (green < red): ${magGrey.toList()}", magGrey[1] < magGrey[0])
    }

    @Test
    fun perspectiveHomographyIdentityAndGeneralQuad() {
        val w = 100f
        val h = 60f
        val invId = PerspectiveHomography.inverseQuadToUnitSquareColumnMajor(
            topLeft = Point2F(0f, 0f),
            topRight = Point2F(w, 0f),
            bottomLeft = Point2F(0f, h),
            bottomRight = Point2F(w, h)
        )
        val mid = PerspectiveHomography.project(invId, 50f, 30f)
        assertEquals(0.5f, mid.x, 1e-5f)
        assertEquals(0.5f, mid.y, 1e-5f)

        // General trapezoid quad maps all 4 destination corners back to unit square corners
        val tl = Point2F(12f, 8f)
        val tr = Point2F(88f, 14f)
        val bl = Point2F(4f, 56f)
        val br = Point2F(96f, 52f)
        val invTrap = PerspectiveHomography.inverseQuadToUnitSquareColumnMajor(tl, tr, bl, br)
        val pTL = PerspectiveHomography.project(invTrap, tl.x, tl.y)
        val pTR = PerspectiveHomography.project(invTrap, tr.x, tr.y)
        val pBL = PerspectiveHomography.project(invTrap, bl.x, bl.y)
        val pBR = PerspectiveHomography.project(invTrap, br.x, br.y)
        assertEquals(0f, pTL.x, 1e-4f); assertEquals(0f, pTL.y, 1e-4f)
        assertEquals(1f, pTR.x, 1e-4f); assertEquals(0f, pTR.y, 1e-4f)
        assertEquals(0f, pBL.x, 1e-4f); assertEquals(1f, pBL.y, 1e-4f)
        assertEquals(1f, pBR.x, 1e-4f); assertEquals(1f, pBR.y, 1e-4f)
    }

    @Test
    fun gaussianKernelWeightsSumToOne() {
        for (sigma in listOf(0.5f, 1.0f, 2.5f, 6.0f, 12.0f)) {
            val w = GaussianKernel.discreteWeights(sigma)
            var sum = w[0].toDouble()
            for (i in 1 until w.size) sum += 2.0 * w[i]
            assertEquals(1.0, sum, 1e-4)

            val lin = GaussianKernel.linearTaps(sigma)
            var linSum = lin.weights[0].toDouble()
            for (i in 1 until lin.count) linSum += 2.0 * lin.weights[i]
            assertEquals(1.0, linSum, 1e-4)
        }
    }

    @Test
    fun pcgRandomUniformStats() {
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        val n = 64
        for (y in 0 until n) {
            for (x in 0 until n) {
                val rgb = PcgRandom.hashRgb(x, y, 42)
                for (c in rgb) {
                    assertTrue("Out of [0, 1): $c", c >= 0f && c < 1f)
                }
                sumR += rgb[0]; sumG += rgb[1]; sumB += rgb[2]
            }
        }
        val count = (n * n).toDouble()
        assertTrue(abs(sumR / count - 0.5) < 0.03)
        assertTrue(abs(sumG / count - 0.5) < 0.03)
        assertTrue(abs(sumB / count - 0.5) < 0.03)
    }

    @Test
    fun float16CodecRoundTrip() {
        val values = floatArrayOf(0f, -0f, 1f, -1f, 0.5f, 0.25f, 2.75f, 100f, -42.5f, 65504f, 0.0001f)
        for (v in values) {
            val h = Float16Codec.floatToHalfBits(v)
            val back = Float16Codec.halfBitsToFloat(h)
            val tol = maxOf(1e-4f, abs(v) * 1e-3f)
            assertEquals("Half round-trip failed for $v", v, back, tol)
        }
    }

    @Test
    fun shaderErrorAnnotationHighlightsFailingLine() {
        val src = "#version 310 es\nvoid main() {\n    bad_symbol = 1;\n}"
        val log = "ERROR: 0:3: 'bad_symbol' : undeclared identifier"
        val annotated = GlChecks.annotateShaderSource(src, log)
        assertTrue(annotated.contains(">>>   3:     bad_symbol = 1;"))
        assertTrue(annotated.contains("      1: #version 310 es"))
    }

    @Test
    fun closeResultSafelyClosesNestedCollectionsAndHandlesCycles() {
        var closes = 0
        fun makeCloseable() = AutoCloseable { closes++ }

        val a = makeCloseable()
        val b = makeCloseable()
        val c = makeCloseable()
        val d = makeCloseable()
        val e = makeCloseable()
        val f = makeCloseable()
        val throwing = AutoCloseable {
            closes++
            throw RuntimeException("simulated close error")
        }

        val cyclic = ArrayList<Any>()
        cyclic.add(a)
        cyclic.add(throwing)
        cyclic.add(arrayOf(b, Pair(c, Triple(d, e, mapOf("k" to f)))))
        cyclic.add(cyclic) // self-reference cycle

        GpuContext.closeResultSafely(cyclic)
        assertEquals(7, closes)
    }
}
