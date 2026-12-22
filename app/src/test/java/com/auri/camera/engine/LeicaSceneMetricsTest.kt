package com.auri.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.pow

class LeicaSceneMetricsTest {

    @Test
    fun smoothstepMatchesStandardHermite() {
        assertEquals(0.0f, LeicaSceneMetrics.smoothstep(10f, 20f, 5f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.smoothstep(10f, 20f, 10f), 1e-6f)
        assertEquals(0.5f, LeicaSceneMetrics.smoothstep(10f, 20f, 15f), 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics.smoothstep(10f, 20f, 20f), 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics.smoothstep(10f, 20f, 30f), 1e-6f)
        // Degenerate equal edges
        assertEquals(1.0f, LeicaSceneMetrics.smoothstep(5f, 5f, 5f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.smoothstep(5f, 5f, 4.9f), 1e-6f)
    }

    @Test
    fun filmToneFormulasMatchClasses11DexExact() {
        // filmDenoise(iso): smoothstep(400, 2400, iso), 0 for non-positive / NaN
        assertEquals(0.0f, LeicaSceneMetrics.filmDenoise(0f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.filmDenoise(-100f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.filmDenoise(Float.NaN), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.filmDenoise(400f), 1e-6f)
        assertEquals(0.5f, LeicaSceneMetrics.filmDenoise(1400f), 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics.filmDenoise(2400f), 1e-6f)

        // filmDetailStrength(p50, iso)
        assertEquals(0.12f, LeicaSceneMetrics.filmDetailStrength(0.50f, 100f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.filmDetailStrength(0.50f, 1600f), 1e-6f)
        assertEquals(0.0f, LeicaSceneMetrics.filmDetailStrength(0.05f, 100f), 1e-6f)
        // Invalid ISO falls back to sIso = 0.40 -> (1 - 0.40) * 0.12 * 1.0 = 0.072
        assertEquals(0.072f, LeicaSceneMetrics.filmDetailStrength(0.50f, 0f), 1e-6f)

        // filmGamma(p50, iso)
        // Bright scene (p50 >= 0.55) -> darkF = 0 -> 1.08
        assertEquals(1.08f, LeicaSceneMetrics.filmGamma(0.60f, 100f), 1e-6f)
        // Dark scene (p50 <= 0.18), low ISO (<= 200) -> 1.08 + 0.14 = 1.22
        assertEquals(1.22f, LeicaSceneMetrics.filmGamma(0.10f, 100f), 1e-6f)
        // Dark scene (p50 <= 0.18), high ISO (>= 1600) -> 1.08 + (0.14 - 0.07) = 1.15
        assertEquals(1.15f, LeicaSceneMetrics.filmGamma(0.10f, 1600f), 1e-6f)

        // filmWhitePoint(p10, p998)
        assertEquals(1.0f, LeicaSceneMetrics.filmWhitePoint(0.10f, 0.99f), 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics.filmWhitePoint(0.10f, 0.80f), 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics.filmWhitePoint(0.70f, 0.90f), 1e-6f) // p998 - p10 = 0.20 < 0.25
        assertEquals(0.90f, LeicaSceneMetrics.filmWhitePoint(0.10f, 0.85f), 1e-6f) // max(0.90, 0.865)
        assertEquals(0.955f, LeicaSceneMetrics.filmWhitePoint(0.10f, 0.94f), 1e-6f)
    }

    @Test
    fun daylightAndIndoorFlagsMatchClasses13DexExact() {
        // Daylight: iso in (0, 64] and expNs in (0, 12_000_000]
        assertTrue(LeicaSceneMetrics.daylightFlag(iso = 50f, exposureSec = 1.0 / 500.0))
        assertTrue(LeicaSceneMetrics.daylightFlag(iso = 64f, exposureSec = 0.012))
        assertFalse(LeicaSceneMetrics.daylightFlag(iso = 65f, exposureSec = 1.0 / 500.0))
        assertFalse(LeicaSceneMetrics.daylightFlag(iso = 50f, exposureSec = 0.013))
        assertFalse(LeicaSceneMetrics.daylightFlag(iso = 0f, exposureSec = 1.0 / 500.0))

        // Indoor: iso >= 160 || expNs >= 12_000_000
        assertFalse(LeicaSceneMetrics.indoorFlag(iso = 100f, exposureSec = 1.0 / 120.0))
        assertTrue(LeicaSceneMetrics.indoorFlag(iso = 160f, exposureSec = 1.0 / 1000.0))
        assertTrue(LeicaSceneMetrics.indoorFlag(iso = 50f, exposureSec = 0.012))

        // hdrGainmapRatioMax
        assertEquals(1.06f, LeicaSceneMetrics(isIndoor = false).hdrGainmapRatioMax, 1e-6f)
        assertEquals(1.0f, LeicaSceneMetrics(isIndoor = true).hdrGainmapRatioMax, 1e-6f)
    }

    @Test
    fun analyzeRgbaFloatsAndBytesMatchAcrossWarmAndNeutralScenes() {
        val count = 64 * 64
        val warmFloats = FloatArray(count * 4)
        val warmBytes = ByteArray(count * 4)
        // Warm neutral patch (R=204/255, G=178/255, B=140/255): mx-mn = 64/255 = 0.251 < 0.30, y ~ 0.69
        for (i in 0 until count) {
            val r = 204
            val g = 178
            val b = 140
            warmBytes[i * 4] = r.toByte()
            warmBytes[i * 4 + 1] = g.toByte()
            warmBytes[i * 4 + 2] = b.toByte()
            warmBytes[i * 4 + 3] = 255.toByte()

            warmFloats[i * 4] = r / 255f
            warmFloats[i * 4 + 1] = g / 255f
            warmFloats[i * 4 + 2] = b / 255f
            warmFloats[i * 4 + 3] = 1f
        }

        val mFloat = LeicaSceneMetrics.analyzeRgbaFloats(warmFloats, count, iso = 400f, exposureSec = 1.0 / 60.0, aperture = 1.8)
        val mByte = LeicaSceneMetrics.analyzeRgbaBytes(warmBytes, count, iso = 400f, exposureSec = 1.0 / 60.0, aperture = 1.8)
        assertEquals(mFloat, mByte)

        val expectedRb = 204f / 140f
        val expectedCct = 5200f / expectedRb
        assertEquals(expectedCct, mFloat.estimatedCCT, 1.0f)
        assertTrue(mFloat.wbGainR < 1.0f)
        assertTrue(mFloat.wbGainB > 1.0f)
        assertEquals(1.0f, mFloat.wbGainG, 1e-6f)
        assertFalse(mFloat.isDaylight)
        assertTrue(mFloat.isIndoor)

        val expectedEv = LeicaSceneMetrics.ev100(1.8, 1.0 / 60.0, 400.0)
        val expectedLux = (2.5 * 2.0.pow(expectedEv)).toFloat()
        assertEquals(expectedLux, mFloat.estimatedLux, 0.5f)
    }

    @Test
    fun quantize8BitClampsAndRoundsToRgba8Levels() {
        assertEquals(0.0f, LeicaSceneMetrics.quantize8Bit(-0.5f), 0f)
        assertEquals(1.0f, LeicaSceneMetrics.quantize8Bit(1.8f), 0f)
        assertEquals(128.0f / 255.0f, LeicaSceneMetrics.quantize8Bit(0.5f), 1e-6f)
        assertEquals(64.0f / 255.0f, LeicaSceneMetrics.quantize8Bit(0.25f), 1e-6f)
        assertEquals(191.0f / 255.0f, LeicaSceneMetrics.quantize8Bit(0.75f), 1e-6f)
    }

    @Test
    fun daylightParamsMatchClasses13ScalarSetup() {
        // Daylight branch
        val dayMetrics = LeicaSceneMetrics(isDaylight = true, isIndoor = false, estimatedCCT = 4200f)
        val dayP = LeicaDaylightParams.from(dayMetrics, isVibrant = true)
        assertEquals(exp(0.008f), dayP.redGain, 1e-6f)
        assertEquals(exp(-0.008f), dayP.blueGain, 1e-6f)
        assertEquals(4.0f, dayP.neutralWarmAmp, 1e-5f) // smoothstep(3200, 5200, 4200) = 0.5 -> 0.5 * 8 = 4.0
        assertEquals(0.16f, dayP.vibranceBoost, 1e-6f)

        // Daylight out-of-range CCT falls back to fadeVal = 0.55 -> 4.4
        val dayOor = LeicaDaylightParams.from(
            LeicaSceneMetrics(isDaylight = true, isIndoor = false, estimatedCCT = 1500f),
            isVibrant = false
        )
        assertEquals(4.4f, dayOor.neutralWarmAmp, 1e-5f)
        assertEquals(0.0f, dayOor.vibranceBoost, 1e-6f)

        // Indoor warm tungsten (3000K): (200 - 333.333) * 0.0007 = -0.093333
        val indP = LeicaDaylightParams.from(
            LeicaSceneMetrics(isDaylight = false, isIndoor = true, estimatedCCT = 3000f),
            isVibrant = false
        )
        val expectedDelta = (200.0f - 1_000_000.0f / 3000.0f) * 0.0007f
        assertEquals(exp(expectedDelta), indP.redGain, 1e-6f)
        assertEquals(exp(-expectedDelta), indP.blueGain, 1e-6f)
        assertEquals(0.0f, indP.neutralWarmAmp, 1e-6f)
    }
}
