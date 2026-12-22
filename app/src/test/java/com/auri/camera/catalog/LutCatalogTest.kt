package com.auri.camera.catalog

import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.SavedPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LutCatalogTest {
    @get:Rule
    val dir = TemporaryFolder()

    private fun catalog() = LutCatalog(
        catalogJsonLoader = { File("src/main/assets/luts/catalog.json").readText() },
        bundledCubeLoader = { null },
        storageRootDir = dir.root,
        prefs = null
    )

    private fun cube(n: Int, value: (r: Int, g: Int, b: Int) -> String = { r, g, b ->
        "${r / (n - 1f)} ${g / (n - 1f)} ${b / (n - 1f)}"
    }) = buildString {
        append("TITLE \"t\" # comment\r\nLUT_3D_SIZE $n\r\nDOMAIN_MIN 0 0 0\r\n")
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) append(value(r, g, b)).append('\n')
    }

    @Test
    fun cubeSizesOutsideTwoToSixtyFiveAreRefused() {
        assertNotNull(LutCatalog.parseCubeFile(cube(2)))
        assertNull(LutCatalog.parseCubeFile("LUT_3D_SIZE 1\n0 0 0\n"))
        assertNull(LutCatalog.parseCubeFile("LUT_3D_SIZE 66\n" + "0 0 0\n".repeat(10)))
        assertNull("too few rows", LutCatalog.parseCubeFile(cube(3).lines().dropLast(3).joinToString("\n")))
        assertNull(LutCatalog.parseCubeFile("not a cube"))
    }

    @Test
    fun largestCubeShrinksTo33AndKeepsItsColors() {
        assertEquals(64, LutCatalog.parseCubeFile(cube(64))!!.dimension)
        val small = LutCatalog.parseCubeFile(cube(65))!!
        assertEquals(33, small.dimension)
        for (i in listOf(0, 7, 32)) assertEquals(i / 32f, small.rgbaFloats[i * 4], 1e-5f)
    }

    @Test
    fun cubeValuesAreClamped() {
        val c = LutCatalog.parseCubeFile(cube(2) { r, _, _ -> if (r == 0) "-0.5 .25 1e-1" else "2 1 0" })!!
        assertEquals(listOf(0f, 0.25f, 0.1f, 1f, 1f, 1f, 0f, 1f), c.rgbaFloats.take(8))
    }

    @Test
    fun importSurvivesARestartAndDeleteRemovesOnlyItsOwnFile() {
        val c = catalog()
        val e = c.importCube("My / LUT", cube(2))
        c.importCube("other", cube(2))
        assertEquals("My / LUT", e.name)
        val again = catalog()
        val stored = again.byKey(e.key)
        assertEquals(e.key, stored.key)
        assertEquals(2, again.loadCube(stored)!!.dimension)
        again.deleteCustomEntry(stored)
        assertFalse(File(stored.customPath!!).exists())
        assertEquals(1, catalog().customLutEntries().size)
        assertThrows(CubeImportException::class.java) { c.importCube("bad", "LUT_3D_SIZE 2\n") }
    }

    @Test
    fun savedRecipesSurviveARestart() {
        val p = SavedPreset("id1", "Mine", "leica_sepia", 0.7, 1, PaletteSelection(tone = 10.0), ColorAdjust(contrast = 5.0))
        catalog().saveUserPreset(p)
        assertEquals(p, catalog().byKey("preset_id1").savedPreset)
    }

    @Test
    fun oldLunaKeysAndUnknownKeysResolve() {
        val c = catalog()
        assertEquals("leica_m9_neural", c.byKey("luna_cinema").key)
        assertEquals("leica_m3_monopan", c.byKey("luna_real").key)
        assertEquals("original", c.byKey("gone").key)
    }

    @Test
    fun favoritesToggle() {
        val c = catalog()
        c.toggleFavorite("cl_pearl")
        assertTrue(c.isFavorite("cl_pearl"))
        assertEquals(listOf("cl_pearl"), c.favoriteEntries().map { it.key })
        c.toggleFavorite("cl_pearl")
        assertTrue(c.favoriteEntries().isEmpty())
    }
}
