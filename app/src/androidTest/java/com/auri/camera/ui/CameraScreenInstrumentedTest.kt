package com.auri.camera.ui

import android.Manifest
import android.graphics.Bitmap
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.MainActivity
import com.auri.camera.audio.AuriSounds
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.ui.camera.CameraViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The app itself, used by hand. Screenshots go to `files/shots`. */
@RunWith(AndroidJUnit4::class)
class CameraScreenInstrumentedTest {
    private val hand = Hand()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings get() = AppSettings.shared
    private lateinit var activity: ActivityScenario<MainActivity>
    private lateinit var vm: CameraViewModel
    private val density = context.resources.displayMetrics.density

    @Before
    fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        settings.setBody(CaptureBody.PHOTO_43)
        settings.setFilterKey("original")
    }

    private fun launch(introDone: Boolean = true) {
        settings.setHasCompletedIntro(introDone)
        activity = ActivityScenario.launch(MainActivity::class.java)
        activity.onActivity { vm = it.camera }
        if (introDone) running()
    }

    private fun running() = waitFor { vm.engine.status.value.isRunning && vm.engine.framesDrawnForTest > 5 }

    @After
    fun tearDown() {
        waitFor(60_000) { vm.engine.processingCount.value == 0 && vm.library.pendingSaves.value == 0 }
        activity.close()
        kotlinx.coroutines.runBlocking { vm.library.clearAll().join() }
        context.contentResolver.delete(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName)
        )
    }

    private fun waitFor(ms: Long = 25_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!condition()) {
            if (System.currentTimeMillis() > end) {
                shot("failed")
                throw AssertionError("not after $ms ms; ${vm.engine.status.value} ${vm.engine.capture.value} zoom ${vm.engine.zoom.value} toast ${vm.toast}")
            }
            Thread.sleep(30)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var r: Result<T>? = null
        instrumentation.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }


    private fun shot(name: String, after: Long = 600): Bitmap {
        Thread.sleep(after)
        val b = instrumentation.uiAutomation.takeScreenshot()
        val file = File(context.filesDir, "shots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return b
    }

    @Test
    fun introLeadsThroughTheTourToTheCamera() {
        launch(introDone = false)
        assertFalse("the camera waits for the intro", vm.engine.status.value.isRunning)
        shot("intro_hold")
        val orb = hand.bounds("Begin")
        hand.down(orb.exactCenterX(), orb.exactCenterY())
        Thread.sleep(300)
        assertTrue("let go too early, it starts again", hand.sees("Begin"))
        Thread.sleep(700)
        hand.up()
        waitFor { hand.sees("Explore") }
        Thread.sleep(3_200)
        shot("intro_greeting")
        hand.tap("Explore")
        shot("intro_tour1")
        hand.tap("TAP ANYWHERE TO CONTINUE")
        Thread.sleep(400)
        shot("intro_tour2")
        hand.tap("TAP ANYWHERE TO CONTINUE")
        waitFor { settings.hasCompletedIntro.value }
        running()
    }

    @Test
    fun viewfinderFocusZoomAndShutter() {
        launch()
        val picture = shot("camera_photo")
        // The camera's picture must be in the middle of the screen, not a black hole
        val px = (0 until 64).map { picture.getPixel(picture.width * (it % 8 + 1) / 9, picture.height * (30 + it / 8 * 3) / 100) }
        assertTrue("black viewfinder", px.count { (it and 0xFFFFFF) != 0 } > 32)

        val finder = hand.bounds("Viewfinder")
        val (fx, fy) = hand.at(finder, 0.3f, 0.6f)
        hand.tap(fx, fy)
        waitFor { vm.focusPoint != null }
        assertEquals(0.3f, vm.focusPoint!!.x, 0.01f)
        assertEquals(0.6f, vm.focusPoint!!.y, 0.01f)
        assertEquals(0.6, vm.aperture.params.value.focusY!!, 0.01)
        shot("camera_focus")
        hand.down(finder.exactCenterX(), finder.exactCenterY())
        waitFor { vm.engine.focusUi.value.isLocked }
        hand.up()
        Thread.sleep(300)
        assertTrue("lifting the finger keeps the lock", vm.engine.focusUi.value.isLocked)
        shot("camera_lock")
        hand.tap(fx, fy)
        waitFor { !vm.engine.focusUi.value.isLocked && vm.focusPoint == null }

        hand.tap("Exposure compensation", y = 0.25f)
        Thread.sleep(400)
        assertEquals(1.5f, onMain { vm.manual.ev }, 0.11f)
        repeat(2) { hand.tap("Exposure compensation") }
        Thread.sleep(400)
        assertEquals(0f, onMain { vm.manual.ev }, 0f)

        hand.tap("Shutter")
        waitFor(60_000) { vm.engine.lastPhoto.value != null }
        waitFor(60_000) { vm.library.assets.value.size == 1 }

        // The front camera can zoom
        hand.tap("Switch to the front camera")
        waitFor { vm.engine.status.value.let { it.isFront && it.isRunning } }
        hand.pinch(finder.exactCenterX(), finder.exactCenterY(), 60f, 170f)
        waitFor { vm.engine.zoom.value.zoom > 2 }
        assertNull("a pinch is not a tap", vm.focusPoint)
        val before = vm.engine.zoom.value.zoom
        val lens = hand.bounds("1 times", part = true)
        hand.down(lens.exactCenterX(), lens.exactCenterY())
        hand.drag(-120 * density, 0f)
        waitFor { vm.dialOpen && vm.engine.zoom.value.zoom > before * 1.5 }
        shot("camera_dial")
        hand.up()
        hand.tap("Close zoom dial")
        hand.tap("Switch to the back camera")
        waitFor { vm.engine.status.value.let { !it.isFront && it.isRunning } }
    }

    @Test
    fun tabsMenusSheetsAndPages() {
        launch()
        hand.tap("XPAN")
        Thread.sleep(300)
        assertEquals(CaptureBody.XPAN, settings.body.value)
        shot("camera_xpan")
        hand.tap("PHOTO")
        Thread.sleep(300)
        assertEquals("back to the last photo format", CaptureBody.PHOTO_43, settings.body.value)

        hand.tap("HQ")
        Thread.sleep(300)
        assertEquals(CaptureMode.HQ, onMain { vm.mode })
        assertEquals("the picture shows what HQ does", "HQ", onMain { vm.intro })
        shot("intro_hq", 0)
        waitFor { vm.intro == null }
        hand.tap("HQ mode")
        shot("camera_hq_menu")
        hand.tap("Ultra Pixel", part = true)
        Thread.sleep(300)
        assertEquals(CaptureMode.UP, onMain { vm.mode })
        hand.tap("NIGHT")
        Thread.sleep(200)
        shot("intro_night", 0)
        assertEquals(CaptureMode.NIGHT, onMain { vm.mode })
        waitFor { vm.intro == null }
        hand.tap("LONG EXP")
        Thread.sleep(350)
        shot("intro_long", 0)
        waitFor { vm.intro == null }
        running()
        shot("camera_long")
        hand.tap("LONG EXP")
        Thread.sleep(300)
        assertEquals("a second tap leads back", CaptureMode.NORMAL, onMain { vm.mode })

        for ((sheet, open) in listOf<Pair<CameraViewModel.Sheet, () -> Unit>>(
            CameraViewModel.Sheet.MORE to { hand.tap("MORE ▾") },
            CameraViewModel.Sheet.PRO to { hand.tap("Pro controls") },
            CameraViewModel.Sheet.APERTURE to { hand.tap("Aperture") },
            CameraViewModel.Sheet.FILTER to { hand.tap("Look:", part = true) }
        )) {
            open()
            Thread.sleep(300)
            assertEquals(sheet, onMain { vm.sheet })
            Thread.sleep(500)
            shot("sheet_${sheet.name.lowercase()}")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            Thread.sleep(300)
            assertNull(onMain { vm.sheet })
        }
        for (p in CameraViewModel.Page.entries) {
            onMain { vm.open(p) }
            Thread.sleep(600)
            shot("page_${p.name.lowercase()}")
            assertEquals(p, onMain { vm.page })
            assertEquals("the camera rests only under the Lab", p != CameraViewModel.Page.LAB, vm.engine.status.value.isRunning)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor { vm.page == null }
        }
        running()
        hand.bounds("Viewfinder")
    }

    @Test
    fun timerBurstVolumeKeyAndRecipe() {
        launch()
        onMain { vm.toggleTimer() }
        val lever = hand.bounds("Self-timer")
        hand.down(lever.exactCenterX(), lever.exactCenterY())
        hand.drag(0f, -36 * density)
        hand.up()
        assertTrue("${vm.timerSeconds}", vm.timerSeconds in 4.0..5.5)
        shot("camera_timer")
        onMain { vm.timerSeconds = 1.0 }
        hand.tap("Start timer")
        Thread.sleep(300)
        assertNotNull(onMain { vm.timerLeft })
        waitFor(60_000) { vm.library.assets.value.size == 1 }
        onMain { vm.toggleTimer() }

        // Held: a series. The key goes the same way as the button
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)
        instrumentation.sendKeySync(down)
        waitFor { vm.engine.capture.value.burstCount >= 2 }
        instrumentation.sendKeySync(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP))
        waitFor { !vm.engine.capture.value.isBurst }
        waitFor(60_000) { vm.library.assets.value.size >= 3 }

        onMain { vm.adjust = vm.adjust.copy(contrast = 30.0); vm.presetName = "Mine" }
        hand.tap("Save")
        val entry = onMain { vm.catalog.byKey(settings.filterKey.value) }
        assertEquals("Mine", entry.name)
        assertEquals(30.0, entry.savedPreset!!.adjust.contrast, 0.0)
        assertTrue("not applied twice", onMain { vm.adjust.isZero })
        settings.setFilterKey("original")
        vm.catalog.deleteCustomEntry(entry)
    }

    @Test
    fun soundsLoadAndUnload() {
        launch()
        waitFor { vm.sounds.loadedForTest == AuriSounds.FILES.size }
        activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        assertEquals(0, vm.sounds.loadedForTest)
        waitFor { !vm.engine.status.value.isRunning }
        activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        running()
    }
}
