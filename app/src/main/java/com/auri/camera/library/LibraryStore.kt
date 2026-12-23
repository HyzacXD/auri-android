package com.auri.camera.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.engine.ImagePipelinePhotos
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.multiframe.BurstMerger
import com.auri.camera.raw.RawDevelopmentStyle
import com.auri.camera.raw.RawDeveloper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The Auri Library: ungraded masters with recipes that can be edited at any time (`AuriLibraryStore.swift`).
 *
 * All changes run one after another on one background thread; the flows carry copies for the UI. The folder lies in the
 * app's no-backup storage.
 */
class LibraryStore internal constructor(root: File, private val options: () -> Options) {
    /** The three library settings, read at every save. */
    class Options(val enabled: Boolean, val keepDng: Boolean, val capGigabytes: Double)

    /** Where the ungraded picture comes from. RAW is developed on the library's own thread. */
    sealed interface Master {
        class Image(val bitmap: Bitmap) : Master
        class Raw(val dng: ByteArray, val style: RawDevelopmentStyle, val iso: Float) : Master
    }

    private val files = LibraryFiles(root)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** The truth; only touched on [scope]. */
    private var items: List<AuriAsset> = emptyList()
    private val thumbs = LruCache<String, Bitmap>(400)
    private val waiting = AtomicInteger()

    private val _assets = MutableStateFlow<List<AuriAsset>>(emptyList())
    val assets: StateFlow<List<AuriAsset>> = _assets.asStateFlow()
    private val _totalBytes = MutableStateFlow(0L)
    val totalBytes: StateFlow<Long> = _totalBytes.asStateFlow()
    private val _latestThumbnail = MutableStateFlow<Bitmap?>(null)
    val latestThumbnail: StateFlow<Bitmap?> = _latestThumbnail.asStateFlow()
    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()
    private val _pendingSaves = MutableStateFlow(0)
    /** Photos still being written. */
    val pendingSaves: StateFlow<Int> = _pendingSaves.asStateFlow()

    /** A photo that is still being processed. Lives in memory only: if the app ends, so does the photo. */
    class Developing(val id: String, val preview: Bitmap?)

    private val _developing = MutableStateFlow<List<Developing>>(emptyList())
    /** Newest first. The finished photo has the same id; until [endDeveloping] both may be there. */
    val developing: StateFlow<List<Developing>> = _developing.asStateFlow()

    fun beginDeveloping(id: String, preview: Bitmap?) {
        if (options().enabled) _developing.update { listOf(Developing(id, preview)) + it }
    }

    /** Takes effect after the saves asked for before, so the photo is there when its placeholder goes. */
    fun endDeveloping(id: String): Job = scope.launch { _developing.update { all -> all.filter { it.id != id } } }

    init {
        scope.launch {
            try {
                items = files.load()
                publish()
            } catch (e: IOException) {
                Log.e(TAG, "could not load the library", e)
            }
            _isLoaded.value = true
        }
    }

    // MARK: - Saving

    /**
     * Stores the ungraded picture of a capture. Returns at once unless several saves are waiting already; then it waits,
     * so that a burst cannot pile up full-size pictures in memory. [id]: of its placeholder, see [developing]. Bitmaps must not be recycled before the save is done.
     */
    suspend fun saveCapture(
        master: Master, graded: Bitmap, params: RenderParams, exif: ExifMetadata, mode: CaptureMode, algo: NormalAlgo, dng: ByteArray?,
        id: String? = null
    ) {
        val options = options()
        if (!options.enabled) return
        val p = params.copy(
            aperture = if (exif.focusMirrored) params.aperture.mirroredFocus() else params.aperture,
            lensAperture = exif.fNumber?.takeIf { it > 0 } ?: params.lensAperture,
            exposureSec = exif.exposureTime?.takeIf { it > 0 } ?: params.exposureSec,
            // The Lab always draws the recipe's frame; this photo was saved without one
            frameStyle = if (params.autoFrame) params.frameStyle else FrameStyle.NONE
        )
        val behind = waiting.incrementAndGet()
        _pendingSaves.update { it + 1 }
        val job = scope.launch {
            try {
                insert(master, graded, EditRecipe.of(p), exif, AssetSource.CAMERA, mode, algo, dng.takeIf { options.keepDng }, id)
            } catch (e: Exception) {
                Log.e(TAG, "could not save a capture", e)
            } finally {
                waiting.decrementAndGet()
                _pendingSaves.update { it - 1 }
            }
        }
        if (behind > 2) job.join()
    }

