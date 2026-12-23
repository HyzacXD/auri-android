package com.auri.camera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.engine.ImagePipelinePhotos
import com.auri.camera.engine.LeicaLowLightPolicy
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuException
import com.auri.camera.gpu.GpuImage
import com.auri.camera.library.LibraryStore
import com.auri.camera.library.MediaExport
import com.auri.camera.longexp.LongExposureAccumulator
import com.auri.camera.longexp.SharpLayer
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier
import com.auri.camera.multiframe.BurstMerger
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.night.NightAccumulator
import com.auri.camera.raw.DngWriter
import com.auri.camera.raw.RawDepth
import com.auri.camera.raw.RawDeveloper
import com.auri.camera.raw.RawDevelopmentStyle
import com.auri.camera.raw.RawFormat
import com.auri.camera.raw.RawFrame
import com.auri.camera.raw.RawMetaFactory
import com.auri.camera.raw.RawRect
import com.auri.camera.raw.RawSuperRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What was set when the shutter was pressed. */
class Shot(
    val traits: CameraTraits,
    val params: RenderParams,
    val mode: CaptureMode,
    val sceneTier: SceneTier,
    /** Clockwise degrees that turn the sensor picture upright. */
    val rotation: Int,
    /** Front camera: photos are saved the way the viewfinder showed them. */
    val mirrored: Boolean,
    /** Focal length of the framing, digital zoom included. */
    val focalMM: Int
)

/** Pictures of one photo that wait to be processed. [size]: the bytes they hold. */
sealed class PhotoJob(val shot: Shot, val size: Long) {
    /** Stands for the photo until it is saved. */
    var placeholder: Placeholder? = null
}

class SingleJob(
    shot: Shot, size: Long,
    /** Empty when the processed picture is wanted or the lens has no RAW. */
    val raws: List<Frame>, val jpeg: Frame,
    val algo: NormalAlgo,
    /** Exposure (seconds x ISO) the RAW frames stand for; they may be darker to keep highlights. */
    val meteredProduct: Double,
    val saveRaw: Boolean, val keepOriginal: Boolean,
    /** RAW always shows the whole sensor, so it is not used with digital zoom. */
    val zoomed: Boolean = false
) : PhotoJob(shot, size)

class MergeJob(
    shot: Shot, size: Long, var frames: List<Frame>, val requested: Int, val upscale: Double,
    /** As in [SingleJob]: light the photo should show when its RAW frames were taken darker, else 0. */
    val meteredProduct: Double = 0.0
) : PhotoJob(shot, size)

class NightJob(shot: Shot, size: Long, var frames: List<Frame>, var highlight: Frame?, val isTripod: Boolean) : PhotoJob(shot, size)

/** A finished photo. */
class Developed(
    val photo: Bitmap,
    /** The same without look, crop and frame. */
    val master: Bitmap,
    val exif: ExifMetadata,
    val note: String?
)

/** Turns captured frames into saved photos (`processSingleJob` and its siblings). One job at a time. */
class PhotoProcessor(context: Context, private val settings: AppSettings) {
    private val app = context.applicationContext
    private val pipeline by lazy { ImagePipeline.getInstance(app) }
    private val library by lazy { LibraryStore.getInstance(app, settings) }
    private val merger = BurstMerger(app.cacheDir)

    /**
     * Shows in the library that a photo is on its way; [process] ends that. [seen]: the viewfinder at the
     * time, if there is no JPEG to show.
     */
    fun announce(job: PhotoJob, scope: CoroutineScope, seen: Bitmap? = null) {
        val jpeg = when (job) {
            is SingleJob -> job.jpeg.jpeg
            is MergeJob -> job.frames.firstOrNull { it.jpeg != null }?.jpeg
            is NightJob -> job.frames.firstOrNull { it.jpeg != null }?.jpeg
        }
        job.placeholder = Placeholder(library, scope, job.shot, jpeg, seen)
    }

