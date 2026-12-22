package com.auri.camera.raw

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Color science engine for Android Camera2 RAW and Adobe DNG 1.4 (`Camera -> XYZ -> linear sRGB`).
 *
 * Supports two authoritative paths:
 * 1. **Camera2 `COLOR_CORRECTION_TRANSFORM` + `COLOR_CORRECTION_GAINS`**: uses the HAL's per-shot
 *    white-balanced camera-to-linear-sRGB transform directly.
 * 2. **DNG 1.4 dual-illuminant pipeline**: solves scene white point `(x, y)` and CCT from
 *    `AsShotNeutral` (or `AsShotWhiteXY`) via `ColorMatrix1/2` + `CameraCalibration1/2` +
 *    `AnalogBalance`, interpolates in inverse-CCT (mireds), and maps `CameraWB -> XYZ_D50 -> linear sRGB`
 *    via interpolated `ForwardMatrix1/2` (preferred) or Bradford-adapted `inv(ColorMatrix)`.
 */
object RawColorScience {

    /** Which matrix source produced [ResolvedColor]. */
    enum class ColorSource {
        CAMERA2_TRANSFORM,
        DNG_FORWARD_MATRIX,
        DNG_COLOR_MATRIX,
        IDENTITY_FALLBACK
    }

    data class ResolvedColor(
        /** White balance gains in Android Camera2 `(R, G_even, G_odd, B)` order, normalized to `min == 1.0`. */
        val wbGainsRggb: FloatArray,
        /** 3x3 row-major matrix mapping white-balanced camera RGB to linear sRGB (D65). */
        val cameraWbToLinearSrgbRowMajor: FloatArray,
        /** 3x3 column-major matrix ready for GLSL `uniform mat3`. */
        val cameraWbToLinearSrgbColMajor: FloatArray,
        /** Estimated scene correlated color temperature in Kelvin. */
        val estimatedCct: Float,
        /** Estimated CIE 1931 `(x, y)` white point. */
        val whiteXY: FloatArray,
        /** Linear exposure multiplier `2^baselineExposure`. */
        val baselineExposureGain: Float,
        val source: ColorSource
    )

    // CIE Standard Illuminant white points (Y = 1.0)
    val XYZ_D50 = doubleArrayOf(0.96422, 1.0, 0.82521)
    val XYZ_D65 = doubleArrayOf(0.95047, 1.0, 1.08883)
    val XY_D50 = doubleArrayOf(0.34567, 0.35850)
    val XY_D65 = doubleArrayOf(0.31271, 0.32902)

    // CIE XYZ (D50) -> linear sRGB (D65) using ICC Bradford chromatic adaptation (row-major)
    val XYZ_D50_TO_LINEAR_SRGB = doubleArrayOf(
         3.1338561, -1.6168667, -0.4906146,
        -0.9787684,  1.9161415,  0.0334540,
         0.0719453, -0.2289914,  1.4052427
    )

    // Linear sRGB (D65) -> CIE XYZ (D50) (exact inverse of above, row-major)
    val LINEAR_SRGB_TO_XYZ_D50 = doubleArrayOf(
        0.4360747, 0.3850649, 0.1430804,
        0.2225045, 0.7168786, 0.0606169,
        0.0139322, 0.0971045, 0.7141733
    )

    // CIE XYZ (D65) -> linear sRGB (D65) (IEC 61966-2-1, row-major)
    val XYZ_D65_TO_LINEAR_SRGB = doubleArrayOf(
         3.2404542, -1.5371385, -0.4985314,
        -0.9692660,  1.8760108,  0.0415560,
         0.0556434, -0.2040259,  1.0572252
    )

    // Linear sRGB (D65) -> CIE XYZ (D65) (row-major)
    val LINEAR_SRGB_TO_XYZ_D65 = doubleArrayOf(
        0.4124564, 0.3575761, 0.1804375,
        0.2126729, 0.7151522, 0.0721750,
        0.0193339, 0.1191920, 0.9503041
    )

    // Bradford cone response matrix M_B and its inverse (row-major)
    private val BRADFORD = doubleArrayOf(
         0.8951000,  0.2664000, -0.1614000,
        -0.7502000,  1.7135000,  0.0367000,
         0.0389000, -0.0685000,  1.0296000
    )

