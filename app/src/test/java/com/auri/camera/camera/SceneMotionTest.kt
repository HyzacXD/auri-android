package com.auri.camera.camera

import com.auri.camera.multiframe.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sin

class SceneMotionTest {
    private val w = 360
    private val h = 480

    private fun room(x: Double, y: Double) = 0.3 + 0.08 * sin(x / 5 + sin(y / 13) * 2) + 0.08 * sin(y / 6 + sin(x / 17) * 2)
    private fun person(x: Double, y: Double) = 0.5 + 0.15 * sin(x / 4 + 1) * sin(y / 7)

    /** Frames 1/15 s apart; [hand] and [walk] in pixels of the small picture a second. */
    private fun watch(hand: Double, walk: Double): SceneMotion? {
        val r = Random(4)
        val meter = MotionMeter()
        for (n in 0 until 6) {
            val t = n / 15.0
            meter.add(GrayImage(w, h, FloatArray(w * h) {
                val x = it % w - hand * t
                val y = (it / w).toDouble()
                val inside = x - walk * t in 120.0..230.0 && y > 150
                ((if (inside) person(x - walk * t, y) else room(x, y)) + r.nextGaussian() * 0.01).toFloat()
            }), 1_000_000 + (t * 1e9).toLong())
        }
        return meter.result()
    }

    private val k = 4096.0 / 480

    @Test
    fun tellsTheHandFromPeople() {
        val still = watch(0.0, 0.0)!!
        assertTrue("$still", still.hand < 6 && still.subject == 0.0)
        val shaky = watch(8.0, 0.0)!!
        assertEquals(8 * k, shaky.hand, 8.0)
        assertEquals(0.0, shaky.subject, 0.0)
        val walking = watch(3.0, 15.0)!!
        assertEquals(3 * k, walking.hand, 8.0)
        assertEquals(15 * k, walking.subject, 20.0)
    }

    @Test
    fun saysNothingAboutAnEmptyWall() {
        val meter = MotionMeter()
        repeat(5) { meter.add(GrayImage(w, h, FloatArray(w * h) { 0.2f }), it * 66_000_000L) }
        assertNull(meter.result())
    }
}
