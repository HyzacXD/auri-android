package com.auri.camera.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import com.auri.camera.model.ExifMetadata
import com.auri.camera.raw.RawRect
import com.auri.camera.video.Pixels
import com.auri.camera.video.VideoOffer
import com.auri.camera.video.VideoSize
import kotlin.math.abs

/** The characteristics of one camera id that the engine uses. */
class CameraTraits(val id: String, val chars: CameraCharacteristics, listed: Boolean) {
    private fun modes(key: CameraCharacteristics.Key<IntArray>): Set<Int> = chars[key]?.toSet().orEmpty()

    val capabilities = modes(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
    val requestKeys: Set<String> = chars.availableCaptureRequestKeys.mapTo(HashSet()) { it.name }
    val sessionKeys: Set<String> = chars.availableSessionKeys.orEmpty().mapTo(HashSet()) { it.name }
    fun supports(key: android.hardware.camera2.CaptureRequest.Key<*>) = key.name in requestKeys

    private val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
    val activeArray: Rect = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: Rect(0, 0, 4000, 3000)
    private val aspect = activeArray.width().toDouble() / activeArray.height()
    val rawSize: Size? = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }

    /** The part of a RAW picture with image data. */
    val rawActive: RawRect? = rawSize?.let { s ->
        val a = chars[CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE] ?: activeArray
        val full = chars[CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE]
        // Some cameras deliver the whole pixel array, others only the active part
        if (full != null && s == full && a.right <= s.width && a.bottom <= s.height) RawRect(a.left, a.top, a.right, a.bottom)
        else RawRect(0, 0, s.width, s.height)
    }

    /** Full-resolution JPEG of the normal sensor mode, about 12 megapixels. */
    val jpegSize: Size? = pick(map?.getOutputSizes(ImageFormat.JPEG), 17_000_000)

    /** Ways to a photo with all pixels of the sensor, the best first. */
    private val ownFullRes = FullRes.of(chars, requestKeys, capabilities.toSet(), aspect)
    val fullRes: List<FullRes> get() = FullRes.simulated ?: ownFullRes

    /** The largest viewfinder stream of the sensor's shape whose long side is at most [longSide]. */
    fun previewSize(longSide: Int): Size =
        map?.getOutputSizes(SurfaceTexture::class.java)?.filter { it.width <= longSide }?.toTypedArray()?.let { pick(it, Long.MAX_VALUE) }
            ?: Size(640, 480)

    private fun pick(sizes: Array<Size>?, maxPixels: Long): Size? {
        val fitting = sizes.orEmpty().filter { it.width.toLong() * it.height <= maxPixels }
        val shaped = fitting.filter { abs(it.width.toDouble() / it.height / aspect - 1) < 0.02 }
        return shaped.ifEmpty { fitting }.maxByOrNull { it.width.toLong() * it.height }
    }

