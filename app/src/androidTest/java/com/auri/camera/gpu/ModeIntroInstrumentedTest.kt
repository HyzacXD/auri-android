package com.auri.camera.gpu

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.media.ImageReader
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** What the viewfinder really shows while a mode begins. */
@RunWith(AndroidJUnit4::class)
class ModeIntroInstrumentedTest {
    private val w = 240
    private val h = 320

    /** A grey scene with fine stripes on the left and one lamp on the right. */
    private val scene = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        val c = Canvas(this)
        c.drawColor(Color.rgb(90, 90, 90))
        for (x in 0 until 60 step 2) c.drawRect(x.toFloat(), 0f, x + 1f, h.toFloat(), Paint().apply { color = Color.rgb(150, 150, 150) })
        c.drawRect(160f, 200f, 168f, 208f, Paint().apply { color = Color.WHITE })
    }

    private fun shown(intro: ModeIntro?, seconds: Float): Bitmap = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).use { reader ->
        PreviewSurface(GpuContext.preview).use { screen ->
            screen.attach(reader.surface)
            GpuContext.preview.run { upload(scene).use { screen.present(it, PreviewSurface.FitMode.FILL, intro = intro, introSeconds = seconds) } }
            var image = reader.acquireLatestImage()
            repeat(100) { if (image == null) { Thread.sleep(20); image = reader.acquireLatestImage() } }
            image!!.use {
                val plane = it.planes[0]
                Bitmap.createBitmap(plane.rowStride / 4, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(plane.buffer) }
            }
        }
    }

    private fun Bitmap.red(x: Int, y: Int) = Color.red(getPixel(x, y))
    private fun Bitmap.mean() = (0 until h step 5).sumOf { y -> (0 until w step 5).sumOf { x -> red(x, y) } } / (h / 5 * (w / 5))
    private fun difference(a: Bitmap, b: Bitmap) = (0 until h).maxOf { y -> (0 until w).maxOf { x -> abs(a.red(x, y) - b.red(x, y)) } }

    @Test
    fun everyIntroEndsInTheUntouchedPicture() {
        val plain = shown(null, 0f)
        assertTrue("the picture itself", difference(plain, scene) <= 2)
        for (i in ModeIntro.entries) assertEquals(i.name, 0, difference(plain, shown(i, i.seconds)))
    }

    @Test
    fun hqBeginsCoarse() {
        fun stripes(b: Bitmap) = (10 until 50).sumOf { abs(b.red(it, 50) - b.red(it + 1, 50)) } / 40
        assertTrue(stripes(shown(null, 0f)) > 50)
        assertTrue(stripes(shown(ModeIntro.SHARPEN, 0.05f)) < 15)
    }

    @Test
    fun theCameraComesIntoFocusAfterTheOpening() {
        fun stripes(b: Bitmap) = (10 until 50).sumOf { abs(b.red(it, 50) - b.red(it + 1, 50)) } / 40
        assertTrue("dark", shown(ModeIntro.FOCUS, 0f).mean() < 5)
        val soft = shown(ModeIntro.FOCUS, 0.5f)
        assertTrue("soft ${stripes(soft)}", stripes(soft) < 25)
        assertTrue("as bright as the picture", abs(soft.mean() - shown(null, 0f).mean()) < 8)
    }

    @Test
    fun longExposureDrawsTrailsFromTheLightsOnly() {
        val b = shown(ModeIntro.TRAILS, 0.55f)
        // Outwards from the middle (120, 176) through the lamp
        assertTrue("trail ${b.red(184, 220)}", b.red(184, 220) > 120)
        assertTrue("nothing elsewhere", abs(b.red(120, 40) - 90) <= 2)
    }

    @Test
    fun nightBeginsDark() {
        val plain = shown(null, 0f).mean()
        val dark = shown(ModeIntro.LIFT, 0f).mean()
        val half = shown(ModeIntro.LIFT, 0.4f).mean()
        assertTrue("$dark < $half < $plain", dark < plain / 4 && half > dark + 10 && half < plain - 10)
    }
}
