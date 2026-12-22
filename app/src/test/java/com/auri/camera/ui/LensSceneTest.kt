package com.auri.camera.ui

import com.auri.camera.ui.intro.LensScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LensSceneTest {
    private var stops = 0
    private var opened = 0
    private fun scene(still: Boolean = false) = LensScene(still, { stops++ }, { opened++ })
    private fun LensScene.run(seconds: Double) = repeat((seconds * 60).toInt()) { advance(1 / 60f) }

    private fun LensScene.turnBy(total: Float) {
        press(3f)
        for (i in 1..40) {
            drag(3f + total * i / 40)  // across the place where the angle wraps
            advance(1 / 60f)
        }
        release()
    }

    @Test
    fun turningEitherWayOpensWithAClickPerStop() {
        for (way in listOf(1f, -1f)) {
            stops = 0
            opened = 0
            val s = scene()
            s.run(1.0)
            s.turnBy(way * 2.2f)
            s.run(1.0)
            assertEquals(8, stops)
            assertEquals(1, opened)
            s.run(LensScene.END.toDouble())
            assertTrue(s.isOver)
        }
    }

    @Test
    fun aShortTurnRestsOnAStop() {
        val s = scene()
        s.turnBy(0.6f)
        s.run(2.0)
        assertEquals(0f, (s.turn / LensScene.STEP + 0.5f) % 1 - 0.5f, 0.02f)
        assertTrue(s.turn > 0.5f)
        assertFalse(s.isOpen)
    }

    @Test
    fun tapsOpenItToo() {
        val s = scene()
        repeat(4) {
            s.press(1f)
            s.release()
            s.run(1.0)
        }
        assertTrue(s.isOpen)
    }

    @Test
    fun untouchedItOnlyStirs() {
        val s = scene()
        var most = 0f
        repeat(1200) { s.advance(1 / 60f); most = maxOf(most, s.turn) }
        assertTrue("$most", most in 0.1f..0.5f)
        assertEquals(0, stops)
        assertFalse(s.isOpen)
    }

    @Test
    fun withoutAnimationsTheNameComesAtOnce() {
        val s = scene(still = true)
        s.run(5.0)
        assertEquals(0f, s.turn, 0f)
        s.openFully()
        s.run(1.0)
        assertTrue(s.secondsOpen >= LensScene.NAME)
    }

    @Test
    fun theScaleMatchesTheStops() {
        LensScene.STOPS.forEachIndexed { i, f -> assertEquals(f, LensScene.fStop(i * LensScene.STEP), f * 0.01f) }
    }
}
