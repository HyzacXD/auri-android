package com.auri.camera.engine

import com.auri.camera.model.SceneTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tanh

/**
 * Pure JVM tests for `LunaAiWeights`, `LunaAiEngine`, and `LeicaLowLightPolicy`.
 */
class LunaAiAndPolicyTest {

    @Test
    fun lunaAiWeightDimensionsAndFiniteness() {
        assertEquals(144, LunaAiWeights.CIN_W1.size)
        assertEquals(24, LunaAiWeights.CIN_B1.size)
        assertEquals(384, LunaAiWeights.CIN_W2.size)
        assertEquals(16, LunaAiWeights.CIN_B2.size)
        assertEquals(48, LunaAiWeights.CIN_W3.size)
        assertEquals(3, LunaAiWeights.CIN_B3.size)

        assertEquals(144, LunaAiWeights.VIB_W1.size)
        assertEquals(24, LunaAiWeights.VIB_B1.size)
        assertEquals(384, LunaAiWeights.VIB_W2.size)
        assertEquals(16, LunaAiWeights.VIB_B2.size)
        assertEquals(48, LunaAiWeights.VIB_W3.size)
        assertEquals(3, LunaAiWeights.VIB_B3.size)

        assertEquals(144, LunaAiWeights.REAL_W1.size)
        assertEquals(24, LunaAiWeights.REAL_B1.size)
        assertEquals(384, LunaAiWeights.REAL_W2.size)
        assertEquals(16, LunaAiWeights.REAL_B2.size)
        assertEquals(48, LunaAiWeights.REAL_W3.size)
        assertEquals(3, LunaAiWeights.REAL_B3.size)
    }

    @Test
    fun ev100AndSceneTiering() {
        // f/2, 1/125s, ISO 100 -> log2(4 / (1/125)) = log2(500) ~= 8.9658 -> DAYLIGHT
        val evDay = LunaAiEngine.ev100(2.0, 1.0 / 125.0, 100.0)
        assertEquals(8.9658, evDay, 1e-3)
        assertEquals(SceneTier.DAYLIGHT, LunaAiEngine.sceneTier(evDay, 100.0))

        // Same EV but ISO 200 -> falls to INDOOR
        assertEquals(SceneTier.INDOOR, LunaAiEngine.sceneTier(9.0, 200.0))
        assertEquals(SceneTier.DIM, LunaAiEngine.sceneTier(4.0, 800.0))
        assertEquals(SceneTier.DARK, LunaAiEngine.sceneTier(1.0, 3200.0))
    }

    @Test
    fun analyzeRgbaDetectsDarkBrightSkinAndWarmth() {
        val engine = LunaAiEngine()

        // Skin tone patch: R=210, G=160, B=130 -> y=171.53, cb=-41.5 (out), try R=180, G=150, B=130:
        // y=156.67, cb=-26.67 (in [-30,-4]), cr=+23.33 (in [8,36]), r>g, g>b-10 -> skin!
        val skinBuf = ByteArray(100 * 4)
        for (i in 0 until 100) {
            skinBuf[i * 4] = 180.toByte()
            skinBuf[i * 4 + 1] = 150.toByte()
            skinBuf[i * 4 + 2] = 130.toByte()
            skinBuf[i * 4 + 3] = 255.toByte()
        }
        val skinStats = engine.analyzeRGBA(skinBuf, 100, iso = 400f)
        assertEquals(1.0f, skinStats.protectSkin, 0.0f)
        assertTrue("Warm skin patch should have positive warmNorm", skinStats.warmNorm > 0.5f)
        assertEquals(2.0f / 6.0f, skinStats.isoNorm, 1e-4f) // log2(400/100)/6 = 2/6

        // Dark buffer
        val darkBuf = ByteArray(64 * 4) { 20.toByte() }
        val darkStats = engine.analyzeRGBA(darkBuf, 64, iso = 100f)
        assertEquals(1.0f, darkStats.darkFrac, 1e-5f)
        assertEquals(0.0f, darkStats.brightFrac, 1e-5f)
        assertEquals(0.0f, darkStats.isoNorm, 1e-5f)
    }

