package com.auri.camera.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The saved file, read back the way a gallery does. */
class UltraHdrInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val mine = ArrayList<Uri>()

    @After
    fun clean() = mine.forEach { context.contentResolver.delete(it, null, null) }

    /** A lamp left of the middle of a dim room. */
    private fun room(): Bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888).apply {
        Canvas(this).apply {
            drawColor(Color.rgb(90, 80, 70))
            drawCircle(400f, 450f, 60f, Paint().apply { color = Color.WHITE })
        }
    }

    private fun save(params: RenderParams): Pair<Bitmap, ByteArray> = runBlocking {
        val exif = ExifMetadata(rawProperties = mapOf(ExifInterface.TAG_MAKE to "vivo"), make = "vivo", iso = 100)
        val photo = GpuContext.stills.submit { ImagePipeline.getInstance(context).renderFull(this, room(), params, exif) }
        val uri = MediaExport.savePhoto(context, photo, exif, "Test", ultraHdr = params.ultraHdr).jpeg
        mine += uri
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)!! to bytes
    }

    @Test
    fun theLampShinesInsideTheFrameAndNothingElseDoes() {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        for (style in listOf(FrameStyle.NONE, FrameStyle.POLAROID_WHITE, FrameStyle.LEICA_CLASSIC_WHITE)) {
            val (photo, bytes) = save(RenderParams(ultraHdr = true, frameStyle = style, body = CaptureBody.PHOTO_43))
            assertTrue("$style has no gain map", photo.hasGainmap())
            val map = photo.gainmap!!
            assertTrue("$style ${map.ratioMax[0]}", map.ratioMax[0] in 2f..4.01f)
            val c = map.gainmapContents.copy(Bitmap.Config.ARGB_8888, false)
            // One cell of the map covers 4 pixels, so its edge may lie that far beside the lamp's, but the middle must agree
            val kx = photo.width / c.width.toDouble()
            val ky = photo.height / c.height.toDouble()
            var sx = 0.0
            var sy = 0.0
            var n = 0
            for (y in 0 until c.height) for (x in 0 until c.width) if (Color.green(c.getPixel(x, y)) > 128) {
                sx += (x + .5) * kx
                sy += (y + .5) * ky
                n++
            }
            val area = n * kx * ky
            assertEquals("$style: the lamp alone", Math.PI * 60 * 60, area, 2500.0)
            // The lamp in the finished photo: from its middle outwards until it gets dim
            var l = (sx / n).toInt()
            var r = l
            var t = (sy / n).toInt()
            var b = t
            val row = t
            val column = l
            while (Color.green(photo.getPixel(l, row)) > 180) l--
            while (Color.green(photo.getPixel(r, row)) > 180) r++
            while (Color.green(photo.getPixel(column, t)) > 180) t--
            while (Color.green(photo.getPixel(column, b)) > 180) b++
            assertEquals("$style: lamp width", 120.0, (r - l).toDouble(), 6.0)
            assertEquals("$style: shift to the side", (l + r + 1) / 2.0, sx / n, 1.5)
            assertEquals("$style: shift up or down", (t + b + 1) / 2.0, sy / n, 1.5)
            assertTrue("$style: corner", Color.green(c.getPixel(1, 1)) < 8 && Color.green(c.getPixel(c.width - 2, c.height - 2)) < 8)
            assertEquals("vivo", ExifInterface(bytes.inputStream()).getAttribute(ExifInterface.TAG_MAKE))
        }
    }

    @Test
    fun ordinaryPhotosHaveNone() {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val (photo, bytes) = save(RenderParams(authenticLighting = true))
        assertFalse(photo.hasGainmap())
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("hdrgm"))
    }
}