    private val BRADFORD_INV = doubleArrayOf(
         0.9869929, -0.1470543,  0.1599627,
         0.4323053,  0.5183603,  0.0492912,
        -0.0085287,  0.0400428,  0.9684867
    )

    private val IDENTITY_3X3 = doubleArrayOf(
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0
    )

    // Robertson (1968) Planckian isotemperature lookup table: (mired, u, v, slope_t)
    // Covers 1667 K (600 mired) to infinity (0 mired) with < 1 K error across photographic range.
    private val ROBERTSON_TABLE = arrayOf(
        doubleArrayOf(0.0, 0.18006, 0.26352, -0.24341),
        doubleArrayOf(10.0, 0.18066, 0.26589, -0.25479),
        doubleArrayOf(20.0, 0.18133, 0.26846, -0.26876),
        doubleArrayOf(30.0, 0.18208, 0.27119, -0.28539),
        doubleArrayOf(40.0, 0.18293, 0.27407, -0.30470),
        doubleArrayOf(50.0, 0.18388, 0.27709, -0.32675),
        doubleArrayOf(60.0, 0.18494, 0.28021, -0.35156),
        doubleArrayOf(70.0, 0.18611, 0.28342, -0.37915),
        doubleArrayOf(80.0, 0.18740, 0.28668, -0.40955),
        doubleArrayOf(90.0, 0.18880, 0.28997, -0.44278),
        doubleArrayOf(100.0, 0.19032, 0.29326, -0.47888),
        doubleArrayOf(125.0, 0.19462, 0.30141, -0.58204),
        doubleArrayOf(150.0, 0.19962, 0.30921, -0.70471),
        doubleArrayOf(175.0, 0.20525, 0.31647, -0.84901),
        doubleArrayOf(200.0, 0.21142, 0.32312, -1.01820),
        doubleArrayOf(225.0, 0.21807, 0.32909, -1.21680),
        doubleArrayOf(250.0, 0.22511, 0.33439, -1.45120),
        doubleArrayOf(275.0, 0.23247, 0.33904, -1.72980),
        doubleArrayOf(300.0, 0.24010, 0.34308, -2.06370),
        doubleArrayOf(325.0, 0.24792, 0.34655, -2.46810),
        doubleArrayOf(350.0, 0.25591, 0.34951, -2.96410),
        doubleArrayOf(375.0, 0.26400, 0.35200, -3.58140),
        doubleArrayOf(400.0, 0.27218, 0.35407, -4.36330),
        doubleArrayOf(425.0, 0.28039, 0.35577, -5.37620),
        doubleArrayOf(450.0, 0.28863, 0.35714, -6.72620),
        doubleArrayOf(475.0, 0.29685, 0.35823, -8.59550),
        doubleArrayOf(500.0, 0.30505, 0.35907, -11.3240),
        doubleArrayOf(525.0, 0.31320, 0.35968, -15.6280),
        doubleArrayOf(550.0, 0.32129, 0.36011, -23.3250),
        doubleArrayOf(575.0, 0.32931, 0.36038, -40.7700),
        doubleArrayOf(600.0, 0.33724, 0.36051, -116.450)
    )

    /** Maps EXIF / DNG `CalibrationIlluminant` tag codes to correlated color temperature (Kelvin). */
    fun illuminantToCct(code: Int): Double = when (code) {
        1 -> 5500.0   // Daylight
        2 -> 4200.0   // Fluorescent
        3 -> 2856.0   // Tungsten (incandescent)
        4 -> 5500.0   // Flash
        9 -> 5500.0   // Fine weather
        10 -> 6500.0  // Cloudy weather
        11 -> 7500.0  // Shade
        12 -> 6400.0  // Daylight fluorescent (D 5700 - 7100K)
        13 -> 5000.0  // Day white fluorescent (N 4600 - 5400K)
        14 -> 4150.0  // Cool white fluorescent (W 3900 - 4500K)
        15 -> 3450.0  // White fluorescent (WW 3200 - 3700K)
        17 -> 2856.0  // Standard light A
        18 -> 4874.0  // Standard light B
        19 -> 6774.0  // Standard light C
        20 -> 5503.0  // D55
        21 -> 6504.0  // D65
        22 -> 7504.0  // D75
        23 -> 5003.0  // D50
        24 -> 3200.0  // ISO studio tungsten
        else -> 6504.0
    }

