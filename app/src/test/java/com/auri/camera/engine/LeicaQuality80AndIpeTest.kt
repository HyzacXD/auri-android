package com.auri.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM tests for `LeicaQuality80Engine` (chroma noise estimator, Y-gate, Lm9Stats classifier),
 * `PersonMask.hasPerson`, and `LeicaIpeAeEngine` (`ipe_ae_compact.json` table routing & AE scale).
 */
class LeicaQuality80AndIpeTest {

    private fun assetsDir(): File {
        val candidates = listOf(File("src/main/assets"), File("app/src/main/assets"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/assets")
    }

    @Test
    fun lowLightYGateMatchesExactPiecewiseFalloff() {
        assertEquals(1.0f, LeicaQuality80Engine.lowLightYGate(0f), 1e-6f)
        assertEquals(1.0f, LeicaQuality80Engine.lowLightYGate(56f), 1e-6f)
        assertEquals(0.86f, LeicaQuality80Engine.lowLightYGate(80f), 1e-5f)
        assertEquals(0.72f, LeicaQuality80Engine.lowLightYGate(104f), 1e-6f)
        assertEquals(0.72f, LeicaQuality80Engine.lowLightYGate(143.9f), 1e-6f)
        assertEquals(0.36f, LeicaQuality80Engine.lowLightYGate(160f), 1e-5f)
        assertEquals(0.0f, LeicaQuality80Engine.lowLightYGate(176f), 1e-6f)
        assertEquals(0.0f, LeicaQuality80Engine.lowLightYGate(255f), 1e-6f)
    }

    @Test
    fun chromaNoiseEstimatorGatesCleanAndMeasuresNoisy() {
        val sw = 64
        val sh = 64
        // Flat constant image -> 0 noise
        val flat = ByteArray(sw * sh * 4) { 128.toByte() }
        assertEquals(0.0f, LeicaQuality80Engine.estimateChromaNoiseFromRgba(flat, sw, sh), 1e-6f)

        // Checkerboard alternating both Co (R-B) and Cg (G - (R+B)/2) chroma noise -> high sigma, capped at 24.0
        val noisy = ByteArray(sw * sh * 4)
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                val p = (y * sw + x) * 4
                val flip = ((x + y) and 1) == 0
                noisy[p] = (if (flip) 150 else 110).toByte()
                noisy[p + 1] = (if (flip) 145 else 111).toByte()
                noisy[p + 2] = (if (flip) 110 else 150).toByte()
                noisy[p + 3] = 255.toByte()
            }
        }
        val sigma = LeicaQuality80Engine.estimateChromaNoiseFromRgba(noisy, sw, sh)
        assertTrue("Noisy chroma should exceed 3.0 gate, got $sigma", sigma >= 3.0f)
        assertTrue("Sigma must cap at 24.0, got $sigma", sigma <= 24.0f)
    }

    @Test
    fun lm9BucketClassifierCoversAll6Buckets() {
        fun fill(r: Int, g: Int, b: Int): ByteArray {
            val out = ByteArray(64 * 48 * 4)
            for (i in 0 until 64 * 48) {
                out[i * 4] = r.toByte()
                out[i * 4 + 1] = g.toByte()
                out[i * 4 + 2] = b.toByte()
                out[i * 4 + 3] = 255.toByte()
            }
            return out
        }

        assertEquals("plainA", LeicaQuality80Engine.classifyLm9Bucket(fill(180, 180, 180), 64, 48))
        assertEquals("plainB", LeicaQuality80Engine.classifyLm9Bucket(fill(60, 60, 60), 64, 48))
        assertEquals("skyA", LeicaQuality80Engine.classifyLm9Bucket(fill(110, 145, 220), 64, 48))
        assertEquals("vegA", LeicaQuality80Engine.classifyLm9Bucket(fill(110, 160, 100), 64, 48))
        assertEquals("vegB", LeicaQuality80Engine.classifyLm9Bucket(fill(40, 90, 40), 64, 48))

        // skyB: >12% bright sky pixels (y > 0.35, b > g+10, b > r+20) while overall meanY < 0.45
        val skyB = fill(20, 20, 20)
        for (i in 0 until (64 * 48 / 5)) {
            skyB[i * 4] = 100.toByte()
            skyB[i * 4 + 1] = 130.toByte()
            skyB[i * 4 + 2] = 200.toByte()
        }
        assertEquals("skyB", LeicaQuality80Engine.classifyLm9Bucket(skyB, 64, 48))
    }

    @Test
    fun personMaskHasPersonDetectionRules() {
        val w = 64
        val h = 64
        assertFalse(PersonMask.hasPerson(FloatArray(w * h) { 0.0f }, w, h))
        assertFalse(PersonMask.hasPerson(FloatArray(w * h) { 0.15f }, w, h))

        // Only 3 confident pixels (< 0.2% of 4096 = 8) -> false
        val tiny = FloatArray(w * h) { 0.0f }
        tiny[0] = 0.9f; tiny[1] = 0.9f; tiny[2] = 0.9f
        assertFalse(PersonMask.hasPerson(tiny, w, h))

        // Real person region (10% of pixels >= 0.8) -> true
        val person = FloatArray(w * h) { if (it < 400) 0.85f else 0.02f }
        assertTrue(PersonMask.hasPerson(person, w, h))
    }

    @Test
    fun ipeAeEngineLoadsCompactTablesAndResolvesM9AndTele() {
        val raw = File(assetsDir(), "leica_engine/ipe_ae_compact.json").readText(Charsets.UTF_8)
        val engine = LeicaIpeAeEngine.fromJson(raw)
        assertTrue(engine.isLoaded)

        // AE stylization scale bounded and responsive to lux
        val lowLuxScale = engine.aeStylizationScale(10f)
        val midLuxScale = engine.aeStylizationScale(300f)
        val highLuxScale = engine.aeStylizationScale(900f)
        assertTrue(lowLuxScale in 0.4f..1.2f)
        assertTrue(midLuxScale in 0.4f..1.2f)
        assertTrue(highLuxScale in 0.4f..1.2f)

        // Resolve M9 (zoom = 1.0) and Tele (zoom = 3.0)
        val metrics = LeicaSceneMetrics(estimatedLux = 300f, estimatedCCT = 5000f, dynamicRange = 4.0f)
        for (zoom in floatArrayOf(1.0f, 3.0f)) {
            val resolved = engine.resolveParams(metrics, zoom)
            assertNotNull("Expected resolved IPE params for zoom=$zoom", resolved)
            resolved!!
            assertEquals(257, resolved.gamma257.size)
            assertTrue(resolved.gamma257.all { it in 0.0f..1.0f })
            assertEquals(1.0f, resolved.row0[0] + resolved.row0[1] + resolved.row0[2], 1e-4f)
            assertEquals(1.0f, resolved.row1[0] + resolved.row1[1] + resolved.row1[2], 1e-4f)
            assertEquals(1.0f, resolved.row2[0] + resolved.row2[1] + resolved.row2[2], 1e-4f)
            assertTrue(resolved.aeEvMul in 0.5f..1.2f)
        }
    }
}
