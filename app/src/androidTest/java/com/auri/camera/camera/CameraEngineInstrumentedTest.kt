package com.auri.camera.camera

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import kotlin.math.sqrt

/** The whole engine on whatever camera the device has (the emulator offers full manual control and RAW). */
@RunWith(AndroidJUnit4::class)
class CameraEngineInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var activity: ActivityScenario<ComponentActivity>
    private lateinit var settings: AppSettings
    private lateinit var engine: CameraEngine
    private var appLibrary: LibraryStore? = null
    private val scope = CoroutineScope(Dispatchers.Default)
    private val toasts = Collections.synchronizedList(ArrayList<String>())
    private val params = RenderParams(body = CaptureBody.PHOTO_43)

    @Before
    fun setUp() {
        GpuContext.init(context)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        activity = ActivityScenario.launch(ComponentActivity::class.java)
        val prefs = context.getSharedPreferences("camera_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        settings = AppSettings(prefs)
        settings.setSaveToAuriLibrary(false)
        appLibrary = LibraryStore.swapForTest(null)
        engine = CameraEngine(context, settings)
        engine.renderParams = params
        scope.launch { engine.toasts.collect { toasts += it } }
        engine.start()
        await("camera", 20_000, engine.status) { it.isRunning }
        await("exposure", 5_000, engine.telemetry) { it != Telemetry() }
    }

    @After
    fun tearDown() {
        runBlocking { engine.release() }
        LibraryStore.swapForTest(appLibrary)
        scope.cancel()
        activity.close()
        // The photos of this test
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        context.contentResolver.query(images, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use {
            while (it.moveToNext()) if (it.getString(1) == context.packageName) context.contentResolver.delete(ContentUris.withAppendedId(images, it.getLong(0)), null, null)
        }
    }

    private fun <T> await(what: String, ms: Long, flow: Flow<T>, ok: (T) -> Boolean): T = runBlocking {
        try {
            withTimeout(ms) { flow.first(ok) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("no $what after $ms ms; toasts $toasts; ${engine.status.value}; ${engine.capture.value}", e)
        }
    }

    /** Both cameras in turn: on the emulator the back one is as simple as they come, the front one has everything. */
    private fun onEachCamera(test: (front: Boolean) -> Unit) {
        test(engine.status.value.isFront)
        useCamera(!engine.status.value.isFront)
        test(engine.status.value.isFront)
    }

    private fun useCamera(front: Boolean) {
        if (engine.status.value.isFront == front) return
        engine.toggleFrontBack()
        await("camera front=$front", 15_000, engine.status) { it.isRunning && it.isFront == front && it.hasRaw == front }
        val shown = engine.framesDrawnForTest
        await("frames", 5_000, engine.telemetry) { true }
        val end = System.currentTimeMillis() + 5_000
        while (engine.framesDrawnForTest < shown + 5 && System.currentTimeMillis() < end) Thread.sleep(20)
    }

    private fun shoot(m: CaptureMode, ms: Long = 60_000): LastPhoto {
        val before = engine.lastPhoto.value
        val t = System.currentTimeMillis()
        engine.triggerCapture(m)
        val p = await("$m photo", ms, engine.lastPhoto) { it !== before }!!
        await("$m finished", 10_000, engine.capture) { !it.isCapturing }
        Log.i(TAG, "[TEST] $m ${p.master?.width}x${p.master?.height} in ${System.currentTimeMillis() - t} ms, ${p.exif.specLine}, toasts $toasts")
        return p
    }

    /** Toasts arrive a moment after the photo they belong to. */
    private fun toast(what: Regex): MatchResult {
        val end = System.currentTimeMillis() + 3_000
        while (true) {
            toasts.lastOrNull()?.let { what.find(it) }?.let { return it }
            if (System.currentTimeMillis() > end) throw AssertionError("no toast like $what in $toasts")
            Thread.sleep(20)
        }
    }

    private fun preview(): Bitmap = await("snapshot", 5_000, kotlinx.coroutines.flow.flow { while (true) { emit(snapshot()); delay(50) } }) { it != null }!!
    private suspend fun snapshot() = engine.snapshotForTest()

    private fun grey(b: Bitmap, w: Int, h: Int): FloatArray {
        val s = Bitmap.createScaledBitmap(b, w, h, true)
        val px = IntArray(w * h).also { s.getPixels(it, 0, w, 0, 0, w, h) }
        val f = FloatArray(w * h) { ((px[it] shr 16 and 255) + (px[it] shr 8 and 255) * 2 + (px[it] and 255)) / 4f }
        val mean = f.average().toFloat()
        val dev = sqrt(f.map { (it - mean) * (it - mean) }.average()).toFloat().coerceAtLeast(1e-3f)
        return FloatArray(f.size) { (f[it] - mean) / dev }
    }

    /** The saved picture must be the viewfinder's, neither turned nor mirrored. */
    private fun assertSameView(what: String, photo: Bitmap, seen: Bitmap) {
        val n = 24
        val a = grey(photo, n, n)
        val b = grey(seen, n, n)
        fun score(map: (Int, Int) -> Int) = (0 until n * n).sumOf { (a[it] * b[map(it % n, it / n)]).toDouble() } / (n * n)
        val m = n - 1
        val all = listOf(
            "same" to score { x, y -> y * n + x }, "mirrored" to score { x, y -> y * n + m - x }, "180" to score { x, y -> (m - y) * n + m - x },
            "flipped" to score { x, y -> (m - y) * n + x }, "90" to score { x, y -> (m - x) * n + y }, "270" to score { x, y -> x * n + m - y },
            "transposed" to score { x, y -> x * n + y }, "transverse" to score { x, y -> (m - x) * n + m - y }
        )
        Log.i(TAG, "[TEST] $what view " + all.joinToString { "%s %.2f".format(it.first, it.second) })
        assertEquals("$what $all", "same", all.maxBy { it.second }.first)
        assertTrue("$what $all", all[0].second > 0.5)
    }

    @Test
    fun fullResolutionTestSurvivesARefusalAndTellsTheSizes() {
        useCamera(front = false)
        try {
            // A size that the camera does not deliver
            FullRes.simulated = listOf(FullRes(FullRes.Way.LISTED, android.util.Size(8192, 6144)))
            engine.testFullRes()
            val told = await("result", 40_000, engine.fullResTest) { it != null && !it.startsWith("Testing") }!!
            Log.i(TAG, "[TEST] $told")
            assertTrue(told, told.startsWith("NO  LISTED 8192x6144") && "Largest listed: JPEG" in told)
        } finally {
            FullRes.simulated = null
        }
        await("viewfinder again", 20_000, engine.status) { it.isRunning }
        shoot(CaptureMode.NORMAL)
        assertTrue(toasts.toString(), toasts.isEmpty())
    }

    @Test
    fun viewfinderControlsAndLenses() {
        Log.i(TAG, "[TEST] ${engine.hardwareReport()}\n${engine.cameraReport().take(3000)}")
        assertEquals("the back camera of the emulator cannot zoom", 1, engine.status.value.lensStops.size)
        useCamera(front = true)
        engine.setContinuousZoom(3.0)
        await("zoom", 2_000, engine.zoom) { it.zoom == 3.0 }
        await("raw off when zoomed", 2_000, engine.status) { !it.hasRaw }
        engine.selectLens(0)
        await("raw again", 5_000, engine.status) { it.hasRaw && it.isRunning }
        // Manual exposure reaches the sensor and AUTO returns
        engine.applyManualParams(ManualCamParams(shutterIndex = 7, isoIndex = 4))
        await("1/125 at ISO 400", 5_000, engine.telemetry) { it.iso == 400f && kotlin.math.abs(it.shutterSec - 0.008) < 1e-4 }
        engine.applyManualParams(ManualCamParams())
        await("automatic exposure", 5_000, engine.telemetry) { it.iso != 400f || kotlin.math.abs(it.shutterSec - 0.008) > 1e-3 }
        engine.lockAeAf(100f, 200f, 300f, 400f)
        await("lock", 6_000, engine.focusUi) { it.isLocked && it.isSettled }
        engine.resumeContinuousAF()
        await("release", 2_000, engine.focusUi) { it == FocusUi() }
        useCamera(front = false)
        assertTrue(toasts.toString(), toasts.isEmpty())
    }

    @Test
    fun ordinaryPhotosMatchTheViewfinder() = onEachCamera { front ->
        val seen = preview()
        val isp = shoot(CaptureMode.NORMAL)
        assertTrue(isp.master!!.height > isp.master!!.width)
        assertSameView("isp front=$front", isp.master!!, seen)
        assertTrue(toasts.toString(), toasts.isEmpty())
    }

    /** The settings for Samsung and OPPO must work with a camera that keeps its promises, too. */
    @Test
    fun photosWithTheLimitsOfOtherBrands() {
        val own = PhoneQuirks.current
        try {
            PhoneQuirks.current = PhoneQuirks.of("OPPO", "OPPO")
            engine.stop(leaving = false)
            await("stopped", 10_000, engine.status) { !it.isRunning }
            engine.start()
            await("camera", 20_000, engine.status) { it.isRunning }
            onEachCamera { front ->
                val seen = preview()
                assertSameView("photo front=$front", shoot(CaptureMode.NORMAL).master!!, seen)
                shoot(CaptureMode.HQ)
            }
            assertTrue(toasts.toString(), toasts.none { "could not" in it || "refused" in it })
        } finally {
            PhoneQuirks.current = own
        }
    }

    /** With the flash itself, and with the torch in its place as on Samsung phones. */
    @Test
    fun photosWithFlash() {
        val own = PhoneQuirks.current
        try {
            engine.cycleFlash()
            await("flash on", 5_000, engine.status) { it.flash == FlashMode.ON }
            println("flash here: ${engine.status.value.hasFlash}")
            for (quirks in listOf(own, PhoneQuirks.of("samsung", "samsung"))) {
                PhoneQuirks.current = quirks
                shoot(CaptureMode.NORMAL)
            }
            assertTrue(toasts.toString(), toasts.isEmpty())
        } finally {
            PhoneQuirks.current = own
        }
    }

    @Test
    fun rawPhotosMatchTheViewfinder() {
        settings.setNormalAlgo(NormalAlgo.RAW_HDR)
        shoot(CaptureMode.NORMAL)
        toast(Regex("Lens does not expose RAW — used Hardware ISP$"))
        toasts.clear()
        useCamera(front = true)
        for (algo in listOf(NormalAlgo.RAW_HDR, NormalAlgo.PROCESS_ZERO)) {
            settings.setNormalAlgo(algo)
            settings.setSaveRawDng(algo == NormalAlgo.PROCESS_ZERO)
            val now = preview()
            val p = shoot(CaptureMode.NORMAL)
            save("raw_${algo.name}", p.picture)
            assertSameView(algo.name, p.master!!, now)
        }
        assertTrue(toasts.toString(), toasts.isEmpty())
        val names = galleryNames()
        assertEquals(names.toString(), 3, names.count { it.endsWith(".jpg") })
        assertEquals(names.toString(), 1, names.count { it.endsWith(".dng") })
    }

    private fun galleryNames(): List<String> {
        val names = ArrayList<String>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null
        )!!.use { while (it.moveToNext()) if (it.getString(1) == context.packageName) names += it.getString(0) }
        return names
    }

    private fun save(name: String, b: Bitmap) {
        val dir = java.io.File(context.filesDir, "shots").apply { mkdirs() }
        java.io.File(dir, "$name.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    @Test
    fun mergedPhotos() {
        val seen = preview()
        assertSameView("hq", shoot(CaptureMode.HQ).master!!, seen)
        toast(Regex("^HQ: Burst [46]"))
        assertTrue(shoot(CaptureMode.UP, 120_000).picture.width > 0)
        toast(Regex("^Ultra Pixel: Merged"))
    }

    @Test
    fun mergedRawPhotos() {
        useCamera(front = true)
        val seen = preview()
        val p = shoot(CaptureMode.HQ_RAW)
        save("hq_raw", p.picture)
        assertSameView("hq raw", p.master!!, seen)
        toast(Regex("^HQ RAW: Fused ([3-6])/\\1 16-bit"))
        settings.setSaveToAuriLibrary(true)
        val library = LibraryStore.getInstance(context, settings)
        val known = library.assets.value.map { it.id }.toSet()
        val seenWaiting = java.util.Collections.synchronizedSet(HashSet<String>())
        val watch = scope.launch(kotlinx.coroutines.Dispatchers.IO) { library.developing.collect { all -> seenWaiting += all.map { it.id } } }
        val large = shoot(CaptureMode.UP, 180_000)
        watch.cancel()
        save("up_raw", large.picture)
        toast(Regex("^Ultra Pixel: Merged [1-6]/6 RAW frames"))
        await("placeholder gone", 10_000, library.developing) { it.isEmpty() }
        val new = library.assets.value.map { it.id }.filter { it !in known }
        val saved = library.asset(new.single())!!
        val master = library.loadMaster(saved)!!
        runBlocking { library.delete(new.toSet()).join() }
        assertSameView("raw ultra pixel", master, seen)
        assertEquals(p.master!!.width * 2, master.width)
        assertEquals("one photo, in the place of its placeholder", seenWaiting.toList(), new)
        assertEquals("the gallery gets finished photos only", 2, galleryNames().size)
    }

    @Test
    fun nightOnBothCameras() {
        settings.setNightSeconds(3)
        onEachCamera { front ->
            val seen = preview()
            val p = shoot(CaptureMode.NIGHT, 120_000)
            save("night_$front", p.picture)
            assertSameView("night front=$front", p.master!!, seen)
            toast(Regex("^Night Stack"))
        }
    }

    /** The camera restarts between long exposures and everything else; the photo has to wait for that. */
    @Test
    fun shutterInTheSameMomentAsAModeChange() {
        useCamera(true)
        repeat(3) {
            engine.handleModeChanged(CaptureMode.LONG_EXP)
            Thread.sleep(300)
            await("long exposure viewfinder", 15_000, engine.status) { it.isRunning }
            Thread.sleep(500)
            val restarts = engine.lastPhoto.value
            engine.handleModeChanged(CaptureMode.HQ)
            engine.triggerCapture(CaptureMode.HQ)
            await("photo ${it + 1}", 60_000, engine.lastPhoto) { p -> p !== restarts }
            await("end", 10_000, engine.capture) { c -> !c.isCapturing }
        }
        assertTrue("$toasts", toasts.none { "Camera" in it || "captured" in it })
    }

    @Test
    fun nightStoppedAtOnceStillGivesAPhoto() {
        val before = engine.lastPhoto.value
        engine.triggerCapture(CaptureMode.NIGHT)
        await("night running", 3_000, engine.capture) { it.isCapturing }
        engine.triggerCapture(CaptureMode.NIGHT)
        await("stopped", 8_000, engine.capture) { !it.isCapturing }
        await("stopped night photo", 60_000, engine.lastPhoto) { it !== before }
    }

    @Test
    fun longExposure() {
        settings.setLongExpMode(LongExposureMode.SILKY_WATER)
        settings.setLongExpSeconds(2)
        onEachCamera { front ->
            val seen = preview()
            // Pressed right after the mode switch, while the streams still change
            engine.handleModeChanged(CaptureMode.LONG_EXP)
            val p = shoot(CaptureMode.LONG_EXP, 60_000)
            assertSameView("long front=$front", p.master!!, seen)
            assertTrue(toasts.toString(), toast(Regex("^Silky Water: (\\d+) frames blended")).groupValues[1].toInt() >= 3)
            engine.handleModeChanged(CaptureMode.NORMAL)
            await("photo streams", 10_000, engine.status) { it.isRunning && it.hasRaw == front }
        }
    }

    @Test
    fun doubleExposure() {
        engine.triggerCapture(CaptureMode.DOUBLE_EXP)
        await("first exposure", 10_000, engine.firstExposure) { it != null }
        await("ready", 5_000, engine.capture) { !it.isCapturing }
        shoot(CaptureMode.DOUBLE_EXP)
        await("no first exposure", 2_000, engine.firstExposure) { it == null }
    }

    @Test
    fun burstQueueAndLeavingTheApp() {
        shoot(CaptureMode.FAST) // loads tables that stay
        val images = GpuContext.stills.run { poolInUseBytes }
        engine.startBurstCapture(CaptureMode.NORMAL)
        await("three of a burst", 10_000, engine.capture) { it.burstCount >= 3 }
        engine.stopBurstCapture()
        engine.stop()
        await("camera closed", 8_000, engine.status) { !it.isRunning }
        await("queue empty", 60_000, engine.processingCount) { it == 0 }
        assertNotNull(engine.lastPhoto.value)
        assertEquals("GPU images left behind", images, GpuContext.stills.run { poolInUseBytes })
        engine.start()
        await("camera again", 15_000, engine.status) { it.isRunning }
        shoot(CaptureMode.FAST)
        assertTrue(toasts.toString(), toasts.isEmpty())
    }

    @Test
    fun anotherAppTakesTheCamera() {
        val manager = context.getSystemService(CameraManager::class.java)
        val id = checkNotNull(Regex("Sensor: id (\\w+)").find(engine.hardwareReport())).groupValues[1]
        val taken = CompletableDeferred<CameraDevice>()
        // The same user opening it again counts as another client and pushes the first one out
        manager.openCamera(id, context.mainExecutor, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { taken.complete(d) }
            override fun onDisconnected(d: CameraDevice) = d.close()
            override fun onError(d: CameraDevice, error: Int) = d.close()
        })
        val d = runBlocking { withTimeout(10_000) { taken.await() } }
        runBlocking { delay(300) }
        d.close()
        await("camera back", 20_000, engine.status) { it.isRunning }
        assertNull(engine.status.value.problem)
        val p = shoot(CaptureMode.NORMAL)
        assertFalse(p.master!!.isRecycled)
    }

    private companion object {
        const val TAG = "AuriCameraTest"
    }
}
