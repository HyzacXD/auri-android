package com.auri.camera.night

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NightTileMathTest {
    private val columns = 20
    private val rows = 16

    private fun flow(x: (Int) -> Float, known: (Int) -> Boolean) = FloatArray(columns * rows * 4) {
        val i = it / 4
        when (it % 4) {
            0 -> x(i)
            3 -> if (known(i)) 1f else 0f
            else -> 0f
        }
    }

    /** Tiles of brightness [mean] whose frames differ by [variance]; [other]: brightness of the frame. */
    private fun stats(variance: (Int) -> Float, mean: (Int) -> Float = { 0.5f }, other: (Int) -> Float = mean) = TileStats(
        FloatArray(columns * rows * 4) { val i = it / 4; floatArrayOf(mean(i), other(i), variance(i), variance(i) / 12)[it % 4] },
        FloatArray(columns * rows * 4) { floatArrayOf(0.01f, 0.01f, 0.0005f, 1f)[it % 4] }
    )

    @Test
    fun tilesWithoutDetailFollowTheirNeighbours() {
        val out = NightTileMath.settle(flow({ if (it % 3 == 0) 9f else 2f }) { it % 3 != 0 }, columns, rows)
        for (i in 0 until columns * rows) assertEquals("tile $i", 2f, out[i * 4], 0f)
    }

    @Test
    fun oneTileAgainstAllOthersIsAMistakeButAnObjectIsNot() {
        val alone = 8 * columns + 5
        val thing = setOf(100, 101, 102, 120, 121, 122, 140, 141, 142)
        val out = NightTileMath.settle(flow({ if (it == alone) 7f else if (it in thing) -4f else 1f }) { true }, columns, rows)
        assertEquals(1f, out[alone * 4], 0f)
        for (i in thing) assertEquals("tile $i", -4f, out[i * 4], 0f)
    }

    @Test
    fun nothingKnownMeansNoShift() =
        assertTrue(NightTileMath.settle(flow({ 5f }) { false }, columns, rows).filterIndexed { i, _ -> i % 4 < 2 }.all { it == 0f })

    @Test
    fun movementDoesNotCountAsNoise() {
        // Six of ten tiles show something that moved
        val curve = NightTileMath.noiseCurve(stats({ if (it % 10 < 6) 0.05f else 0.001f }))
        assertEquals(0.001f, curve.at(0.5f), 0.0002f)
        // Everything moved: twice the anchor's own noise is the most there can be
        assertTrue(NightTileMath.noiseCurve(stats({ 0.05f })).at(0.5f) < 0.0025f)
    }

    @Test
    fun flickerIsFoundAlongRowsAndAlongColumns() {
        for (sideways in listOf(false, true)) {
            fun lamp(i: Int) = if ((if (sideways) i % columns else i / columns) < 6) 1.06f else 0.95f
            val s = stats({ 0.001f }, other = { 0.5f / lamp(it) })
            val g = NightTileMath.flicker(s, NightTileMath.noiseCurve(s), columns, rows)
            val n = maxOf(columns, rows)
            for (i in 0 until columns * rows) {
                val x = i % columns
                val y = i / columns
                if ((if (sideways) x else y) in 5..6) continue
                assertEquals("$x, $y", lamp(i), g[y * 4] * g[(n + x) * 4], 0.02f)
            }
        }
    }

    @Test
    fun exposureComesFromTheRootsOfLight() {
        assertEquals(1.44f, NightTileMath.exposure(stats({ 0.001f }, { 0.6f }, { 0.5f })), 1e-3f)
        assertEquals(1f, NightTileMath.exposure(stats({ 0.001f }, { 0.5f }, { 0.498f })), 0f)
    }
}