    /** Converts CIE 1931 chromaticity `(x, y)` to correlated color temperature (Kelvin) via Robertson's method. */
    fun xyToCct(x: Double, y: Double): Double {
        val denom = -2.0 * x + 12.0 * y + 3.0
        if (abs(denom) < 1e-9) return 6504.0
        val u = 4.0 * x / denom
        val v = 6.0 * y / denom

        var lastDt = 0.0
        var lastMired = 0.0
        for (i in ROBERTSON_TABLE.indices) {
            val row = ROBERTSON_TABLE[i]
            val mired = row[0]
            val ru = row[1]
            val rv = row[2]
            val t = row[3]
            val dt = ((v - rv) - t * (u - ru)) / kotlin.math.sqrt(1.0 + t * t)
            if (i > 0 && ((dt <= 0.0 && lastDt >= 0.0) || (dt >= 0.0 && lastDt <= 0.0))) {
                val frac = if (abs(lastDt - dt) > 1e-12) lastDt / (lastDt - dt) else 0.0
                val m = lastMired + frac * (mired - lastMired)
                return if (m > 1.0) (1_000_000.0 / m).coerceIn(1667.0, 50000.0) else 50000.0
            }
            lastDt = dt
            lastMired = mired
        }
        return if (lastDt < 0.0) 50000.0 else 1667.0
    }

    /** Converts CIE 1931 `(x, y)` to CIE XYZ normalized to `Y = 1.0`. */
    fun xyToXyz(x: Double, y: Double): DoubleArray {
        val sy = y.coerceAtLeast(1e-6)
        return doubleArrayOf(x / sy, 1.0, (1.0 - x - sy) / sy)
    }

    /** Converts CIE XYZ to CIE 1931 `(x, y)`. */
    fun xyzToXy(xyz: DoubleArray): DoubleArray {
        val sum = xyz[0] + xyz[1] + xyz[2]
        if (abs(sum) < 1e-9) return XY_D50.copyOf()
        return doubleArrayOf(
            (xyz[0] / sum).coerceIn(0.05, 0.85),
            (xyz[1] / sum).coerceIn(0.05, 0.85)
        )
    }

    /** Bradford chromatic adaptation 3x3 matrix (row-major) adapting `srcXyz` white to `dstXyz` white. */
    fun bradfordMatrix(srcXyz: DoubleArray, dstXyz: DoubleArray): DoubleArray {
        val srcCone = mulVec3(BRADFORD, srcXyz)
        val dstCone = mulVec3(BRADFORD, dstXyz)
        val diag = doubleArrayOf(
            dstCone[0] / srcCone[0].coerceAtLeast(1e-9), 0.0, 0.0,
            0.0, dstCone[1] / srcCone[1].coerceAtLeast(1e-9), 0.0,
            0.0, 0.0, dstCone[2] / srcCone[2].coerceAtLeast(1e-9)
        )
        return mulMat3(BRADFORD_INV, mulMat3(diag, BRADFORD))
    }

    /**
     * Inverse-CCT (mired) interpolation weight `g in [0, 1]` for blending `g * M1 + (1 - g) * M2`
     * between calibration illuminants `(cct1, cct2)` at scene temperature `cct`.
     */
    fun miredWeight(cct: Double, cct1: Double, cct2: Double): Double {
        val m = 1_000_000.0 / cct.coerceIn(1500.0, 50000.0)
        val m1 = 1_000_000.0 / cct1.coerceIn(1500.0, 50000.0)
        val m2 = 1_000_000.0 / cct2.coerceIn(1500.0, 50000.0)
        if (abs(m1 - m2) < 1e-6) return 1.0
        return ((m - m2) / (m1 - m2)).coerceIn(0.0, 1.0)
    }

