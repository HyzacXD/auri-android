package com.auri.camera.night

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightLightsTest {
    private val lights = NightLights(4f)

    /** A light of true brightness [v] (1 = the stack burns out), as both frames see it. */
    private fun seen(v: Float) = lights.mix(minOf(v, 1f), minOf(v, 1f), minOf(v, 1f), v / 4, v / 4, v / 4)?.get(0) ?: v

    @Test
    fun brighterLightsStayBrighter() {
        val out = (1..40).map { seen(it / 10f) }
        out.zipWithNext { a, b -> assertTrue("$a then $b", b > a) }
        assertTrue("${out.last()}", out.last() < 1.16f)
        assertEquals("no step where it begins", 0.72f, seen(0.721f), 0.003f)
    }

    @Test
    fun darkPartsStayUntouched() = assertNull(lights.mix(0.7f, 0.5f, 0.2f, 0f, 0f, 0f))

    @Test
    fun aRedSignKeepsItsHue() {
        val out = lights.mix(1f, 0.6f, 0.4f, 0.75f, 0.15f, 0.1f)!!
        assertEquals(5f, out[0] / out[1], 0.01f)
        assertEquals(7.5f, out[0] / out[2], 0.01f)
    }

    @Test
    fun aLampThatWentOutInTheShortFrameStaysLit() {
        val out = lights.mix(1f, 1f, 1f, 0.02f, 0.02f, 0.02f)!!
        assertTrue("${out[0]}", out[0] > 0.72f)
        assertArrayEquals(floatArrayOf(out[0], out[0], out[0]), out, 1e-6f)
    }
}
