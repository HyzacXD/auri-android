package com.auri.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class LeicaParamsShadingTest {

    private fun assetBytes(relPath: String): ByteArray {
        val candidates = listOf(
            File("src/main/assets/$relPath"),
            File("app/src/main/assets/$relPath")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Asset file not found: $relPath")
        return file.readBytes()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun rootM9SnapshotArchiveIsUsedNotLegend18OrPreview() {
        val m9Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M9_SNAPSHOT)
        val m10rBytes = assetBytes(LeicaParamsShadingEngine.ASSET_M10R_SNAPSHOT)
        val m3Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M3)

        // Exact SHA-256 from REUSE.md §3A confirming root snapshot variant
        assertEquals(
            "b2b7769ad97ff11205ec052f910153066c43763b7ddc2860bc3a57972e52d9eb",
            sha256Hex(m9Bytes)
        )
        assertEquals(
            "9713e4f6310b27b4e2db9d9c82c327ab7dc4aadbf49ffc805427e14ac80981c4",
            sha256Hex(m10rBytes)
        )
        assertEquals(
            "6e9217ee8c59872a3d700614681c30742df01d9bc9b44b7f2a170eeaab68052b",
            sha256Hex(m3Bytes)
        )
    }

    @Test
    fun parsesAllThreeArchivesWithExactHeadersAndSceneTrees() {
        val engine = LeicaParamsShadingEngine(
            m9Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M9_SNAPSHOT),
            m10rBytes = assetBytes(LeicaParamsShadingEngine.ASSET_M10R_SNAPSHOT),
            m3Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M3)
        )

        val expectedScenes = setOf("common", "protrait", "night", "plants", "food", "sunrise_sunset")
        val expectedZooms = floatArrayOf(0.6f, 1.0f, 3.0f, 4.3f, 10.0f)

        val m9 = engine.archiveFor(LeicaParamsShadingEngine.ParamProfile.M9)!!
        assertEquals(114, m9.lutCount)
        assertEquals(4096, m9.lutOff)
        assertEquals(expectedScenes, m9.scenes.keys)
        assertArrayEquals(expectedZooms, m9.zooms, 1e-4f)

        val m10r = engine.archiveFor(LeicaParamsShadingEngine.ParamProfile.M10R)!!
        assertEquals(108, m10r.lutCount)
        assertEquals(expectedScenes, m10r.scenes.keys)

        val m3 = engine.archiveFor(LeicaParamsShadingEngine.ParamProfile.M3)!!
        assertEquals(6, m3.lutCount)
        assertEquals(expectedScenes, m3.scenes.keys)
    }

    @Test
    fun cornersWeightsSumToOneAcrossLuxAndCctGrid() {
        val engine = LeicaParamsShadingEngine(
            m9Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M9_SNAPSHOT)
        )
        val m9 = engine.archiveFor(LeicaParamsShadingEngine.ParamProfile.M9)!!
        val tree = m9.scenes["common"]!!

        for (lux in listOf(0, 50, 150, 280, 420, 600, 1000)) {
            for (cct in listOf(2000, 2800, 3800, 5000, 6500, 8500, 10000)) {
                val weights = engine.corners(tree, lux, cct)
                assertTrue("Expected non-empty weights at lux=$lux cct=$cct", weights.isNotEmpty())
                val sum = weights.sumOf { it.second.toDouble() }.toFloat()
                assertEquals("Weights must sum to 1 at lux=$lux cct=$cct", 1.0f, sum, 1e-4f)
                for ((idx, w) in weights) {
                    assertTrue("Index out of range: $idx", idx in 0 until m9.lutCount)
                    assertTrue("Negative weight: $w", w > 0f)
                }
            }
        }
    }

    @Test
    fun blendedCubeAndShadingProduceValidRangesAndSceneFallback() {
        val engine = LeicaParamsShadingEngine(
            m9Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M9_SNAPSHOT),
            m10rBytes = assetBytes(LeicaParamsShadingEngine.ASSET_M10R_SNAPSHOT),
            m3Bytes = assetBytes(LeicaParamsShadingEngine.ASSET_M3)
        )

        for (profile in LeicaParamsShadingEngine.ParamProfile.entries) {
            val cube = engine.blendedCubeFloats(profile, scene = "common", lux = 350, cct = 5200)
            assertNotNull(cube)
            cube!!
            assertEquals(17 * 17 * 17 * 4, cube.size)
            for (i in 0 until 17 * 17 * 17) {
                val p = i * 4
                assertTrue(cube[p] in 0f..1f)
                assertTrue(cube[p + 1] in 0f..1f)
                assertTrue(cube[p + 2] in 0f..1f)
                assertEquals(1f, cube[p + 3], 0f)
            }
            // Verify R-fastest ordering: voxel (16,0,0) has high R, voxel (0,0,16) has high B
            val redCorner = 16 * 4
            val blueCorner = (16 * 17 * 17) * 4
            assertTrue("Expected high R at (16,0,0) for $profile", cube[redCorner] > 0.7f)
            assertTrue("Expected high B at (0,0,16) for $profile", cube[blueCorner + 2] > 0.7f)

            // Unknown scene name falls back cleanly to "common"
            val fallbackCube = engine.blendedCubeFloats(profile, scene = "nonexistent_scene", lux = 350, cct = 5200)
            assertArrayEquals(cube, fallbackCube!!, 1e-6f)

            // Shading across every zoom tier
            for (zoom in floatArrayOf(0.5f, 0.6f, 1.0f, 2.5f, 3.0f, 5.0f, 10.0f)) {
                val sh = engine.blendedShadingParams(profile, zoom = zoom, lux = 350, cct = 5200)
                assertEquals(8, sh.size)
                assertTrue("Expected valid p3 >= 0.1 for $profile zoom=$zoom", sh[3] >= 0.1f)
                for (v in sh) assertTrue(v.isFinite())
            }
        }

        // Empty engine falls back to DEFAULT_SHADING_PARAMS
        val emptyEngine = LeicaParamsShadingEngine()
        assertArrayEquals(
            LeicaParamsShadingEngine.DEFAULT_SHADING_PARAMS,
            emptyEngine.blendedShadingParams(LeicaParamsShadingEngine.ParamProfile.M9, 1.0f, 300, 5000),
            1e-6f
        )
    }
}
