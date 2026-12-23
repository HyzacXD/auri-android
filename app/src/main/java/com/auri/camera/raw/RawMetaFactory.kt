package com.auri.camera.raw

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

/**
 * Bridges Android Camera2 (`CameraCharacteristics`, `CaptureResult`, `Image`) into plain-data
 * [RawMeta] and [RawFrame] objects, honoring all device-verified channel orderings and quirks.
 */
object RawMetaFactory {

    /**
     * Extracts plain-data [RawMeta] from Camera2 [characteristics] and [result].
     *
     * Corrections enforced (verified on vivo X300 Pro & AOSP DngCreator):
     * - `SENSOR_DYNAMIC_BLACK_LEVEL` is indexed in CFA 2x2 order (nth value = nth CFA channel),
     *   matching `SENSOR_BLACK_LEVEL_PATTERN.getOffsetForIndex(x, y)`.
     * - `STATISTICS_LENS_SHADING_CORRECTION_MAP` and `COLOR_CORRECTION_GAINS` are in
     *   `(R, G_even, G_odd, B)` order.
     * - `SENSOR_NOISE_PROFILE` is in CFA 2x2 order.
     * - ISO values exceeding `SENSOR_INFO_SENSITIVITY_RANGE.upper` (e.g. 59816 vs 19200 on
     *   vivo X300 Pro telephoto) are accepted without clamping or rejection.
     */
    fun fromCamera2(
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        make: String = Build.MANUFACTURER ?: "",
        model: String = Build.MODEL ?: ""
    ): RawMeta? {
        val cfaCode = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: return null
        if (cfaCode !in 0..3) return null
        val cfa = CfaPattern.fromCamera2(cfaCode)

        val whiteLevelInt = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            ?: return null
        val whiteLevel = whiteLevelInt.toFloat()

        // Black level in CFA 2x2 order: pos 0=(0,0), 1=(1,0), 2=(0,1), 3=(1,1)
        val dynBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val staticBl = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevel = FloatArray(4) { pos ->
            val dv = if (dynBl != null && dynBl.size >= 4) dynBl[pos] else Float.NaN
            if (dv.isFinite() && dv >= 0f && dv < whiteLevel * 0.5f) {
                dv
            } else {
                (staticBl?.getOffsetForIndex(pos and 1, pos shr 1) ?: 0).toFloat()
            }
        }

        // White balance gains in (R, G_even, G_odd, B) order
        val cg = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wbGains = cg?.let {
            floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue)
        }
        val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.toRowMajor3x3()

        // DNG-style calibration matrices from CameraCharacteristics
        val cm1 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.toRowMajor3x3()
        val cm2 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.toRowMajor3x3()
        val cc1 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.toRowMajor3x3()
        val cc2 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.toRowMajor3x3()
        val fm1 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.toRowMajor3x3()
        val fm2 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.toRowMajor3x3()
        val illum1 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21
        val illum2 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0

        val neutralRationals = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val asShotNeutral = if (neutralRationals != null && neutralRationals.size >= 3) {
            floatArrayOf(
                neutralRationals[0].toFloat(),
                neutralRationals[1].toFloat(),
                neutralRationals[2].toFloat()
            )
        } else {
            null
        }

        // Noise profile in CFA 2x2 order: 4 pairs (S, O)
        val npPairs = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val noiseProfile = if (npPairs != null && npPairs.isNotEmpty()) {
            FloatArray(8) { idx ->
                val pairIdx = min(idx / 2, npPairs.size - 1)
                val pair = npPairs[pairIdx]
                val v = if (idx % 2 == 0) pair.first else pair.second
                if (v.isFinite() && v >= 0.0) v.toFloat() else 0f
            }
        } else {
            null
        }

        // Lens shading map in (R, G_even, G_odd, B) order; skip if already applied by HAL
        val shadingApplied = characteristics.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
        val lscMap = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val lensShading = if (!shadingApplied && lscMap != null && lscMap.columnCount >= 2 && lscMap.rowCount >= 2) {
            val cols = lscMap.columnCount
            val rows = lscMap.rowCount
            val gains = FloatArray(4 * cols * rows)
            for (ch in 0 until 4) {
                val base = ch * cols * rows
                for (r in 0 until rows) {
                    for (c in 0 until cols) {
                        gains[base + r * cols + c] = lscMap.getGainFactor(ch, c, r)
                    }
                }
            }
            LensShadingData(cols, rows, gains)
        } else {
            null
        }