    /**
     * Resolves white balance gains `(R, G_even, G_odd, B)` and the 3x3 `CameraWB -> linear sRGB`
     * color correction matrix from [meta].
     */
    fun resolveColor(meta: RawMeta): ResolvedColor {
        val baselineGain = 2.0.pow(meta.baselineExposure.toDouble()).toFloat()

        // Path 1: Live Camera2 COLOR_CORRECTION_TRANSFORM + COLOR_CORRECTION_GAINS
        val camGains = meta.wbGains
        val camCcm = meta.colorCorrectionTransform
        if (!meta.preferDngMatrices &&
            camGains != null && camGains.size >= 4 &&
            camCcm != null && camCcm.size >= 9 &&
            camGains.all { it.isFinite() && it > 0.05f && it < 50f } &&
            camCcm.any { it.isFinite() && abs(it) > 0.05f }
        ) {
            val normGains = normalizeWbGains(camGains)
            val ccmD = DoubleArray(9) { camCcm[it].toDouble() }
            val balanced = normalizeCcmRowsIfClose(ccmD)
            val estCct = estimateCctFromMeta(meta, normGains)
            val rowF = FloatArray(9) { balanced[it].toFloat() }
            return ResolvedColor(
                wbGainsRggb = normGains,
                cameraWbToLinearSrgbRowMajor = rowF,
                cameraWbToLinearSrgbColMajor = transpose3x3(rowF),
                estimatedCct = estCct.first.toFloat(),
                whiteXY = floatArrayOf(estCct.second[0].toFloat(), estCct.second[1].toFloat()),
                baselineExposureGain = baselineGain,
                source = ColorSource.CAMERA2_TRANSFORM
            )
        }

        // Path 2: DNG / CameraCharacteristics dual-illuminant ForwardMatrix or ColorMatrix
        val cm1 = meta.colorMatrix1?.takeIf { it.size >= 9 && it.any { v -> abs(v) > 1e-4f } }?.toDouble3x3()
        val cm2 = meta.colorMatrix2?.takeIf { it.size >= 9 && it.any { v -> abs(v) > 1e-4f } }?.toDouble3x3()
        val fm1 = meta.forwardMatrix1?.takeIf { it.size >= 9 && it.any { v -> abs(v) > 1e-4f } }?.toDouble3x3()
        val fm2 = meta.forwardMatrix2?.takeIf { it.size >= 9 && it.any { v -> abs(v) > 1e-4f } }?.toDouble3x3()
        val cc1 = meta.cameraCalibration1?.takeIf { it.size >= 9 && abs(det3(it.toDouble3x3())) > 1e-6 }?.toDouble3x3() ?: IDENTITY_3X3
        val cc2 = meta.cameraCalibration2?.takeIf { it.size >= 9 && abs(det3(it.toDouble3x3())) > 1e-6 }?.toDouble3x3() ?: cc1
        val ab = diag3(
            meta.analogBalance?.takeIf { it.size >= 3 && it.all { v -> v > 1e-4f } }
                ?.let { doubleArrayOf(it[0].toDouble(), it[1].toDouble(), it[2].toDouble()) }
                ?: doubleArrayOf(1.0, 1.0, 1.0)
        )

        val hasDual = meta.calibrationIlluminant2 != 0 && (cm2 != null || fm2 != null)
        val cct1 = illuminantToCct(meta.calibrationIlluminant1)
        val cct2 = if (hasDual) illuminantToCct(meta.calibrationIlluminant2) else cct1

        // 2a. Determine scene white point (x, y), CCT, and camera neutral vector
        val (whiteXY, cct, camNeutral) = solveWhitePointAndNeutral(meta, cm1, cm2, cc1, cc2, ab, cct1, cct2, hasDual)
        val g = if (hasDual) miredWeight(cct, cct1, cct2) else 1.0

        val ccInterp = if (hasDual) lerpMat3(cc2, cc1, g) else cc1
        val abCc = mulMat3(ab, ccInterp)
        val invAbCc = invert3(abCc) ?: IDENTITY_3X3

        // Build 4-channel WB gains (R, G_even, G_odd, B), preserving G_even/G_odd ratio if supplied in wbGains
        val rawWb4 = if (camGains != null && camGains.size >= 4 && camGains.all { it.isFinite() && it > 0.05f }) {
            normalizeWbGains(camGains)
        } else {
            val invR = 1.0 / camNeutral[0].coerceAtLeast(1e-6)
            val invG = 1.0 / camNeutral[1].coerceAtLeast(1e-6)
            val invB = 1.0 / camNeutral[2].coerceAtLeast(1e-6)
            normalizeWbGains(floatArrayOf(invR.toFloat(), invG.toFloat(), invG.toFloat(), invB.toFloat()))
        }
        val wbR = rawWb4[0].toDouble()
        val wbG = 0.5 * (rawWb4[1].toDouble() + rawWb4[2].toDouble())
        val wbB = rawWb4[3].toDouble()
        val invW = diag3(doubleArrayOf(1.0 / wbR, 1.0 / wbG, 1.0 / wbB))

        // 2b. ForwardMatrix path (preferred per DNG 1.4 §6)
        if (fm1 != null) {
            val fm = if (hasDual && fm2 != null) lerpMat3(fm2, fm1, g) else fm1
            val refNeutral = mulVec3(invAbCc, camNeutral)
            val dMat = diag3(
                doubleArrayOf(
                    1.0 / refNeutral[0].coerceAtLeast(1e-6),
                    1.0 / refNeutral[1].coerceAtLeast(1e-6),
                    1.0 / refNeutral[2].coerceAtLeast(1e-6)
                )
            )
            // CameraWB -> CameraRaw (invW) -> Reference (invAbCc) -> WhiteBalancedRef (dMat) -> XYZ_D50 (fm) -> linear sRGB
            val camWbToXyzD50 = mulMat3(fm, mulMat3(dMat, mulMat3(invAbCc, invW)))
            val rawCcm = mulMat3(XYZ_D50_TO_LINEAR_SRGB, camWbToXyzD50)
            // Remove arbitrary scalar scale of camNeutral so white-balanced neutral (1,1,1) maps to (1,1,1)
            val whiteOut = mulVec3(rawCcm, doubleArrayOf(1.0, 1.0, 1.0))
            val scale = if (whiteOut[1] > 1e-6) 1.0 / whiteOut[1] else 1.0
            val scaledCcm = DoubleArray(9) { rawCcm[it] * scale }
            val finalCcm = normalizeCcmRowsIfClose(scaledCcm)
            val rowF = FloatArray(9) { finalCcm[it].toFloat() }
            return ResolvedColor(
                wbGainsRggb = rawWb4,
                cameraWbToLinearSrgbRowMajor = rowF,
                cameraWbToLinearSrgbColMajor = transpose3x3(rowF),
                estimatedCct = cct.toFloat(),
                whiteXY = floatArrayOf(whiteXY[0].toFloat(), whiteXY[1].toFloat()),
                baselineExposureGain = baselineGain,
                source = ColorSource.DNG_FORWARD_MATRIX
            )
        }

        // 2c. ColorMatrix-only path (DNG 1.4 §6 fallback when ForwardMatrix is absent)
        if (cm1 != null) {
            val cm = if (hasDual && cm2 != null) lerpMat3(cm2, cm1, g) else cm1
            val xyzToCam = mulMat3(abCc, cm)
            val camToXyzScene = invert3(xyzToCam)
            if (camToXyzScene != null) {
                val whiteXyz = xyToXyz(whiteXY[0], whiteXY[1])
                val adaptToD50 = bradfordMatrix(whiteXyz, XYZ_D50)
                val camWbToXyzD50 = mulMat3(adaptToD50, mulMat3(camToXyzScene, invW))
                val rawCcm = mulMat3(XYZ_D50_TO_LINEAR_SRGB, camWbToXyzD50)
                val whiteOut = mulVec3(rawCcm, doubleArrayOf(1.0, 1.0, 1.0))
                val scale = if (whiteOut[1] > 1e-6) 1.0 / whiteOut[1] else 1.0
                val scaledCcm = DoubleArray(9) { rawCcm[it] * scale }
                val finalCcm = normalizeCcmRowsIfClose(scaledCcm)
                val rowF = FloatArray(9) { finalCcm[it].toFloat() }
                return ResolvedColor(
                    wbGainsRggb = rawWb4,
                    cameraWbToLinearSrgbRowMajor = rowF,
                    cameraWbToLinearSrgbColMajor = transpose3x3(rowF),
                    estimatedCct = cct.toFloat(),
                    whiteXY = floatArrayOf(whiteXY[0].toFloat(), whiteXY[1].toFloat()),
                    baselineExposureGain = baselineGain,
                    source = ColorSource.DNG_COLOR_MATRIX
                )
            }
        }

        // Fallback identity
        val idF = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        return ResolvedColor(
            wbGainsRggb = rawWb4,
            cameraWbToLinearSrgbRowMajor = idF,
            cameraWbToLinearSrgbColMajor = idF.copyOf(),
            estimatedCct = 6504f,
            whiteXY = floatArrayOf(XY_D65[0].toFloat(), XY_D65[1].toFloat()),
            baselineExposureGain = baselineGain,
            source = ColorSource.IDENTITY_FALLBACK
        )
    }

