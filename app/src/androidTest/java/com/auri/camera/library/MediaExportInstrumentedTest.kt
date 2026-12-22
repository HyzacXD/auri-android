package com.auri.camera.library

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.ImagePipelinePhotos
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaExportInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val mine = ArrayList<Uri>()

    /** Removes exactly the entries these tests created. */
    @After
    fun cleanUp() = mine.forEach { context.contentResolver.delete(it, null, null) }

    private fun picture(w: Int = 300, h: Int = 200) =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(180, 90, 40)) }

    /** A camera JPEG held sideways, with the metadata a phone writes. */
    private fun cameraJpeg(): ByteArray {
        val f = File.createTempFile("cam", ".jpg", context.cacheDir)
        try {
            val img = picture().apply { for (x in 0 until 40) for (y in 0 until 40) setPixel(x, y, Color.BLUE) }
            f.outputStream().use { img.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            ExifInterface(f).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, "6")
                setAttribute(ExifInterface.TAG_MAKE, "vivo")
                setAttribute(ExifInterface.TAG_MODEL, "X300 Pro")
                setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.004")
                setAttribute(ExifInterface.TAG_F_NUMBER, "1.6")
                setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "320")
                setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:03:04 05:06:07")
                setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00")
                setAttribute(ExifInterface.TAG_XMP, "<x:xmpmeta xmlns:x='adobe:ns:meta/'>hdrgm:Version</x:xmpmeta>")
                setLatLong(-33.5, -70.25)
                setAltitude(12.0)
                saveAttributes()
            }
            return f.readBytes()
        } finally {
            f.delete()
        }
    }

    private fun column(uri: Uri, name: String): String? =
        context.contentResolver.query(uri, arrayOf(name), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }

    private fun bytes(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    @Test
    fun photoKeepsItsMetadataAndDngSitsNextToIt() = runBlocking {
        val exif = ImagePipelinePhotos.extractExif(cameraJpeg())
        val dng = ByteArray(5000) { it.toByte() }
        val saved = MediaExport.savePhoto(context, picture(200, 300), exif, "Leica Sepia", dng)
        mine += saved.jpeg
        saved.dng?.let { mine += it }

        assertNull(saved.dngError)
        assertTrue(Regex("XPAN_[0-9A-F]{8}").matches(saved.baseName))
        assertEquals("${saved.baseName}.jpg", column(saved.jpeg, MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("${saved.baseName}.dng", column(saved.dng!!, MediaStore.MediaColumns.DISPLAY_NAME))
        for (uri in listOf(saved.jpeg, saved.dng!!)) {
            assertEquals("Pictures/Auri/", column(uri, MediaStore.MediaColumns.RELATIVE_PATH))
            assertEquals("0", column(uri, MediaStore.MediaColumns.IS_PENDING))
        }
        assertArrayEquals("DNG is untouched", dng, bytes(saved.dng!!))

        val jpeg = bytes(saved.jpeg)
        val out = ExifInterface(jpeg.inputStream())
        assertEquals(1, out.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals("Auri (Leica Sepia)", out.getAttribute(ExifInterface.TAG_SOFTWARE))
        assertEquals("vivo", out.getAttribute(ExifInterface.TAG_MAKE))
        assertEquals(0.004, out.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0), 1e-6)
        assertEquals(1.6, out.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0), 1e-6)
        assertEquals(320, out.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0))
        assertEquals("2026:03:04 05:06:07", out.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals("+08:00", out.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        val place = out.latLong
        assertNotNull(place)
        assertEquals("southern hemisphere", -33.5, place!![0], 1e-4)
        assertEquals("western hemisphere", -70.25, place[1], 1e-4)
        assertFalse("gain map metadata", String(jpeg, Charsets.ISO_8859_1).contains("hdrgm"))
        assertEquals(200 to 300, ImagePipelinePhotos.decodeUpright(jpeg)!!.let { it.width to it.height })
    }

    @Test
    fun decodingTurnsAndShrinks() {
        val data = cameraJpeg()
        val full = ImagePipelinePhotos.decodeUpright(data)!!
        assertEquals(200 to 300, full.width to full.height)
        assertTrue("turned clockwise: blue is top right", Color.blue(full.getPixel(190, 10)) > 200)
        assertTrue(Color.blue(full.getPixel(10, 10)) < 100)
        assertEquals(100 to 150, ImagePipelinePhotos.decodeUpright(data, 150)!!.let { it.width to it.height })
        assertEquals("never enlarged", 300, ImagePipelinePhotos.decodeUpright(data, 5000)!!.height)
        assertNull(ImagePipelinePhotos.decodeUpright(ByteArray(100)))
        val none = ImagePipelinePhotos.extractExif(ByteArray(0))
        assertNull(none.model)
        assertNull(none.iso)
        assertNull(none.exposureTime)
    }

    @Test
    fun plainDngExport() = runBlocking {
        val f = File.createTempFile("raw", ".dng", context.cacheDir).apply { writeBytes(ByteArray(100) { 7 }) }
        val uri = MediaExport.saveDng(context, f)
        mine += uri
        f.delete()
        assertArrayEquals(ByteArray(100) { 7 }, bytes(uri))
        assertTrue(column(uri, MediaStore.MediaColumns.DISPLAY_NAME)!!.endsWith(".dng"))
    }
}
