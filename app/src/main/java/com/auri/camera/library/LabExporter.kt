package com.auri.camera.library

import android.content.Context
import android.graphics.Bitmap
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.AppSettings
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.raw.RawDepth
import com.auri.camera.raw.RawDeveloper
import com.auri.camera.raw.RawDevelopmentStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Full-resolution copies of edited photos for the gallery (`AuriLabExporter`). */
class LabExporter(context: Context) {
    private val app = context.applicationContext
    private val store = LibraryStore.getInstance(app, AppSettings.shared)
    private val pipeline by lazy { ImagePipeline.getInstance(app) }

    /** [fromDng] develops the RAW file again instead of using the master. */
    @Throws(IOException::class)
    suspend fun export(a: AuriAsset, params: RenderParams = a.recipe.renderParams, fromDng: Boolean = false): SavedPhoto {
        val exif = withContext(Dispatchers.IO) { store.fullExif(a) }
        val dng = if (fromDng) store.dngFile(a)?.takeIf { it.exists() } else null
        val image = if (dng != null) {
            val style = RawDevelopmentStyle.forPhoto(a.normalAlgo == NormalAlgo.PROCESS_ZERO, params.authenticLighting)
            GpuContext.stills.submit {
                RawDeveloper.developDng(this, dng, style, isoOverride = (exif.iso ?: 100).toFloat()).use { d ->
                    if (d.image.linear) CiOps.linearToSrgb(this, d.image).use { pipeline.renderFull(this, it, params, exif) }
                    else if (style == RawDevelopmentStyle.RAW_HDR) RawDepth.apply(this, d.image).use { pipeline.renderFull(this, it, params, exif) }
                    else pipeline.renderFull(this, d.image, params, exif)
                }
            }
        } else {
            val master = withContext(Dispatchers.IO) { store.loadMaster(a) } ?: throw IOException("The photo could not be opened.")
            render(master, params, exif)
        }
        return save(image, params, exif)
    }

    /** A picture that is not in the library. */
    @Throws(IOException::class)
    suspend fun export(picture: Bitmap, params: RenderParams, exif: ExifMetadata): SavedPhoto = save(render(picture, params, exif), params, exif)

    suspend fun exportDng(a: AuriAsset) {
        MediaExport.saveDng(app, store.dngFile(a)?.takeIf { it.exists() } ?: throw IOException("The DNG is gone."))
    }

    private suspend fun render(picture: Bitmap, params: RenderParams, exif: ExifMetadata) =
        GpuContext.stills.submit { pipeline.renderFull(this, picture, params, exif) }

    private suspend fun save(image: Bitmap, params: RenderParams, exif: ExifMetadata): SavedPhoto = try {
        MediaExport.savePhoto(app, image, exif, LutCatalog.getInstance(app).byKey(params.filterKey).name, ultraHdr = params.ultraHdr)
    } finally {
        image.recycle()
    }
}
