package com.auri.camera.camera

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class FocusControllerTest {
    private var controls = Controls()
    private var degrees = 0.0
    private var broken = false
    private val sounds = ArrayList<String>()

    private fun TestScope.focus() = FocusController(
        backgroundScope, { controls = it(controls) }, { if (broken) throw IOException("gone") else 7 },
        { reset -> if (reset) degrees = 0.0; degrees },
        object : CaptureFeedback {
            override fun focusLocked() { sounds += "beep" }
            override fun haptic(strength: Haptic) { sounds += strength.name }
        }
    )

    @Test
    fun tapHoldsUntilThePhoneTurnsAway() = runTest {
        val f = focus()
        f.tap(.2f to .3f)
        runCurrent()
        assertTrue(f.ui.value.isTapActive && f.ui.value.isAdjusting)
        assertEquals(Focus.Single, controls.focus)
        assertFalse(controls.aeLock)
        f.onState(6, 4, 2) // older than the trigger
        runCurrent()
        assertFalse(f.ui.value.isSettled)
        f.onState(8, 4, 2)
        runCurrent()
        assertTrue(f.ui.value.isSettled && controls.aeLock)
        assertEquals(listOf("beep"), sounds)
        advanceTimeBy(5_000)
        assertTrue("held while the phone is still", f.ui.value.isTapActive)
        degrees = 20.0
        advanceTimeBy(200)
        assertEquals(FocusUi(), f.ui.value)
        assertEquals(Controls(), controls)
    }

    @Test
    fun lockStaysAndANewTapReplacesIt() = runTest {
        val f = focus()
        f.lock(.5f to .5f)
        runCurrent()
        f.onState(8, 5, null)
        runCurrent()
        assertEquals(listOf("HEAVY", "beep"), sounds)
        degrees = 90.0
        advanceTimeBy(60_000)
        assertTrue(f.ui.value.isLocked)
        f.tap(.1f to .1f)
        assertFalse(f.ui.value.isLocked)
        assertEquals(.1f to .1f, controls.point)
        f.resume()
        advanceTimeBy(10_000)
        assertNull(controls.point)
        assertEquals("the replaced scan never reported", 2, sounds.size)
    }

    @Test
    fun aSilentCameraDoesNotHangTheReticle() = runTest {
        val f = focus()
        f.tap(.5f to .5f)
        advanceTimeBy(3_400)
        assertTrue(f.ui.value.isSettled)
        broken = true
        f.tap(.5f to .5f)
        runCurrent()
        assertEquals(FocusUi(), f.ui.value)
    }
}