    val afModes = modes(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
    val awbModes = modes(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
    val aeModes = modes(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
    val noiseModes = modes(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
    val edgeModes = modes(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
    val toneModes = modes(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
    val oisModes = modes(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
    val shadingMapModes = modes(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
    val hasFlash = chars[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
    val aeRegions = (chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0) > 0
    val afRegions = (chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0) > 0
    val evStep = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toDouble() ?: 0.0
    val evRange: Range<Int> = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
    val hasAutoFocus = CameraMetadata.CONTROL_AF_MODE_AUTO in afModes

    /** Smooth in light, slow enough in the dark: at most 60 frames a second, free to fall to 15 or lower. */
    val fpsRange: Range<Int>? = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.filter { it.upper <= 60 }
        ?.minWithOrNull(compareBy({ if (it.lower <= 15) 0 else it.lower }, { -it.upper }, { -it.lower }))

    val curvePoints = if (CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in toneModes) chars[CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS] ?: 0 else 0
    val reportsLensShift = CameraMetadata.STATISTICS_OIS_DATA_MODE_ON in modes(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)
    /** Sensor times count from the same start as those of the gyroscope. */
    val realtime = chars[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    private val fpsRanges = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()

    private val hlg = Build.VERSION.SDK_INT >= 33 && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in capabilities &&
        chars[CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES]?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true

    /**
     * Sizes and rates come from the camera; whether an encoder keeps up is checked by [encodes]. Some makers do not tell other apps
     * about 60 frames a second, so that is offered anyway until it was [refused]; [VideoStage] measures what really comes.
     * The whole sensor is offered only as fast as told: a cut from 16:9 can stand in. [wholeUpTo]: the largest size for it.
     */
    fun videoOffer(refused: (VideoSize, Int, whole: Boolean) -> Boolean, wholeUpTo: VideoSize, encodes: (Pixels, Int) -> Boolean): VideoOffer {
        fun rates(s: VideoSize, whole: Boolean): List<Int> {
            val size = (if (whole) wholeSize(s) else videoSize(s)) ?: return emptyList()
            val shortest = map?.getOutputMinFrameDuration(SurfaceTexture::class.java, size) ?: 0L
            return RATES.filter { fps ->
                val told = fpsRange(fps) != null && (shortest <= 0 || shortest <= 1.02e9 / fps)
                (told || fps > 30 && !whole) && !((fps > 30 || whole) && refused(s, fps, whole)) && encodes(Pixels(size.width, size.height), fps)
            }
        }
        fun all(whole: Boolean) = VideoSize.entries.filter { !whole || it <= wholeUpTo }.associateWith { rates(it, whole) }.filterValues { it.isNotEmpty() }
        return VideoOffer(
            all(false), all(true), hlg, curvePoints,
            makerSteady = Build.VERSION.SDK_INT >= 33 && CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in modes(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
            optical = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes
        )
    }

    /** What the camera says about its speed, for the hardware report. */
    fun speeds(): String = buildString {
        append("ranges ${fpsRanges.joinToString(" ") { "${it.lower}-${it.upper}" }}")
        for (s in VideoSize.entries) videoSize(s)?.let { append(" · ${s.label} every ${(map?.getOutputMinFrameDuration(SurfaceTexture::class.java, it) ?: 0L) / 100_000 / 10.0} ms") }
        for (s in VideoSize.entries) wholeSize(s)?.let { append(" · ${it.width}x${it.height} every ${(map?.getOutputMinFrameDuration(SurfaceTexture::class.java, it) ?: 0L) / 100_000 / 10.0} ms") }
        val fast = map?.highSpeedVideoSizes.orEmpty().filter { it.width >= 1920 }
        if (fast.isNotEmpty()) append(" · high speed ${fast.joinToString(" ") { z -> "${z.width}x${z.height}@${map!!.getHighSpeedVideoFpsRangesFor(z).maxOf { it.upper }}" }}")
    }

    private fun videoSize(s: VideoSize) = map?.getOutputSizes(SurfaceTexture::class.java)?.find { it.width == s.long && it.height == s.short }

    /** The sensor's own shape, about as wide as [s]. */
    private fun wholeSize(s: VideoSize) = map?.getOutputSizes(SurfaceTexture::class.java)
        ?.filter { it.width in (if (s == VideoSize.UHD) 3200..4160 else 1440..2100) && abs(it.width * 3.0 / it.height / 4 - 1) < 0.01 && it.width % 2 == 0 && it.height % 2 == 0 }
        ?.minByOrNull { abs(it.width - s.long) }

    /** The stream for video of [s]; without one, the largest wide picture the camera has. */
    fun videoStream(s: VideoSize?, whole: Boolean = false): Size = (if (whole) s?.let(::wholeSize) else null) ?: s?.let(::videoSize)
        ?: map?.getOutputSizes(SurfaceTexture::class.java)?.filter { it.width <= 1920 && abs(it.width * 9.0 / it.height / 16 - 1) < 0.02 }?.maxByOrNull { it.width }
        ?: previewSize(1920)

    /** Always [fps], or at most [fps] where the camera has no such range; `null` when it cannot be that fast. */
    fun fpsRange(fps: Int): Range<Int>? = fpsRanges.find { it.lower == fps && it.upper == fps } ?: fpsRanges.filter { it.upper == fps }.maxByOrNull { it.lower }

    val info: CameraInfo = run {
        val focal = chars[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull()
        val size = chars[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]
        val iso = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
        val exposure = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]
        val zoom = if (Build.VERSION.SDK_INT >= 30) chars[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] else null
        val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities && iso != null && exposure != null
        CameraInfo(
            id = id,
            front = chars[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_FRONT,
            focal35 = ExifMetadata.computeFocal35(focal, size?.width, size?.height) ?: 0,
            aperture = chars[CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES]?.firstOrNull()?.toDouble() ?: 1.8,
            sensorOrientation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
            listed = listed,
            physicalIds = chars.physicalCameraIds,
            limits = if (iso == null || exposure == null) SensorLimits() else
                SensorLimits(iso.lower.toFloat(), iso.upper.toFloat(), exposure.lower / 1e9, exposure.upper / 1e9),
            zoom = zoom?.let { it.lower..it.upper } ?: (1f..(chars[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f)),
            nearestFocus = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
            // 4 and up are RGB and monochrome sensors, which the RAW development does not know
            hasRaw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities && rawSize != null &&
                (chars[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT] ?: -1) in 0..3,
            hasManualSensor = manual,
            hasOis = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes
        )
    }

    companion object {
        private const val TAG = "AuriCamera"

        /** Phones with hidden lenses number them right after the public ones. */
        private const val HIDDEN_IDS = 10
        private val RATES = listOf(24, 25, 30, 60)

        /**
         * All cameras that answer, hidden ones included. `cameraIdList` alone is not enough: the vivo X300 Pro lists two of
         * its five real cameras and still opens the others.
         */
        @SuppressLint("NewApi")
        @Throws(CameraAccessException::class)
        fun probe(manager: CameraManager, quirks: PhoneQuirks = PhoneQuirks.current): Map<String, CameraTraits> {
            val all = manager.cameraIdList.toList()
            val listed = all.filter { (it.toIntOrNull() ?: 0) < quirks.firstReservedId }.ifEmpty { all }
            val found = LinkedHashMap<String, CameraTraits>()
            fun add(id: String) {
                if (id in found) return
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES].orEmpty()) return
                    if (c[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_EXTERNAL) return
                    found[id] = CameraTraits(id, c, id in listed)
                } catch (e: Exception) {
                    // Hidden ids that do not exist fail in vendor-specific ways
                    if (id in listed) Log.w(TAG, "camera $id does not answer", e)
                }
            }
            listed.forEach(::add)
            found.values.flatMap { it.info.physicalIds }.forEach(::add)
            if (quirks.hiddenCameras) for (i in 0 until HIDDEN_IDS) add("$i")
            return found
        }

        private fun Array<Range<Int>>?.orEmpty() = this ?: emptyArray()
        private fun IntArray?.orEmpty() = this ?: IntArray(0)
    }
}
