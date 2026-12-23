package com.auri.camera.longexp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameFitTest {
    @Test
    fun aJumpIsRefusedAndTheRestGoesOn() {
        val fit = FrameFit()
        repeat(5) { assertTrue(fit.accepts(0.97f)) }
        assertFalse(fit.accepts(0.35f))
        assertTrue("a bus passes", fit.accepts(0.65f))
        assertTrue(fit.accepts(0.95f))
    }

    @Test
    fun waterThatNeverHoldsStillIsKept() {
        val fit = FrameFit()
        for (e in listOf(0.40f, 0.35f, 0.45f, 0.30f, 0.38f)) assertTrue("$e", fit.accepts(e))
    }
}