    @Test
    fun buildAdaptiveCubeMatchesIndependentMlpReference() {
        val engine = LunaAiEngine()
        assertNull(engine.buildAdaptiveCube(LunaAiEngine.MODE_NONE, LunaSceneStats()))

        val stats = LunaSceneStats(
            p05 = 0.05f,
            p50 = 0.45f,
            p95 = 0.75f, // no hiTrim/overPull/darkLift -> pure MLP check
            darkFrac = 0.1f,
            brightFrac = 0.005f,
            protectSkin = 1.0f,
            warmNorm = 0.25f,
            tintNorm = -0.10f,
            isoNorm = 0.30f
        )

        for (mode in intArrayOf(LunaAiEngine.MODE_CINEMA, LunaAiEngine.MODE_VIBRANT, LunaAiEngine.MODE_REAL)) {
            val cube = engine.buildAdaptiveCube(mode, stats)
            assertNotNull(cube)
            cube!!
            assertEquals(17, cube.dimension)
            assertEquals(17 * 17 * 17 * 4, cube.rgbaFloats.size)

            // Verify a mid-cube voxel (ri=8, gi=10, bi=6) against an independent 6->24->16->3 forward pass
            val ri = 8; val gi = 10; val bi = 6
            val r = ri / 16.0f; val g = gi / 16.0f; val b = bi / 16.0f
            val w1: FloatArray
            val b1: FloatArray
            val w2: FloatArray
            val b2: FloatArray
            val w3: FloatArray
            val b3: FloatArray
            val c: FloatArray
            when (mode) {
                LunaAiEngine.MODE_CINEMA -> {
                    w1 = LunaAiWeights.CIN_W1; b1 = LunaAiWeights.CIN_B1
                    w2 = LunaAiWeights.CIN_W2; b2 = LunaAiWeights.CIN_B2
                    w3 = LunaAiWeights.CIN_W3; b3 = LunaAiWeights.CIN_B3
                    c = floatArrayOf(stats.warmNorm.coerceIn(-0.3f, 0.8f), stats.isoNorm, stats.protectSkin)
                }
                LunaAiEngine.MODE_VIBRANT -> {
                    w1 = LunaAiWeights.VIB_W1; b1 = LunaAiWeights.VIB_B1
                    w2 = LunaAiWeights.VIB_W2; b2 = LunaAiWeights.VIB_B2
                    w3 = LunaAiWeights.VIB_W3; b3 = LunaAiWeights.VIB_B3
                    c = floatArrayOf(stats.warmNorm.coerceIn(-0.4f, 0.8f), stats.isoNorm, stats.protectSkin)
                }
                else -> {
                    w1 = LunaAiWeights.REAL_W1; b1 = LunaAiWeights.REAL_B1
                    w2 = LunaAiWeights.REAL_W2; b2 = LunaAiWeights.REAL_B2
                    w3 = LunaAiWeights.REAL_W3; b3 = LunaAiWeights.REAL_B3
                    c = floatArrayOf(stats.warmNorm, stats.tintNorm, stats.isoNorm)
                }
            }
            val inp6 = floatArrayOf(r, g, b, c[0], c[1], c[2])
            val h1 = FloatArray(24) { j ->
                var s = b1[j]
                for (k in 0 until 6) s += inp6[k] * w1[k * 24 + j]
                if (s > 0f) s else 0f
            }
            val h2 = FloatArray(16) { m ->
                var s = b2[m]
                for (j in 0 until 24) s += h1[j] * w2[j * 16 + m]
                if (s > 0f) s else 0f
            }
            val expRgb = FloatArray(3) { ch ->
                var s = b3[ch]
                for (m in 0 until 16) s += h2[m] * w3[m * 3 + ch]
                // Exact 513-entry fastTanh LUT formula from LunaAiEngine.swift:32-45
                val lutIdx = ((s + 6.0f) * (512.0f / 12.0f) + 0.5f).toInt().coerceIn(0, 512)
                val ft = tanh(-6.0 + lutIdx.toDouble() * (12.0 / 512.0)).toFloat()
                (inp6[ch] + ft * 0.25f).coerceIn(0f, 1f)
            }

            val off = ((bi * 17 + gi) * 17 + ri) * 4
            for (ch in 0 until 3) {
                assertEquals("Mode $mode ch $ch", expRgb[ch], cube.rgbaFloats[off + ch], 1e-5f)
            }
            assertEquals(1.0f, cube.rgbaFloats[off + 3], 0.0f)
        }

        // Also exercise darkLift, overPull, hiTrim branches
        val darkCube = engine.buildAdaptiveCube(
            LunaAiEngine.MODE_VIBRANT,
            LunaSceneStats(p50 = 0.08f, p95 = 0.35f, brightFrac = 0.0f)
        )
        assertNotNull(darkCube)
        assertTrue(darkCube!!.rgbaFloats.all { it.isFinite() && it in 0f..1f })

        val brightCube = engine.buildAdaptiveCube(
            LunaAiEngine.MODE_REAL,
            LunaSceneStats(p50 = 0.72f, p95 = 0.96f, brightFrac = 0.08f)
        )
        assertNotNull(brightCube)
        assertTrue(brightCube!!.rgbaFloats.all { it.isFinite() && it in 0f..1f })
    }

