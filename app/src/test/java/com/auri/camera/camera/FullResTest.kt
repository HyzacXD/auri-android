package com.auri.camera.camera

import com.auri.camera.camera.FullRes.Way
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullResTest {
    private val normal = listOf(4096 to 3072, 4096 to 2304)
    private val full = 8192 to 6144
    private fun ways(
        keys: Set<String> = emptySet(), quad: Boolean = false, vendor: List<Pair<Int, Int>> = emptyList(),
        sizes: List<Pair<Int, Int>> = normal, fullSizes: List<Pair<Int, Int>> = emptyList(), mode: Boolean = false
    ) = FullRes.Offer(4 / 3.0, keys, quad, vendor, sizes, fullSizes, mode).ways()

    @Test
    fun makersWayComesBeforeAndroidsWay() {
        val all = ways(setOf(FullRes.XIAOMI_NAME, FullRes.MEDIATEK_NAME), true, listOf(full), normal + full, listOf(full), true)
        assertEquals(listOf(Way.XIAOMI, Way.ANDROID, Way.LISTED), all.map { it.first })
        assertEquals(listOf(Way.MEDIATEK, Way.ANDROID, Way.LISTED), ways(setOf(FullRes.MEDIATEK_NAME), sizes = normal + full, fullSizes = listOf(full), mode = true).map { it.first })
    }

    @Test
    fun nothingIsOfferedWithoutASizeOrASwitch() {
        assertEquals(emptyList<Any>(), ways(setOf(FullRes.MEDIATEK_NAME, FullRes.XIAOMI_NAME), quad = true))
        assertEquals("no switch", emptyList<Any>(), ways(vendor = listOf(full), quad = true))
        assertEquals("not a sensor of that kind", emptyList<Any>(), ways(setOf(FullRes.XIAOMI_NAME), vendor = listOf(full)))
        assertEquals("the mode cannot be asked for", emptyList<Any>(), ways(fullSizes = listOf(full)))
    }

    @Test
    fun aSwitchWithoutASizeIsGuessedAtTwiceTheNormalOne() {
        fun guess(vararg keys: String, sizes: List<Pair<Int, Int>> = normal) = FullRes.Offer(4 / 3.0, keys.toSet(), normalSizes = sizes).guess()
        assertEquals(full, guess(FullRes.MEDIATEK_NAME))
        assertEquals("no switch", null, guess())
        assertEquals("a listed size needs no guess", null, guess(FullRes.MEDIATEK_NAME, sizes = normal + full))
        assertEquals("sensor without joined pixels", null, guess(FullRes.MEDIATEK_NAME, sizes = listOf(1600 to 1200)))
    }

    @Test
    fun theLargestPictureThatFitsAndHasTheSensorsShape() {
        val sizes = listOf(16384 to 12288, 8192 to 4608, 8192 to 6144, 8000 to 6000, 9000 to 5062)
        assertEquals(listOf(Way.ANDROID to full), ways(fullSizes = sizes, mode = true))
    }

    @Test
    fun sizeTableHoldsOnlyJpegOutputs() {
        val t = intArrayOf(0x21, 8192, 6144, 0, 0x21, 4096, 3072, 1, 35, 8192, 6144, 0, 0x100, 8000, 6000, 0, 0x21, 1)
        assertEquals(listOf(8192 to 6144, 8000 to 6000), FullRes.table(t))
        assertEquals(emptyList<Any>(), FullRes.table(null))
    }

    private class Store(var value: String? = null) : FullResMemory.Store {
        override fun get() = value
        override fun put(value: String) { this.value = value }
    }

    @Test
    fun theWayThatWorkedIsRememberedAndTriedFirst() {
        val store = Store()
        FullResMemory(store, "phone").run {
            failed("2", Way.MEDIATEK)
            worked("2", Way.ANDROID)
        }
        val later = FullResMemory(store, "phone")
        assertEquals(Way.ANDROID, later.best("2"))
        assertEquals(listOf(Way.ANDROID, Way.XIAOMI, Way.MEDIATEK, Way.LISTED), Way.entries.sortedBy { later.rank("2", it) })
        assertEquals("a good guess for the other lenses", Way.ANDROID, Way.entries.minBy { later.rank("3", it) })
        assertTrue("another system", FullResMemory(store, "phone after an update").isEmpty)
        assertTrue("damaged", FullResMemory(Store("phone\nx|y"), "phone").isEmpty)
    }

    @Test
    fun aWayIsGivenUpForGoodOnlyAfterFailingInTwoRuns() {
        val store = Store()
        FullResMemory(store, "phone").run {
            failed("2", Way.ANDROID)
            failed("2", Way.ANDROID)
            assertTrue(isOut("2", Way.ANDROID))
        }
        FullResMemory(store, "phone").run {
            assertFalse(isOut("2", Way.ANDROID))
            failed("2", Way.ANDROID)
        }
        assertTrue(FullResMemory(store, "phone").isOut("2", Way.ANDROID))
    }
}
