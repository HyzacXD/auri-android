package com.auri.camera.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.RenderParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Portrait and face tracking on a photo of a person, which is not part of the repository: see scripts/test_video.sh. */
@RunWith(AndroidJUnit4::class)
class VideoPersonInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var gpu: GpuContext
    private lateinit var person: Bitmap

    @Before
    fun setUp() {
        val file = File(PICTURE)
        assumeTrue("no picture at $PICTURE", file.exists())
        person = BitmapFactory.decodeFile(PICTURE)
        GpuContext.init(context)
        gpu = GpuContext.preview
    }

    /** An upright film frame with the person somewhere in it. */
    private fun frame(left: Int, top: Int = 260): Bitmap = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888).also {
        Canvas(it).apply {
            drawColor(Color.rgb(70, 90, 80))
            drawBitmap(person, null, Rect(left, top, left + 540, top + 540), Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private fun save(b: Bitmap, name: String) =
        File(context.filesDir, "shots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

    @Test
    fun theFaceIsFoundAndFollowed() {
        val seen = AtomicReference<Subject?>()
        val follower = SubjectFollower { seen.set(it) }
        val faces = ArrayList<Pair<Int, Subject?>>()
        for (i in 0 until 24) {
            val left = -60 + i * 6
            val grey = gpu.run { upload(frame(left)).use { VideoRenderer.grey(this, it) } }
            follower.see(grey, 0)
            // The first look loads the network
            Thread.sleep(if (i < 2) 1_500 else 160)
            faces += left to seen.get()
        }
        follower.close()
        val (l0, first) = faces[2]
        val (l1, last) = faces.last()
        Log.i("AuriVideoTest", "face $first, later $last")
        assertTrue("a face, by itself", first!!.isFace && !first.chosen)
        // It is in the upper middle of the photo
        assertEquals(l0 + 0.43 * 540, first.box.x * 540.0, 45.0)
        assertEquals("it went along", (l1 - l0) / 540.0, (last!!.box.x - first.box.x).toDouble(), 0.05)
        assertTrue(last.isSure)
    }

    @Test
    fun portraitKeepsSkinWhileTheLookChangesTheRest() {
        val plan = VideoPlan(VideoSize.HD, 30, VideoCurve.STANDARD, null, VideoCodec.AVC, tenBit = false, maker = false, optical = false, margin = 0.0)
        val video = VideoParams(denoise = VideoDenoise.OFF, portrait = true, bokeh = false, skinProtect = 1.0, skinLight = 0.0, surroundingsLight = -0.6, surroundingsColour = -0.8)
        val renderer = VideoRenderer(gpu, ImagePipeline.getInstance(context), plan, mirrored = false, sensorOrientation = 90, path = null, budget = 100_000_000)
        val picture = frame(0)
        fun show(v: VideoParams): Bitmap = gpu.run {
            upload(picture).use { f -> renderer.frame(this, f, FrameClock(0, 0, 0), FrameShape(540, 960, 700.0), FrameLook(RenderParams(), 100f, v, 0)).use { download(it) } }
        }
        val plain = show(video.copy(portrait = false))
        var out = show(video)
        repeat(12) { Thread.sleep(400); out = show(video) }
        gpu.run { renderer.close() }
        save(plain, "person_plain")
        save(out, "person_portrait")
        fun mean(b: Bitmap, r: Rect): List<Int> {
            var s = intArrayOf(0, 0, 0)
            for (y in r.top until r.bottom) for (x in r.left until r.right) b.getPixel(x, y).let { s[0] += Color.red(it); s[1] += Color.green(it); s[2] += Color.blue(it) }
            return s.map { it / (r.width() * r.height()) }
        }
        val cheek = Rect(210, 370, 240, 390)
        val wall = Rect(20, 60, 100, 140)
        Log.i("AuriVideoTest", "cheek ${mean(plain, cheek)} -> ${mean(out, cheek)}, wall ${mean(plain, wall)} -> ${mean(out, wall)}")
        for (c in 0..2) assertEquals("skin stays", mean(plain, cheek)[c].toDouble(), mean(out, cheek)[c].toDouble(), 9.0)
        assertTrue("the rest gets darker", mean(out, wall)[1] < mean(plain, wall)[1] * 0.75)
    }

    private companion object {
        const val PICTURE = "/data/local/tmp/auri_person.png"
    }
}
