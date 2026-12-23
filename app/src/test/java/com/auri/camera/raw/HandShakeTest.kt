package com.auri.camera.raw

import com.auri.camera.multiframe.SRMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.max

class HandShakeTest {
    private val columns = 64
    private val rows = 48
    private val start = HandShake.of(SRMatrix.translation(3.0, -2.0), columns, rows)

    /** What the tiles should find: a shift, a turn and the bend of a rolling shutter. */
    private fun truth(c: Int, r: Int): Pair<Double, Double> {
        val u = (c + .5) / columns * 2 - 1
        val v = (r + .5) / rows * 2 - 1
        return 3.0 + .4 - .3 * v + .2 * v * v to -2.0 - .3 + .3 * u
    }

    private fun refined(hasDetail: (Int, Int) -> Boolean, wrong: (Int, Int) -> Boolean): FloatArray {
        val random = Random(3)
        return FloatArray(columns * rows * 4).also {
            for (r in 0 until rows) for (c in 0 until columns) {
                val i = (r * columns + c) * 4
                val (x, y) = truth(c, r)
                val off = if (wrong(c, r)) 1.2 else 0.0
                val sure = hasDetail(c, r)
                it[i] = if (sure) (x + off + random.nextGaussian() * .05).toFloat() else 3f
                it[i + 1] = if (sure) (y - off + random.nextGaussian() * .05).toFloat() else -2f
                it[i + 3] = if (sure) 1f else 0f
            }
        }
    }

    private fun worst(h: HandShake): Double {
        var w = 0.0
        for (r in 0 until rows) for (c in 0 until columns) {
            val (x, y) = truth(c, r)
            w = max(w, hypot(h.shifts[(r * columns + c) * 2] - x, h.shifts[(r * columns + c) * 2 + 1] - y))
        }
        return w
    }

    @Test
    fun followsTheHandAndNotTheThingsThatMove() {
        val h = start.smoothed(refined({ c, r -> (c * 7 + r * 5) % 3 != 0 }, { c, r -> c in 10..30 && r in 10..35 }))
        assertTrue("worst tile ${worst(h)}", worst(h) < .04)
    }

    @Test
    fun staysWhereItWasWithoutDetail() {
        assertSame(start, start.smoothed(refined({ c, r -> r == 0 && c < 10 }, { _, _ -> false })))
        // Detail in a corner must not bend the rest of the picture away
        val h = start.smoothed(refined({ c, r -> c < 16 && r < 14 }, { _, _ -> false }))
        assertTrue("worst tile ${worst(h)}", worst(h) < 1.0)
    }

    @Test
    fun findsTheRowsAStripNeeds() {
        // Two quads up are four pixels
        assertEquals(94 until 199, start.movingRows(100..199, 1536, 2))
        assertEquals(0 until 9, start.movingRows(0..9, 1536, 2))
        assertNull(HandShake.of(SRMatrix.translation(0.0, -100.0), columns, rows).movingRows(0..9, 1536, 2))
    }
}
