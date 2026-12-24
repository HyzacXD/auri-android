package com.auri.camera.longexp

import com.auri.camera.model.LongExposureMode
import org.junit.Assert.assertEquals
import org.junit.Test

class FramePaceTest {
    private val kept = HashMap<String, Float>()
    private val pace = FramePace({ kept[it] ?: 0f }, { k, v -> kept[k] = v })
    private val water = LongExposureMode.SILKY_WATER

    @Test
    fun startsCarefullyAndGrowsWithTheSpeed() {
        assertEquals(2048, pace.edge(water, 3008))
        assertEquals("less than the scene wants is never exceeded", 2006, pace.edge(LongExposureMode.NEON_TRAILS, 2006))
        pace.learn(water, 90, 8.0, 1920, 1440)
        assertEquals(3008, pace.edge(water, 3008))
        pace.learn(water, 90, 15.0, 1920, 1440)
        assertEquals(2048, pace.edge(water, 3008))
        pace.learn(water, 90, 45.0, 1920, 1440)
        assertEquals(1600, pace.edge(water, 3008))
        assertEquals("other scenes learn for themselves", 2048, pace.edge(LongExposureMode.LIGHT_PAINTING, 3008))
        assertEquals("stars take their time", 4012, pace.edge(LongExposureMode.STAR_TRAILS, 4012))
    }

    @Test
    fun aFewFramesTeachNothing() {
        pace.learn(water, 5, 200.0, 1920, 1440)
        assertEquals(2048, pace.edge(water, 3008))
    }

    @Test
    fun shortExposuresComeMoreOftenOnlyOnFastPhones() {
        assertEquals(1 / 30.0, pace.interval(water, 0.010, 1920, 1440), 1e-6)
        pace.learn(water, 90, 6.0, 1920, 1440)
        assertEquals(1 / 60.0, pace.interval(water, 0.010, 1920, 1440), 1e-6)
        assertEquals("never shorter than the exposure", 0.050, pace.interval(water, 0.050, 1920, 1440), 1e-6)
        pace.learn(water, 90, 30.0, 1920, 1440)
        assertEquals(1 / 30.0, pace.interval(water, 0.010, 1920, 1440), 1e-6)
    }

    @Test
    fun missedFramesAreCounted() {
        val t = FrameTally()
        for (n in 0L..12L) t.came(n * 33_000_000)
        for (n in listOf(2L, 3L, 5L, 6L, 10L)) t.used(n * 33_000_000)
        assertEquals(5, t.count)
        assertEquals(9, t.offered)
        assertEquals(33.0, t.everyMs, 1e-6)
    }
}
