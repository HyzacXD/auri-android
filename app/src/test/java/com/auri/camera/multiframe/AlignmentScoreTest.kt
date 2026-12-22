package com.auri.camera.multiframe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

class AlignmentScoreTest {
    private fun rgb(v: Int, a: Int = 255) = (a shl 24) or (v shl 16) or (v shl 8) or v

    @Test
    fun countsMatchesEdgesAndCappedOutliers() {
        val w = 100
        val h = 80
        val ref = IntArray(w * h) { rgb(if (it % w < 50) 60 else 160) }
        val same = AlignmentScore.of(ref, ref, w, h, 18f)
        assertEquals(0f, same.robustMad, 0f)
        assertEquals(1f, same.inliers, 0f)
        assertEquals("one column of 80 is an edge", 1f / 80, same.edges, 1e-6f)
        // A quarter of the counted area is wrong by 200 levels; the cap is 36
        val moved = IntArray(w * h) { if (it % w in 10 until 30) rgb(255) else ref[it] }
        val s = AlignmentScore.of(ref, moved, w, h, 18f)
        assertEquals(0.75f, s.inliers, 1e-6f)
        assertTrue(s.unclampedMad > 4 * s.robustMad)
        assertEquals("the edge is still in place", 1f, s.edgeInliers, 0f)
        val hidden = IntArray(w * h) { if (it % w < 60) 0 else ref[it] }
        assertEquals("mostly outside the frame", 0f, AlignmentScore.of(ref, hidden, w, h, 18f).inliers, 0f)
    }

    /** Noise must not pull the result to half pixels, where interpolation hides it. */
    @Test
    fun refinerFindsTheShiftInNoise() {
        val w = 200
        val h = 160
        val fw = w + 2 * SubPixelRefiner.MARGIN
        val fh = h + 2 * SubPixelRefiner.MARGIN
        fun shot(dx: Double, dy: Double, noise: Double, seed: Long): FloatArray {
            val r = Random(seed)
            val out = FloatArray(fw * fh * 4)
            for (y in 0 until fh) for (x in 0 until fw) {
                val u = x - dx
                val v = y - dy
                val c = 0.45 + 0.13 * sin(u * 0.31 + 2 * sin(v * 0.05)) + 0.13 * sin(v * 0.27 + u * 0.09) + 0.08 * sin(u * 0.9 - v * 0.7)
                for (k in 0..2) out[(y * fw + x) * 4 + k] = (c * (1 - 0.1 * k) + r.nextGaussian() * noise).toFloat()
                out[(y * fw + x) * 4 + 3] = 1f
            }
            return out
        }
        for ((dx, dy) in listOf(0.0 to 0.0, 0.31 to -0.18, -1.62 to 2.4, 0.05 to 0.44)) for (noise in listOf(0.0, 0.03)) {
            val (ax, ay) = SubPixelRefiner.refine(shot(0.0, 0.0, noise, 1), shot(dx, dy, noise, 2), w, h)
            println("shift $dx $dy noise $noise -> $ax $ay")
            assertTrue("$dx,$dy noise $noise gave $ax,$ay", abs(ax + dx) < 0.03 && abs(ay + dy) < 0.03)
        }
    }
}
