package com.auri.camera.model

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.aperture.ApertureDepthMap
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Photographic EXIF metadata mapped to Android sources (`Build.*`, Camera2 [CaptureResult],
 * and AndroidX [ExifInterface]), preserving all display formatting from iOS `AppModels.swift`.
 */
data class ExifMetadata(
    /** Raw EXIF key/value pairs (keyed by `ExifInterface.TAG_*`). */
    val rawProperties: Map<String, String> = emptyMap(),
    /** Optional encoded HDR gainmap auxiliary payload (Android equivalent of iOS `hdrGainmapAuxiliary`). */
    val hdrGainmapBytes: ByteArray? = null,
    /** Metric disparity map (gravity-upright), when available. */
    val metricDepth: ApertureDepthMap? = null,
    /** Digital zoom at shutter press (`metricDepth` is not cropped by it). */
    val depthZoom: Double = 1.0,
    /** True when photo and viewfinder disagree about horizontal mirroring. */
    val focusMirrored: Boolean = false,
    val make: String? = null,
    val model: String? = null,
    val lensModel: String? = null,
    val focal35: Int? = null,
    val fNumber: Double? = null,
    val exposureTime: Double? = null,
    val iso: Int? = null,
    val dateTime: String? = null,
    val locationTag: String? = null
) {
    /** With the fields as tags, for pictures no camera file describes: only tags are written to a photo. */
    fun withTags(): ExifMetadata = copy(rawProperties = buildMap {
        make?.let { put(ExifInterface.TAG_MAKE, it) }
        model?.let { put(ExifInterface.TAG_MODEL, it) }
        lensModel?.let { put(ExifInterface.TAG_LENS_MODEL, it) }
        focal35?.let { put(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString()) }
        fNumber?.let { put(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", it)) }
        exposureTime?.let { put(ExifInterface.TAG_EXPOSURE_TIME, it.toString()) }
        iso?.let { put(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        dateTime?.let {
            put(ExifInterface.TAG_DATETIME, it)
            put(ExifInterface.TAG_DATETIME_ORIGINAL, it)
        }
    } + rawProperties)

    val deviceLabel: String
        get() {
            val mk = make?.trim().orEmpty()
            val md = model?.trim().orEmpty()
            if (md.isNotEmpty() && mk.isNotEmpty() && md.lowercase(Locale.US).startsWith(mk.lowercase(Locale.US))) {
                return md
            }
            if (md.isNotEmpty() && mk.isNotEmpty()) return "$mk $md"
            if (md.isNotEmpty()) return md
            return readableHardwareModel()
        }

    val focalString: String
        get() {
            val fl = focal35
            return if (fl != null && fl > 0) "${fl}mm" else "24mm"
        }

    val apertureString: String
        get() {
            val ap = fNumber
            return if (ap != null && ap > 0.0) String.format(Locale.US, "f/%.1f", ap) else "f/1.8"
        }

    val shutterString: String
        get() {
            val exp = exposureTime
            return if (exp != null && exp > 0.0) {
                if (exp < 0.5) {
                    "1/${max(1, (1.0 / exp).roundToInt())}s"
                } else {
                    String.format(Locale.US, "%.1fs", exp)
                }
            } else {
                "1/125s"
            }
        }

    val isoString: String
        get() {
            val i = iso
            return if (i != null && i > 0) "ISO$i" else "ISO100"
        }

    val specLine: String
        get() = "$focalString   $apertureString   $shutterString   $isoString"

    val dateLabel: String
        get() {
            val dt = dateTime
            if (dt != null && dt.length >= 16) {
                val dPart = dt.substring(0, 10).replace(':', '.')
                val tPart = dt.substring(11, 16)
                return "$dPart  $tPart"
            }
            return formatDisplayDate(System.currentTimeMillis())
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExifMetadata) return false
        return rawProperties == other.rawProperties &&
            hdrGainmapBytes.contentEquals(other.hdrGainmapBytes) &&
            metricDepth == other.metricDepth &&
            depthZoom == other.depthZoom &&
            focusMirrored == other.focusMirrored &&
            make == other.make &&
            model == other.model &&
            lensModel == other.lensModel &&
            focal35 == other.focal35 &&
            fNumber == other.fNumber &&
            exposureTime == other.exposureTime &&
            iso == other.iso &&
            dateTime == other.dateTime &&
            locationTag == other.locationTag
    }

    override fun hashCode(): Int {
        var result = rawProperties.hashCode()
        result = 31 * result + (hdrGainmapBytes?.contentHashCode() ?: 0)
        result = 31 * result + (metricDepth?.hashCode() ?: 0)
        result = 31 * result + depthZoom.hashCode()
        result = 31 * result + focusMirrored.hashCode()
        result = 31 * result + (make?.hashCode() ?: 0)
        result = 31 * result + (model?.hashCode() ?: 0)
        result = 31 * result + (lensModel?.hashCode() ?: 0)
        result = 31 * result + (focal35 ?: 0)
        result = 31 * result + (fNumber?.hashCode() ?: 0)
        result = 31 * result + (exposureTime?.hashCode() ?: 0)
        result = 31 * result + (iso ?: 0)
        result = 31 * result + (dateTime?.hashCode() ?: 0)
        result = 31 * result + (locationTag?.hashCode() ?: 0)
        return result
    }

    companion object {
        private const val FULL_FRAME_DIAGONAL_MM = 43.266615305567875 // sqrt(36^2 + 24^2)

        /** Every tag about the shot. Tags about the stored pixels, maker notes and XMP (gain map data) are left out. */
        private val STANDARD_EXIF_TAGS = listOf(
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_IMAGE_DESCRIPTION,
            ExifInterface.TAG_ARTIST,
            ExifInterface.TAG_COPYRIGHT,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_EXPOSURE_PROGRAM,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_SENSITIVITY_TYPE,
            ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
            ExifInterface.TAG_SHUTTER_SPEED_VALUE,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_BRIGHTNESS_VALUE,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_MAX_APERTURE_VALUE,
            ExifInterface.TAG_SUBJECT_DISTANCE,
            ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_LIGHT_SOURCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_SENSING_METHOD,
            ExifInterface.TAG_EXPOSURE_MODE,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
            ExifInterface.TAG_SCENE_CAPTURE_TYPE,
            ExifInterface.TAG_GAIN_CONTROL,
            ExifInterface.TAG_CONTRAST,
            ExifInterface.TAG_SATURATION,
            ExifInterface.TAG_SHARPNESS,
            ExifInterface.TAG_SUBJECT_DISTANCE_RANGE,
            ExifInterface.TAG_LENS_SPECIFICATION,
            ExifInterface.TAG_LENS_MAKE,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_GPS_VERSION_ID,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_DOP,
            ExifInterface.TAG_GPS_SPEED_REF,
            ExifInterface.TAG_GPS_SPEED,
            ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
            ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_H_POSITIONING_ERROR
        )

        /**
         * Human-readable hardware name built from Android [Build.MANUFACTURER] and [Build.MODEL],
         * deduplicating manufacturer prefixes (e.g. `"Google"` + `"Pixel 9 Pro"` -> `"Google Pixel 9 Pro"`,
         * `"Samsung"` + `"Samsung SM-S928U"` -> `"Samsung SM-S928U"`).
         */
        fun readableHardwareModel(
            manufacturer: String? = Build.MANUFACTURER,
            model: String? = Build.MODEL
        ): String {
            val mk = manufacturer?.trim().orEmpty()
            val md = model?.trim().orEmpty()
            if (md.isNotEmpty() && mk.isNotEmpty()) {
                if (md.lowercase(Locale.US).startsWith(mk.lowercase(Locale.US))) {
                    return md
                }
                val niceMk = mk.replaceFirstChar { c ->
                    if (c.isLowerCase()) c.titlecase(Locale.US) else c.toString()
                }
                return "$niceMk $md"
            }
            if (md.isNotEmpty()) return md
            if (mk.isNotEmpty()) return mk
            return "Android"
        }

        /**
         * Computes 35mm-equivalent focal length from physical lens focal length and sensor size.
         */
        fun computeFocal35(
            focalLengthMm: Float?,
            sensorWidthMm: Float?,
            sensorHeightMm: Float?
        ): Int? {
            if (focalLengthMm == null || focalLengthMm <= 0f) return null
            if (sensorWidthMm == null || sensorHeightMm == null || sensorWidthMm <= 0f || sensorHeightMm <= 0f) {
                return null
            }
            val sensorDiag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble())
            if (sensorDiag <= 1e-4) return null
            val eq = (focalLengthMm.toDouble() * (FULL_FRAME_DIAGONAL_MM / sensorDiag)).roundToInt()
            return if (eq > 0) eq else null
        }

        /**
         * Builds [ExifMetadata] from a Camera2 [CaptureResult] and optional [CameraCharacteristics].
         */
        fun fromCaptureResult(
            result: CaptureResult,
            characteristics: CameraCharacteristics? = null,
            nowMillis: Long = System.currentTimeMillis()
        ): ExifMetadata {
            val make = Build.MANUFACTURER?.trim()?.takeIf { it.isNotEmpty() }
            val model = Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }

            val fNumber = result.get(CaptureResult.LENS_APERTURE)?.toDouble()?.takeIf { it > 0.0 }
            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val exposureSec = exposureNs?.takeIf { it > 0L }?.let { it.toDouble() / 1_000_000_000.0 }

            val rawIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val postBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            val effectiveIso = rawIso?.takeIf { it > 0 }?.let {
                ((it.toLong() * postBoost.toLong()) / 100L).toInt().coerceAtLeast(1)
            }

            val focalMm = result.get(CaptureResult.LENS_FOCAL_LENGTH)
            val sensorSize = characteristics?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val focal35 = computeFocal35(focalMm, sensorSize?.width, sensorSize?.height)

            val lensModel = if (focalMm != null && focalMm > 0f && fNumber != null) {
                String.format(Locale.US, "%.2fmm f/%.1f", focalMm, fNumber)
            } else {
                null
            }

            val exifDate = formatExifDate(nowMillis)
            val raw = buildMap {
                make?.let { put(ExifInterface.TAG_MAKE, it) }
                model?.let { put(ExifInterface.TAG_MODEL, it) }
                lensModel?.let { put(ExifInterface.TAG_LENS_MODEL, it) }
                focal35?.let { put(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString()) }
                fNumber?.let { put(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", it)) }
                exposureSec?.let { put(ExifInterface.TAG_EXPOSURE_TIME, it.toString()) }
                effectiveIso?.let { put(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                put(ExifInterface.TAG_DATETIME_ORIGINAL, exifDate)
            }

            return ExifMetadata(
                rawProperties = raw,
                make = make,
                model = model,
                lensModel = lensModel,
                focal35 = focal35,
                fNumber = fNumber,
                exposureTime = exposureSec,
                iso = effectiveIso,
                dateTime = exifDate
            )
        }

        /**
         * Builds [ExifMetadata] from an AndroidX [ExifInterface] instance.
         */
        fun fromExifInterface(exif: ExifInterface): ExifMetadata {
            val raw = HashMap<String, String>()
            for (tag in STANDARD_EXIF_TAGS) {
                exif.getAttribute(tag)?.let { raw[tag] = it }
            }
            val focal35 = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
                .takeIf { it > 0 }
            val fNumber = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
                .takeIf { it > 0.0 }
            val exposureTime = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                .takeIf { it > 0.0 }
            val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
                .takeIf { it > 0 }
            val dateTime = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME)

            return ExifMetadata(
                rawProperties = raw,
                make = exif.getAttribute(ExifInterface.TAG_MAKE),
                model = exif.getAttribute(ExifInterface.TAG_MODEL),
                lensModel = exif.getAttribute(ExifInterface.TAG_LENS_MODEL),
                focal35 = focal35,
                fNumber = fNumber,
                exposureTime = exposureTime,
                iso = iso,
                dateTime = dateTime
            )
        }

        fun formatExifDate(epochMillis: Long): String =
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(epochMillis))

        fun formatDisplayDate(epochMillis: Long): String =
            SimpleDateFormat("yyyy.MM.dd  HH:mm", Locale.US).format(Date(epochMillis))
    }
}