    private fun solveWhitePointAndNeutral(
        meta: RawMeta,
        cm1: DoubleArray?,
        cm2: DoubleArray?,
        cc1: DoubleArray,
        cc2: DoubleArray,
        ab: DoubleArray,
        cct1: Double,
        cct2: Double,
        hasDual: Boolean
    ): Triple<DoubleArray, Double, DoubleArray> {
        val asShotNeutral = meta.asShotNeutral?.takeIf { it.size >= 3 && it.all { v -> v.isFinite() && v > 1e-5f } }
        val asShotXY = meta.asShotWhiteXY?.takeIf { it.size >= 2 && it[0] > 0.05f && it[1] > 0.05f }

        // Case 1: AsShotNeutral present (normal Android Camera2 / DNG case)
        if (asShotNeutral != null) {
            val neutral = doubleArrayOf(asShotNeutral[0].toDouble(), asShotNeutral[1].toDouble(), asShotNeutral[2].toDouble())
            if (cm1 == null) {
                return Triple(XY_D65.copyOf(), 6504.0, neutral)
            }
            var xy = XY_D50.copyOf()
            var cct = 5003.0
            for (iter in 0 until 20) {
                cct = xyToCct(xy[0], xy[1])
                val g = if (hasDual && cm2 != null) miredWeight(cct, cct1, cct2) else 1.0
                val cm = if (hasDual && cm2 != null) lerpMat3(cm2, cm1, g) else cm1
                val cc = if (hasDual) lerpMat3(cc2, cc1, g) else cc1
                val xyzToCam = mulMat3(ab, mulMat3(cc, cm))
                val camToXyz = invert3(xyzToCam) ?: break
                val xyz = mulVec3(camToXyz, neutral)
                val nextXy = xyzToXy(xyz)
                val delta = abs(nextXy[0] - xy[0]) + abs(nextXy[1] - xy[1])
                xy = nextXy
                if (delta < 1e-7) break
            }
            cct = xyToCct(xy[0], xy[1])
            return Triple(xy, cct, neutral)
        }

        // Case 2: AsShotWhiteXY present (no AsShotNeutral)
        if (asShotXY != null) {
            val xy = doubleArrayOf(asShotXY[0].toDouble(), asShotXY[1].toDouble())
            val cct = xyToCct(xy[0], xy[1])
            val xyz = xyToXyz(xy[0], xy[1])
            val neutral = if (cm1 != null) {
                val g = if (hasDual && cm2 != null) miredWeight(cct, cct1, cct2) else 1.0
                val cm = if (hasDual && cm2 != null) lerpMat3(cm2, cm1, g) else cm1
                val cc = if (hasDual) lerpMat3(cc2, cc1, g) else cc1
                mulVec3(mulMat3(ab, mulMat3(cc, cm)), xyz)
            } else {
                doubleArrayOf(1.0, 1.0, 1.0)
            }
            return Triple(xy, cct, neutral)
        }

        // Case 3: Fallback to Camera2 wbGains if supplied, else D65
        val camGains = meta.wbGains?.takeIf { it.size >= 4 && it.all { v -> v.isFinite() && v > 0.05f } }
        if (camGains != null) {
            val gMid = 0.5 * (camGains[1] + camGains[2])
            val neutral = doubleArrayOf(1.0 / camGains[0], 1.0 / gMid, 1.0 / camGains[3])
            return Triple(XY_D65.copyOf(), 6504.0, neutral)
        }
        return Triple(XY_D65.copyOf(), 6504.0, doubleArrayOf(1.0, 1.0, 1.0))
    }

