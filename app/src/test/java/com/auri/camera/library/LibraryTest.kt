package com.auri.camera.library

import com.auri.camera.aperture.ApertureParams
import com.auri.camera.aperture.ApertureStyle
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/** Cases of `scripts/library/main.swift`, plus damage to the files. */
class LibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    // MARK: - Policy

    /** Item 0 is the oldest. */
    private fun items(vararg sizes: Long, favorites: Set<Int> = emptySet()) =
        sizes.mapIndexed { i, s -> LibraryPolicy.Item("$i", s, i.toLong(), i in favorites) }

    private fun pruned(items: List<LibraryPolicy.Item>, cap: Long) = LibraryPolicy.idsToPrune(items, cap).map { it.toInt() }

    @Test
    fun pruning() {
        assertEquals("exactly at the cap", emptyList<Int>(), pruned(items(10, 10, 10), 30))
        assertEquals("oldest first, down to 90 %", listOf(0), pruned(items(10, 10, 10, 10), 35))
        assertEquals("stops at 90 %", listOf(0, 1), pruned(items(10, 10, 10, 10), 30))
        assertEquals("favorites are skipped", listOf(2), pruned(items(10, 10, 10, 10, favorites = setOf(0, 1)), 35))
        assertEquals("only favorites", emptyList<Int>(), pruned(items(10, 10, 10, favorites = setOf(0, 1, 2)), 5))
        assertEquals("the newest survives", listOf(0), pruned(items(10, 50), 20))
        assertEquals("0 is unlimited", emptyList<Int>(), pruned(items(10, 10, 10), 0))
        assertEquals("input order does not matter", listOf(0), pruned(items(10, 10, 10, 10).reversed(), 35))
        assertEquals("empty", emptyList<Int>(), pruned(emptyList(), 5))
        assertEquals(listOf(3_000_000_000, 0, 0), listOf(3.0, 0.0, -1.0).map(LibraryPolicy::capBytes))
    }

    private fun near(p: Pair<Double, Double>?, x: Double, y: Double) {
        assertEquals(x, p!!.first, 1e-6)
        assertEquals(y, p.second, 1e-6)
    }

    @Test
    fun focusFollowsTheCrop() {
        near(LibraryPolicy.remapFocus(.5, .5, 4000.0, 3000.0, 4.0 / 3, 65.0 / 24), .5, .5)
        val wide = LibraryPolicy.remapFocus(.2, .4, 4000.0, 3000.0, 4.0 / 3, 16.0 / 9)
        near(wide, .2, (.4 * 3000 - 375) / 2250)
        near(LibraryPolicy.remapFocus(.4, .2, 3000.0, 4000.0, 4.0 / 3, 1.0), .4, (.2 * 4000 - 500) / 3000)
        near(LibraryPolicy.remapFocus(wide!!.first, wide.second, 4000.0, 3000.0, 16.0 / 9, 4.0 / 3), .2, .4)
        assertNull(LibraryPolicy.remapFocus(.5, .05, 4000.0, 3000.0, 4.0 / 3, 65.0 / 24))
        val ratios = listOf(65.0 / 24, 4.0 / 3, 1.5, 16.0 / 9, 1.0)
        assertEquals(3, LibraryPolicy.closestRatio(4000.0, 2250.0, ratios))
        assertEquals(1, LibraryPolicy.closestRatio(3000.0, 4000.0, ratios))
    }

    // MARK: - Recipe

    private val params = RenderParams(
        filterKey = "k", filterStrength = 0.4, authenticLighting = true, sceneTier = SceneTier.DARK, zoomRatio = 2.5f,
        adjust = ColorAdjust(contrast = 12.0), exposureEV = -0.7,
        aperture = ApertureParams(enabled = true, style = ApertureStyle.HEART, focusX = .2, focusY = .3, orientation = 1),
        body = CaptureBody.XPAN, frameStyle = FrameStyle.LEICA_FILM_DARK, customSubtitle = "s", ultraHdr = true
    )

    @Test
    fun recipeKeepsEveryFieldAndTurnsTheFocusUpright() {
        val back = EditRecipe.of(params).renderParams
        assertEquals(params.copy(aperture = params.aperture.copy(focusX = .3, focusY = .8, orientation = 0)), back)
        val json = LibraryJson.encodeToString(EditRecipe.serializer(), EditRecipe.of(params))
        assertEquals(EditRecipe.of(params), LibraryJson.decodeFromString(EditRecipe.serializer(), json))
    }

    @Test
    fun strangeFieldsKeepTheirDefaultAndHarmNothingElse() {
        val r = LibraryJson.decodeFromString(
            EditRecipe.serializer(),
            """{"filterKey":"k","filterStrength":"strong","body":"9000","aperture":{"style":"new"},"zoomRatio":null,"future":[1],"exposureEV":1.5}"""
        )
        assertEquals(EditRecipe(filterKey = "k", exposureEV = 1.5), r)
    }

    // MARK: - Files

    private fun asset(time: Long, id: String = UUID.randomUUID().toString()) = AuriAsset(
        id, time, AssetSource.CAMERA, CaptureMode.NORMAL, NormalAlgo.HARDWARE_ISP, 4, 3, "master.jpg", null, "thumb.jpg", 5, false,
        ExifSnapshot.of(ExifMetadata(iso = 100), time), EditRecipe.of(params), EditRecipe.of(params)
    )

    private fun LibraryFiles.save(a: AuriAsset) {
        folder(a.id).mkdirs()
        master(a).writeText("x")
        writeSidecar(a)
    }

    @Test
    fun damagedOrMissingIndexIsRebuilt() {
        val files = LibraryFiles(temp.root)
        val all = listOf(asset(3), asset(2), asset(1))
        files.load()
        all.reversed().forEach { files.save(it) }
        val index = File(temp.root, "library_index.json")
        for (damage in listOf<(File) -> Unit>({ it.delete() }, { it.writeText("{") }, { it.writeText("{}") }, { it.writeText("") })) {
            damage(index)
            assertEquals(all, files.load())
            assertTrue(index.readText().contains(all[0].id))
        }
        // One bad entry costs nothing either
        index.writeText(index.readText().replaceFirst("\"createdAt\":3", "\"createdAt\":\"?\""))
        assertEquals(all, files.load())
    }

    @Test
    fun interruptedSavesGoAndUnknownFilesStay() {
        val files = LibraryFiles(temp.root)
        files.load()
        val good = asset(1).also { files.save(it) }
        val half = files.folder(UUID.randomUUID().toString()).apply { mkdirs(); resolve("master.jpg").writeText("x") }
        val newer = files.folder(UUID.randomUUID().toString()).apply { mkdirs(); resolve("sidecar.json").writeText("{\"v\":2}") }
        val other = File(temp.root, "assets/notes").apply { mkdirs() }
        assertEquals(listOf(good), files.load())
        assertFalse(half.exists())
        assertTrue(newer.exists() && other.exists())
    }

    @Test
    fun deletedFoldersLeaveTheIndex() {
        val files = LibraryFiles(temp.root)
        files.load()
        val a = asset(1).also { files.save(it) }
        val b = asset(2).also { files.save(it) }
        assertEquals(listOf(b, a), files.load())
        files.remove(b.id)
        files.remove("..")
        assertEquals(listOf(a), files.load())
    }

    @Test
    fun failedWriteKeepsTheOldFile() {
        val f = temp.newFile().apply { writeText("old") }
        runCatching { LibraryFiles.write(f) { it.writeText("new"); throw java.io.IOException() } }
        assertEquals("old", f.readText())
        assertEquals(1, temp.root.listFiles()!!.size)
    }
}
