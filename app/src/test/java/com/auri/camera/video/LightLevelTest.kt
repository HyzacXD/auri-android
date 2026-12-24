package com.auri.camera.video

import com.auri.camera.aperture.ApertureParams
import com.auri.camera.ui.camera.VideoSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
import kotlin.math.sin

class LightLevelTest {
    /** Light of a scene at a place of a 9:16 frame. */
    private fun scene(u: Double, v: Double) = 0.18 * 2.0.pow(1.6 * sin(u * 7) + 1.2 * sin(v * 9 + 1))

    /** The signal for a frame of [aspect]; a wider one shows more at the sides. */
    private fun picture(aspect: Double, signal: (Double) -> Double, light: (Double, Double) -> Double = ::scene) = FloatArray(48 * 64 * 4) { i ->
        val x = ((i / 4) % 48 + 0.5) / 48
        val y = (i / 4 / 48 + 0.5) / 64
        signal(light((x - 0.5) * aspect / (9.0 / 16) + 0.5, y)).toFloat()
    }

    private fun usual() = LightLevel.cells(picture(0.75, VideoCurve.STANDARD::encode), 0.75) { LightLevel.decode(null, it) }

    @Test
    fun aBrighterHlgPictureIsTakenBack() {
        // This maker's HLG is 1.5 stops brighter than the standard says
        val hlg = LightLevel.cells(picture(9.0 / 16, { VideoCurve.HLG.encode(it * 2.83) }), 9.0 / 16) { LightLevel.decode(LightSource.HLG, it) }
        assertEquals(1 / 2.83, LightLevel.factor(usual(), hlg)!!, 0.03)
    }

    /** The vivo X300 Pro needs 0.23; a little less was once taken for nonsense, and its log film came out two stops too bright. */
    @Test
    fun aMuchBrighterHlgPictureIsTakenBackToo() {
        for (k in listOf(4.35, 5.5, 7.0)) {
            // Its highlights end where those of the usual picture do
            val hlg = LightLevel.cells(picture(9.0 / 16, { VideoCurve.HLG.encode((it * k).coerceAtMost(3.75)) }), 9.0 / 16) { LightLevel.decode(LightSource.HLG, it) }
            assertEquals("$k", 1 / k, LightLevel.factor(usual(), hlg)!!, 0.1 / k)
        }
    }

    @Test
    fun twoMeasurementsHaveToAgree() {
        assertTrue(LightLevel.agree(0.23, 0.24))
        assertFalse(LightLevel.agree(0.23, 0.30))
    }

    @Test
    fun aCorrectPictureStays() {
        val carrier = LightLevel.cells(picture(9.0 / 16, { Carrier.encode(it / 2) }), 9.0 / 16) { 2 * LightLevel.decode(LightSource.CARRIER, it) }
        assertEquals(1.0, LightLevel.factor(usual(), carrier)!!, 0.05)
    }

    @Test
    fun anotherSceneOrTheDarkSaysNothing() {
        val other = LightLevel.cells(picture(9.0 / 16, VideoCurve.HLG::encode) { u, v -> 0.18 * 2.0.pow(3 * sin(u * 23 + v * 31)) * if (u > v) 6.0 else 0.2 }, 9.0 / 16) { LightLevel.decode(LightSource.HLG, it) }
        assertNull(LightLevel.factor(usual(), other))
        assertNull(LightLevel.factor(DoubleArray(48) { 0.001 }, DoubleArray(48) { 0.002 }))
    }

    @Test
    fun settingsOfTheFirstVersionKeepWhatTheyDid() {
        val off = VideoSettings.fromFirst("""{"size":"UHD","denoise":"STRONG","skinWarmth":0.4,"fStop":4.0}""")
        assertEquals(VideoParams(size = VideoSize.UHD, aperture = ApertureParams(fStop = 4.0)), off)
        assertFalse(off.grades)
        val on = VideoSettings.fromFirst("""{"portrait":true,"skinWarmth":0.4,"fStop":4.0}""")
        assertTrue(on.grades && on.aperture.enabled && on.aperture.fStop == 4.0 && on.skinWarmth == 0.4)
        assertFalse(VideoSettings.fromFirst("""{"portrait":true,"bokeh":false}""").aperture.enabled)
    }
}
