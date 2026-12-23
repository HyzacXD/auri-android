package com.auri.camera.library

import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class LibraryStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "library-test")
    private var options = LibraryStore.Options(enabled = true, keepDng = true, capGigabytes = 0.0)

    @Before
    @After
    fun clean() {
        root.deleteRecursively()
    }

    private fun open() = LibraryStore(root) { options }.also { s -> runBlocking { s.isLoaded.first { it } } }
    private fun picture(w: Int, h: Int, c: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }
    private suspend fun LibraryStore.idle() = pendingSaves.first { it == 0 }

    private val exif = ExifMetadata(
        rawProperties = mapOf(ExifInterface.TAG_MAKE to "vivo", ExifInterface.TAG_GPS_LATITUDE_REF to "N"),
        make = "vivo", fNumber = 1.57, exposureTime = 0.01, iso = 200, focusMirrored = true
    )

    private suspend fun LibraryStore.shoot(c: Int = Color.RED, params: RenderParams = RenderParams(), w: Int = 800, h: Int = 600) =
        saveCapture(LibraryStore.Master.Image(picture(w, h, c)), picture(400, 300, Color.GREEN), params, exif, CaptureMode.NIGHT, NormalAlgo.HARDWARE_ISP, byteArrayOf(1, 2, 3))

    @Test
    fun captureSurvivesARestart() = runBlocking {
        val store = open()
        store.shoot(params = RenderParams(frameStyle = FrameStyle.LEICA_FILM_DARK, aperture = ApertureParams(focusX = .2, focusY = .6)))
        store.idle()
        val a = store.assets.value.single()
        assertEquals(800 to 600, a.pixelWidth to a.pixelHeight)
        assertEquals("not framed when saved", FrameStyle.NONE, a.recipe.frameStyle)
        assertEquals("mirrored back", .8, a.recipe.aperture.focusX!!, 1e-9)
        assertEquals(1.57, a.recipe.lensAperture, 0.0)
        assertEquals(store.totalBytes.value, a.fileSizeBytes)
        assertTrue(store.latestThumbnail.value!!.width == 360)

        val again = open()
        assertEquals(listOf(a), again.assets.value)
        assertTrue("master is ungraded", Color.red(again.loadMaster(a)!!.getPixel(10, 10)) > 240)
        assertTrue("thumbnail is graded", Color.green(again.loadThumbnail(a)!!.getPixel(10, 10)) > 240)
        assertTrue(again.dngFile(a)!!.readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals("vivo", again.fullExif(a).rawProperties[ExifInterface.TAG_MAKE])
        assertEquals(200, again.fullExif(a).iso)
    }

    @Test
    fun editsFavoritesAndDeletes() = runBlocking {
        val store = open()
        repeat(4) { store.shoot() }
        store.idle()
        val (d, c, b, a) = store.assets.value
        val recipe = b.recipe.copy(exposureEV = 1.0)
        store.updateRecipe(b.id, recipe, picture(900, 900, Color.BLUE)).join()
        store.toggleFavorite(a.id).join()
        store.delete(setOf(c.id, "unknown")).join()
        val again = open()
        assertEquals(listOf(d.id, b.id, a.id), again.assets.value.map { it.id })
        val edited = again.asset(b.id)!!
        assertEquals(recipe, edited.recipe)
        assertEquals(b.recipe, edited.initialRecipe)
        assertNotEquals(b.editedAt, edited.editedAt)
        assertTrue(Color.blue(again.loadThumbnail(edited)!!.getPixel(5, 5)) > 240)
        assertTrue(again.asset(a.id)!!.isFavorite)
        again.clearAll().join()
        assertEquals(0L, again.totalBytes.value)
        assertNull(again.latestThumbnail.value)
        assertTrue(open().assets.value.isEmpty())
    }

    @Test
    fun aPhotoTakesThePlaceOfItsPlaceholder() = runBlocking {
        val store = open()
        val one = java.util.UUID.randomUUID().toString()
        store.beginDeveloping(one, picture(20, 20, Color.RED))
        store.beginDeveloping("two", null)
        assertEquals(listOf("two", one), store.developing.value.map { it.id })
        store.saveCapture(
            LibraryStore.Master.Image(picture(800, 600, Color.RED)), picture(400, 300, Color.GREEN), RenderParams(), exif, CaptureMode.UP,
            NormalAlgo.HARDWARE_ISP, null, one
        )
        store.endDeveloping(one).join()
        assertEquals("in place before the placeholder goes", listOf(one), store.assets.value.map { it.id })
        assertEquals(listOf("two"), store.developing.value.map { it.id })
        // Its photo was lost
        store.endDeveloping("two").join()
        assertTrue(store.developing.value.isEmpty())
        val again = open()
        assertEquals(listOf(one), again.assets.value.map { it.id })
        assertTrue(again.developing.value.isEmpty())
        options = LibraryStore.Options(enabled = false, keepDng = true, capGigabytes = 0.0)
        store.beginDeveloping("three", null)
        assertTrue("nothing will come", store.developing.value.isEmpty())
    }

    @Test
    fun settingsAreFollowed() = runBlocking {
        val store = open()
        options = LibraryStore.Options(enabled = false, keepDng = true, capGigabytes = 0.0)
        store.shoot()
        store.idle()
        assertTrue(store.assets.value.isEmpty())
        options = LibraryStore.Options(enabled = true, keepDng = false, capGigabytes = 0.0)
        repeat(3) { store.shoot() }
        store.idle()
        assertFalse(store.assets.value.first().hasDng)
        // Room for less than two of them
        val oldest = store.assets.value.last()
        options = LibraryStore.Options(enabled = true, keepDng = false, capGigabytes = store.assets.value[0].fileSizeBytes * 1.5e-9)
        store.shoot()
        store.idle()
        assertEquals(1, store.assets.value.size)
        assertFalse(store.masterFile(oldest).exists())
    }

    @Test
    fun hugeCapturesAreTrimmed() = runBlocking {
        val store = open()
        store.shoot(w = 6400, h = 4800)
        store.idle()
        val a = store.assets.value.single()
        assertEquals(4096 to 3072, a.pixelWidth to a.pixelHeight)
    }

    @Test
    fun importedPicturesGetTheClosestCrop() = runBlocking {
        val store = open()
        val jpeg = ByteArrayOutputStream().also { picture(900, 1600, Color.GRAY).compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val a = store.import(jpeg)
        assertEquals(CaptureBody.RATIO_169, a.recipe.body)
        assertEquals(AssetSource.IMPORTED, a.source)
        assertEquals(a, store.asset(a.id))
        assertTrue(abs(Color.red(store.loadMaster(a, 100)!!.getPixel(5, 5)) - Color.red(Color.GRAY)) < 4)
        try {
            store.import(byteArrayOf(1, 2, 3))
            fail()
        } catch (_: IOException) {
        }
        assertEquals("nothing left behind", 1, File(root, "assets").list()!!.size)
    }
}
