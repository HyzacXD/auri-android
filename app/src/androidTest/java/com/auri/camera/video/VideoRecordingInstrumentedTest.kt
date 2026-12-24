package com.auri.camera.video

import android.Manifest
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.camera.CameraEngine
import com.auri.camera.gpu.GpuContext
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/** From the camera to a finished file. The emulator is far too slow for every frame, so frame rates are not judged here. */
@RunWith(AndroidJUnit4::class)
class VideoRecordingInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var activity: ActivityScenario<ComponentActivity>
    private lateinit var engine: CameraEngine
    private var appLibrary: LibraryStore? = null
    private val scope = CoroutineScope(Dispatchers.Default)
    private val toasts = Collections.synchronizedList(ArrayList<String>())
    private val saved = Collections.synchronizedList(ArrayList<SavedVideo>())
    private val quick = VideoParams(denoise = VideoDenoise.OFF, steadiness = Steadiness.OFF, tracking = false)

    @Before
    fun setUp() {
        GpuContext.init(context)
        for (p in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, p)
        activity = ActivityScenario.launch(ComponentActivity::class.java)
        val prefs = context.getSharedPreferences("video_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        context.getSharedPreferences("video_cleaning", Context.MODE_PRIVATE).edit().clear().commit()
        appLibrary = LibraryStore.swapForTest(null)
        engine = CameraEngine(context, AppSettings(prefs))
        engine.renderParams = RenderParams()
        scope.launch { engine.toasts.collect { toasts += it } }
        scope.launch { engine.videos.collect { saved += it } }
    }

    @After
    fun tearDown() {
        runBlocking { engine.release() }
        LibraryStore.swapForTest(appLibrary)
        scope.cancel()
        activity.close()
        for (u in listOf(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Images.Media.EXTERNAL_CONTENT_URI))
            context.contentResolver.delete(u, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName))
    }

    private fun <T> await(what: String, ms: Long, flow: Flow<T>, ok: (T) -> Boolean): T = runBlocking {
        try {
            withTimeout(ms) { flow.first(ok) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("no $what after $ms ms; toasts $toasts; ${engine.status.value}; ${engine.video.value}", e)
        }
    }

    private fun wait(what: String, ms: Long = 15_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("no $what after $ms ms; toasts $toasts; ${engine.status.value}; ${engine.video.value}")
            Thread.sleep(20)
        }
    }

    private fun begin(p: VideoParams) {
        engine.videoParams = p
        engine.handleModeChanged(CaptureMode.VIDEO)
        engine.start()
        await("video mode", 25_000, engine.video) { it.plan != null }
        frames(4)
    }

    private fun frames(n: Int) {
        val shown = engine.framesDrawnForTest
        wait("$n frames", 30_000) { engine.framesDrawnForTest >= shown + n }
    }

    private fun record(ms: Long, during: () -> Unit = {}): SavedVideo {
        val before = saved.size
        engine.triggerCapture(CaptureMode.VIDEO)
        await("recording", 15_000, engine.video) { it.isRecording && !it.isBusy }
        Thread.sleep(ms)
        during()
        engine.triggerCapture(CaptureMode.VIDEO)
        await("end", 40_000, engine.video) { !it.isRecording && !it.isBusy }
        wait("file", 3_000) { saved.size > before }
        return saved.last()
    }

    private class Track(val format: MediaFormat, val times: List<Long>) {
        val mime get() = format.getString(MediaFormat.KEY_MIME)!!
    }

    private fun tracks(v: SavedVideo): List<Track> {
        val e = MediaExtractor().apply { setDataSource(context, v.uri, null) }
        return (0 until e.trackCount).map { i ->
            e.selectTrack(i)
            e.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val times = ArrayList<Long>()
            while (e.sampleTime >= 0) {
                times += e.sampleTime
                if (!e.advance()) break
            }
            e.unselectTrack(i)
            Track(e.getTrackFormat(i), times)
        }.also { e.release() }
    }

    private fun check(v: SavedVideo): List<Track> {
        val all = tracks(v)
        Log.i("AuriVideoTest", "${v.name}: ${v.seconds} s, ${v.frames} frames, " + all.joinToString { "${it.format} ${it.times.size} from ${it.times.firstOrNull()} to ${it.times.lastOrNull()}" })
        val picture = all.single { it.mime.startsWith("video/") }
        assertEquals("every drawn frame is in the file", v.frames, picture.times.size)
        assertTrue("times grow", picture.times.zipWithNext().all { (a, b) -> b > a })
        assertTrue("nothing after the end", picture.times.last() / 1e6 <= v.seconds + 0.1)
        MediaMetadataRetriever().apply { setDataSource(context, v.uri) }.use { assertNotNull("a frame", it.getFrameAtTime(0)) }
        return all
    }

    @Test
    fun recordsPicturesAndSoundWithoutTheGapOfAPause() {
        begin(quick)
        var paused = 0.0
        val v = record(2_500) {
            engine.pauseRecording()
            await("pause", 3_000, engine.video) { it.isPaused }
            paused = engine.video.value.seconds
            Thread.sleep(2_500)
            assertEquals("the clock rests", paused, engine.video.value.seconds, 0.4)
            engine.pauseRecording()
            await("going on", 3_000, engine.video) { !it.isPaused }
            Thread.sleep(1_500)
        }
        assertTrue("${v.seconds} s", v.seconds in 3.5..6.0)
        val all = check(v)
        assertTrue("frames ${v.frames}", v.frames >= 3)
        val sound = all.single { it.mime.startsWith("audio/") }
        assertEquals("the sound is as long as the film", v.seconds, (sound.times.last() - sound.times.first()) / 1e6, 0.6)
        assertTrue("sound without holes", sound.times.zipWithNext().maxOf { (a, b) -> b - a } < 120_000)
        assertEquals(48_000, sound.format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
    }

    @Test
    fun everythingAtOnceStillMakesAFile() {
        begin(VideoParams(denoise = VideoDenoise.STRONG, steadiness = Steadiness.ACTIVE, tracking = true, skinProtect = 0.5, skinLight = 0.15))
        // The emulator's back camera cannot zoom
        engine.toggleFrontBack()
        await("front camera", 25_000, engine.status) { it.isFront && it.isRunning }
        await("video there", 10_000, engine.video) { it.plan != null }
        frames(3)
        engine.follow(500f, 500f, 1_000f, 1_000f)
        val v = record(6_000) {
            val zoom = engine.zoom.value.zoom
            val front = engine.status.value.isFront
            engine.toggleFrontBack()
            wait("refusal") { toasts.any { "lens" in it } }
            assertEquals("the camera stays", front, engine.status.value.isFront)
            engine.setContinuousZoom(zoom * 1.5)
            wait("zoom") { engine.zoom.value.zoom > zoom * 1.4 }
            frames(3)
        }
        check(v)
        assertTrue(v.frames >= 3)
        Log.i("AuriVideoTest", engine.hardwareReport().lines().last())
    }

    @Test
    fun logIsRecordedAndPhotosAreTakenBesides() {
        begin(quick.copy(curve = VideoCurve.S_LOG3))
        assertEquals(VideoCurve.S_LOG3, engine.video.value.plan!!.curve)
        val before = engine.lastPhoto.value
        val v = record(2_500) {
            engine.photoFromVideo()
            wait("photo") { engine.lastPhoto.value !== before }
        }
        check(v)
        val p = engine.lastPhoto.value!!.picture
        assertEquals("upright 16:9", 16 / 9f, p.height.toFloat() / p.width, 0.02f)
        assertTrue("still recorded", v.frames >= 3)
    }

    @Test
    fun aPointTappedForPhotosDoesNotHoldTheVideo() {
        engine.start()
        await("camera", 25_000, engine.status) { it.isRunning }
        engine.tapToFocus(500f, 500f, 1_000f, 1_000f)
        await("tap", 5_000, engine.focusUi) { it.isTapActive }
        begin(quick.copy(tracking = true))
        assertEquals(false, engine.focusUi.value.isTapActive)
        engine.follow(600f, 500f, 1_000f, 1_000f)
        val s = await("subject", 20_000, engine.video) { it.subject != null }.subject!!
        assertTrue("chosen by the tap: $s", s.chosen && s.box.contains(0.6f, 0.5f))
    }

    /** Switching from the usual picture to log compares the two; the emulator's room is equally bright in both. */
    @Test
    fun theLightOfLogIsComparedWithTheUsualPicture() {
        val levels = InstrumentationRegistry.getInstrumentation().targetContext.getSharedPreferences("video_light", android.content.Context.MODE_PRIVATE)
        levels.edit().clear().commit()
        begin(quick)
        frames(12)
        engine.videoParams = quick.copy(curve = VideoCurve.S_LOG3)
        wait("comparison", 60_000) { levels.all.isNotEmpty() }
        assertEquals(1f, levels.all.values.single() as Float, 0.12f)
    }

    /** The mode and log are remembered, so the app may start with them and never show the usual picture. */
    @Test
    fun logIsComparedWhenTheAppStartsWithIt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val levels = app.getSharedPreferences("video_light", android.content.Context.MODE_PRIVATE)
        levels.edit().clear().commit()
        app.getSharedPreferences("video_notes", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        begin(quick.copy(curve = VideoCurve.S_LOG3))
        wait("comparison", 60_000) { levels.all.isNotEmpty() }
        assertEquals(1f, levels.all.values.single() as Float, 0.12f)
        assertEquals(VideoCurve.S_LOG3, engine.video.value.plan!!.curve)
        record(2_500)
        val note = VideoNotes.all(app).single()
        android.util.Log.i("AuriVideoTest", "note: $note")
        assertTrue(note, note.contains("S-LOG3") && note.contains("light ×") && note.contains("longest gap"))
        assertTrue(engine.hardwareReport().contains("Recorded $note"))
    }

    /** Another app, a call, the home button: what was filmed stays. */
    @Test
    fun leavingTheAppSavesTheRecording() {
        begin(quick.copy(bitrate = 3.0))
        engine.triggerCapture(CaptureMode.VIDEO)
        await("recording", 15_000, engine.video) { it.isRecording && !it.isBusy }
        frames(5)
        engine.stop()
        wait("file", 30_000) { saved.size == 1 }
        check(saved.single())
        // And photos work again afterwards
        await("camera closed", 10_000, engine.status) { !it.isRunning }
        engine.handleModeChanged(CaptureMode.NORMAL)
        engine.start()
        await("camera", 25_000, engine.status) { it.isRunning }
        assertEquals(null, engine.video.value.plan)
        val last = engine.lastPhoto.value
        frames(3)
        engine.triggerCapture(CaptureMode.NORMAL)
        await("photo", 60_000, engine.lastPhoto) { it !== last }
    }

    /** The file, the photo beside it and the places for the focus all have the chosen shape. */
    @Test
    fun filmsHaveTheChosenShape() {
        for (shape in listOf(VideoShape.SENSOR, VideoShape.SCOPE, VideoShape.SQUARE)) {
            begin(quick.copy(shape = shape, tracking = shape == VideoShape.SQUARE))
            await("$shape", 25_000, engine.video) { it.plan?.shape == shape }
            frames(4)
            val plan = engine.video.value.plan!!
            Log.i("AuriVideoTest", "$shape: $plan")
            val before = engine.lastPhoto.value
            val v = record(1_500) {
                engine.photoFromVideo()
                wait("photo") { engine.lastPhoto.value !== before }
                if (shape == VideoShape.SQUARE) {
                    engine.follow(500f, 150f, 1_000f, 1_000f)
                    val s = await("subject", 20_000, engine.video) { it.subject?.chosen == true }.subject!!
                    assertTrue("where it was tapped: $s", s.box.contains(0.5f, 0.15f))
                }
            }
            val f = check(v).single { it.mime.startsWith("video/") }.format
            val w = f.getInteger(MediaFormat.KEY_WIDTH)
            val h = f.getInteger(MediaFormat.KEY_HEIGHT)
            assertEquals("$shape: $w x $h", shape.ratio, w.toDouble() / h, shape.ratio * 0.015)
            assertEquals(plan.cut!!.film, Pixels(w, h))
            val p = engine.lastPhoto.value!!.picture
            assertEquals("photo", shape.ratio, p.height.toDouble() / p.width, shape.ratio * 0.015)
        }
    }

    /** The clean copy takes the place and the name of the recording, sound included; a new recording goes first. */
    @Test
    fun noiseIsReducedAfterwards() {
        val results = Collections.synchronizedList(ArrayList<Cleaned>())
        scope.launch { engine.cleaner.results.collect { results += it } }
        begin(quick.copy(denoise = VideoDenoise.LIGHT))
        val first = record(3_000)
        val before = check(first)
        await("work", 10_000, engine.cleaner.state) { it != null }
        val second = record(1_500)
        wait("clean videos", 90_000) { results.size == 2 }
        await("rest", 5_000, engine.cleaner.state) { it == null }
        assertTrue("${results.map { it.note }}", results.all { it.uri != null })
        for ((v, r) in listOf(first, second).zip(results)) {
            val names = context.contentResolver.query(r.uri!!, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
            assertEquals(v.name, names)
            assertEquals("the noisy one is gone", 0, context.contentResolver.query(v.uri, null, null, null, null)?.use { it.count } ?: 0)
        }
        val after = check(SavedVideo(results[0].uri!!, first.name, first.seconds, first.frames))
        for (kind in listOf("video/", "audio/")) {
            val a = before.single { it.mime.startsWith(kind) }
            val b = after.single { it.mime.startsWith(kind) }
            assertEquals("$kind samples", a.times.size, b.times.size)
            assertTrue("$kind times", a.times.zip(b.times).all { (x, y) -> kotlin.math.abs(x - y) < 1_500 })
        }
    }

    /** Every way to look at a log film, and the files for editors. */
    @Test
    fun logCanBeSeenThroughLuts() {
        val folder = java.io.File(context.cacheDir, "lut_test").apply { mkdirs() }
        // Turns everything green, whatever it is
        val file = java.io.File(folder, "All green.cube").apply { writeText("LUT_3D_SIZE 2\n" + "0.0 0.8 0.0\n".repeat(8)) }
        val bad = java.io.File(folder, "bad.cube").apply { writeText("hello") }
        val own = ViewLuts.add(context, android.net.Uri.fromFile(file))
        try {
            assertEquals(true, try { ViewLuts.add(context, android.net.Uri.fromFile(bad)); false } catch (e: java.io.IOException) { true })
            assertTrue(ViewLuts.all(context).contains(own))
            begin(quick.copy(curve = VideoCurve.S_LOG3))
            for (view in listOf(ViewLuts.STRONG, ViewLuts.LOOK, own.id, ViewLuts.OWN + "gone.cube", ViewLuts.NEUTRAL)) {
                engine.videoParams = quick.copy(curve = VideoCurve.S_LOG3, view = view)
                frames(3)
                assertEquals("$view: $toasts", null, engine.status.value.problem)
            }
            engine.videoParams = quick.copy(curve = VideoCurve.S_LOG3, view = own.id)
            check(record(1_500))
            val made = GpuContext.preview.run { ViewLuts.load(context, own.id)!!.uploadLut3D(this).use { it.size } }
            assertEquals(2, made)
            repeat(2) { ViewLuts.export(context, VideoCurve.S_LOG3) }
            val names = context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName), null)!!
                .use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
            assertEquals("once each", listOf("Auri S-LOG3 to Rec709 Contrast.cube", "Auri S-LOG3 to Rec709 Neutral.cube"), names.sorted())
        } finally {
            ViewLuts.remove(context, own.id)
            folder.deleteRecursively()
            context.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName))
        }
        assertTrue(ViewLuts.all(context).none { it.id == own.id })
    }

    /** The emulator's front camera has a 4:3 picture that is as fast as the wide one. */
    @Test
    fun theWholeSensorIsFilmed() {
        begin(quick.copy(shape = VideoShape.SENSOR))
        engine.toggleFrontBack()
        await("front camera", 25_000, engine.status) { it.isFront && it.isRunning }
        val plan = await("4:3 of the sensor", 15_000, engine.video) { it.plan?.whole == true }.plan!!
        assertEquals(Pixels(1920, 1440), plan.cut!!.stream)
        assertEquals("nothing is cut off", plan.cut!!.stream, plan.cut!!.part)
        frames(3)
        val f = check(record(2_000)).single { it.mime.startsWith("video/") }.format
        assertEquals(plan.cut!!.film, Pixels(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT)))
        engine.videoParams = quick.copy(shape = VideoShape.POST)
        assertEquals(Pixels(1800, 1440), await("4:5", 15_000, engine.video) { it.plan?.shape == VideoShape.POST }.plan!!.cut!!.part)
    }
}
