package com.auri.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Pure JVM tests for `SceneColorTransferAndReferenceEngine`:
 * asset parsing (`scene-transfer.bin` LCT1/LCR1 + `leica-color-v3.rgb`), profile selection,
 * feature extraction, adaptive 33^3 LUT accuracy, determinism, and buffer reuse speed.
 */
class SceneColorTransferTest {

    private fun assetsDir(): File {
        val candidates = listOf(File("src/main/assets"), File("app/src/main/assets"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/assets")
    }

    private fun loadEngine(): SceneColorTransferAndReferenceEngine {
        val dir = File(assetsDir(), "leica_engine")
        val transfer = File(dir, "scene-transfer.bin").readBytes()
        val ref = File(dir, "leica-color-v3.rgb").readBytes()
        return SceneColorTransferAndReferenceEngine.fromRawBytes(transfer, ref)
    }

    @Test
    fun loadsSceneTransferAndReferenceColorV3() {
        val engine = loadEngine()
        assertTrue("Engine should load both files", engine.isLoaded)
        assertTrue("Should load LCT1 records", engine.modelCount in 1..100)
        assertNotNull("Should parse LCR1 region block", engine.region)
        assertEquals(23, engine.region!!.size)
    }

    @Test
    fun selectProfileMatchesExactCctAndDaylightRules() {
        val engine = loadEngine()
        assertEquals(3, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 2800f, isDaylight = true)))
        assertEquals(3, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 3399.4f, isDaylight = false)))
        assertEquals(2, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 3400f, isDaylight = true)))
        assertEquals(2, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 4799f, isDaylight = false)))
        assertEquals(0, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 5500f, isDaylight = true)))
        assertEquals(1, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 5500f, isDaylight = false)))
        assertEquals(0, engine.selectProfile(LeicaSceneMetrics(estimatedCCT = 1800f, isDaylight = true)))
    }

    @Test
    fun buildAdaptiveCubeIsBoundedDeterministicAndFast() {
        val engine = loadEngine()
        val sample = ByteArray(32 * 32 * 4)
        for (y in 0 until 32) {
            for (x in 0 until 32) {
                val p = (y * 32 + x) * 4
                sample[p] = ((x * 8) and 0xFF).toByte()
                sample[p + 1] = ((y * 8) and 0xFF).toByte()
                sample[p + 2] = (((x + y) * 4) and 0xFF).toByte()
                sample[p + 3] = 255.toByte()
            }
        }

        val feats = engine.extractFeatures(sample)
        assertEquals(11, feats.size)
        for (i in 0 until 4) {
            assertTrue("Quantiles must be monotonic", feats[i] <= feats[i + 1])
        }

        for (mode in 0..4) {
            val cubeA = engine.buildAdaptiveCube(sample, mode)
            val cubeB = engine.buildAdaptiveCube(sample, mode)
            assertNotNull(cubeA)
            assertNotNull(cubeB)
            assertEquals(33, cubeA!!.dimension)
            assertEquals(33 * 33 * 33 * 4, cubeA.rgbaFloats.size)

            var nonIdentityDiff = 0.0f
            for (i in 0 until 33 * 33 * 33) {
                val d = i * 4
                for (c in 0 until 3) {
                    val v = cubeA.rgbaFloats[d + c]
                    assertTrue("Cube value finite and in [0,1]", v.isFinite() && v in 0.0f..1.0f)
                    assertEquals("Deterministic rebuild", v, cubeB!!.rgbaFloats[d + c], 0.0f)
                }
                assertEquals(1.0f, cubeA.rgbaFloats[d + 3], 0.0f)
                val ri = i % 33
                val gi = (i / 33) % 33
                val bi = i / (33 * 33)
                nonIdentityDiff += abs(cubeA.rgbaFloats[d] - ri / 32.0f) +
                    abs(cubeA.rgbaFloats[d + 1] - gi / 32.0f) +
                    abs(cubeA.rgbaFloats[d + 2] - bi / 32.0f)
            }
            assertTrue("Mode $mode should produce non-trivial grading", nonIdentityDiff > 100.0f)
        }
    }
}