        // Hot pixels map
        val hpPoints = result.get(CaptureResult.STATISTICS_HOT_PIXEL_MAP)
        val hotPixels = if (hpPoints != null && hpPoints.isNotEmpty()) {
            IntArray(hpPoints.size * 2).also { arr ->
                for (i in hpPoints.indices) {
                    arr[i * 2] = hpPoints[i].x
                    arr[i * 2 + 1] = hpPoints[i].y
                }
            }
        } else {
            null
        }

        // Keep raw sensor ISO in `iso` (for RAW exposure equalization) and carry
        // CONTROL_POST_RAW_SENSITIVITY_BOOST separately (RAW pixels do not include post-RAW boost).
        // Never clamp ISO to declared sensitivity range (vivo X300 Pro reports ISO 59816 vs 19200).
        val sensorIso = max(1f, (result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toFloat())
        val postRawBoost = (result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100).coerceAtLeast(1)

        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
        val aperture = result.get(CaptureResult.LENS_APERTURE) ?: 1.8f
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: 0f

        return RawMeta(
            cfa = cfa,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            wbGains = wbGains,
            colorCorrectionTransform = ccm,
            colorMatrix1 = cm1,
            colorMatrix2 = cm2,
            cameraCalibration1 = cc1,
            cameraCalibration2 = cc2,
            forwardMatrix1 = fm1,
            forwardMatrix2 = fm2,
            calibrationIlluminant1 = illum1,
            calibrationIlluminant2 = illum2,
            asShotNeutral = asShotNeutral,
            noiseProfile = noiseProfile,
            lensShading = lensShading,
            lensShadingApplied = shadingApplied,
            hotPixels = hotPixels,
            iso = sensorIso,
            postRawSensitivityBoost = postRawBoost,
            exposureTimeNs = expNs,
            aperture = aperture,
            focalLengthMm = focal,
            make = make,
            model = model
        )
    }

    /**
     * Copies a Camera2 [Image] (`RAW_SENSOR`, `RAW10`, or `RAW12`) into a direct [ByteBuffer]-backed
     * [RawFrame], preserving [Image.Plane.getRowStride] verbatim (including RAW10 row padding).
     *
     * Copies into an owned direct buffer so the caller can immediately `image.close()` to release
     * the `ImageReader` buffer slot.
     */
    fun frameFromImage(
        image: Image,
        meta: RawMeta,
        activeArray: RawRect? = null
    ): RawFrame {
        val format = when (image.format) {
            ImageFormat.RAW_SENSOR -> RawFormat.RAW16
            ImageFormat.RAW10 -> RawFormat.RAW10
            ImageFormat.RAW12 -> RawFormat.RAW12
            else -> throw IllegalArgumentException("Unsupported RAW ImageFormat: ${image.format}")
        }
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val src = plane.buffer.duplicate()
        val byteLen = src.remaining()
        val alignedLen = (byteLen + 3) and 3.inv()
        val direct = ByteBuffer.allocateDirect(alignedLen).order(ByteOrder.nativeOrder())
        direct.put(src)
        while (direct.position() < alignedLen) direct.put(0)
        direct.rewind()
        direct.limit(byteLen)

        val active = activeArray ?: RawRect(0, 0, image.width, image.height)
        return RawFrame(
            width = image.width,
            height = image.height,
            rowStride = rowStride,
            format = format,
            buffer = direct,
            cfa = meta.cfa,
            activeArray = active,
            meta = meta
        )
    }

    private fun ColorSpaceTransform.toRowMajor3x3(): FloatArray = FloatArray(9) { i ->
        getElement(i % 3, i / 3).toFloat()
    }
}

/**
 * Android HDR+ RAW capture policy helpers (burst exposure planning & ZSL RAW ring buffer).
 *
 * Device note:
 * Always open the physical lens camera ID directly for RAW streams rather than requesting physical
 * RAW streams through a logical multi-camera ID (on vivo X300 Pro, requesting physical telephoto
 * RAW through logical id 0 crashed the camera service).
 */
object RawCapturePolicy {

    /**
     * Always open physical lens IDs directly for RAW streams rather than through a logical camera ID.
     */
    const val REQUIRE_DIRECT_PHYSICAL_CAMERA_FOR_RAW: Boolean = true

    /** From this share of burnt-out picture on, a burst is taken darker. */
    private const val BURNT = 0.005f

    fun isBurnt(clippedShare: Float) = clippedShare >= BURNT

    /**
     * Frames to take when [byLight] is what the brightness of the scene asks for. Burning highlights need a darker burst
     * even in full sun, and darker frames need company against noise.
     */
    fun hdrFrames(byLight: Int, clippedShare: Float): Int = if (clippedShare >= BURNT) max(HIGHLIGHT_FRAMES, byLight) else byLight

    const val HIGHLIGHT_FRAMES = 3