    @Throws(IOException::class)
    suspend fun process(job: PhotoJob): Developed = try {
        withContext(Dispatchers.Default) {
            when (job) {
                is SingleJob -> single(job)
                is MergeJob -> merge(job)
                is NightJob -> night(job)
            }
        }
    } finally {
        withContext(NonCancellable) { job.placeholder?.end() }
    }

    // --- single

    private suspend fun single(job: SingleJob): Developed {
        val shot = job.shot
        val exif = exif(shot, job.raws.firstOrNull() ?: job.jpeg)
        val wantsRaw = job.algo != NormalAlgo.HARDWARE_ISP
        val params = badge(shot, job.shot.mode.lunaBadgeSuffix)
        val raw = if (wantsRaw && job.raws.isNotEmpty()) {
            val style = RawDevelopmentStyle.forPhoto(job.algo == NormalAlgo.PROCESS_ZERO, params.authenticLighting)
            developRaw(shot, job.raws, style, job.meteredProduct, params, exif)
        } else null
        val dng = if (job.saveRaw || settings.saveToAuriLibrary.value && settings.keepRawDngInAuriLibrary.value) {
            job.raws.firstOrNull()?.let { f -> rawFrame(shot, f)?.let(DngWriter::writeToBytes) }
        } else null
        val master: Bitmap
        val photo: Bitmap
        if (raw != null) {
            master = raw.first
            photo = raw.second
        } else {
            master = decode(shot, job.jpeg)
            photo = GpuContext.stills.submit { pipeline.renderFull(this, master, params, exif, applyFrame = params.autoFrame) }
        }
        val algo = if (raw != null) job.algo else NormalAlgo.HARDWARE_ISP
        library.saveCapture(LibraryStore.Master.Image(master), photo, params, exif, shot.mode, algo, dng, job.placeholder?.id)
        if (job.keepOriginal) {
            val original = if (raw != null) decode(shot, job.jpeg) else master
            MediaExport.savePhoto(app, original, exif, "Original")
        }
        val name = filterName(params)
        val saved = MediaExport.savePhoto(app, photo, exif, if (raw != null) "$name · ${job.algo.shortTag}" else name, dng.takeIf { job.saveRaw }, params.ultraHdr)
        val note = when {
            wantsRaw && raw == null && job.zoomed -> "${job.algo.label}: RAW needs an unzoomed lens — used Hardware ISP"
            wantsRaw && raw == null -> "${job.algo.label}: Lens does not expose RAW — used Hardware ISP"
            saved.dngError != null -> "The DNG could not be saved"
            job.saveRaw && dng == null -> "No RAW at this zoom — saved without DNG"
            else -> null
        }
        return Developed(photo, master, exif, note)
    }

    /** The developed picture and the finished photo, or `null` when the camera's data cannot be developed. */
    private suspend fun developRaw(
        shot: Shot, frames: List<Frame>, style: RawDevelopmentStyle, meteredProduct: Double, params: RenderParams, exif: ExifMetadata
    ): Pair<Bitmap, Bitmap>? {
        val raws = frames.mapNotNull { rawFrame(shot, it) }.ifEmpty { return null }
        val m = raws[0].meta
        val taken = m.exposureTimeNs / 1e9 * m.iso * m.postRawSensitivityBoost / 100
        val gain = if (meteredProduct > 0 && taken > 0) (meteredProduct / taken).coerceIn(1.0, 8.0).toFloat() else 1f
        return GpuContext.stills.submit {
            // Colours measured by several frames instead of guessed from neighbours; needs enough of them
            val measured = if (shot.mode == CaptureMode.HQ_RAW && raws.size >= 4) try {
                RawSuperRes.develop(this, raws, style, gain)
            } catch (e: GpuException) {
                Log.w("PhotoProcessor", "merging colours failed, using the simple merge", e)
                null
            } else null
            val upright = upright(this, measured ?: RawDeveloper.developBurst(this, raws, style, exposureGain = gain).image, shot)
            val developed = srgb(this, upright)
            val toned = if (style == RawDevelopmentStyle.RAW_HDR) developed.use { RawDepth.apply(this, it) } else developed
            toned.use { image ->
                val master = download(image)
                master to pipeline.renderFull(this, image, params, exif, applyFrame = params.autoFrame)
            }
        }
    }

