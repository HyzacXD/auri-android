package com.auri.camera.longexp

import com.auri.camera.multiframe.GrayImage
import com.auri.camera.multiframe.SRMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class FrameTrackerTest {
    private val w = 502
    private val h = 376

    private fun scene(x: Double, y: Double) = 0.4 + 0.10 * sin(x / 5 + sin(y / 13) * 2) + 0.10 * sin(y / 6 + sin(x / 17) * 2)

    /** The scene as a hand sees it: turned by [deg] around the middle and shifted. */
    private fun move(dx: Double, dy: Double, deg: Double): SRMatrix {
        val a = Math.toRadians(deg)
        val cx = w / 2.0
        val cy = h / 2.0
        return SRMatrix(doubleArrayOf(cos(a), -sin(a), cx - cos(a) * cx + sin(a) * cy + dx, sin(a), cos(a), cy - sin(a) * cx - cos(a) * cy + dy, 0.0, 0.0, 1.0))
    }

    private fun picture(map: SRMatrix, noise: Double, seed: Long, car: (Int, Int) -> Double? = { _, _ -> null }): GrayImage {
        val back = map.inverse!!
        val r = Random(seed)
        return GrayImage(w, h, FloatArray(w * h) {
            val x = it % w
            val y = it / w
            ((car(x, y) ?: scene(back.x(x.toDouble(), y.toDouble()), back.y(x.toDouble(), y.toDouble()))) + r.nextGaussian() * noise).toFloat()
        })
    }

    private fun worst(a: SRMatrix, b: SRMatrix) = listOf(20.0 to 20.0, 480.0 to 20.0, 20.0 to 350.0, 480.0 to 350.0)
        .maxOf { (x, y) -> hypot(a.x(x, y) - b.x(x, y), a.y(x, y) - b.y(x, y)) }

    @Test
    fun followsAHandThroughNoise() {
        val t = FrameTracker(picture(SRMatrix.IDENTITY, 0.01, 1))
        var map = SRMatrix.IDENTITY
        for (n in 1..12) {
            val truth = move(n * 1.3, n * -0.9, n * 0.12)
            map = t.find(picture(truth, 0.01, 1L + n), map)!!
            assertTrue("frame $n: ${worst(map, truth)} px", worst(map, truth) < 0.25)
        }
    }

    @Test
    fun ignoresACarThatFillsAThirdOfThePicture() {
        val t = FrameTracker(picture(SRMatrix.IDENTITY, 0.005, 1) )
        val truth = move(2.0, 1.0, 0.1)
        val map = t.find(picture(truth, 0.005, 2) { x, y -> if (y > 250) scene(x + 6.0, y + 0.0) else null }, SRMatrix.IDENTITY)
        assertNotNull(map)
        assertTrue("${worst(map!!, truth)} px", worst(map, truth) < 0.4)
    }

    @Test
    fun waterInTheLowerHalfDoesNotTiltThePicture() {
        val water = { x: Int, y: Int -> if (y > 215) 0.4 + 0.12 * sin(x / 6.0) + 0.05 * sin(y / 4.0) else null }
        val later = { x: Int, y: Int -> if (y > 215) 0.4 + 0.12 * sin((x - 2 - (y - 215) * 0.01) / 6.0) + 0.05 * sin(y / 4.0 + 0.3) else null }
        val t = FrameTracker(picture(SRMatrix.IDENTITY, 0.005, 1, water))
        val truth = move(0.7, -0.4, 0.05)
        val map = t.find(picture(truth, 0.005, 2, later), SRMatrix.IDENTITY)!!
        assertTrue("${worst(map, truth)} px", worst(map, truth) < 0.3)
    }

    @Test
    fun saysWhenItCannotTell() {
        val t = FrameTracker(picture(SRMatrix.IDENTITY, 0.005, 1))
        assertNull(t.find(picture(move(90.0, 40.0, 0.0), 0.005, 2), SRMatrix.IDENTITY))
        val sky = GrayImage(w, h, FloatArray(w * h) { 0.3f })
        assertNull(FrameTracker(sky).find(sky, SRMatrix.IDENTITY))
    }

    @Test
    fun noiseIsMeasuredByBrightness() {
        val side = StreamNoise.PATCHES * StreamNoise.PATCH
        val r = Random(5)
        fun frame(shift: Float) = FloatArray(side * side * 4).also { v ->
            for (i in 0 until side * side) {
                val patch = i / side / 16
                val light = patch / 32f
                // A third of the picture moves
                val moved = if (i % side / 16 % 3 == 0) shift * (i % 2) else 0f
                val n = (r.nextGaussian() * (0.002 + 0.01 * light)).toFloat()
                for (c in 0..2) v[i * 4 + c] = light + n + moved
            }
        }
        val k = StreamNoise.measure(frame(0f), frame(0.2f)).knots
        for (i in 1..6) {
            val light = i / 7f * i / 7f
            assertEquals("brightness $light", 0.002f + 0.01f * light, k[i], 0.0012f)
        }
    }
}
