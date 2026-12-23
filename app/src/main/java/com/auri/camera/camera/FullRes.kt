package com.auri.camera.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Size
import kotlin.math.abs

/** One way to a photo with all pixels of the sensor, where the normal photo joins four of them into one. */
data class FullRes(
    val way: Way, val size: Size,
    /** The camera does not list this size: only for the test in the settings, until that has shown it to work. */
    val isGuess: Boolean = false
) {
    /** In the order they are tried. */
    enum class Way {
        /** Xiaomi's own switch. */
        XIAOMI,
        /** MediaTek's own switch, whoever made the phone. */
        MEDIATEK,
        /** Android's full-resolution sensor mode. */
        ANDROID,
        /** The camera simply lists the large picture among its normal ones. */
        LISTED
    }

    fun apply(b: CaptureRequest.Builder, t: CameraTraits) {
        when (way) {
            Way.XIAOMI -> {
                b[XIAOMI_SWITCH] = true
                if (MEDIATEK_SWITCH.name in t.requestKeys) b[MEDIATEK_SWITCH] = intArrayOf(1)
            }
            Way.MEDIATEK -> b[MEDIATEK_SWITCH] = intArrayOf(1)
            Way.ANDROID -> if (Build.VERSION.SDK_INT >= 31) b[CaptureRequest.SENSOR_PIXEL_MODE] = CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
            Way.LISTED -> Unit
        }
    }

    /** Whether the maker's switch must be known before the session starts. */
    fun isSessionSetting(t: CameraTraits): Boolean = when (way) {
        Way.XIAOMI -> XIAOMI_SWITCH.name in t.sessionKeys
        Way.MEDIATEK -> MEDIATEK_SWITCH.name in t.sessionKeys
        else -> false
    }

    /** What a camera says about itself, as far as it matters here. Sizes are width and height. */
    class Offer(
        val aspect: Double, val requestKeys: Set<String>, val quadSensor: Boolean = false, val vendorSizes: List<Pair<Int, Int>> = emptyList(),
        val normalSizes: List<Pair<Int, Int>> = emptyList(), val fullSizes: List<Pair<Int, Int>> = emptyList(), val hasFullMode: Boolean = false
    ) {
        /** At most one size for each way, best way first. */
        fun ways(): List<Pair<Way, Pair<Int, Int>>> {
            val listed = largest(normalSizes)
            val vendor = largest(vendorSizes) ?: listed
            return listOfNotNull(
                vendor?.takeIf { quadSensor && XIAOMI_NAME in requestKeys }?.let { Way.XIAOMI to it },
                vendor?.takeIf { MEDIATEK_NAME in requestKeys && XIAOMI_NAME !in requestKeys }?.let { Way.MEDIATEK to it },
                largest(fullSizes)?.takeIf { hasFullMode }?.let { Way.ANDROID to it },
                listed?.let { Way.LISTED to it }
            )
        }

        /**
         * For a camera with MediaTek's switch that names no large size: twice its normal one, as four pixels are joined
         * into one.
         */
        fun guess(): Pair<Int, Int>? {
            if (MEDIATEK_NAME !in requestKeys || ways().any { it.first == Way.MEDIATEK || it.first == Way.XIAOMI }) return null
            return largest(normalSizes.map { (w, h) -> 2 * w to 2 * h })
        }

        private fun largest(sizes: List<Pair<Int, Int>>) = sizes
            .filter { (w, h) -> h > 0 && w.toLong() * h in MIN_PIXELS..MAX_PIXELS && abs(w.toDouble() / h / aspect - 1) < 0.025 }
            .maxByOrNull { (w, h) -> w.toLong() * h }
    }

    companion object {
        /** For tests: what every camera offers. */
        internal var simulated: List<FullRes>? = null

        const val XIAOMI_NAME = "xiaomi.remosaic.enabled"
        const val MEDIATEK_NAME = "com.mediatek.control.capture.remosaicenable"
        private const val MIN_PIXELS = 40_000_000L
        /** Merging 100 or 200 megapixels does not fit into a phone's memory. */
        private const val MAX_PIXELS = 70_000_000L

        private val XIAOMI_SWITCH by lazy { CaptureRequest.Key(XIAOMI_NAME, Boolean::class.javaObjectType) }
        private val MEDIATEK_SWITCH by lazy { CaptureRequest.Key(MEDIATEK_NAME, IntArray::class.java) }

        private val QUAD_SENSOR = setOf(
            "com.xiaomi.qcfa.supported", "com.xiaomi.miCam.sensorInfo.qcfaSupported", "org.codeaurora.qcamera3.quadra_cfa.is_qcfa_sensor"
        )
        private val SIZE_TABLES = setOf(
            "com.xiaomi.scaler.availableStreamConfigurations", "xiaomi.scaler.availableStreamConfigurations",
            "org.codeaurora.qcamera3.quadra_cfa.availableStreamConfigurations"
        )

        fun of(chars: CameraCharacteristics, requestKeys: Set<String>, capabilities: Set<Int>, aspect: Double): List<FullRes> {
            val names = chars.keys.mapTo(HashSet()) { it.name }
            var full: List<Pair<Int, Int>> = emptyList()
            var hasMode = false
            if (Build.VERSION.SDK_INT >= 31) {
                full = jpegs(chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION])
                hasMode = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in capabilities ||
                    CaptureRequest.SENSOR_PIXEL_MODE.name in requestKeys
            }
            val offer = Offer(
                aspect, requestKeys, QUAD_SENSOR.any { it in names && isOn(chars, it) },
                SIZE_TABLES.filter { it in names }.flatMap { table(vendor(chars, it, IntArray::class.java)) },
                jpegs(chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]), full, hasMode
            )
            return offer.ways().map { (way, s) -> FullRes(way, Size(s.first, s.second)) } +
                listOfNotNull(offer.guess()?.let { FullRes(Way.MEDIATEK, Size(it.first, it.second), isGuess = true) })
        }

        private fun jpegs(map: StreamConfigurationMap?): List<Pair<Int, Int>> = map?.let { m ->
            listOfNotNull(m.getOutputSizes(ImageFormat.JPEG), m.getHighResolutionOutputSizes(ImageFormat.JPEG)).flatMap { it.asList() }.map { it.width to it.height }
        }.orEmpty()

        /** The JPEG outputs in a table of format, width, height and direction. */
        internal fun table(values: IntArray?): List<Pair<Int, Int>> = values?.asList().orEmpty().chunked(4)
            .filter { it.size == 4 && (it[0] == HAL_BLOB || it[0] == ImageFormat.JPEG) && it[3] == 0 }.map { it[1] to it[2] }

        private const val HAL_BLOB = 0x21

        /** Phones store the same flag as a byte or as a number. */
        private fun isOn(chars: CameraCharacteristics, name: String) =
            vendor(chars, name, ByteArray::class.java)?.firstOrNull()?.let { it.toInt() != 0 } ?: (vendor(chars, name, IntArray::class.java)?.firstOrNull() ?: 0) != 0

        /** A setting of the maker; `null` if it is missing or of another type. */
        internal fun <T> vendor(chars: CameraCharacteristics, name: String, type: Class<T>): T? = try {
            chars[CameraCharacteristics.Key(name, type)]
        } catch (_: RuntimeException) {
            // Not the type this phone uses
            null
        }
    }
}