    // --- HQ, HQ RAW, Ultra Pixel

    private suspend fun merge(job: MergeJob): Developed {
        val shot = job.shot
        val frames = job.frames
        val exif = exif(shot, frames[0])
        val params = badge(shot, shot.mode.lunaBadgeSuffix)
        val raws = frames.filter { it.raw != null }
        // Next to the photo only when asked for: the gallery would show both
        val dng = if (settings.saveRawDng.value || settings.saveToAuriLibrary.value && settings.keepRawDngInAuriLibrary.value) {
            raws.firstOrNull()?.let { f -> rawFrame(shot, f)?.let(DngWriter::writeToBytes) }
        } else null
        var used = 0
        val large = if (shot.mode == CaptureMode.UP) enlargeRaw(shot, raws, params, exif) else null
        val developed = large?.let { (count, pictures) -> pictures.also { used = count } } ?: if (raws.isEmpty()) null else {
            used = raws.size
            developRaw(shot, raws, RawDevelopmentStyle.forPhoto(false, params.authenticLighting), job.meteredProduct, params, exif)
        }
        val (master, photo) = developed ?: run {
            val iso = (exif.iso ?: 100).toFloat()
            val pictures = ArrayList<MappedImage>()
            try {
                for (f in frames) {
                    if (f.jpeg == null) continue
                    val b = decode(shot, f)
                    pictures += MappedImage.from(app.cacheDir, b)
                    b.recycle()
                }
                job.frames = emptyList()
                val merged = GpuContext.stills.submit { merger.merge(this, pictures, job.upscale, iso) } ?: throw IOException("Multi-frame merge failed")
                merged.use { m ->
                    pictures.forEach { it.close() }
                    used = m.alignedCount
                    m.lab to GpuContext.stills.submit { pipeline.renderFull(this, m, params, exif, applyFrame = params.autoFrame) }
                }
            } finally {
                pictures.forEach { it.close() }
            }
        }
        library.saveCapture(LibraryStore.Master.Image(master), photo, params, exif, shot.mode, NormalAlgo.HARDWARE_ISP, dng, job.placeholder?.id)
        val real = developed != null
        val tag = when (shot.mode) {
            CaptureMode.UP -> "UP"
            CaptureMode.HQ_RAW -> if (real) "HQ RAW" else "HQ"
            else -> "HQ"
        }
        MediaExport.savePhoto(app, photo, exif, "${filterName(params)} · $tag", dng.takeIf { settings.saveRawDng.value }, params.ultraHdr)
        val total = if (real) raws.size else frames.size
        val note = when (shot.mode) {
            CaptureMode.UP -> "Ultra Pixel: Merged $used/$total ${if (large != null) "RAW frames" else "frames"} (${(photo.width.toLong() * photo.height / 1e6).roundToInt()}MP)"
            CaptureMode.HQ_RAW -> if (real) "HQ RAW: Fused $used/$total 16-bit DNG frames" else "Lens has no RAW — fused $used/$total HQ frames"
            else -> "HQ: Burst $total · Merged $used/$total frames"
        }
        return Developed(photo, master, exif, note)
    }

    /** Ultra Pixel from RAW frames: how many were merged, the picture and the finished photo; `null` if that does not work. */
    private suspend fun enlargeRaw(shot: Shot, frames: List<Frame>, params: RenderParams, exif: ExifMetadata): Pair<Int, Pair<Bitmap, Bitmap>>? {
        val raws = frames.mapNotNull { rawFrame(shot, it) }.ifEmpty { return null }
        val style = RawDevelopmentStyle.forPhoto(false, params.authenticLighting)
        val turn = FrameGeometry.exifOrientation(shot.rotation, shot.mirrored)
        return try {
            GpuContext.stills.submit { RawSuperRes.merge2x(this, raws, style, turn, app.cacheDir) }.use { m ->
                m.alignedCount to (m.lab to GpuContext.stills.submit { pipeline.renderFull(this, m, params, exif, applyFrame = params.autoFrame) })
            }
        } catch (e: GpuException) {
            Log.w("PhotoProcessor", "RAW Ultra Pixel failed, using the normal size", e)
            null
        }
    }

