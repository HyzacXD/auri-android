package com.auri.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraHdrTest {
    private fun lights(w: Int = 200, h: Int = 120, gray: (Int, Int) -> Int) = UltraHdr.highlights(w, h) { buffer, y, count ->
        for (row in 0 until count) for (x in 0 until w) buffer[row * w + x] = gray(x, y + row).let { 255 shl 24 or (it shl 16) or (it shl 8) or it }
    }

    private fun UltraHdr.Highlights.at(x: Int, y: Int) = stops[y / UltraHdr.CELL * width + x / UltraHdr.CELL]

    @Test
    fun aLampShinesAndTheRoomStaysAsItIs() {
        val l = lights { x, y -> if (x in 80..99 && y in 40..59) 255 else 90 }
        assertTrue("lamp ${l.at(90, 50)}", l.at(90, 50) > 1.5f)
        assertEquals(0f, l.at(20, 20), 0f)
        assertEquals(0f, l.at(180, 100), 0f)
    }

    @Test
    fun aWhiteWallDoesNotGlare() {
        val wall = lights { x, _ -> if (x < 150) 250 else 90 }.at(50, 50)
        assertTrue("wall $wall", wall in 0.3f..0.9f)
    }

    @Test
    fun aDarkPictureStaysDark() {
        assertTrue(lights { x, _ -> x / 3 }.stops.max() <= 0.3f)
        assertEquals(0f, lights { _, _ -> 0 }.stops.max(), 0f)
    }

    @Test
    fun coloredLightsCountAndOddSizesFit() {
        val red = UltraHdr.highlights(203, 121) { b, y, n ->
            for (r in 0 until n) for (x in 0 until 203) b[r * 203 + x] = if (x in 80..99 && y + r in 40..59) 0xFFFF1010.toInt() else 0xFF303030.toInt()
        }
        assertEquals(51, red.width)
        assertEquals(31, red.height)
        assertTrue("neon ${red.at(90, 50)}", red.at(90, 50) > 0.1f)
        assertTrue(red.stops.all { it.isFinite() && it >= 0 && it <= red.maxStops })
    }

    @Test
    fun brighterNeverShinesLess() {
        val l = lights(1024, 8) { x, _ -> x / 4 }
        for (x in 1 until l.width) assertTrue("at $x", l.stops[x] >= l.stops[x - 1] - 1e-6f)
    }
}
