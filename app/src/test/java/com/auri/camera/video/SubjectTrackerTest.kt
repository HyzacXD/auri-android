package com.auri.camera.video

import com.auri.camera.multiframe.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

class SubjectTrackerTest {
    private val w = 288
    private val h = 512

    /** A patterned ball of radius [r] before a patterned wall. */
    private fun picture(cx: Double, cy: Double, r: Double, seed: Long, hidden: Boolean = false): GrayImage {
        val noise = Random(seed)
        return GrayImage(w, h, FloatArray(w * h) {
            val x = (it % w).toDouble()
            val y = (it / w).toDouble()
            val u = (x - cx) / r
            val v = (y - cy) / r
            val back = 0.35 + 0.08 * sin(x / 9) * sin(y / 11) + 0.05 * sin((x + y) / 23)
            val value = if (!hidden && hypot(u, v) < 1) 0.55 + 0.25 * sin(u * 5 + 1) * sin(v * 4) + 0.1 * u else back
            max(0.0, value + noise.nextGaussian() * 0.012).toFloat()
        })
    }

    private fun start(cx: Double, cy: Double, r: Double) =
        SubjectBox((cx / w).toFloat(), (cy / h).toFloat(), (2 * r / w).toFloat(), (2 * r / h).toFloat())

    private fun off(b: SubjectBox, cx: Double, cy: Double) = hypot(b.x * w - cx, b.y * h - cy)

    @Test
    fun followsAMovingSubjectThatComesCloser() {
        val t = SubjectTracker(picture(80.0, 150.0, 26.0, 0), start(80.0, 150.0, 26.0))
        for (n in 1..90) {
            val cx = 80 + n * 1.4
            val cy = 150 + n * 2.2 + 12 * sin(n / 6.0)
            val r = 26 * (1 + n / 200.0)
            val b = t.next(picture(cx, cy, r, n.toLong()))
            assertTrue("frame $n: ${off(b, cx, cy)} px", t.isSure && off(b, cx, cy) < r * 0.3)
        }
        val size = t.box(picture(0.0, 0.0, 1.0, 1)).width * w / 2
        assertEquals("grows along", 26 * 1.45, size.toDouble(), 7.0)
    }

    @Test
    fun waitsBehindATreeAndGoesOn() {
        val t = SubjectTracker(picture(140.0, 250.0, 28.0, 0), start(140.0, 250.0, 28.0))
        for (n in 1..20) t.next(picture(140.0 + n, 250.0, 28.0, n.toLong()))
        for (n in 21..35) t.next(picture(0.0, 0.0, 28.0, n.toLong(), hidden = true))
        assertFalse(t.isSure)
        assertFalse(t.isLost)
        for (n in 36..45) t.next(picture(168.0, 254.0, 28.0, n.toLong()))
        assertTrue("found again: ${off(t.box(picture(0.0, 0.0, 1.0, 1)), 168.0, 254.0)}", t.isSure && off(t.box(picture(0.0, 0.0, 1.0, 1)), 168.0, 254.0) < 8)
    }

    @Test
    fun givesUpWhenTheSubjectHasLeft() {
        val t = SubjectTracker(picture(140.0, 250.0, 28.0, 0), start(140.0, 250.0, 28.0))
        for (n in 1..60) t.next(picture(0.0, 0.0, 28.0, n.toLong(), hidden = true))
        assertTrue(t.isLost)
    }

    @Test
    fun aFaceSetsItRight() {
        val p = picture(200.0, 300.0, 24.0, 5)
        val t = SubjectTracker(picture(100.0, 300.0, 24.0, 0), start(100.0, 300.0, 24.0))
        t.correct(p, start(200.0, 300.0, 24.0))
        assertTrue(off(t.next(picture(203.0, 301.0, 24.0, 6)), 203.0, 301.0) < 5)
    }
}