    /** Adds a picture from outside, ungraded and with the crop that trims least. */
    @Throws(IOException::class)
    suspend fun import(data: ByteArray): AuriAsset = scope.async {
        val picture = ImagePipelinePhotos.decodeUpright(data) ?: throw IOException("This picture could not be opened.")
        val exif = ImagePipelinePhotos.extractExif(data)
        val bodies = CaptureBody.entries
        val body = bodies[LibraryPolicy.closestRatio(
            picture.width.toDouble(), picture.height.toDouble(), bodies.map { it.aspectRatio.toDouble() }
        )]
        val defaults = RenderParams()
        val params = defaults.copy(
            body = body,
            lensAperture = exif.fNumber?.takeIf { it > 0 } ?: defaults.lensAperture,
            exposureSec = exif.exposureTime?.takeIf { it > 0 } ?: defaults.exposureSec
        )
        insert(
            Master.Image(picture), picture, EditRecipe.of(params), exif, AssetSource.IMPORTED, CaptureMode.NORMAL, NormalAlgo.HARDWARE_ISP, null
        )
    }.await()

    private fun insert(
        master: Master, thumbSource: Bitmap, recipe: EditRecipe, exif: ExifMetadata, source: AssetSource, mode: CaptureMode,
        algo: NormalAlgo, dng: ByteArray?, wantedId: String? = null
    ): AuriAsset {
        val id = wantedId ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val dir = files.folder(id)
        if (!dir.mkdirs()) throw IOException("no folder for a new photo")
        try {
            val file = File(dir, "master.jpg")
            val (width, height) = writeMaster(file, master, exif, capped = source == AssetSource.CAMERA)
            val thumb = thumbnail(thumbSource)
            val thumbFile = File(dir, "thumb.jpg")
            writeThumb(thumbFile, thumb)
            val dngFile = dng?.takeIf { it.isNotEmpty() }?.let { bytes -> File(dir, "master.dng").also { it.writeBytes(bytes) } }
            val asset = AuriAsset(
                id, now, source, mode, algo, width, height, file.name, dngFile?.name, thumbFile.name,
                file.length() + thumbFile.length() + (dngFile?.length() ?: 0), false, ExifSnapshot.of(exif, now), recipe, recipe
            )
            files.writeSidecar(asset)
            thumbs.put(key(asset), thumb)
            items = listOf(asset) + items
            prune()
            commit()
            return asset
        } catch (t: Throwable) {
            if (items.none { it.id == id }) dir.deleteRecursively()
            throw t
        }
    }

    /** Writes the upright master with its metadata and returns its size. */
    private fun writeMaster(file: File, master: Master, exif: ExifMetadata, capped: Boolean): Pair<Int, Int> {
        val full = when (master) {
            is Master.Image -> master.bitmap
            is Master.Raw -> GpuContext.stills.run {
                RawDeveloper.developDng(this, master.dng, master.style, isoOverride = master.iso).use { developed ->
                    if (developed.image.linear) CiOps.linearToSrgb(this, developed.image).use { download(it) } else download(developed.image)
                }
            }
        }
        // Merged 48 MP pictures are trimmed to stay lean; 12 and 24 MP photos and imports keep every pixel
        val long = max(full.width, full.height)
        val image = if (capped && full.width.toLong() * full.height > 30_000_000 && long > BurstMerger.LAB_EDGE) {
            val k = BurstMerger.LAB_EDGE.toDouble() / long
            Bitmap.createScaledBitmap(full, (full.width * k).roundToInt(), (full.height * k).roundToInt(), true)
        } else {
            full
        }
        try {
            // A gain map belongs to the camera's own picture; editing it further would be wrong
            if (Build.VERSION.SDK_INT >= 34 && image.hasGainmap()) image.gainmap = null
            LibraryFiles.write(file) { part ->
                compress(part, image, 95)
                val tags = ExifInterface(part)
                for ((tag, value) in MediaExport.uprightTags(exif)) tags.setAttribute(tag, value)
                tags.saveAttributes()
            }
            return image.width to image.height
        } finally {
            if (image !== full) image.recycle()
            if (master is Master.Raw) full.recycle()
        }
    }