    // --- night

    private suspend fun night(job: NightJob): Developed {
        val shot = job.shot
        val frames = job.frames
        val exif = exif(shot, frames[0])
        val iso = (exif.iso ?: 1600).toFloat()
        val scores = frames.map { nightSharpness(shot, it) }
        val first = if (scores[0] >= max(scores.max(), 1e-4f) * 0.78f) 0 else scores.indexOf(scores.max())
        val order = listOf(first) + frames.indices.filter { it != first }.sortedByDescending { scores[it] }
        var stack: NightAccumulator? = null
        try {
            for (i in order) {
                val picture = nightPicture(shot, frames[i]) ?: continue
                GpuContext.stills.submit {
                    picture(this).use { image ->
                        val s = stack ?: ExposurePlans.nightSize(image.width, image.height).let { (w, h) -> NightAccumulator(app, w, h, iso) }.also { stack = it }
                        s.addFrame(this, image, job.isTripod)
                    }
                }
            }
            val s = stack ?: throw IOException("No night frames")
            job.highlight?.let { h ->
                val gain = rawBrightness(shot, frames[first]) / max(1e-9, rawBrightness(shot, h))
                nightPicture(shot, h)?.let { p -> GpuContext.stills.submit { p(this).use { s.mergeHighlightAnchor(this, it, job.isTripod, gain.toFloat()) } } }
            }
            // The stack holds everything now
            job.frames = emptyList()
            job.highlight = null
            val amount = if (settings.nightAiDenoise.value) settings.nightAiDenoiseAmount.value.toFloat() else 0f
            val merged = GpuContext.stills.submit { s.finish(this, amount) } ?: throw IOException("Night stack failed")
            val master = merged.use { it.toBitmap() }
            val dark = LeicaLowLightPolicy.isDarkScene(iso, exif.exposureTime ?: 0.08)
            val params = shot.params.copy(
                isNightStack = true, sceneTier = if (dark) SceneTier.DARK else shot.params.sceneTier, lunaBadgeText = "IRO. Night"
            )
            val photo = GpuContext.stills.submit { pipeline.renderFull(this, master, params, exif, applyCrop = false, applyFrame = params.autoFrame) }
            library.saveCapture(LibraryStore.Master.Image(master), photo, params, exif, CaptureMode.NIGHT, NormalAlgo.HARDWARE_ISP, null, job.placeholder?.id)
            MediaExport.savePhoto(app, photo, exif, "${filterName(params)} Night", ultraHdr = params.ultraHdr)
            val ai = if (s.usedNeuralDenoise) " · AI Denoise" else ""
            return Developed(photo, master, exif, "Night Stack: ${"%.1f".format(Locale.US, s.effectiveFrames)} of ${frames.size} frames merged$ai")
        } finally {
            stack?.let { s -> GpuContext.stills.submit { s.close() } }
        }
    }

    /** Light a developed RAW frame stands for: exposure and every gain. */
    private fun rawBrightness(shot: Shot, f: Frame): Double =
        RawMetaFactory.fromCamera2(shot.traits.chars, f.result)?.let { it.exposureProduct() * it.postRawLinearGain() } ?: 0.0