    private fun estimateCctFromMeta(meta: RawMeta, wbGains: FloatArray): Pair<Double, DoubleArray> {
        val cm1 = meta.colorMatrix1?.takeIf { it.size >= 9 && it.any { v -> abs(v) > 1e-4f } }?.toDouble3x3()
        if (cm1 != null) {
            val gMid = 0.5 * (wbGains[1] + wbGains[2])
            val neutral = meta.asShotNeutral?.let {
                doubleArrayOf(it[0].toDouble(), it[1].toDouble(), it[2].toDouble())
            } ?: doubleArrayOf(1.0 / wbGains[0], 1.0 / gMid, 1.0 / wbGains[3])
            val inv = invert3(cm1)
            if (inv != null) {
                val xy = xyzToXy(mulVec3(inv, neutral))
                return xyToCct(xy[0], xy[1]) to xy
            }
        }
        return 6504.0 to XY_D65.copyOf()
    }

    /** Normalizes 4 WB gains so `min(gains) == 1.0` (sensor saturation aligns with 1.0 on most sensitive channel). */
    fun normalizeWbGains(gains: FloatArray): FloatArray {
        val minG = min(min(gains[0], gains[1]), min(gains[2], gains[3]))
        if (minG <= 1e-5f) return floatArrayOf(1f, 1f, 1f, 1f)
        val inv = 1f / minG
        return floatArrayOf(gains[0] * inv, gains[1] * inv, gains[2] * inv, gains[3] * inv)
    }

