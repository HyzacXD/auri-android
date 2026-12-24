package com.auri.camera.ui

import android.Manifest
import android.graphics.Bitmap
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Build
import android.os.SystemClock
import com.auri.camera.model.LightMode
import com.auri.camera.CrashReport
import com.auri.camera.MainActivity
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.audio.AuriSounds
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.ui.camera.CameraViewModel
import com.auri.camera.ui.camera.TourStep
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
        settings.setCheckForUpdates(false)
    }

    private fun launch(introDone: Boolean = true) {
        settings.setHasCompletedIntro(introDone)
        if (introDone) settings.setHasCompletedTour(true)
        activity = ActivityScenario.launch(MainActivity::class.java)
        activity.onActivity {
            vm = it.camera
            vm.aperture.set(ApertureParams())
        }
        if (introDone) running()
    }

    private fun running() = waitFor { vm.engine.status.value.isRunning && vm.engine.framesDrawnForTest > 5 }

    @After
    fun tearDown() {
        animations(true)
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
                throw AssertionError("not after $ms ms; ${vm.engine.status.value} ${vm.engine.capture.value} zoom ${vm.engine.zoom.value} toast ${vm.toast}, tour ${vm.tour}, sheet ${vm.sheet}; ${hand.everything()}")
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

    private fun animations(on: Boolean) =
        instrumentation.uiAutomation.executeShellCommand("settings put global animator_duration_scale ${if (on) 1 else 0}").close()

    /** Reached, and also there for a screen reader. */
    private fun step(s: TourStep) {
        waitFor(60_000) { vm.tour == s }
        waitFor { hand.sees(s.title) }
    }

    /** The whole way of a new user: turn the ring, then do every step of the tour. */
    @Test
    fun introAndTourAreDoneByHand() {
        settings.setUpdateNoticeSeen(false)
        settings.setHasCompletedTour(false)
        // Only a phone that has not tried yet uses the intro for that
        (context.applicationContext as com.auri.camera.AuriApplication).camera.forgetFullResForTest()
        launch(introDone = false)
        waitFor { hand.sees("Turn the ring") }
        // It uses the time to find out how this phone takes its largest photos
        waitFor(20_000) { vm.engine.status.value.isRunning }
        shot("intro_1_ring", 2_000)
        val screen = hand.bounds("Lens ring")
        val r = screen.width() * 0.38f
        fun at(degrees: Int) = Math.toRadians(degrees.toDouble()).let { screen.exactCenterX() + r * Math.sin(it).toFloat() to screen.exactCenterY() - r * Math.cos(it).toFloat() }
        at(-60).let { (x, y) -> hand.down(x, y) }
        for (d in -55..10 step 5) at(d).let { (x, y) -> hand.move(x, y); Thread.sleep(25) }
        shot("intro_2_half", 900)
        for (d in 15..80 step 5) at(d).let { (x, y) -> hand.move(x, y); Thread.sleep(25) }
        hand.up()
        for (i in 3..5) shot("intro_${i}_open", 250)
        waitFor(60_000) { settings.hasCompletedIntro.value }
        // The emulator never finishes a frame in time; an endless animation leaves no gap for the screen reader's questions
        animations(false)
        running()
        step(TourStep.FOCUS)
        shot("tour_1")
        val finder = hand.bounds("Viewfinder")
        val (x, y) = hand.at(finder, 0.5f, 0.4f)
        hand.down(x, y)
        waitFor { vm.engine.focusUi.value.isLocked }
        hand.up()
        step(TourStep.APERTURE)
        shot("tour_2")
        val before = vm.aperture.params.value
        hand.tap("Aperture")
        waitFor { hand.sees("OFF") }
        shot("tour_2_sheet")
        hand.tap("OFF")
        step(TourStep.LOOK)
        shot("tour_3")
        val look = vm.catalog.top5Entries(settings.pinnedFavorites.value).first()
        val strength = settings.filterStrength.value
        hand.tap("Look: Original")
        step(TourStep.LOOK_PICK)
        shot("tour_3_pick")
        hand.tap(look.name)
        step(TourStep.LOOK_MOOD)
        assertEquals(look.key, settings.filterKey.value)
        shot("tour_3_mood")
        hand.tap("Palette", x = 0.8f, y = 0.3f)
        step(TourStep.LOOK_STRENGTH)
        assertTrue(vm.palette.color > 20)
        shot("tour_3_strength")
        hand.tap("Next")
        step(TourStep.LOOK_LIBRARY)
        shot("tour_3_library")
        hand.tap("All Looks")
        waitFor { vm.page == CameraViewModel.Page.LOOKS }
        hand.tap("Done")
        step(TourStep.SHUTTER)
        shot("tour_4")
        hand.tap("Shutter")
        step(TourStep.DONE)
        shot("tour_5")
        assertFalse("told only by closing the last card", settings.updateNoticeSeen.value)
        hand.tap("Start shooting")
        waitFor { settings.hasCompletedTour.value }
        assertTrue(settings.updateNoticeSeen.value)
        assertEquals("the blur was only for trying", before.enabled, vm.aperture.params.value.enabled)
        assertFalse(vm.engine.focusUi.value.isLocked)
        assertTrue(vm.palette.isNeutral)
        assertEquals(strength, settings.filterStrength.value, 0.0)
        assertEquals("the look stays", look.key, settings.filterKey.value)
    }

    @Test
    fun introAndTourCanBeSkipped() {
        settings.setHasCompletedTour(false)
        launch(introDone = false)
        hand.tap("Skip")
        waitFor { settings.hasCompletedIntro.value }
        running()
        step(TourStep.FOCUS)
        hand.tap("Skip")
        waitFor { settings.hasCompletedTour.value && !hand.sees(TourStep.FOCUS.title) }
    }

    @Test
    fun aNewVersionIsOfferedOnATappableToast() {
        launch()
        var tapped = false
        onMain { vm.show("Auri 9 is out · Tap to get it", 60_000) { tapped = true } }
        waitFor { hand.sees("Auri 9 is out · Tap to get it") }
        shot("update_toast")
        hand.tap("Auri 9 is out · Tap to get it")
        waitFor { tapped }
    }

    @Test
    fun zeroShutterLagIsSwitchedInTheViewfinderAndForgotten() {
        val engine = (context.applicationContext as com.auri.camera.AuriApplication).camera
        engine.zeroLagForTest = true
        launch()
        shot("zero_lag_off")
        hand.tap("Zero Shutter Lag")
        waitFor { settings.zeroShutterLag.value }
        assertNull("the button is no point to focus on", vm.focusPoint)
        shot("zero_lag_on")
        hand.tap("Shutter")
        waitFor(60_000) { vm.library.assets.value.size == 1 }
        onMain { vm.toggle(com.auri.camera.model.CaptureMode.NIGHT) }
        waitFor { !hand.sees("Zero Shutter Lag") }
        onMain { vm.toggle(com.auri.camera.model.CaptureMode.NIGHT) }
        waitFor { hand.sees("Zero Shutter Lag") }
        settings.setBody(CaptureBody.XPAN)
        shot("zero_lag_xpan", 1_500)
        activity.close()
        launch()
        assertFalse("off again after a restart", settings.zeroShutterLag.value)
        engine.zeroLagForTest = false
    }

    @Test
    fun aVideoIsSetUpAndRecordedByHand() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        context.getSharedPreferences("video", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        launch()
        hand.tap("VIDEO")
        waitFor { vm.engine.video.value.plan != null }
        waitFor { hand.sees("Record") }
        shot("video_1", 2_500)
        hand.tap("Aspect ratio")
        waitFor { hand.sees("2.39:1 · Cinema") }
        shot("video_1_shapes", 500)
        hand.tap("2.39:1 · Cinema")
        for (shape in listOf(com.auri.camera.video.VideoShape.SCOPE, com.auri.camera.video.VideoShape.XPAN, com.auri.camera.video.VideoShape.POST, com.auri.camera.video.VideoShape.SENSOR)) {
            if (shape != com.auri.camera.video.VideoShape.SCOPE) onMain { vm.videoSettings.set(vm.videoSettings.params.value.copy(shape = shape)) }
            waitFor(20_000) { vm.engine.video.value.plan?.shape == shape }
            shot("video_1_shape_${shape.name.lowercase()}", 2_000)
        }
        hand.tap("Background blur")
        waitFor { vm.sheet == CameraViewModel.Sheet.APERTURE }
        hand.tap("OFF")
        waitFor { vm.videoSettings.params.value.aperture.enabled }
        shot("video_1_blur", 1_500)
        onMain { vm.videoSettings.set(vm.videoSettings.params.value.let { it.copy(aperture = it.aperture.copy(enabled = false)) }); vm.closeSheet() }
        hand.tap("Video settings")
        waitFor { hand.sees("Stabilisation: Standard") }
        shot("video_2_sheet", 1_500)
        repeat(3) { instrumentation.uiAutomation.executeShellCommand("input swipe 360 1400 360 900 300").close(); Thread.sleep(900) }
        shot("video_2_bitrate", 500)
        onMain { vm.videoSettings.set(vm.videoSettings.params.value.copy(curve = com.auri.camera.video.VideoCurve.S_LOG3, denoise = com.auri.camera.video.VideoDenoise.OFF)) }
        waitFor { vm.engine.video.value.plan?.curve == com.auri.camera.video.VideoCurve.S_LOG3 }
        shot("video_3_log", 1_500)
        repeat(3) { instrumentation.uiAutomation.executeShellCommand("input swipe 360 900 360 1450 300").close(); Thread.sleep(900) }
        shot("video_3_luts", 500)
        waitFor { hand.sees("My Look") }
        hand.tap("My Look")
        waitFor { vm.videoSettings.params.value.view == com.auri.camera.video.ViewLuts.LOOK }
        onMain { vm.closeSheet() }
        waitFor { !hand.sees("Stabilisation: Standard") }
        hand.tap("Record")
        waitFor { vm.engine.video.value.isRecording }
        waitFor { hand.sees("Pause") }
        shot("video_4_recording", 2_500)
        hand.tap("NIGHT")
        waitFor { vm.toast == "Stop the recording first" }
        assertEquals("the mode stays", com.auri.camera.model.CaptureMode.VIDEO, vm.mode)
        hand.tap("Stop")
        waitFor(40_000) { !vm.engine.video.value.isRecording }
        waitFor { vm.toast?.startsWith("Saved to Movies/Auri") == true }
        shot("video_5_saved", 1_800)
        context.contentResolver.delete(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName))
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
        // Found while the finger still holds the dial open: 3.5 s later it closes by itself
        val close = hand.at(hand.bounds("Close zoom dial"), 0.5f, 0.5f)
        hand.up()
        val lifted = SystemClock.uptimeMillis()
        hand.tap(close.first, close.second)
        waitFor { !vm.dialOpen }
        assertTrue("closed by the button, not by the timer", SystemClock.uptimeMillis() - lifted < 3_000)
        hand.tap("Switch to the back camera")
        waitFor { vm.engine.status.value.let { !it.isFront && it.isRunning } }
    }

    @Test
    fun lightHasThreeStatesAndACrashCanBeReported() {
        settings.setLight(LightMode.OFF)
        CrashReport.write(context, "main", IllegalStateException("lens cap on"))
        try {
            launch()
            waitFor(40_000) { hand.sees("Auri closed unexpectedly") }
            shot("report")
            assertTrue(vm.report!!.text.let { "lens cap on" in it && "Lenses:" in it && "RAW DNG" in it })
            hand.tap("Not now")
            waitFor { vm.report == null }
            waitFor { CrashReport.pending(context) == null }
            for (mode in listOf(LightMode.AUTHENTIC, LightMode.ULTRA_HDR, LightMode.OFF)) {
                if (mode == LightMode.ULTRA_HDR && Build.VERSION.SDK_INT < 34) continue
                hand.tap("Light")
                waitFor { settings.light == mode }
                assertEquals(mode, onMain { vm.engine.renderParams.light })
                shot("light_${mode.name.lowercase()}")
            }
        } finally {
            CrashReport.clear(context)
            settings.setLight(LightMode.OFF)
        }
    }

    /** Asks the real file on GitHub. Any answer will do, but there must be one. */
    @Test
    fun checkNowAnswers() {
        launch()
        onMain { vm.checkNow() }
        waitFor { vm.updateStatus.let { it != null && it != "Checking…" } }
        onMain { vm.open(CameraViewModel.Page.SETTINGS) }
        waitFor { vm.page == CameraViewModel.Page.SETTINGS }
        android.util.Log.i("AuriUpdate", "[TEST] ${vm.updateStatus}")
        assertTrue(vm.updateStatus!!.let { it == "You're up to date" || it.endsWith("is out") || it == "Could not reach GitHub" })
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
            CameraViewModel.Sheet.MORE to { hand.tap("+") },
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
            if (p == CameraViewModel.Page.UPDATE) {
                waitFor { vm.page == CameraViewModel.Page.SETTINGS }
                Thread.sleep(600)
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            }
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