    /** Sharpness of a night frame, judged by its middle so that no frame is developed twice in full. */
    private suspend fun nightSharpness(shot: Shot, f: Frame): Float {
        val raw = rawFrame(shot, f)
        if (raw != null) {
            val a = raw.activeArray
            val w = min(a.width, 1536) and 3.inv()
            val h = min(a.height, 1152) and 3.inv()
            val left = a.left + (a.width - w) / 2 and 1.inv()
            val top = a.top + (a.height - h) / 2 and 1.inv()
            // The shading map would be stretched over the cut-out
            val part = RawFrame(
                raw.width, raw.height, raw.rowStride, raw.format, raw.buffer, raw.cfa, RawRect(left, top, left + w, top + h),
                raw.meta.copy(lensShading = null)
            )
            return GpuContext.stills.submit {
                RawDeveloper.developSingle(this, part, RawDevelopmentStyle.NIGHT_RAW, printTiming = false).use { FrameAligner.steadySharpness(this, it.image) }
            }
        }
        val b = f.jpeg?.let { ImagePipelinePhotos.decodeUpright(it, 1600) } ?: return 0f
        return GpuContext.stills.submit { upload(b).use { FrameAligner.steadySharpness(this, it) } }.also { b.recycle() }
    }

    /** Loads the frame, upright and cut to the body's shape. */
    private fun nightPicture(shot: Shot, f: Frame): ((Gpu) -> GpuImage)? {
        val raw = rawFrame(shot, f)
        if (raw != null) return { gpu ->
            cropped(gpu, upright(gpu, RawDeveloper.developSingle(gpu, raw, RawDevelopmentStyle.NIGHT_RAW, printTiming = false).image, shot), shot.params)
        }
        val b = if (f.jpeg != null) decode(shot, f) else return null
        return { gpu -> cropped(gpu, gpu.upload(b).also { b.recycle() }, shot.params) }
    }

    private fun cropped(gpu: Gpu, image: GpuImage, params: RenderParams): GpuImage {
        val r = ImagePipeline.cropToBody(image.width, image.height, params.body)
        if (r.width() == image.width && r.height() == image.height) return image
        return image.use { CiOps.crop(gpu, it, r.left, r.top, r.width(), r.height()) }
    }

    // --- long and double exposure

    /** Finishes a long exposure on the [gpu] that collected it; closes [stack]. */
    @Throws(IOException::class)
    suspend fun longExposure(gpu: GpuContext, stack: LongExposureAccumulator, shot: Shot, mode: LongExposureMode, exif: ExifMetadata, sharp: Frame? = null): Developed {
        val count = stack.frameCount
        val still = sharp?.let { f -> withContext(Dispatchers.Default) { sharpen { decode(shot, f) } } }
        val merged = gpu.submit { stack.use { finished(this, it, still, shot.params) } } ?: throw IOException("No frames were exposed")
        still?.recycle()
        val master = merged.use { it.toBitmap() }
        val params = shot.params.copy(sceneTier = shot.sceneTier, lunaBadgeText = "IRO. ${mode.fullTitle}")
        val photo = GpuContext.stills.submit { pipeline.renderFull(this, master, params, exif, applyCrop = false, applyFrame = params.autoFrame) }
        library.saveCapture(LibraryStore.Master.Image(master), photo, params, exif, CaptureMode.LONG_EXP, NormalAlgo.HARDWARE_ISP, null)
        MediaExport.savePhoto(app, photo, exif, "${filterName(params)} ${mode.fullTitle}", ultraHdr = params.ultraHdr)
        return Developed(photo, master, exif, "${mode.fullTitle}: $count frames blended")
    }

    /** The exposure, with the detail of [photo] where nothing moved. Whatever goes wrong with that, the exposure itself is kept. */
    private fun finished(gpu: Gpu, stack: LongExposureAccumulator, photo: Bitmap?, params: RenderParams): MappedImage? {
        var steady: GpuImage? = null
        var still: GpuImage? = null
        try {
            val place = photo?.let {
                sharpen {
                    steady = stack.steady(gpu)
                    if (steady == null) null else {
                        still = cropped(gpu, gpu.upload(it), params)
                        stack.place(gpu, still!!)
                    }
                }
            }
            val exposure = stack.finish(gpu) ?: return null
            if (place == null) {
                if (photo != null) Log.i("PhotoProcessor", "the sharp photo does not fit the long exposure")
                return exposure
            }
            val both = sharpen { SharpLayer.apply(gpu, app, exposure, still!!, place, steady!!) } ?: return exposure
            exposure.close()
            return both
        } finally {
            steady?.close()
            still?.close()
        }
    }

