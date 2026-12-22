package com.auri.camera.engine

import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.FilterEntry
import com.auri.camera.model.LeicaGlobalStyle
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImagePipelineRoutingTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val entries: List<FilterEntry> =
        json.decodeFromString(File("src/main/assets/luts/catalog.json").readText())

    private fun table(name: String): List<List<String>> =
        javaClass.getResource("/pipeline/$name")!!.readText().trim().lines().map { it.split('\t') }

    private fun name(p: LeicaFilterPipeline): String = when (p) {
        is LeicaFilterPipeline.LeicaColorV3 -> "leicaColorV3:${p.mode}"
        is LeicaFilterPipeline.AiSceneLeica -> "aiSceneLeica:${p.scene}"
        LeicaFilterPipeline.CameraLookCLU1 -> "cameraLookCLU1"
        LeicaFilterPipeline.XPanMono -> "xpanMono"
        else -> p.toString().replaceFirstChar { it.lowercase() }
    }

    /** `routes.tsv` was transcribed from `ImagePipeline.swift` by a separate script. */
    @Test
    fun everyCatalogEntryTakesTheIosRoute() {
        val routes = table("routes.tsv")
        assertEquals(253, entries.size)
        assertEquals(routes.map { it[0] }, entries.map { it.key })
        for ((entry, row) in entries.zip(routes)) {
            for (low in listOf(false, true)) assertEquals(entry.key, row[1], name(LeicaFilterPipeline.resolve(entry, low)))
        }
    }

    @Test
    fun importedCubeWinsOverItsName() {
        val e = FilterEntry(cat = "Custom", name = "x", key = "cl_mine", customPath = "/x.cube")
        assertSame(LeicaFilterPipeline.CustomUserCube, LeicaFilterPipeline.resolve(e))
    }

    @Test
    fun badgesFollowTheRoute() {
        assertNull(LeicaFilterPipeline.CubeMadrid.badge)
        assertEquals("M3", LeicaFilterPipeline.XPanMono.badge)
        assertEquals("V3", LeicaFilterPipeline.LeicaColorV3(2).badge)
    }

    @Test
    fun xpanTablesMatchTheFilmFormula() {
        val byKey = entries.associateBy { it.key }
        val rows = table("xpan_nodes.tsv")
        assertEquals(entries.count { it.xpan != null } * 6, rows.size)
        for (row in rows) {
            val cube = ImagePipeline.buildXPanCube(byKey.getValue(row[0]).xpan!!)
            val (r, g, b) = row.subList(1, 4).map { it.toInt() }
            for (c in 0 until 3) {
                val got = cube.rgbaFloats[((b * 17 + g) * 17 + r) * 4 + c]
                assertEquals("${row[0]} $r,$g,$b channel $c", row[4 + c].toFloat(), got, 2e-6f)
            }
        }
    }

    @Test
    fun vignettesAndGrainNeverAddUp() {
        fun amounts(key: String, style: LeicaGlobalStyle, strength: Double = 1.0, preview: Boolean = false, adjust: ColorAdjust = ColorAdjust()): FinishAmounts {
            val e = entries.first { it.key == key }
            return FinishAmounts.of(e, LeicaFilterPipeline.resolve(e), style, adjust, strength, preview)
        }
        assertEquals(0.72, amounts("leica_m9_neural", LeicaGlobalStyle.AUTHENTIC).vignette, 1e-9)
        assertEquals(0.62, amounts("leica_m9_vibrant", LeicaGlobalStyle.AUTHENTIC).vignette, 1e-9)
        assertEquals(0.24, amounts("original", LeicaGlobalStyle.VIBRANT).vignette, 1e-9)
        val look = FilterEntry(cat = "Camera Looks", name = "x", key = "cl_x", vignette = 0.5f, grain = 0.5f)
        val own = FinishAmounts.of(look, LeicaFilterPipeline.resolve(look), LeicaGlobalStyle.OFF, ColorAdjust(), 1.0, false)
        assertEquals("camera looks draw their own", 0.0, own.vignette, 0.0)
        assertEquals(0.0, own.grain, 0.0)
        assertEquals(0.13, amounts("leica_m9_neural", LeicaGlobalStyle.OFF, strength = 0.5).grain, 1e-9)
        assertEquals(0.0, amounts("leica_m9_neural", LeicaGlobalStyle.OFF, preview = true).grain, 0.0)
        val boosted = amounts("leica_m9_neural", LeicaGlobalStyle.OFF, 1.8, adjust = ColorAdjust(vignetteBoost = 100.0))
        assertEquals("capped", 1.0, boosted.vignette, 0.0)
    }

    @Test
    fun previewMetricsAreReusedForATenthOfASecond() {
        var now = 0L
        var measured = 0
        val slot = PreviewMetricsCache { now }.scene
        fun read() = slot.get { measured++; LeicaSceneMetrics() }
        read()
        now = 99_000_000; read()
        assertEquals(1, measured)
        now = 100_000_000; read()
        assertEquals(2, measured)
    }

    @Test
    fun doubleExposureTableAddsLight() {
        fun expected(a: Int, b: Int): Int {
            val lin = (Math.pow(a / 255.0, 2.2) + Math.pow(b / 255.0, 2.2)) * 0.5 * 1.3
            return (Math.pow(lin.coerceIn(0.0, 1.0), 1 / 2.2) * 255 + 0.5).toInt()
        }
        for (a in 0..255 step 5) for (b in 0..255 step 3) {
            assertTrue("$a+$b", kotlin.math.abs(expected(a, b) - ImagePipelinePhotos.blended(a, b)) <= 1)
        }
        assertEquals(255, ImagePipelinePhotos.blended(255, 255))
        assertEquals(0, ImagePipelinePhotos.blended(0, 0))
    }

    @Test
    fun stripHeightsKeepGlowBlocksWhole() {
        for (w in listOf(100, 4000, 8160, 16320)) assertEquals(0, ImagePipeline.stripRows(w) % StripStats.ROW_ALIGN)
        assertEquals(480, ImagePipeline.stripRows(8160))
        assertEquals(0, StripStats.ROW_ALIGN % StripStats.GLOW_FACTOR)
    }
}
