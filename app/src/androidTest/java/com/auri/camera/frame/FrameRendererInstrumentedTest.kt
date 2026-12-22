package com.auri.camera.frame

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FrameRendererInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val frames = FrameRenderer.getInstance(context)
    private val exif = ExifMetadata(
        make = "vivo", model = "X300 Pro", focal35 = 35, fNumber = 1.6, exposureTime = 1.0 / 250, iso = 200,
        dateTime = "2026:03:04 05:06:07"
    )

    private fun photo(w: Int, h: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
        val p = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(), intArrayOf(0xFF2B4C7E.toInt(), 0xFFD9A066.toInt(), 0xFF6B2737.toInt()),
                null, Shader.TileMode.CLAMP
            )
        }
        Canvas(it).drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
    }

    /** Left, top, right and bottom borders for a 4000x3000 photo, worked out by hand from `FrameRenderer.swift`. */
    private val borders = mapOf(
        FrameStyle.LEICA_CLASSIC_WHITE to listOf(0, 0, 0, 400),
        FrameStyle.LEICA_FILM_DARK to listOf(0, 0, 0, 400),
        FrameStyle.LEICA_BLUR_LIGHT to listOf(0, 0, 0, 400),
        FrameStyle.LEICA_BLUR_DARK to listOf(0, 0, 0, 400),
        FrameStyle.LEICA_LIMITED to listOf(222, 222, 222, 694),
        FrameStyle.LEICA_EXIF_GRID to listOf(0, 433, 0, 511),
        FrameStyle.LEICA_VERTICAL_SIDE to listOf(0, 0, 378, 0),
        FrameStyle.LEICA_MASTER_LENS to listOf(0, 0, 0, 456),
        FrameStyle.LEICA_TOP_CENTER to listOf(0, 0, 0, 0),
        FrameStyle.LEICA_GOLD_EDITION to listOf(222, 222, 222, 822),
        FrameStyle.LEICA_LIVE_MOMENT to listOf(122, 189, 122, 406),
        FrameStyle.HASSELBLAD_CLASSIC to listOf(64, 320, 64, 460),
        FrameStyle.XPAN_GALLERY_MAT to listOf(256, 500, 256, 524),
        FrameStyle.HASSELBLAD_STRIP to listOf(0, 0, 0, 320),
        FrameStyle.HASSELBLAD_IN_IMAGE to listOf(0, 0, 0, 0),
        FrameStyle.HASSELBLAD_LOGO_ONLY to listOf(0, 0, 0, 0),
        FrameStyle.AMBIENT_COLOR_BLUR to listOf(152, 380, 152, 500),
        FrameStyle.FILM_35MM_SPROCKET to listOf(80, 352, 80, 352),
        FrameStyle.FILM_TEXTURED_PAPER to listOf(220, 220, 220, 480),
        FrameStyle.FILM_FROSTED_GOLD to listOf(144, 144, 144, 460),
        FrameStyle.POLAROID_WHITE to listOf(192, 192, 192, 780),
        FrameStyle.POLAROID_BLACK to listOf(192, 192, 192, 780),
        FrameStyle.MINIMAL_STAMP to listOf(0, 0, 0, 0)
    )

    @Test
    fun framesHaveTheIosBordersAndLeaveThePhotoAlone() {
        assertEquals(FrameStyle.entries.toSet() - FrameStyle.NONE, borders.keys)
        val src = photo(4000, 3000)
        // Center of the photo: no frame draws there
        val center = IntArray(1000 * 1000).also { src.getPixels(it, 0, 1000, 1500, 1000, 1000, 1000) }
        for ((style, b) in borders) {
            val out = frames.applyFrame(src, style, exif, customSubtitle = "Hello")
            assertEquals("$style width", 4000 + b[0] + b[2], out.width)
            assertEquals("$style height", 3000 + b[1] + b[3], out.height)
            val got = IntArray(center.size).also { out.getPixels(it, 0, 1000, 1500 + b[0], 1000 + b[1], 1000, 1000) }
            assertArrayEquals("$style moved or changed the photo", center, got)
            out.recycle()
        }
    }

    /** Text and logos must land inside the picture for every shape. The pictures stay on the device for a look. */
    @Test
    fun everyFrameDrawsSomethingInEveryShape() {
        val dir = File(context.getExternalFilesDir(null), "frames").apply { mkdirs() }
        for ((w, h) in listOf(1200 to 900, 900 to 1200, 1300 to 480, 480 to 1300)) {
            val src = photo(w, h)
            for (style in FrameStyle.entries) {
                val out = frames.applyFrame(src, style, exif)
                if (style == FrameStyle.NONE) {
                    assertTrue(out === src)
                    continue
                }
                val seen = HashSet<Int>()
                val px = IntArray(out.width * out.height).also { out.getPixels(it, 0, out.width, 0, 0, out.width, out.height) }
                if (out.width == w && out.height == h) {
                    val before = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
                    assertTrue("$style ${w}x$h is empty", px.indices.count { px[it] != before[it] } > 200)
                } else {
                    val from = if (out.height > h) (out.height - (out.height - h) / 2) * out.width else 0
                    for (i in from until px.size) if (out.height > h || i % out.width >= w) seen += px[i]
                    assertTrue("$style ${w}x$h has no text", seen.size > 20)
                }
                File(dir, "${style.name}_${w}x$h.jpg").outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            }
        }
    }

    @Test
    fun badgeSitsInTheTopLeftCorner() {
        val src = Bitmap.createBitmap(1000, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val out = frames.drawLunaCornerBadge(src, "IRO. Night Art")
        assertTrue("draws in place", out === src)
        var minX = 1000
        var maxY = 0
        var red = 0
        for (y in 0 until 800) for (x in 0 until 1000) {
            val c = out.getPixel(x, y)
            if (Color.red(c) > 200 && Color.green(c) < 60) red++
            if (Color.red(c) > 200) {
                minX = minOf(minX, x)
                maxY = maxOf(maxY, y)
            }
        }
        assertTrue("left edge $minX", minX in 20..24)
        assertTrue("lower edge $maxY", maxY in 30..44)
        assertTrue("red dot", red > 0)
    }
}