    private inline fun <T> sharpen(block: () -> T?): T? = try {
        block()
    } catch (e: GpuException) {
        Log.w("PhotoProcessor", "long exposure without its sharp photo", e)
        null
    } catch (e: IOException) {
        Log.w("PhotoProcessor", "long exposure without its sharp photo", e)
        null
    }

    @Throws(IOException::class)
    suspend fun doubleExposure(first: Bitmap, second: Bitmap, shot: Shot, exif: ExifMetadata): Developed = withContext(Dispatchers.Default) {
        val master = ImagePipelinePhotos.blendDoubleExposure(first, second)
        val photo = GpuContext.stills.submit { pipeline.renderFull(this, master, shot.params, exif, applyFrame = shot.params.autoFrame) }
        library.saveCapture(LibraryStore.Master.Image(master), photo, shot.params, exif, CaptureMode.DOUBLE_EXP, NormalAlgo.HARDWARE_ISP, null)
        MediaExport.savePhoto(app, photo, exif, "${filterName(shot.params)} 2x", ultraHdr = shot.params.ultraHdr)
        Developed(photo, master, exif, null)
    }

    // --- shared

    private fun filterName(p: RenderParams) = LutCatalog.getInstance(app).byKey(p.filterKey).name

    private fun badge(shot: Shot, suffix: String) = shot.params.copy(sceneTier = shot.sceneTier, lunaBadgeText = "IRO.$suffix")

    /** The JPEG upright and, from the front camera, mirrored like the viewfinder. */
    @Throws(IOException::class)
    fun decode(shot: Shot, f: Frame): Bitmap {
        val b = f.jpeg?.let { ImagePipelinePhotos.decodeUpright(it) } ?: throw IOException("The camera returned no picture")
        if (!shot.mirrored) return b
        val m = Matrix().apply { setScale(-1f, 1f) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, false).also { if (it !== b) b.recycle() }
    }

    /** Everything the camera wrote into the JPEG, with the measured values on top. */
    fun exif(shot: Shot, f: Frame): ExifMetadata {
        val measured = ExifMetadata.fromCaptureResult(f.result, shot.traits.chars)
        val written = f.jpeg?.let(ImagePipelinePhotos::extractExif)
        val focal = ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM to shot.focalMM.toString()
        return measured.copy(rawProperties = written?.rawProperties.orEmpty() + measured.rawProperties + focal, focal35 = shot.focalMM)
    }

    private fun upright(gpu: Gpu, image: GpuImage, shot: Shot): GpuImage {
        val o = FrameGeometry.exifOrientation(shot.rotation, shot.mirrored)
        return if (o == 1) image else image.use { RawDeveloper.applyOrientationShader(gpu, it, o) }
    }

    private fun srgb(gpu: Gpu, image: GpuImage): GpuImage = if (image.linear) image.use { CiOps.linearToSrgb(gpu, it) } else image

    private fun rawFrame(shot: Shot, f: Frame): RawFrame? {
        val raw = f.raw ?: return null
        val meta = RawMetaFactory.fromCamera2(shot.traits.chars, f.result) ?: return null
        val area = shot.traits.rawActive?.takeIf { it.right <= raw.width && it.bottom <= raw.height } ?: RawRect(0, 0, raw.width, raw.height)
        val o = FrameGeometry.exifOrientation(shot.rotation, shot.mirrored)
        return RawFrame(raw.width, raw.height, raw.rowStride, RawFormat.RAW16, raw.buffer, meta.cfa, area, meta.copy(orientation = o))
    }
}