    /**
     * Normalizes each row of a 3x3 CCM to sum to `1.0` when all row sums are valid positive
     * (guarantees exact neutral `(1, 1, 1) -> (1, 1, 1)` even with quantized rational HAL matrices).
     */
    private fun normalizeCcmRowsIfClose(ccm: DoubleArray): DoubleArray {
        val out = ccm.copyOf()
        for (r in 0 until 3) {
            val sum = out[r * 3] + out[r * 3 + 1] + out[r * 3 + 2]
            if (sum > 0.25 && sum < 4.0) {
                val inv = 1.0 / sum
                out[r * 3] *= inv
                out[r * 3 + 1] *= inv
                out[r * 3 + 2] *= inv
            }
        }
        return out
    }

    /** IEC 61966-2-1 linear -> sRGB transfer (preserves extended range > 1.0 smoothly). */
    fun linearToSrgb(v: Float): Float {
        if (v <= 0f) return 0f
        return if (v <= 0.0031308f) {
            12.92f * v
        } else {
            (1.055 * v.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
        }
    }

    /** IEC 61966-2-1 sRGB -> linear transfer. */
    fun srgbToLinear(v: Float): Float {
        if (v <= 0f) return 0f
        return if (v <= 0.04045f) {
            v / 12.92f
        } else {
            ((v.toDouble() + 0.055) / 1.055).pow(2.4).toFloat()
        }
    }

    /**
     * Propagates raw Bayer `SENSOR_NOISE_PROFILE` `(S, O)` through per-channel WB gains,
     * post-merge gain, and the 3x3 CCM into opponent `(Y, Co, Cg)` linear variance coefficients:
     *   `Var(Y)  = sY  * max(Y, 0) + oY`
     *   `Var(Co) = sCo * max(Y, 0) + oCo`
     *   `Var(Cg) = sCg * max(Y, 0) + oCg`
     *
     * Note: spatial Lens Shading gain at each pixel scales `s*` linearly and `o*` quadratically
     * inside the denoise shader.
     */
    data class PropagatedYCoCgNoise(
        val sY: Float,
        val oY: Float,
        val sCo: Float,
        val oCo: Float,
        val sCg: Float,
        val oCg: Float
    )

    fun propagateNoiseToYCoCg(
        noiseProfileCfa: FloatArray,
        cfa: CfaPattern,
        color: ResolvedColor,
        postMergeGain: Float = 1.0f
    ): PropagatedYCoCgNoise {
        // Average (S, O) by primary RGB index (R=0, G=1, B=2)
        val sRgb = DoubleArray(3)
        val oRgb = DoubleArray(3)
        val cnt = DoubleArray(3)
        for (pos in 0 until 4) {
            val rgbIdx = cfa.rgbIndexAt(pos)
            sRgb[rgbIdx] += noiseProfileCfa[pos * 2].toDouble()
            oRgb[rgbIdx] += noiseProfileCfa[pos * 2 + 1].toDouble()
            cnt[rgbIdx] += 1.0
        }
        for (c in 0 until 3) {
            if (cnt[c] > 0.0) {
                sRgb[c] /= cnt[c]
                oRgb[c] /= cnt[c]
            }
        }

        val wb = color.wbGainsRggb
        val gRgb = doubleArrayOf(
            wb[0].toDouble() * postMergeGain,
            0.5 * (wb[1].toDouble() + wb[2].toDouble()) * postMergeGain,
            wb[3].toDouble() * postMergeGain
        )

        // T_YCoCg * CCM (3x3 row-major)
        val tYcc = doubleArrayOf(
            0.25, 0.50, 0.25,
            0.50, 0.00, -0.50,
            -0.25, 0.50, -0.25
        )
        val ccmD = DoubleArray(9) { color.cameraWbToLinearSrgbRowMajor[it].toDouble() }
        val a = mulMat3(tYcc, ccmD)

        val sOut = DoubleArray(3)
        val oOut = DoubleArray(3)
        for (row in 0 until 3) {
            var sSum = 0.0
            var oSum = 0.0
            for (c in 0 until 3) {
                val a2 = a[row * 3 + c] * a[row * 3 + c]
                // Var(g_c * x_c) = g_c * S_c * (g_c * x_c) + g_c^2 * O_c
                sSum += a2 * (gRgb[c] * sRgb[c])
                oSum += a2 * (gRgb[c] * gRgb[c] * oRgb[c])
            }
            sOut[row] = sSum
            oOut[row] = oSum
        }
        return PropagatedYCoCgNoise(
            sY = sOut[0].toFloat(),
            oY = oOut[0].toFloat(),
            sCo = sOut[1].toFloat(),
            oCo = oOut[1].toFloat(),
            sCg = sOut[2].toFloat(),
            oCg = oOut[2].toFloat()
        )
    }

    // --- 3x3 Matrix Helpers (row-major) ---

    fun mulMat3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    fun mulVec3(m: DoubleArray, v: DoubleArray): DoubleArray = doubleArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    fun det3(m: DoubleArray): Double =
        m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])

    fun invert3(m: DoubleArray): DoubleArray? {
        val d = det3(m)
        if (abs(d) < 1e-12) return null
        val inv = 1.0 / d
        return doubleArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * inv,
            (m[2] * m[7] - m[1] * m[8]) * inv,
            (m[1] * m[5] - m[2] * m[4]) * inv,
            (m[5] * m[6] - m[3] * m[8]) * inv,
            (m[0] * m[8] - m[2] * m[6]) * inv,
            (m[2] * m[3] - m[0] * m[5]) * inv,
            (m[3] * m[7] - m[4] * m[6]) * inv,
            (m[1] * m[6] - m[0] * m[7]) * inv,
            (m[0] * m[4] - m[1] * m[3]) * inv
        )
    }

    fun diag3(v: DoubleArray): DoubleArray = doubleArrayOf(
        v[0], 0.0, 0.0,
        0.0, v[1], 0.0,
        0.0, 0.0, v[2]
    )

    fun lerpMat3(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
        val u = 1.0 - t
        return DoubleArray(9) { a[it] * u + b[it] * t }
    }

    fun transpose3x3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8]
    )

    private fun FloatArray.toDouble3x3(): DoubleArray = DoubleArray(9) { this[it].toDouble() }
}
