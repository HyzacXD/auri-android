package com.auri.camera.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogCurvesTest {
    /** Published signals for black and middle grey (and white, where the maker names it). */
    @Test
    fun curvesHitThePublishedValues() {
        assertEquals(95.0 / 1023, VideoCurve.S_LOG3.encode(0.0), 1e-6)
        assertEquals(420.0 / 1023, VideoCurve.S_LOG3.encode(0.18), 1e-6)
        assertEquals(598.0 / 1023, VideoCurve.S_LOG3.encode(0.90), 5e-4)
        assertEquals(0.125, VideoCurve.V_LOG.encode(0.0), 1e-6)
        assertEquals(0.4233, VideoCurve.V_LOG.encode(0.18), 1e-3)
        assertEquals(0.48827, VideoCurve.APPLE_LOG.encode(0.18), 1e-3)
        assertEquals(0.391, VideoCurve.LOG_C3.encode(0.18), 1e-3)
        assertEquals(0.0928, VideoCurve.LOG_C3.encode(0.0), 1e-3)
        assertEquals(0.38, VideoCurve.HLG.encode(0.18), 5e-3)
        assertEquals(1.0, VideoCurve.HLG.encode(VideoCurve.HLG_SCALE), 1e-4)
    }

    @Test
    fun everyCurveCanBeUndoneAndHasNoStep() {
        for (c in VideoCurve.entries) {
            var last = c.encode(0.0)
            for (i in 1..3600) {
                val x = i / 1000.0
                val y = c.encode(x)
                assertTrue("$c falls at $x", y > last)
                assertTrue("$c jumps at $x", y - last < 0.02 || x < 0.01)
                assertEquals("$c at $x", x, c.decode(y), 1e-3 * (x + 0.05))
                last = y
            }
        }
    }

    @Test
    fun greyStaysGreyInEveryGamut() {
        for (c in VideoCurve.entries) for (from in listOf(Gamut.REC709, Gamut.REC2020)) {
            val m = from.matrixTo(c.gamut)
            for (r in 0..2) assertEquals("$c row $r", 1.0, m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2], 1e-9)
        }
    }

    @Test
    fun gamutsMatchPublishedMatrices() {
        val sony = Gamut.S_GAMUT3_CINE.toXyz
        val published = doubleArrayOf(0.5990839208, 0.2489255161, 0.1024464902, 0.2150758201, 0.8850685017, -0.1001443219, -0.0320658495, -0.0276583907, 1.1487819910)
        for (i in 0..8) assertEquals(published[i], sony[i], 2e-4)
        val rec709 = Gamut.REC709.toXyz
        assertEquals(0.2126, rec709[3], 1e-3)
        assertEquals(0.7152, rec709[4], 1e-3)
    }

    @Test
    fun carrierFitsCamera2AndCanBeUndone() {
        for (n in listOf(32, 64, 128)) {
            val p = Carrier.points(n)
            assertEquals(0f, p[0], 0f)
            assertEquals(1f, p[2 * n - 2], 1e-6f)
            assertEquals(1f, p[2 * n - 1], 1e-6f)
            for (i in 1 until n) assertTrue(p[2 * i] > p[2 * i - 2])
            // The camera draws straight lines between the points
            for (k in 1..999) {
                val x = k / 1000.0
                val i = (1 until n).first { p[2 * it] >= x }
                val part = (x - p[2 * i - 2]) / (p[2 * i] - p[2 * i - 2])
                val y = p[2 * i - 1] + (p[2 * i + 1] - p[2 * i - 1]) * part
                assertEquals("$n points at $x", x, Carrier.decode(y), 0.006 * x + 1e-4)
            }
        }
    }
}