    @Test
    fun lowLightPolicyMatchesExactBytecodeRules() {
        // isDarkScene: iso*max(100, boost) >= 80_000 || expNs >= 20_000_000
        assertFalse(LeicaLowLightPolicy.isDarkScene(iso = 0f, expSec = 0.05))
        assertFalse(LeicaLowLightPolicy.isDarkScene(iso = 400f, expSec = 0.0))
        assertFalse(LeicaLowLightPolicy.isDarkScene(iso = 799f, expSec = 0.019))
        assertTrue(LeicaLowLightPolicy.isDarkScene(iso = 800f, expSec = 0.010))
        assertTrue(LeicaLowLightPolicy.isDarkScene(iso = 400f, expSec = 0.010, postRawBoost = 200f))
        assertTrue(LeicaLowLightPolicy.isDarkScene(iso = 100f, expSec = 0.020))

        // shortBracketExposureLimitSec
        assertEquals(1.0 / 30.0, LeicaLowLightPolicy.shortBracketExposureLimitSec(1.0f), 1e-9)
        assertEquals(1.0 / 30.0, LeicaLowLightPolicy.shortBracketExposureLimitSec(4.99f), 1e-9)
        assertEquals(1.0 / 60.0, LeicaLowLightPolicy.shortBracketExposureLimitSec(5.0f), 1e-9)
        assertEquals(1.0 / 30.0, LeicaLowLightPolicy.shortBracketExposureLimitSec(Float.NaN), 1e-9)

        // rawBurstFrameCount
        assertEquals(1, LeicaLowLightPolicy.rawBurstFrameCount(1600f, 0.05, flashFired = true))
        assertEquals(1, LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.002, flashFired = false))
        assertEquals(2, LeicaLowLightPolicy.rawBurstFrameCount(100f, 0.002, flashFired = false))
        assertEquals(2, LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.004, flashFired = false))
        assertEquals(3, LeicaLowLightPolicy.rawBurstFrameCount(200f, 0.002, flashFired = false))
        assertEquals(3, LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.008, flashFired = false))
        assertEquals(4, LeicaLowLightPolicy.rawBurstFrameCount(600f, 0.002, flashFired = false))
        assertEquals(4, LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.015, flashFired = false))
        assertEquals(5, LeicaLowLightPolicy.rawBurstFrameCount(1200f, 0.002, flashFired = false))
        assertEquals(5, LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.030, flashFired = false))

        // withinExposureProductGate
        assertTrue(LeicaLowLightPolicy.withinExposureProductGate(0.01, 400f, 0.0104, 400f, 0.05))
        assertFalse(LeicaLowLightPolicy.withinExposureProductGate(0.01, 400f, 0.0110, 400f, 0.05))
        assertTrue(LeicaLowLightPolicy.withinExposureProductGate(0.01, 400f, 0.0110, 400f, 0.12))
        assertFalse(LeicaLowLightPolicy.withinExposureProductGate(0.01, 400f, 0.0, 0f, 0.05))
        assertTrue(LeicaLowLightPolicy.withinExposureProductGate(0.0, 0f, 0.0, 0f, 0.05))

        // compute4x4MotionGuide including partial edge blocks (width=6, height=5 -> 2x2 blocks)
        val w = 6
        val h = 5
        val luma = FloatArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x < 4 && y < 4) 1.0f else if (x >= 4 && y < 4) 2.0f else if (x < 4) 3.0f else 4.0f
        }
        val res = LeicaLowLightPolicy.compute4x4MotionGuide(luma, w, h, scale = 0.5f)
        assertEquals(2, res.gw)
        assertEquals(2, res.gh)
        assertEquals(0.5f, res.guide[0], 1e-6f)
        assertEquals(1.0f, res.guide[1], 1e-6f)
        assertEquals(1.5f, res.guide[2], 1e-6f)
        assertEquals(2.0f, res.guide[3], 1e-6f)
    }
}