    /**
     * Whether a burst of [frames] that is [darker] than metered by this factor gets one more frame, exposed as metered. It holds more light
     * for the shadows than all the others together; the highlights come from the dark ones.
     */
    fun wantsLongFrame(frames: Int, darker: Double) = frames >= 2 && darker >= 1.4

    /** Frames for HQ RAW, one more than RAW HDR+ takes in the same light. */
    fun hqFrames(byLight: Int): Int = (byLight + 1).coerceIn(3, 6)

    data class HdrBurstPlan(
        /** Per-frame shutter duration in nanoseconds (identical across the burst for reliable alignment). */
        val exposureTimeNs: Long,
        /** Per-frame ISO sensitivity (identical across the burst; never rejects ISOs above declared max). */
        val iso: Int,
        /** Number of frames to capture in the burst. */
        val frameCount: Int,
        /** Underexposure ratio applied relative to metered AE (`>= 1.0`, recovered digitally via HDR+ LTM). */
        val hdrRatio: Float
    )

    /**
     * Computes a constant-exposure (or underexposed) HDR+ burst plan following Hasinoff et al. 2016.
     *
     * @param aeExposureNs Metered AE shutter time in nanoseconds.
     * @param aeIso Metered AE ISO (accepted even if above `maxDeclaredIso`, e.g. 59816).
     * @param highlightClippedFraction Fraction `[0, 1]` of pixels clipping at metered AE.
     * @param minExposureNs Sensor minimum exposure time in ns.
     * @param maxHandHeldExposureNs Handheld motion-safe shutter cap (e.g. 33-66 ms).
     * @param desiredFrames Target frame count (default 6 for HDR+, 3 for HQ RAW).
     * @param maxHdrRatio Maximum underexposure factor (default 4.0 = 2 EV; up to 8.0 = 3 EV).
     */
    fun planHdrBurst(
        aeExposureNs: Long,
        aeIso: Int,
        highlightClippedFraction: Float = 0f,
        minExposureNs: Long = 100_000L,
        maxHandHeldExposureNs: Long = 66_000_000L,
        desiredFrames: Int = 6,
        maxHdrRatio: Float = 4.0f
    ): HdrBurstPlan {
        val clipped = highlightClippedFraction.coerceIn(0f, 1f)
        val rawRatio = when {
            clipped < BURNT -> 1.0f
            clipped < 0.02f -> 1.5f
            clipped < 0.06f -> 2.5f
            else -> maxHdrRatio
        }.coerceIn(1.0f, maxHdrRatio)

        val targetExp = (aeExposureNs.toDouble() / rawRatio.toDouble()).toLong()
            .coerceIn(minExposureNs, max(minExposureNs, maxHandHeldExposureNs))
        val effectiveRatio = (aeExposureNs.toDouble() / targetExp.toDouble()).toFloat().coerceAtLeast(1.0f)
        val safeIso = max(1, aeIso)
        val frames = desiredFrames.coerceIn(1, 16)
        return HdrBurstPlan(
            exposureTimeNs = targetExp,
            iso = safeIso,
            frameCount = frames,
            hdrRatio = effectiveRatio
        )
    }
}

/**
 * Bounded ZSL RAW frame ring buffer sized for 25 MB 12 MP `RAW16` frames under a 512 MB heap limit.
 *
 * Uses direct-buffer-backed [RawFrame]s and closes evicted frames immediately.
 */
class RawBurstRing(
    val capacity: Int = 6
) : AutoCloseable {
    init {
        require(capacity >= 1) { "RawBurstRing capacity must be >= 1" }
    }

    private val lock = Any()
    private val ring = ArrayDeque<RawFrame>(capacity)

    fun push(frame: RawFrame) {
        var evicted: RawFrame? = null
        synchronized(lock) {
            if (ring.size >= capacity) {
                evicted = ring.removeFirst()
            }
            ring.addLast(frame)
        }
        evicted?.close()
    }

    /** Drains up to [maxFrames] most recent frames in chronological order; caller takes ownership. */
    fun drainRecent(maxFrames: Int = capacity): List<RawFrame> {
        val result = ArrayList<RawFrame>(min(maxFrames, capacity))
        val toClose = ArrayList<RawFrame>()
        synchronized(lock) {
            while (ring.size > maxFrames) {
                toClose.add(ring.removeFirst())
            }
            while (ring.isNotEmpty()) {
                result.add(ring.removeFirst())
            }
        }
        for (f in toClose) f.close()
        return result
    }

    val size: Int
        get() = synchronized(lock) { ring.size }

    override fun close() {
        val all: List<RawFrame>
        synchronized(lock) {
            all = ring.toList()
            ring.clear()
        }
        for (f in all) f.close()
    }
}
