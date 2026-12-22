package com.auri.camera.night

import com.auri.camera.night.GpuTrial.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GpuTrialTest {
    private val store = object : GpuTrial.Store {
        var value: String? = null
        override fun get() = value
        override fun put(value: String) { this.value = value }
    }

    private fun launch(driver: String = "Mali | r49") = GpuTrial(store, driver)

    @Test
    fun verdictLastsUntilTheDriverChanges() {
        assertEquals(Verdict.UNKNOWN, launch().verdict)
        launch().run { begin(); decide(Verdict.EXACT, 12.5f); end() }
        assertEquals(Verdict.EXACT, launch().verdict)
        assertEquals(12.5f, launch().millis)
        assertEquals(Verdict.UNKNOWN, launch("Mali | r50").verdict)
    }

    @Test
    fun oneInterruptedUseIsForgivenTwoInARowAreNot() {
        launch().run { decide(Verdict.FAST, 5f); begin() }          // app died
        assertEquals(Verdict.FAST, launch().verdict)
        launch().run { begin(); end(); begin() }                    // worked, then died again
        assertEquals(Verdict.FAST, launch().verdict)
        launch().begin()                                            // second death in a row
        assertEquals(Verdict.REJECTED, launch().verdict)
        assertEquals("a new driver gets a new chance", Verdict.UNKNOWN, launch("r50").verdict)
    }

    @Test
    fun crashesDuringTheTrialItselfCountToo() {
        repeat(2) { launch().begin() }
        assertEquals(Verdict.REJECTED, launch().verdict)
    }

    @Test
    fun damagedRecordsAreIgnored() {
        for (bad in listOf("", "x", "FAST|", "?|?|?|Mali | r49")) {
            store.value = bad
            assertEquals(Verdict.UNKNOWN, launch().verdict)
        }
    }

    @Test
    fun weightsComeCompleteFromTheModel() {
        val net = NightWeights(File("src/main/assets/leica_engine/iro_night_denoise.onnx").readBytes())
        assertEquals(12, net.layers.size)
        assertEquals(listOf(13 to 96, 96 to 96, 96 to 12), listOf(0, 1, 11).map { net.layers[it].run { inputs to outputs } })
        assertTrue(net.layers.sumOf { it.weights.remaining() + it.bias.remaining() } > 1_700_000)
    }
}
