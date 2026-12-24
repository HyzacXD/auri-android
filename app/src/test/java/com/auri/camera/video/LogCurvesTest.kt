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

    /** The exported file does in an editor what the formulas say, also between its points. */
    @Test
    fun exportedLutsAreExactEnough() {
        val random = java.util.Random(3)
        for (curve in VideoCurve.entries.filter { it.isLog }) for (contrast in ViewContrast.entries) {
            val text = ViewLuts.cube(curve, contrast)
            assertTrue("Auri reads its own files", com.auri.camera.catalog.LutCatalog.parseCubeFile(text) != null)
            val lines = text.lines().filter { it.isNotEmpty() && it[0].isDigit() }
            val n = text.lines().first { it.startsWith("LUT_3D_SIZE") }.substringAfter(' ').toInt()
            assertEquals(n * n * n, lines.size)
            val table = DoubleArray(lines.size * 3).also { t -> lines.forEachIndexed { i, l -> l.split(' ').forEachIndexed { c, v -> t[i * 3 + c] = v.toDouble() } } }
            fun at(r: Int, g: Int, b: Int, c: Int) = table[((b * n + g) * n + r) * 3 + c]
            fun look(s: DoubleArray, c: Int): Double {
                val i = IntArray(3) { (s[it] * (n - 1)).toInt().coerceAtMost(n - 2) }
                val f = DoubleArray(3) { s[it] * (n - 1) - i[it] }
                return (0..7).sumOf { k ->
                    val d = intArrayOf(k and 1, k shr 1 and 1, k shr 2)
                    (0..2).fold(1.0) { w, a -> w * if (d[a] == 1) f[a] else 1 - f[a] } * at(i[0] + d[0], i[1] + d[1], i[2] + d[2], c)
                }
            }
            // Greys and soft colours, as in nearly every picture
            var sum = 0.0
            repeat(2_000) {
                val light = 0.18 * Math.pow(2.0, random.nextDouble() * 7 - 4)
                val s = DoubleArray(3) { curve.encode(light * (0.8 + 0.4 * random.nextDouble())) }
                val want = ViewLuts.shown(curve, contrast, s)
                for (c in 0..2) {
                    sum += kotlin.math.abs(look(s, c) - want[c])
                    assertEquals("$curve $contrast at $light", want[c], look(s, c), 0.025)
                }
            }
            assertTrue("$curve $contrast mean ${sum / 6_000}", sum / 6_000 < 0.001)
            val grey = ViewLuts.shown(curve, contrast, DoubleArray(3) { curve.encode(0.18) })
            for (c in 0..2) assertEquals("middle grey", VideoCurve.STANDARD.encode(0.18), grey[c], 1e-3)
        }
        val dark = ViewContrast.STRONG.encode(0.03)
        assertTrue("more contrast", dark < ViewContrast.NEUTRAL.encode(0.03) && ViewContrast.STRONG.encode(0.5) > ViewContrast.NEUTRAL.encode(0.5))
    }
}
