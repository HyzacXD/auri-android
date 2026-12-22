package com.auri.camera.library

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.model.ExifMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** What [MediaExport.savePhoto] put into the gallery. */
data class SavedPhoto(
    val jpeg: Uri,
    val baseName: String,
    /** `null` when no DNG was asked for, or when saving it failed ([dngError]). */
    val dng: Uri? = null,
    val dngError: IOException? = null
)

/**
 * Saves photos to `Pictures/Auri` (`saveToPhotos` / `saveDngToPhotos` in `ImagePipeline.swift`).
 *
 * Android has no paired RAW+JPEG asset, so the DNG is a second file with the same base name. The JPEG is upright and
 * never carries the gain map of the original: it would no longer fit the rotated, cropped or graded picture. With
 * `ultraHdr` it keeps the one that [com.auri.camera.engine.UltraHdr] made for exactly this picture.
 */
object MediaExport {
    const val RELATIVE_PATH = "Pictures/Auri"
    const val JPEG_QUALITY = 97
    private const val JPEG_MIME = "image/jpeg"
    private const val DNG_MIME = "image/x-adobe-dng"

    /** The original camera data that must not be copied to a re-encoded picture. */
    private val staleTags = setOf(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.TAG_IMAGE_WIDTH,
        ExifInterface.TAG_IMAGE_LENGTH,
        ExifInterface.TAG_PIXEL_X_DIMENSION,
        ExifInterface.TAG_PIXEL_Y_DIMENSION,
        ExifInterface.TAG_COMPRESSION,
        ExifInterface.TAG_BITS_PER_SAMPLE
    )

    /** Saves the JPEG first. A DNG that cannot be saved does not fail the photo; it is reported in the result. */
    suspend fun savePhoto(
        context: Context,
        image: Bitmap,
        exif: ExifMetadata,
        filterName: String,
        rawDng: ByteArray? = null,
        ultraHdr: Boolean = false
    ): SavedPhoto = withContext(Dispatchers.IO) {
        val base = newBaseName()
        val temp = File.createTempFile("export", ".jpg", context.cacheDir)
        try {
            writeJpeg(temp, image, exif, filterName, ultraHdr)
            val taken = System.currentTimeMillis()
            val jpeg = insert(context.contentResolver, "$base.jpg", JPEG_MIME, taken) { out ->
                temp.inputStream().use { it.copyTo(out) }
            }
            if (rawDng == null || rawDng.isEmpty()) return@withContext SavedPhoto(jpeg, base)
            try {
                val dng = insert(context.contentResolver, "$base.dng", DNG_MIME, taken) { it.write(rawDng) }
                SavedPhoto(jpeg, base, dng)
            } catch (e: IOException) {
                SavedPhoto(jpeg, base, dngError = e)
            }
        } finally {
            temp.delete()
        }
    }

    /** Adds an untouched DNG file. */
    suspend fun saveDng(context: Context, dng: File): Uri = withContext(Dispatchers.IO) {
        insert(context.contentResolver, "${newBaseName()}.dng", DNG_MIME, System.currentTimeMillis()) { out ->
            dng.inputStream().use { it.copyTo(out) }
        }
    }

    /** Encodes [image] upright with all metadata of [exif]. */
    @Throws(IOException::class)
    fun writeJpeg(file: File, image: Bitmap, exif: ExifMetadata, filterName: String, ultraHdr: Boolean = false) {
        // Bitmap.compress would write an Ultra HDR file for a bitmap that still has a gain map
        if (!ultraHdr && Build.VERSION.SDK_INT >= 34 && image.hasGainmap()) image.gainmap = null
        val encoded = file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        if (!encoded) throw IOException("JPEG encoder error")
        val target = ExifInterface(file)
        for ((tag, value) in uprightTags(exif)) target.setAttribute(tag, value)
        target.setAttribute(ExifInterface.TAG_SOFTWARE, "Auri ($filterName)")
        target.saveAttributes()
    }

    /** `uprightMetadata`: everything the camera wrote, except what describes the original pixels. */
    fun uprightTags(exif: ExifMetadata): Map<String, String> =
        exif.rawProperties.filterKeys { it !in staleTags } +
            (ExifInterface.TAG_ORIENTATION to ExifInterface.ORIENTATION_NORMAL.toString())

    private fun newBaseName() = "XPAN_" + UUID.randomUUID().toString().take(8).uppercase()

    /** The entry stays pending, so invisible to other apps, until all bytes are written. */
    private fun insert(
        resolver: ContentResolver,
        name: String,
        mime: String,
        takenMillis: Long,
        write: (java.io.OutputStream) -> Unit
    ): Uri {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Auri")
            put(MediaStore.MediaColumns.DATE_TAKEN, takenMillis)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(collection, values)
        } catch (e: RuntimeException) {
            throw IOException("Gallery refused $name", e)
        } ?: throw IOException("Gallery refused $name")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Cannot write $name")).use(write)
            val visible = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, visible, null, null) != 1) throw IOException("Cannot publish $name")
            return uri
        } catch (t: Throwable) {
            // Only the unfinished entry created above
            resolver.delete(uri, null, null)
            throw if (t is RuntimeException) IOException("Cannot write $name", t) else t
        }
    }
}