    private fun compress(file: File, image: Bitmap, quality: Int) {
        if (!file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, quality, it) }) throw IOException("JPEG encoder error")
    }

    private fun writeThumb(file: File, thumb: Bitmap) = LibraryFiles.write(file) { compress(it, thumb, 80) }

    /** Always a new bitmap, which the cache may keep. */
    private fun thumbnail(image: Bitmap): Bitmap {
        val k = min(1.0, THUMB_EDGE / max(image.width, image.height))
        val small = Bitmap.createScaledBitmap(image, max(1, (image.width * k).roundToInt()), max(1, (image.height * k).roundToInt()), true)
        val thumb = if (small === image) image.copy(Bitmap.Config.ARGB_8888, false) else small
        if (Build.VERSION.SDK_INT >= 34 && thumb.hasGainmap()) thumb.gainmap = null
        return thumb
    }

    // MARK: - Editing

    /** [thumb]: the edited picture at any size, for the album. */
    fun updateRecipe(id: String, recipe: EditRecipe, thumb: Bitmap? = null): Job = change(id) { old ->
        if (old.recipe == recipe && thumb == null) return@change null
        var new = old.copy(recipe = recipe)
        if (thumb != null) try {
            val small = thumbnail(thumb)
            writeThumb(files.thumb(old), small)
            new = new.copy(editedAt = max(System.currentTimeMillis(), (old.editedAt ?: 0) + 1))
            thumbs.put(key(new), small)
        } catch (e: IOException) {
            Log.e(TAG, "could not save a thumbnail", e)
        }
        new
    }

    fun toggleFavorite(id: String): Job = change(id) { it.copy(isFavorite = !it.isFavorite) }

    private fun change(id: String, edit: (AuriAsset) -> AuriAsset?): Job = scope.launch {
        val old = items.find { it.id == id } ?: return@launch
        val new = edit(old) ?: return@launch
        items = items.map { if (it.id == id) new else it }
        try {
            files.writeSidecar(new)
        } catch (e: IOException) {
            Log.e(TAG, "could not save an edit", e)
        }
        commit()
    }

    fun delete(ids: Set<String>): Job = scope.launch {
        remove(ids)
        commit()
    }

    fun clearAll(): Job = scope.launch {
        items = emptyList()
        files.clear()
        thumbs.evictAll()
        commit()
    }

    // MARK: - Reading

    fun asset(id: String): AuriAsset? = assets.value.find { it.id == id }
    fun masterFile(a: AuriAsset): File = files.master(a)
    fun dngFile(a: AuriAsset): File? = files.dng(a)

    /** The ungraded master, at most [maxEdge] long; `null` when it is gone or unreadable. Not for the main thread. */
    fun loadMaster(a: AuriAsset, maxEdge: Int = Int.MAX_VALUE): Bitmap? = try {
        ImagePipelinePhotos.decodeUpright(files.master(a).readBytes(), maxEdge)
    } catch (_: IOException) {
        null
    }

    /** Not for the main thread. */
    fun loadThumbnail(a: AuriAsset): Bitmap? = thumbs[key(a)]
        ?: BitmapFactory.decodeFile(files.thumb(a).path)?.also { thumbs.put(key(a), it) }

    /** The snapshot with everything stored in the master file, for exports. */
    fun fullExif(a: AuriAsset): ExifMetadata = a.exif.metadata(
        try {
            ExifMetadata.fromExifInterface(ExifInterface(files.master(a))).rawProperties
        } catch (_: IOException) {
            emptyMap()
        }
    )

    // MARK: - Index

    private fun remove(ids: Set<String>) {
        items.filter { it.id in ids }.forEach { files.remove(it.id) }
        items = items.filter { it.id !in ids }
    }

    private fun prune() {
        val all = items.map { LibraryPolicy.Item(it.id, it.fileSizeBytes, it.createdAt, it.isFavorite) }
        remove(LibraryPolicy.idsToPrune(all, LibraryPolicy.capBytes(options().capGigabytes)).toSet())
    }

    private fun commit() {
        try {
            files.writeIndex(items)
        } catch (e: IOException) {
            Log.e(TAG, "could not write the index", e)
        }
        publish()
    }

    private fun publish() {
        _latestThumbnail.value = items.firstOrNull()?.let(::loadThumbnail)
        _totalBytes.value = items.sumOf { it.fileSizeBytes }
        _assets.value = items
    }

    private fun key(a: AuriAsset) = "${a.id}-${a.editedAt ?: 0}"

    companion object {
        private const val TAG = "AuriLibrary"
        private const val THUMB_EDGE = 360.0

        @Volatile
        private var instance: LibraryStore? = null

        /** With `null` the next [getInstance] reads the settings it is given. Returns the old one, to be put back. */
        internal fun swapForTest(store: LibraryStore?): LibraryStore? = instance.also { instance = store }

        fun getInstance(context: Context, settings: AppSettings): LibraryStore = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: LibraryStore(File(app.noBackupFilesDir, "AuriLibrary")) {
                Options(settings.saveToAuriLibrary.value, settings.keepRawDngInAuriLibrary.value, settings.auriLibraryCapGB.value)
            }.also { instance = it }
        }
    }
}
