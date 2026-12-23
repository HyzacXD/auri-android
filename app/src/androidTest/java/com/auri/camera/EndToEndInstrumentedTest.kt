package com.auri.camera

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Build
import com.auri.camera.model.LightMode
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.ui.camera.CameraViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/** Every capture mode in the app itself: from the shutter to the gallery entry and the library's master and sidecar. */
@RunWith(AndroidJUnit4::class)
class EndToEndInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private var activity: ActivityScenario<out CameraActivity>? = null
    private lateinit var vm: CameraViewModel
    private var longSeconds = 0

    private class Photo(val id: Long, val width: Int, val height: Int, val mime: String, val path: String, val pending: Int)

    @Before
    fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val s = AppSettings.shared
        s.setHasCompletedIntro(true)
        s.setHasCompletedTour(true)
        s.setCheckForUpdates(false)
        s.setSaveToAuriLibrary(true)
        s.setBody(CaptureBody.PHOTO_43)
        s.setFilterKey("original")
        longSeconds = s.longExpSeconds.value
        s.setLongExpSeconds(2)
        clearGallery()
    }

    @After
    fun tearDown() {
        AppSettings.shared.setLongExpSeconds(longSeconds)
        if (::vm.isInitialized) {
            waitFor("the queue", 60_000) { vm.engine.processingCount.value == 0 && vm.library.pendingSaves.value == 0 }
            runBlocking { vm.library.clearAll().join() }
        }
        activity?.close()
        clearGallery()
    }

    private fun waitFor(what: String, ms: Long = 25_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("no $what after $ms ms; ${vm.engine.status.value} ${vm.engine.capture.value} toast ${vm.toast}")
            Thread.sleep(30)
        }
    }

    private fun gallery(): List<Photo> = buildList {
        val columns = arrayOf("_id", "width", "height", "mime_type", "relative_path", "is_pending", "owner_package_name")
        context.contentResolver.query(images, columns, null, null, "_id DESC")?.use {
            while (it.moveToNext()) if (it.getString(6) == context.packageName)
                add(Photo(it.getLong(0), it.getInt(1), it.getInt(2), it.getString(3), it.getString(4), it.getInt(5)))
        }
    }

    private fun clearGallery() = gallery().forEach { context.contentResolver.delete(ContentUris.withAppendedId(images, it.id), null, null) }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun <T : CameraActivity> launch(intent: Intent) {
        activity = ActivityScenario.launch<T>(intent).also { a -> a.onActivity { vm = it.camera } }
        waitFor("viewfinder") { vm.engine.status.value.isRunning && vm.engine.framesDrawnForTest > 5 }
    }

    private fun shoot(mode: CaptureMode, front: Boolean) {
        val what = "$mode front=$front"
        clearGallery()
        runBlocking { vm.library.clearAll().join() }
        onMain { vm.launch(mode) }
        assertEquals(what, mode, vm.mode)
        onMain { vm.shutterClick() }
        if (mode == CaptureMode.DOUBLE_EXP) {
            waitFor("$what: first exposure", 30_000) { vm.engine.firstExposure.value != null }
            onMain { vm.shutterClick() }
        }
        // Without a real GPU the night network and merging RAW frames to twice the size take minutes
        waitFor("$what: library entry", if (mode == CaptureMode.NIGHT || mode == CaptureMode.UP || mode == CaptureMode.HQ_RAW) 300_000 else 90_000) { vm.library.assets.value.size == 1 }
        waitFor("$what: gallery entry", 60_000) { gallery().any { it.mime == "image/jpeg" && it.pending == 0 && it.width > 0 } }
        // Until then the camera refuses to change, as on iOS
        waitFor("$what: end", 10_000) { !vm.engine.capture.value.isCapturing && vm.engine.processingCount.value == 0 }

        val asset = vm.library.assets.value.single()
        assertEquals(what, mode, asset.captureMode)
        val master = vm.library.masterFile(asset)
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(master.path, it) }
        assertEquals("$what: master", asset.pixelWidth to asset.pixelHeight, size.outWidth to size.outHeight)
        assertTrue("$what: sidecar", File(master.parentFile, "sidecar.json").readText().contains(asset.id))
        assertNotNull("$what: thumbnail", vm.library.loadThumbnail(asset))

        val saved = gallery()
        // The library keeps one of its own only if asked to
        assertEquals("$what: DNG", if (AppSettings.shared.saveRawDng.value) 1 else 0, saved.count { it.mime == "image/x-adobe-dng" })
        val photo = saved.single { it.mime == "image/jpeg" }
        assertTrue("$what: ${photo.path}", photo.path.startsWith("DCIM") || photo.path.startsWith("Pictures"))
        if (Build.VERSION.SDK_INT >= 34) context.contentResolver.openInputStream(ContentUris.withAppendedId(images, photo.id))!!.use {
            assertEquals("$what: Ultra HDR", AppSettings.shared.light == LightMode.ULTRA_HDR, BitmapFactory.decodeStream(it)!!.hasGainmap())
        }
        // The phone is upright and the format is 4:3
        assertEquals("$what: ${photo.width}x${photo.height}", 4f / 3, photo.height.toFloat() / photo.width, 0.02f)
        assertTrue("$what: at least a megapixel", photo.width * photo.height > 1_000_000)
        context.contentResolver.openInputStream(ContentUris.withAppendedId(images, photo.id))!!.use {
            val e = ExifInterface(it)
            assertTrue("$what: orientation", e.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0).let { o -> o == 0 || o == ExifInterface.ORIENTATION_NORMAL })
            for (tag in listOf(ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_MODEL))
                assertNotNull("$what: $tag", e.getAttribute(tag))
            val taken = e.dateTimeOriginal!!
            assertTrue("$what: date", abs(System.currentTimeMillis() - taken) < 14 * 3_600_000L)
        }
    }

    private fun shootOnBothCameras(vararg modes: CaptureMode) {
        launch<MainActivity>(Intent(context, MainActivity::class.java))
        repeat(2) {
            for (m in modes) shoot(m, vm.engine.status.value.isFront)
            val front = vm.engine.status.value.isFront
            onMain { vm.flip() }
            waitFor("other camera") { vm.engine.status.value.let { it.isRunning && it.isFront != front } }
        }
    }

    @Test
    fun singlePhotos() = try {
        AppSettings.shared.setLight(LightMode.ULTRA_HDR)
        shootOnBothCameras(CaptureMode.NORMAL, CaptureMode.FAST, CaptureMode.DOUBLE_EXP)
    } finally {
        AppSettings.shared.setLight(LightMode.OFF)
    }

    /** Authentic Lighting may deepen a photo, never wash it out: colours stay, contrast does not drop. */
    @Test
    fun authenticLightingDoesNotWashOut() {
        launch<MainActivity>(Intent(context, MainActivity::class.java))
        fun measure(mode: LightMode): Pair<Double, Double> {
            onMain { AppSettings.shared.setLight(mode) }
            waitFor("light") { vm.engine.renderParams.light == mode }
            Thread.sleep(1_500)
            shoot(CaptureMode.NORMAL, vm.engine.status.value.isFront)
            val id = gallery().single { it.mime == "image/jpeg" }.id
            val b = context.contentResolver.openInputStream(ContentUris.withAppendedId(images, id))!!.use { BitmapFactory.decodeStream(it)!! }
            val small = android.graphics.Bitmap.createScaledBitmap(b, 90, 120, true).copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val hsv = FloatArray(3)
            val light = ArrayList<Double>()
            var color = 0.0
            for (y in 0 until 120) for (x in 0 until 90) {
                val c = small.getPixel(x, y)
                android.graphics.Color.colorToHSV(c, hsv)
                color += hsv[1]
                light += android.graphics.Color.luminance(c).toDouble().let { Math.cbrt(it) }
            }
            val mean = light.average()
            return Math.sqrt(light.sumOf { (it - mean) * (it - mean) } / light.size) to color / light.size
        }
        try {
            val off = measure(LightMode.OFF)
            val on = measure(LightMode.AUTHENTIC)
            android.util.Log.i("AuriLight", "[TEST] contrast, colour: off $off, authentic $on")
            assertTrue("contrast $off $on", on.first > off.first * 0.97)
            assertTrue("colour $off $on", on.second in off.second * 0.9..off.second * 1.25)
        } finally {
            onMain { AppSettings.shared.setLight(LightMode.OFF) }
        }
    }

    @Test
    fun mergedPhotos() = shootOnBothCameras(CaptureMode.HQ, CaptureMode.UP)

    @Test
    fun rawPhotos() {
        launch<MainActivity>(Intent(context, MainActivity::class.java))
        if (!vm.engine.status.value.hasRaw) onMain { vm.flip() }
        waitFor("a camera with RAW") { vm.engine.status.value.let { it.isRunning && it.hasRaw } }
        val settings = AppSettings.shared
        val before = settings.saveRawDng.value
        try {
            settings.setSaveRawDng(false)
            shoot(CaptureMode.HQ_RAW, vm.engine.status.value.isFront)
            settings.setSaveRawDng(true)
            settings.setLight(LightMode.ULTRA_HDR)
            shoot(CaptureMode.HQ_RAW, vm.engine.status.value.isFront)
        } finally {
            settings.setSaveRawDng(before)
            settings.setLight(LightMode.OFF)
        }
    }

    @Test
    fun longPhotos() = shootOnBothCameras(CaptureMode.NIGHT, CaptureMode.LONG_EXP)

    @Test
    fun shortcutsAndCameraIntents() {
        launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_NIGHT))
        assertEquals(CaptureMode.NIGHT, vm.mode)
        fun send(i: Intent) = context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        send(Intent(MainActivity.ACTION_XPAN).setClass(context, MainActivity::class.java))
        waitFor("XPan") { vm.mode == CaptureMode.NORMAL && AppSettings.shared.body.value == CaptureBody.XPAN }
        onMain { vm.open(CameraViewModel.Page.SETTINGS) }
        send(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).setPackage(context.packageName))
        waitFor("the camera instead of the settings") { vm.page == null }
    }

    /** The emulator is not locked here; what the limited camera hides does not depend on that. */
    @Test
    fun secureCameraHidesWhatWasThere() {
        launch<MainActivity>(Intent(context, MainActivity::class.java))
        shoot(CaptureMode.NORMAL, false)
        val old = vm.engine.lastPhoto.value
        assertTrue(vm.isVisible(old))
        activity!!.close()

        launch<SecureCameraActivity>(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE).setPackage(context.packageName))
        assertTrue(vm.isLocked)
        assertTrue("an earlier photo", !vm.isVisible(old))
        onMain { vm.shutterClick() }
        waitFor("a new photo", 60_000) { vm.engine.lastPhoto.value !== old }
        assertTrue("its own photo", vm.isVisible(vm.engine.lastPhoto.value))
        onMain { vm.open(CameraViewModel.Page.LAB) }
        assertNull("the Lab opens in the app, not here", vm.page)
    }
}
