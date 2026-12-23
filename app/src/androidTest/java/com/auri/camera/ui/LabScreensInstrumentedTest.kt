package com.auri.camera.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.GpuContext
import com.auri.camera.library.AuriAsset
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.update.UpdateChannel
import com.auri.camera.ui.common.AuriTheme
import com.auri.camera.ui.filters.FilterLibraryScreen
import com.auri.camera.ui.lab.LabEditor
import com.auri.camera.ui.lab.LabRoot
import com.auri.camera.ui.lab.LabSource
import com.auri.camera.ui.lab.LabTab
import com.auri.camera.ui.library.LibraryScreen
import com.auri.camera.ui.settings.FramePickerScreen
import com.auri.camera.ui.settings.SettingsScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Uses the screens as a person would. Screenshots go to `files/shots`. */
@RunWith(AndroidJUnit4::class)
class LabScreensInstrumentedTest {
    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "ui-test-library")
    private lateinit var store: LibraryStore
    private val settings by lazy { AppSettings.shared }
    private val catalog by lazy { LutCatalog.getInstance(context) }

    @Before
    fun fill() {
        root.deleteRecursively()
        store = LibraryStore(root) { LibraryStore.Options(enabled = true, keepDng = true, capGigabytes = 0.0) }
        runBlocking { store.isLoaded.first { it } }
    }

    @After
    fun clean() {
        root.deleteRecursively()
    }

    private fun scene(w: Int = 1200, h: Int = 900): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
        val c = Canvas(it)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0xFF3F6FA8.toInt(), 0xFFE8B27A.toInt(), Shader.TileMode.CLAMP)
        c.drawPaint(p)
        p.shader = null
        p.color = 0xFF2F4A2C.toInt()
        c.drawRect(0f, h * 0.72f, w.toFloat(), h.toFloat(), p)
        p.color = 0xFFC2412D.toInt()
        c.drawCircle(w * 0.3f, h * 0.6f, h * 0.16f, p)
    }

    private fun shoot(mode: CaptureMode = CaptureMode.NORMAL, params: RenderParams = RenderParams(), dng: Boolean = false): AuriAsset = runBlocking {
        val picture = scene()
        store.saveCapture(
            LibraryStore.Master.Image(picture), picture, params, ExifMetadata(make = "vivo", model = "X300 Pro", focal35 = 24, fNumber = 1.57, exposureTime = 0.01, iso = 125),
            mode, NormalAlgo.HARDWARE_ISP, if (dng) byteArrayOf(1) else null
        )
        store.pendingSaves.first { it == 0 }
        store.assets.value.first()
    }

    private val renders = AtomicInteger()

    private fun editor(a: AuriAsset) = LabEditor(LabSource.Asset(a), store) { base, params, exif, framed ->
        renders.incrementAndGet()
        GpuContext.stills.submit { ImagePipeline.getInstance(context).renderFull(this, base, params, exif, true, framed) }
    }

    private fun shot(name: String) {
        rule.waitForIdle()
        Thread.sleep(400)  // until the frame is on the screen
        val file = File(context.filesDir, "shots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun waitFor(ms: Long = 20_000, condition: () -> Boolean) = rule.waitUntil(ms, condition)
    private fun <T> onMain(block: () -> T): T = rule.runOnIdle(block)

    @Test
    fun editorSavesRecipeAndAlbumPicture() {
        val a = shoot()
        val e = onMain { editor(a) }
        waitFor { e.image != null }
        val first = renders.get()
        onMain { repeat(40) { i -> e.edit { p -> p.copy(exposureEV = i / 40.0) } } }
        waitFor { store.asset(a.id)!!.recipe.exposureEV == 39 / 40.0 }
        rule.waitForIdle()
        assertTrue("stale previews are skipped: ${renders.get() - first}", renders.get() - first < 10)
        assertNull("the album picture waits for the end", store.asset(a.id)!!.editedAt)
        onMain { e.close() }
        waitFor { store.asset(a.id)!!.editedAt != null }
        assertEquals(a.initialRecipe, store.asset(a.id)!!.initialRecipe)
    }

    @Test
    fun cropMovesTheFocusAndResetsWork() {
        val a = shoot(params = RenderParams(frameStyle = FrameStyle.LEICA_FILM_DARK, autoFrame = true, body = CaptureBody.PHOTO_43, zoomRatio = 3f))
        val e = onMain { editor(a) }
        onMain {
            e.setFocus(0.5, 0.05)
            e.setBody(CaptureBody.XPAN)
            assertNull("cropped away", e.params.aperture.uprightFocus)
            e.setBody(CaptureBody.PHOTO_43)
            e.setFocus(0.2, 0.5)
            e.setBody(CaptureBody.RATIO_169)
            assertEquals(0.2, e.params.aperture.focusX!!, 1e-6)
            e.resetToUngraded()
            assertEquals(RenderParams(body = CaptureBody.RATIO_169, zoomRatio = 3f, lensAperture = 1.57, exposureSec = 0.01), e.params)
            e.resetToAsShot()
            assertEquals(a.initialRecipe.renderParams, e.params)
            e.close()
        }
    }

    @Test
    fun labFromPhotoToAlbumAndBack() {
        // The real store of the app; emptied afterwards
        val real = LibraryStore.getInstance(context, settings)
        assertTrue("only on a test device", runBlocking { real.isLoaded.first { it }; real.assets.value.isEmpty() })
        store = real
        try {
            val a = shoot(params = RenderParams(filterKey = "leica_authentic"))
            var closed = false
            rule.setContent { AuriTheme { LabRoot(null) { closed = true } } }
            val picture = hasContentDescription("Photo preview", substring = true)
            waitFor { rule.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
            shot("lab_looks")

            rule.onNodeWithText("Aperture").performClick()
            rule.onNode(picture).performTouchInput { click(Offset(width * 0.3f, height * 0.6f)) }
            waitFor { real.asset(a.id)!!.recipe.aperture.enabled }
            val f = real.asset(a.id)!!.recipe.aperture
            assertEquals(0.3, f.focusX!!, 0.01)
            assertEquals(0.6, f.focusY!!, 0.01)
            waitFor(60_000) { rule.onAllNodes(hasTextNode("Preparing depth model…")).fetchSemanticsNodes().isEmpty() }
            shot("lab_aperture")

            rule.onNode(picture).performTouchInput { down(center); advanceEventTime(400) }
            rule.mainClock.advanceTimeBy(400)
            rule.onNodeWithText("BEFORE (Ungraded)").assertIsDisplayed()
            rule.onNode(picture).performTouchInput { up() }
            assertEquals("holding does not focus", 0.3, real.asset(a.id)!!.recipe.aperture.focusX!!, 0.01)

            for (t in listOf(LabTab.LIGHT, LabTab.ADJUST, LabTab.CROP)) {
                rule.onNodeWithText(t.title).performClick()
                shot("lab_${t.title.lowercase()}")
            }
            rule.onNodeWithContentDescription("More").performClick()
            rule.onNodeWithText("Info").performClick()
            rule.onNodeWithText("1200 × 900 (1.1 MP)").assertIsDisplayed()
            shot("lab_info")
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

            rule.onNodeWithText("Library").performClick()
            rule.onNodeWithText("Auri Library").assertIsDisplayed()
            waitFor { real.asset(a.id)!!.editedAt != null }
            rule.onNode(hasContentDescription("Photo,", substring = true)).performClick()
            waitFor { rule.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(picture).performTouchInput { swipeDown(center.y, center.y + 900f, 250) }
            waitFor { closed }
        } finally {
            runBlocking { real.clearAll().join() }
        }
    }

    private fun hasTextNode(text: String) = androidx.compose.ui.test.hasText(text)

    @Test
    fun albumFiltersSelectsAndDeletes() {
        shoot()
        shoot(CaptureMode.NIGHT)
        val x = shoot(params = RenderParams(body = CaptureBody.XPAN), dng = true)
        runBlocking { store.toggleFavorite(x.id).join() }
        var exported = emptyList<AuriAsset>()
        rule.setContent { AuriTheme { LibraryScreen(store, null, {}, {}, { exported = it }, {}) } }
        val photos = hasContentDescription("Photo,", substring = true)
        fun count() = rule.onAllNodes(photos).fetchSemanticsNodes().size
        waitFor { count() == 3 }
        val still = hasContentDescription("Photo, still developing")
        store.beginDeveloping("new", scene(120, 90))
        waitFor { rule.onAllNodes(still).fetchSemanticsNodes().size == 1 }
        shot("album")
        store.endDeveloping("new")
        waitFor { count() == 3 }
        rule.onNodeWithText("Night").performClick()
        assertEquals(1, count())
        rule.onNodeWithText("All").performClick()
        rule.onNodeWithText("Select").performClick()
        rule.onAllNodes(photos)[0].performClick()
        rule.onAllNodes(photos)[1].performClick()
        rule.onNodeWithText("2 Selected").assertIsDisplayed()
        shot("album_selecting")
        rule.onNodeWithText("Delete").performClick()
        rule.onNodeWithText("Delete 2 photos from Auri Library?").assertIsDisplayed()
        rule.onAllNodes(hasTextNode("Delete")).let { it[it.fetchSemanticsNodes().size - 1].performClick() }
        waitFor { store.assets.value.size == 1 }
        rule.onNodeWithText("Select").performClick()
        rule.onAllNodes(photos)[0].performClick()
        rule.onNodeWithText("Export").performClick()
        assertEquals(1, onMain { exported.size })
    }

    @Test
    fun looksCanBeFoundPinnedAndChosen() {
        val before = settings.filterKey.value to settings.pinnedFavorites.value
        try {
            var closed = false
            rule.setContent { AuriTheme { FilterLibraryScreen(settings, catalog, {}, {}) { closed = true } } }
            shot("filters")
            rule.onNodeWithText("Leica Signature").performClick()
            shot("filters_collection")
            rule.onNodeWithText("Back").performClick()
            rule.onNodeWithContentDescription("Search looks").performTextInput("velvia")
            waitFor { rule.onAllNodes(hasTextNode("1 MATCHES")).fetchSemanticsNodes().isNotEmpty() }
            val name = catalog.byKey("xpan_velvia50").name
            rule.onNodeWithContentDescription("Pin $name").performClick()
            assertTrue(settings.isPinnedFavorite("xpan_velvia50") || before.second.size >= 5)
            rule.onNodeWithText(name).performClick()
            assertTrue(closed)
            assertEquals("xpan_velvia50", settings.filterKey.value)
        } finally {
            settings.setFilterKey(before.first)
            settings.setPinnedFavorites(before.second)
        }
    }

    @Test
    fun settingsChangeTheRealValues() {
        val grid = settings.showGrid.value
        val algo = settings.normalAlgo.value
        val channel = settings.updateChannel.value
        var checks = 0
        try {
            rule.setContent { AuriTheme { SettingsScreen(settings, store, { "REPORT TEXT" }, {}, {}, {}, updateStatus = "You're up to date", onCheckNow = { checks++ }) } }
            shot("settings")
            rule.onNodeWithText("Capture Engine").performScrollTo().performClick()
            rule.onAllNodes(hasTextNode(NormalAlgo.PROCESS_ZERO.label)).let { it[it.fetchSemanticsNodes().size - 1].performClick() }
            assertEquals(NormalAlgo.PROCESS_ZERO, settings.normalAlgo.value)
            rule.onNodeWithText("3×3 Composition Grid").performScrollTo().performClick()
            assertEquals(!grid, settings.showGrid.value)
            rule.onNodeWithText("Check Now").performScrollTo().performClick()
            assertEquals(1, checks)
            rule.onNodeWithText("Update Channel").performClick()
            rule.onNodeWithText(UpdateChannel.DEV.label).performClick()
            assertEquals(UpdateChannel.DEV, settings.updateChannel.value)
            assertEquals("another channel is asked at once", 2, checks)
            rule.onNodeWithText("You're up to date").assertIsDisplayed()
            shot("settings_update")
            rule.onNodeWithText("Camera & Iro Capabilities").performScrollTo().performClick()
            rule.onNodeWithText("REPORT TEXT").performScrollTo().assertIsDisplayed()
            shot("settings_end")
        } finally {
            settings.setUpdateChannel(channel)
            settings.setShowGrid(grid)
            settings.setNormalAlgo(algo)
        }
    }

    @Test
    fun updatePageExplainsThePermissionFirst() {
        val said = ArrayList<String>()
        var may = false
        var state by androidx.compose.runtime.mutableStateOf<com.auri.camera.update.UpdateState>(com.auri.camera.update.UpdateState.Idle)
        val release = com.auri.camera.update.Release(99, "9.9", "https://github.com/HyzacXD/auri-android/releases/tag/v9.9")
        val details = com.auri.camera.update.ReleaseDetails("## New\n- **Night** is better", com.auri.camera.update.ReleaseApk("", 104_536_580, null))
        rule.setContent {
            AuriTheme {
                com.auri.camera.ui.settings.UpdateScreen(
                    release, details, null, state, { may }, { said += "allow" }, { said += "download" }, { said += "cancel" }, { said += "install" },
                    { said += "retry" }, { said += "github" }, { said += "close" }
                )
            }
        }
        rule.onNodeWithText("Night is better").assertIsDisplayed()
        shot("update")
        val button = androidx.compose.ui.test.hasText("Download and Install", substring = true)
        rule.onNode(button).performClick()
        rule.onNodeWithText("Let Auri install its updates?").assertIsDisplayed()
        shot("update_why")
        assertEquals("nothing before the explanation", emptyList<String>(), said)
        rule.onNodeWithText("Use GitHub Instead").performClick()
        rule.onNode(button).performClick()
        rule.onNodeWithText("Continue").performClick()
        may = true
        rule.onNode(button).performClick()
        assertEquals(listOf("github", "allow", "download"), said)
        state = com.auri.camera.update.UpdateState.Loading(40_000_000, 104_536_580)
        shot("update_loading")
        rule.onNodeWithText("Cancel").performClick()
        state = com.auri.camera.update.UpdateState.Ready(99, java.io.File("x"), false)
        rule.onNodeWithText("Install").performClick()
        rule.onNodeWithText("Settings").performClick()
        assertEquals(listOf("cancel", "install", "close"), said.takeLast(3))
    }

    @Test
    fun choosingAFrameTurnsItOn() {
        val before = settings.frameStyle.value to settings.autoFrame.value
        try {
            settings.setAutoFrame(false)
            rule.setContent { AuriTheme { FramePickerScreen(settings, scene(), ExifMetadata(make = "vivo", model = "X300 Pro"), {}) } }
            rule.onNodeWithText("Leica Classic White").performClick()
            assertEquals(FrameStyle.LEICA_CLASSIC_WHITE to true, settings.frameStyle.value to settings.autoFrame.value)
            waitFor { rule.onAllNodes(hasContentDescription("Preview of Leica Classic White")).fetchSemanticsNodes().isNotEmpty() }
            Thread.sleep(500)
            shot("frames")
        } finally {
            settings.setFrameStyle(before.first)
            settings.setAutoFrame(before.second)
        }
    }

    @Test
    fun rulerAndSlidersAnswerToAccessibility() {
        var stop = 2.0
        rule.setContent { AuriTheme { com.auri.camera.ui.common.ApertureRuler(stop) { stop = it } } }
        rule.onNodeWithContentDescription("Aperture").performSemanticsAction(SemanticsActions.SetProgress) { it(7f) }
        rule.waitForIdle()
        assertEquals(8.0, stop, 0.0)
        assertNotNull(rule.onNodeWithContentDescription("Aperture").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        rule.onNodeWithContentDescription("Aperture").performTouchInput { swipe(center, center + Offset(200f, 0f), 200) }
        rule.waitForIdle()
        assertNotEquals(8.0, stop, 0.0)
    }
}
