package com.auri.camera.night

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.abs

class NightToneMapperTest {
    private val w = 160
    private val h = 96

    private fun render(rgb: (Int, Int) -> FloatArray): IntArray {
        val p = List(3) { c -> FloatBuffer.wrap(FloatArray(w * h) { rgb(it % w, it / w)[c] }) }
        val out = ByteBuffer.allocate(w * h * 4)
        NightToneMapper.render(p[0], p[1], p[2], w, h, out)
        return IntArray(w * h * 4) { out[it].toInt() and 255 }
    }

    private fun mean(px: IntArray, x0: Int, x1: Int, c: Int): Double {
        var s = 0.0
        for (y in 0 until h) for (x in x0 until x1) s += px[(y * w + x) * 4 + c]
        return s / ((x1 - x0) * h)
    }

    @Test
    fun darkGreyIsLiftedAndStaysNeutral() {
        val px = render { x, _ -> FloatArray(3) { if (x < 16) 0.0002f else if (x < 110) 0.03f else 0.10f } }
        val g = mean(px, 60, 90, 1)
        assertTrue("0.03 is 48 in sRGB, got $g", g > 60)
        for (c in listOf(0, 2)) assertTrue(abs(mean(px, 60, 90, c) - g) < 3)
        assertTrue("black stays black", mean(px, 0, 10, 1) < 12)
        assertTrue(px.filterIndexed { i, _ -> i % 4 == 3 }.all { it == 255 })
    }

    @Test
    fun brighterStaysBrighterAndLampsKeepDetail() {
        val levels = floatArrayOf(0.001f, 0.01f, 0.03f, 0.08f, 0.2f, 0.5f, 0.9f, 1.05f)
        val px = render { x, _ -> FloatArray(3) { levels[x / 20] } }
        val seen = levels.indices.map { mean(px, it * 20 + 6, it * 20 + 14, 1) }
        assertTrue("$seen", seen.zipWithNext().all { (a, b) -> b > a })
        assertTrue("$seen", seen.last() < 254.5)
    }

    @Test
    fun colourCastIsOnlyPartlyRemoved() {
        val px = render { x, _ -> if (x % 32 < 4) FloatArray(3) { 0.0005f } else floatArrayOf(0.14f, 0.10f, 0.06f) }
        assertTrue(mean(px, 70, 90, 0) > mean(px, 70, 90, 2) + 20)
    }

    @Test
    fun noiseDoesNotBrightenAVeryDarkPhoto() {
        fun dark(noise: Float) = java.util.Random(3).let { r ->
            render { x, _ -> FloatArray(3) { (if (x < 40) 0.006f else if (x < 110) 0.014f else 0.03f) + noise * r.nextGaussian().toFloat() } }
        }
        val clean = mean(dark(0f), 0, w, 1)
        val noisy = mean(dark(0.001f), 0, w, 1)
        assertTrue("clean $clean noisy $noisy", abs(noisy - clean) < 3)
    }
}
