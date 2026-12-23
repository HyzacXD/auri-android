package com.auri.camera.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

class LocalToneTest {
    private val w = 320
    private val h = 200

    private fun toned(light: FloatArray, look: LocalTone.Look): FloatArray {
        val f = LocalTone.solve(light, w, h, look)
        return FloatArray(light.size) { LocalTone.shown(f[it * 2] * LocalTone.stops(light[it]) + f[it * 2 + 1]) }
    }

    private fun swing(v: FloatArray, xs: IntRange) = xs.maxOf { v[100 * w + it] } - xs.minOf { v[100 * w + it] }

    @Test
    fun nothingAskedNothingDone() {
        val r = Random(1)
        val light = FloatArray(w * h) { (0.4f + 0.3f * sin(it % w * 0.05f) + 0.1f * r.nextFloat()).coerceIn(0f, 1f) }
        val out = toned(light, LocalTone.Look(1f, 1f, 0.03f) { it })
        for (i in light.indices) assertEquals(light[i], out[i], 0.012f)
    }

    /** The point of it: a curve that darkens takes contrast out of what lies in the dark; this does not. */
    @Test
    fun darkensWithoutLosingTexture() {
        val curve = { x: Float -> x.pow(1.6f) }
        val light = FloatArray(w * h) { val x = it % w; (if (x < 160) 0.18f else 0.75f) * (1 + 0.08f * sin(x * 0.7f)) }
        val plain = FloatArray(light.size) { curve(light[it]) }
        val out = toned(light, LocalTone.Look(0.75f, 0.75f, 0.03f, curve))
        fun mean(v: FloatArray, r: IntRange) = r.map { v[100 * w + it] }.average().toFloat()
        for (r in listOf(20..130, 190..300)) {
            assertEquals("brightness follows the curve", mean(plain, r), mean(out, r), 0.03f)
            assertTrue("texture ${swing(out, r) / mean(out, r)}", swing(out, r) / mean(out, r) > swing(plain, r) / mean(plain, r))
        }
    }

    @Test
    fun edgesGetNoHalo() {
        val light = FloatArray(w * h) { if (it % w < 160) 0.15f else 0.8f }
        val curve = { x: Float -> x.pow(1.4f) }
        val out = toned(light, LocalTone.Look(0.75f, 0.7f, 0.03f, curve))
        for (x in 100..156) assertTrue("$x: ${out[100 * w + x]}", abs(out[100 * w + x] - curve(0.15f)) < 0.03f)
        for (x in 164..220) assertTrue("$x: ${out[100 * w + x]}", abs(out[100 * w + x] - curve(0.8f)) < 0.05f)
    }
}
