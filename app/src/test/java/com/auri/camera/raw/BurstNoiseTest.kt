package com.auri.camera.raw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

class BurstNoiseTest {
    private val s = 2.9e-3
    private val o = 1.05e-5

    /** What the shader finds for [tiles] tiles of 256 quads; the share [busy] of them holds texture or something that moved. */
    private fun measured(tiles: Int, exposure: Double = 1.0, busy: Double = 0.0, light: (Double) -> Double = { 0.002 + 0.4 * it * it }): FloatArray? {
        val r = Random(5)
        val mean = FloatArray(tiles * 4)
        val apart = FloatArray(tiles * 4)
        val own = FloatArray(tiles * 4)
        for (t in 0 until tiles) {
            val x = light(r.nextDouble())
            val extra = if (r.nextDouble() < busy) 1 + 20 * r.nextDouble() else 1.0
            for (c in 0..3) {
                fun spread(freedom: Double) = 1 + r.nextGaussian() * sqrt(2 / freedom)
                mean[t * 4 + c] = x.toFloat()
                apart[t * 4 + c] = ((s * x * (1 + exposure) + o * (1 + exposure * exposure)) * spread(255.0) * extra).toFloat()
                // Neighbouring values of a filtered picture hang together
                own[t * 4 + c] = ((s * x + o) * spread(90.0) * extra).toFloat()
            }
        }
        return BurstNoise.fit(mean, apart, own, exposure.toFloat())
    }

    private fun assertTrue(p: FloatArray?, tolerance: Double) {
        assertNotNull(p)
        for (c in 0..3) for (x in doubleArrayOf(0.004, 0.05, 0.3)) {
            assertEquals("plane $c at $x", 1.0, (p!![c * 2] * x + p[c * 2 + 1]) / (s * x + o), tolerance)
        }
    }

    @Test
    fun findsTheNoiseOfAPlainBurst() = assertTrue(measured(4000), 0.12)

    @Test
    fun textureAndMovementDoNotCountAsNoise() = assertTrue(measured(4000, busy = 0.5), 0.25)

    @Test
    fun framesOfAnotherExposureTellTheSame() {
        assertTrue(measured(4000, exposure = 4.0), 0.15)
        assertTrue(measured(4000, exposure = 0.5), 0.15)
    }

    @Test
    fun aWallOfOneBrightnessIsRightForThatBrightness() {
        val p = measured(1000, light = { 0.1 })!!
        assertEquals(1.0, (p[0] * 0.1 + p[1]) / (s * 0.1 + o), 0.12)
    }

    @Test
    fun tooFewTilesGiveNoAnswer() = assertNull(measured(40))
}
