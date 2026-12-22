package com.auri.camera.longexp

import com.auri.camera.longexp.LongExposurePacer.Step
import com.auri.camera.model.LongExposureMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class AmbilightConfigTest {
    private val scenes = AmbilightConfig.parse(File("src/main/assets/leica_engine/ambilight_parameter.xml").readText())

    @Test
    fun originalFileIsRead() {
        assertEquals(setOf(0, 1, 2, 3, 4), scenes.keys)
        assertEquals(AmbilightConfig(0.1f, 2006, 1504, 32, false, true, 1.2f, 1.1f, 0.9f), scenes[0])
        assertEquals(1.1f, scenes[1]!!.gainR)
        assertEquals(true, scenes[1]!!.temporalBlur)
    }

    @Test
    fun builtInValuesEqualTheFile() {
        for (m in LongExposureMode.entries) assertEquals(m.name, AmbilightConfig.of(m, scenes), AmbilightConfig.of(m, emptyMap()))
    }

    @Test
    fun starrySkyUsesStarTrailsNotTheCrowd() =
        assertEquals(scenes[3], AmbilightConfig.of(LongExposureMode.STARRY_SKY, scenes))

    @Test
    fun quotedNumbersWorkToo() {
        val c = AmbilightConfig.parse("<sceneMode sceneMode=\"7\"><pp_param_3>8</pp_param_3><pp_param_6>1.5F</pp_param_6></sceneMode>")
        assertEquals(16, c[7]!!.blockSize)
        assertEquals(1.5f, c[7]!!.gainR)
    }

    @Test
    fun tenFramesASecond() {
        val p = LongExposurePacer()
        val steps = (0 until 30).map { p.next(100 + it / 30.0 + 1e-6 * it) }
        assertEquals(10, steps.count { it != Step.SKIP })
        assertEquals(Step.ADD_AND_PREVIEW, steps[0])
        assertEquals(4, steps.count { it == Step.ADD_AND_PREVIEW })
    }
}
