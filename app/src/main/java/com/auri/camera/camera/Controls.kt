package com.auri.camera.camera

import android.graphics.Rect
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import com.auri.camera.video.Carrier
import com.auri.camera.video.LightSource
import com.auri.camera.video.VideoPlan
import com.auri.camera.video.VideoRenderer
import kotlin.math.max
import kotlin.math.roundToInt

sealed interface Focus {
    data object Continuous : Focus
    /** Focused once by a trigger, then held. */
    data object Single : Focus
    /** Lens position in dioptres; 0 = infinity. */
    data class Fixed(val dioptres: Float) : Focus
}

/**
 * Everything the viewfinder and the photos of one moment have in common. Special captures derive their own copy, so
 * dropping that copy always restores the previous state.
 */
data class Controls(
    /** Relative to the lens's own angle of view. */
    val zoom: Double = 1.0,
    val ev: Float = 0f,
    val exposure: Exposure? = null,
    /** With [exposure]: time from one viewfinder frame to the next. */
    val frameNs: Long = 33_333_333L,
    /** Index into `ManualCamParams.wbPresets`. */
    val wbPreset: Int = 0,
    val focus: Focus = Focus.Continuous,
    /** Metering point on the sensor, 0..1; `null` = the whole picture. */
    val point: Pair<Float, Float>? = null,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    val torch: Boolean = false,
    /** Fires the flash; the viewfinder with this setting meters for it. */
    val flash: Boolean = false,
    /** Photos without the vendor's heavy HDR processing (Authentic Lighting). Its colours and contrast stay. */
    val hdrOff: Boolean = false,
    /** Lets the phone answer with a picture from the moment of the press, which it may have already. */
    val zeroLag: Boolean = false,
    /** Set in video mode. */
    val video: VideoPlan? = null,
    /** [point] steers the focus only: a followed subject must not make the whole film brighter and darker. */
    val pointFocusOnly: Boolean = false
) {
    fun apply(b: CaptureRequest.Builder, t: CameraTraits) {
        b[CaptureRequest.CONTROL_MODE] = CameraMetadata.CONTROL_MODE_AUTO
        applyZoom(b, t)
        applyExposure(b, t)
        applyFocus(b, t)
        val awb = AWB.getOrNull(wbPreset)?.takeIf { it in t.awbModes } ?: CameraMetadata.CONTROL_AWB_MODE_AUTO
        b[CaptureRequest.CONTROL_AWB_MODE] = awb
        b[CaptureRequest.CONTROL_AWB_LOCK] = awbLock
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in t.oisModes) {
            // A lens that moves without telling would fight the correction by the gyroscope
            val on = video == null || video.optical && (!video.ownSteady || t.reportsLensShift || CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF !in t.oisModes)
            b[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE] =
                if (on) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        }
        video?.let { applyVideo(b, t, it) }
    }

    private fun applyVideo(b: CaptureRequest.Builder, t: CameraTraits, v: VideoPlan) {
        b[CaptureRequest.CONTROL_CAPTURE_INTENT] = CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
        if (t.supports(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)) {
            b[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = if (v.maker && Build.VERSION.SDK_INT >= 33) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        if (v.ownSteady && v.optical && t.reportsLensShift) b[CaptureRequest.STATISTICS_OIS_DATA_MODE] = CameraMetadata.STATISTICS_OIS_DATA_MODE_ON
        if (v.source == LightSource.CARRIER) {
            val p = Carrier.points(minOf(t.curvePoints, 128))
            b[CaptureRequest.TONEMAP_MODE] = CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE
            b[CaptureRequest.TONEMAP_CURVE] = TonemapCurve(p, p, p)
        }
    }

    private fun applyZoom(b: CaptureRequest.Builder, t: CameraTraits) {
        val z = zoom.toFloat().coerceIn(t.info.zoom.start, max(t.info.zoom.start, t.info.zoom.endInclusive))
        if (Build.VERSION.SDK_INT >= 30 && t.supports(CaptureRequest.CONTROL_ZOOM_RATIO)) {
            b[CaptureRequest.CONTROL_ZOOM_RATIO] = z
        } else {
            b[CaptureRequest.SCALER_CROP_REGION] = cropFor(t, z)
        }
    }

    private fun cropFor(t: CameraTraits, zoom: Float): Rect {
        val a = t.activeArray
        val w = (a.width() / zoom).roundToInt()
        val h = (a.height() / zoom).roundToInt()
        val left = a.left + (a.width() - w) / 2
        val top = a.top + (a.height() - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    /** Log from an 8-bit picture: darker by what the colour shader makes brighter again. */
    private val protects get() = if (video?.source == LightSource.CARRIER) VideoRenderer.PROTECT_EV else 0f
    private fun steps(t: CameraTraits, ev: Float) = t.evRange.clamp((ev / t.evStep).roundToInt())

    /** By how many stops the camera really exposes darker than asked: not at all with a chosen exposure, or at the end of its range. */
    fun protection(t: CameraTraits): Float =
        if (t.evStep <= 0 || exposure != null && t.info.hasManualSensor) 0f else (steps(t, ev) - steps(t, ev - protects)) * t.evStep.toFloat()

    private fun lightsTorch(t: CameraTraits) = torch || flash && usesTorch(PhoneQuirks.current, t.aeModes)

    private fun applyExposure(b: CaptureRequest.Builder, t: CameraTraits) {
        val x = exposure?.takeIf { t.info.hasManualSensor }
        if (x != null) {
            val ns = (x.sec * 1e9).toLong()
            b[CaptureRequest.CONTROL_AE_MODE] = CameraMetadata.CONTROL_AE_MODE_OFF
            b[CaptureRequest.SENSOR_EXPOSURE_TIME] = ns
            b[CaptureRequest.SENSOR_SENSITIVITY] = x.iso.roundToInt()
            b[CaptureRequest.SENSOR_FRAME_DURATION] = max(ns, video?.let { 1_000_000_000L / it.fps } ?: frameNs)
        } else {
            val fires = flash && !lightsTorch(t) && CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH in t.aeModes
            b[CaptureRequest.CONTROL_AE_MODE] = if (fires) CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CameraMetadata.CONTROL_AE_MODE_ON
            b[CaptureRequest.CONTROL_AE_LOCK] = aeLock && !flash
            if (t.evStep > 0) b[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = steps(t, ev - protects)
            (video?.let { t.fpsRange(it.fps) ?: if (it.fps > 30) android.util.Range(it.fps, it.fps) else null } ?: t.fpsRange)?.let { b[CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE] = it }
        }
        if (t.hasFlash) b[CaptureRequest.FLASH_MODE] = if (lightsTorch(t)) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        if (t.aeRegions && !pointFocusOnly) regions(t)?.let { b[CaptureRequest.CONTROL_AE_REGIONS] = it }
    }

    private fun applyFocus(b: CaptureRequest.Builder, t: CameraTraits) {
        val f = focus
        if (f is Focus.Fixed && t.info.hasManualSensor && t.info.nearestFocus > 0) {
            b[CaptureRequest.CONTROL_AF_MODE] = CameraMetadata.CONTROL_AF_MODE_OFF
            b[CaptureRequest.LENS_FOCUS_DISTANCE] = f.dioptres.coerceIn(0f, t.info.nearestFocus)
            return
        }
        val wanted = if (f == Focus.Single) CameraMetadata.CONTROL_AF_MODE_AUTO
        else if (video != null && CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in t.afModes) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        b[CaptureRequest.CONTROL_AF_MODE] = listOf(wanted, CameraMetadata.CONTROL_AF_MODE_AUTO, CameraMetadata.CONTROL_AF_MODE_OFF)
            .firstOrNull { it in t.afModes } ?: return
        if (t.afRegions) regions(t)?.let { b[CaptureRequest.CONTROL_AF_REGIONS] = it }
    }

    /** Coordinates follow the zoomed picture where `CONTROL_ZOOM_RATIO` exists, else the crop. */
    private fun regions(t: CameraTraits): Array<MeteringRectangle>? {
        val (x, y) = point ?: return null
        val area = if (Build.VERSION.SDK_INT >= 30 && t.supports(CaptureRequest.CONTROL_ZOOM_RATIO)) t.activeArray else cropFor(t, zoom.toFloat())
        val r = FrameGeometry.meteringRect(x, y, area.width(), area.height())
        // SENSOR coordinates count from the active array's own corner
        val dx = area.left - t.activeArray.left
        val dy = area.top - t.activeArray.top
        return arrayOf(MeteringRectangle(r[0] + dx, r[1] + dy, r[2] - r[0], r[3] - r[1], MeteringRectangle.METERING_WEIGHT_MAX - 1))
    }

    companion object {
        /** Whether the torch has to stand in for the flash. */
        internal fun usesTorch(quirks: PhoneQuirks, aeModes: Collection<Int>) =
            quirks.torchAsFlash || CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH !in aeModes

        /** In the order of `ManualCamParams.wbPresets`; Camera2 has no colour temperature, but these five presets. */
        private val AWB = intArrayOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO, CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT, CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, CameraMetadata.CONTROL_AWB_MODE_SHADE
        )
    }
}

enum class StillQuality {
    /** As short a wait as possible. */
    FAST,
    /** Little processing, because several frames are merged. */
    MERGE,
    /** The best single picture the camera's own processing gives. */
    BEST
}

/** One exposure to take. */
class StillSpec(
    val jpeg: Boolean,
    val raw: Boolean,
    val quality: StillQuality,
    val controls: Controls,
    /** Clockwise degrees that turn the sensor picture upright. */
    val rotation: Int,
    val fullRes: FullRes? = null,
    /** Only what the photo cannot do without: the second try after the camera refused the first. */
    val plain: Boolean = false
) {
    fun apply(b: CaptureRequest.Builder, t: CameraTraits, quirks: PhoneQuirks = PhoneQuirks.current) {
        controls.apply(b, t)
        val merge = quality == StillQuality.MERGE
        val best = quality == StillQuality.BEST && !controls.hdrOff
        b[CaptureRequest.JPEG_ORIENTATION] = rotation
        b[CaptureRequest.JPEG_QUALITY] = (if (quality == StillQuality.FAST) 95 else 98).coerceAtMost(quirks.maxJpegQuality).toByte()
        if (!plain && (merge || !quirks.ownProcessing)) applyProcessing(b, t, merge, best)
        // Otherwise the phone may answer with a picture from before the flash
        if (controls.flash && t.supports(CaptureRequest.CONTROL_ENABLE_ZSL)) b[CaptureRequest.CONTROL_ENABLE_ZSL] = false
        if (raw && CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON in t.shadingMapModes) {
            b[CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE] = CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
        }
        fullRes?.apply(b, t)
    }

    private fun applyProcessing(b: CaptureRequest.Builder, t: CameraTraits, merge: Boolean, best: Boolean) {
        if (t.supports(CaptureRequest.CONTROL_ENABLE_ZSL)) b[CaptureRequest.CONTROL_ENABLE_ZSL] = (quality == StillQuality.FAST || controls.zeroLag) && controls.exposure == null
        val noise = if (best) CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY else if (merge) CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL else CameraMetadata.NOISE_REDUCTION_MODE_FAST
        listOf(noise, CameraMetadata.NOISE_REDUCTION_MODE_FAST).firstOrNull { it in t.noiseModes }?.let { b[CaptureRequest.NOISE_REDUCTION_MODE] = it }
        val edge = if (best) CameraMetadata.EDGE_MODE_HIGH_QUALITY else if (merge) CameraMetadata.EDGE_MODE_OFF else CameraMetadata.EDGE_MODE_FAST
        listOf(edge, CameraMetadata.EDGE_MODE_FAST).firstOrNull { it in t.edgeModes }?.let { b[CaptureRequest.EDGE_MODE] = it }
        toneMode(t.toneModes, best, controls.hdrOff)?.let { b[CaptureRequest.TONEMAP_MODE] = it }
    }

    companion object {
        /**
         * Never a curve of our own: Android's sRGB curve replaces the one the phone's maker tuned, contrast and colours
         * included, and photos look washed out. FAST is the maker's curve as the viewfinder shows it. `null`: as the system likes.
         */
        internal fun toneMode(available: Collection<Int>, best: Boolean, hdrOff: Boolean): Int? = when {
            best -> CameraMetadata.TONEMAP_MODE_HIGH_QUALITY
            hdrOff -> CameraMetadata.TONEMAP_MODE_FAST
            else -> null
        }.takeIf { it in available }
    }
}
