package com.auri.camera.raw

import com.auri.camera.gpu.GpuImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * RAW development styles matching iOS `RawDevelopmentStyle` in `ImagePipeline.swift` (lines 21-31, 177-180).
 */
enum class RawDevelopmentStyle {
    /** RAW 1x HDR+ / HQ RAW: 16-bit linear development with highlight recovery, shadow latitude, LTM and natural detail. */
    RAW_HDR,

    /** Same base development as [RAW_HDR] without the HDR shadow boost, EDR, LTM or post highlight/shadow polish, for Authentic Lighting. */
    NATIVE_LIGHT,

    /** Halide-inspired minimal Bayer RAW development: 0 luma NR, 0 sharpening, 0 local tone mapping, 0.10 chroma NR floor, analog shoulder curve. */
    PROCESS_ZERO,

    /** Night RAW Burst (`SoftwareRaw`): unboosted linear sensor development (`linear = true`), gamut mapping off, 0.15 chroma NR floor only. */
    NIGHT_RAW;

    companion object {
        /** Exact port of `RawDevelopmentStyle.forPhoto(processZero:authenticLighting:)` in `ImagePipeline.swift`. */
        fun forPhoto(processZero: Boolean, authenticLighting: Boolean): RawDevelopmentStyle = when {
            processZero -> PROCESS_ZERO
            authenticLighting -> NATIVE_LIGHT
            else -> RAW_HDR
        }
    }
}

/**
 * Post-sRGB tone operation matching `ImagePipeline.swift` lines 265-274 and 313-320.
 */
enum class RawPostToneOp {
    /** No post-development Core Image curve (`NATIVE_LIGHT`, `NIGHT_RAW`, colorimetric neutral). */
    NONE,

    /**
     * Exact iOS Process Zero 5-point `CIToneCurve` analog shoulder:
     * `(0, 0), (0.25, 0.245), (0.50, 0.51), (0.78, 0.79), (1.0, 0.99)`.
     */
    PROCESS_ZERO_CURVE,

    /**
     * Exact iOS RAW HDR `CIHighlightShadowAdjust`:
     * `shadowAmount = 0.18, highlightAmount = 0.86`.
     */
    RAW_HDR_HIGHLIGHT_SHADOW
}

/**
 * Full set of RAW development parameters mirroring Apple `CIRAWFilter` controls used in
 * `ImagePipeline.swift` lines 205-365.
 *
 * Because Apple's internal `CIRAWFilter` formulas are not public, each control is implemented with
 * a documented, physically grounded GPU kernel (see `assets/shaders/raw_*.comp`):
 *
 * - [gamutMappingEnabled]: When `true`, out-of-gamut negative linear sRGB channels after CCM are
 *   desaturated smoothly toward constant luminance `Y` along the hue line until `min(r,g,b) == 0`
 *   (exact identity for all in-gamut colors). When `false` (`NIGHT_RAW`), linear CCM output is
 *   preserved uncompressed.
 * - [boostAmount] (`[0, 1]`): Blends in a photographic midtone lift (`pow(Y, 1 - 0.14 * boost)`)
 *   and smooth highlight shoulder above linear knee `0.68` so highlights roll off smoothly instead
 *   of hard-clipping. `0` = straight linear response.
 * - [boostShadowAmount] (`[0, 1]`) and [shadowBias] (`[-1, 1]`): Global linear shadow lift using
 *   pivot `0.18 * exp2(shadowBias * 1.5)` and smooth shadow weight `(1 / (1 + Y / pivot))^1.35`,
 *   anchored near black (`smoothstep` above noise floor) so dark noise does not lift to milky gray.
 * - [extendedDynamicRangeAmount] (`[0, 2]`): Widens the highlight shoulder headroom above linear
 *   `1.0` (`headroom = 1 + 1.5 * edr`) and preserves subtle extended-range luminance detail recovered
 *   by highlight reconstruction and underexposed HDR+ bursts.
 * - [localToneMapAmount] (`[0, 1]`): Mertens/Hasinoff 5-level Laplacian-pyramid exposure fusion
 *   between base short exposure `I_S` and digitally gained long exposure `I_L = G * I`
 *   (`G = 1 + 3 * localToneMapAmount`, modulated by whole-image scene statistics so bright flat
 *   scenes are not over-lifted), preventing dark/bright transition halos. Skipped completely at `0`.
 * - [luminanceNoiseReductionAmount] (`[0, 1]`): Noise-profile-aware 5x5 bilateral luminance
 *   denoiser whose range sigma scales with `sqrt(S * Y + O) / sqrt(mergedFrames)`. Completely
 *   bypassed when `0` (`PROCESS_ZERO`, `NIGHT_RAW`).
 * - [colorNoiseReductionAmount] (`[0, 1]`): Luminance-edge-preserving joint-bilateral chroma
 *   denoiser operating strictly on opponent `(Co, Cg)` while leaving luminance `Y` bit-for-bit
 *   unchanged.
 * - [moireReductionAmount] (`[0, 1]`): Nyquist-frequency luminance-gated chroma anti-aliasing that
 *   attenuates false color on high-frequency patterns while leaving smooth patches untouched.
 * - [contrastAmount] (`[0, 1]`): Smooth cubic S-curve midtone contrast in sRGB luminance
 *   (`mix(y, y*y*(3 - 2*y), contrast * 0.45)`), preserving endpoints and hue.
 * - [detailAmount] (`[0, 1]`): Noise-cored, 5x5-halo-clamped medium-frequency Difference-of-Gaussians
 *   micro-contrast boost (`sigma1 = 1.2, sigma2 = 3.2`) in encoded sRGB luminance.
 * - [sharpnessAmount] (`[0, 1]`): Noise-cored, 5x5-halo-clamped fine-frequency luminance unsharp
 *   mask (`sigma = 0.75`) in encoded sRGB luminance.
 * - [despeckleAmount] (`[0, 1]`): Additional impulse-noise suppression strength on top of Bayer
 *   hot-pixel removal (`0` across all four iOS styles).
 * - [outputLinear]: When `true` (`NIGHT_RAW`), skips global/local tone mapping, contrast/detail/
 *   sharpening and sRGB transfer, returning a linear `GpuImage(linear = true)`.
 */
data class RawStyleParams(
    val gamutMappingEnabled: Boolean,
    val boostAmount: Float,
    val boostShadowAmount: Float,
    val shadowBias: Float,
    val extendedDynamicRangeAmount: Float,
    val localToneMapAmount: Float,
    val luminanceNoiseReductionAmount: Float,
    val colorNoiseReductionAmount: Float,
    val sharpnessAmount: Float,
    val detailAmount: Float,
    val contrastAmount: Float,
    val moireReductionAmount: Float,
    val despeckleAmount: Float,
    val outputLinear: Boolean,
    val postToneOp: RawPostToneOp
) {
    val hasAnyToneMapping: Boolean
        get() = !outputLinear && (
            boostAmount > 1e-5f ||
                boostShadowAmount > 1e-5f ||
                extendedDynamicRangeAmount > 1e-5f ||
                localToneMapAmount > 1e-5f
            )

    val hasAnyDetailOrContrast: Boolean
        get() = !outputLinear && (
            contrastAmount > 1e-5f ||
                detailAmount > 1e-5f ||
                sharpnessAmount > 1e-5f
            )

    companion object {
        /**
         * Exact parameter mapping from `ImagePipeline.swift` lines 229-360 for all four styles.
         * Accepts arbitrary ISO values including values above the camera's declared sensitivity range.
         */
        fun fromStyle(style: RawDevelopmentStyle, iso: Float = 100f): RawStyleParams {
            val safeIso = if (iso.isFinite() && iso > 0f) iso else 100f
            val isoNorm = max(0.0f, min(1.0f, (safeIso - 64.0f) / 1600.0f))

            return when (style) {
                RawDevelopmentStyle.PROCESS_ZERO -> RawStyleParams(
                    gamutMappingEnabled = true,
                    boostAmount = 0.0f,
                    boostShadowAmount = 0.0f,
                    shadowBias = 0.0f,
                    extendedDynamicRangeAmount = 0.0f,
                    localToneMapAmount = 0.0f,
                    luminanceNoiseReductionAmount = 0.0f,
                    colorNoiseReductionAmount = 0.10f,
                    sharpnessAmount = 0.0f,
                    detailAmount = 0.0f,
                    contrastAmount = 0.0f,
                    moireReductionAmount = 0.0f,
                    despeckleAmount = 0.0f,
                    outputLinear = false,
                    postToneOp = RawPostToneOp.PROCESS_ZERO_CURVE
                )

                RawDevelopmentStyle.RAW_HDR, RawDevelopmentStyle.NATIVE_LIGHT -> {
                    val hdr = (style == RawDevelopmentStyle.RAW_HDR)
                    val lumaNr = min(0.32, 0.06 + isoNorm.toDouble() * 0.24).toFloat()
                    RawStyleParams(
                        gamutMappingEnabled = true,
                        boostAmount = 0.78f,
                        boostShadowAmount = if (hdr) 0.58f else 0.0f,
                        shadowBias = if (hdr) 0.14f else 0.0f,
                        extendedDynamicRangeAmount = if (hdr) 0.85f else 0.0f,
                        localToneMapAmount = if (hdr) 0.42f else 0.0f,
                        luminanceNoiseReductionAmount = lumaNr,
                        colorNoiseReductionAmount = 0.45f,
                        sharpnessAmount = 0.24f,
                        detailAmount = 0.30f,
                        contrastAmount = 0.12f,
                        moireReductionAmount = 0.25f,
                        despeckleAmount = 0.0f,
                        outputLinear = false,
                        postToneOp = if (hdr) RawPostToneOp.RAW_HDR_HIGHLIGHT_SHADOW else RawPostToneOp.NONE
                    )
                }

                RawDevelopmentStyle.NIGHT_RAW -> RawStyleParams(
                    gamutMappingEnabled = false,
                    boostAmount = 0.0f,
                    boostShadowAmount = 0.0f,
                    shadowBias = 0.0f,
                    extendedDynamicRangeAmount = 0.0f,
                    localToneMapAmount = 0.0f,
                    luminanceNoiseReductionAmount = 0.0f,
                    colorNoiseReductionAmount = 0.15f,
                    sharpnessAmount = 0.0f,
                    detailAmount = 0.0f,
                    contrastAmount = 0.0f,
                    moireReductionAmount = 0.0f,
                    despeckleAmount = 0.0f,
                    outputLinear = true,
                    postToneOp = RawPostToneOp.NONE
                )
            }
        }

        /** Pure colorimetric linear pass-through (zero NR, zero tone mapping, zero curve) for chart calibration tests. */
        val NEUTRAL_LINEAR = RawStyleParams(
            gamutMappingEnabled = false,
            boostAmount = 0.0f,
            boostShadowAmount = 0.0f,
            shadowBias = 0.0f,
            extendedDynamicRangeAmount = 0.0f,
            localToneMapAmount = 0.0f,
            luminanceNoiseReductionAmount = 0.0f,
            colorNoiseReductionAmount = 0.0f,
            sharpnessAmount = 0.0f,
            detailAmount = 0.0f,
            contrastAmount = 0.0f,
            moireReductionAmount = 0.0f,
            despeckleAmount = 0.0f,
            outputLinear = true,
            postToneOp = RawPostToneOp.NONE
        )

        /** Pure colorimetric sRGB pass-through (zero NR, zero tone mapping, straight IEC sRGB OETF) for chart calibration tests. */
        val NEUTRAL_SRGB = NEUTRAL_LINEAR.copy(
            gamutMappingEnabled = true,
            outputLinear = false
        )
    }
}

/**
 * Supported raw Bayer pixel packings.
 */
enum class RawFormat(val code: Int) {
    /** Camera2 `ImageFormat.RAW_SENSOR` / DNG 16-bit unsigned per sample (2 bytes/pixel). */
    RAW16(0),

    /** Camera2 `ImageFormat.RAW10` MIPI CSI-2 packed (4 pixels in 5 bytes, row-stride padded). */
    RAW10(1),

    /** Camera2 `ImageFormat.RAW12` MIPI CSI-2 packed (2 pixels in 3 bytes, row-stride padded). */
    RAW12(2);

    fun minRowBytes(width: Int): Int = when (this) {
        RAW16 -> width * 2
        RAW10 -> ((width + 3) / 4) * 5
        RAW12 -> ((width + 1) / 2) * 3
    }
}

/**
 * Bayer Color Filter Arrangement matching `CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT`.
 *
 * Distinguishes two channel-indexing conventions explicitly:
 * 1. **CFA spatial order** (`cfaPos = (y & 1) * 2 + (x & 1)`): used by `SENSOR_DYNAMIC_BLACK_LEVEL`,
 *    `SENSOR_BLACK_LEVEL_PATTERN`, `SENSOR_NOISE_PROFILE`, and DNG `BlackLevel` 2x2 arrays.
 * 2. **RGGB Camera2 channel order** (`0 = R, 1 = G_even (row y%2==0), 2 = G_odd (row y%2==1), 3 = B`):
 *    used by `STATISTICS_LENS_SHADING_CORRECTION_MAP` and `COLOR_CORRECTION_GAINS` (`RggbChannelVector`).
 * 3. **Demosaic site order** (`0 = R, 1 = Gr (G on R-row), 2 = Gb (G on B-row), 3 = B`): used by
 *    edge-directed demosaicing so horizontal/vertical R and B neighbor axes are always exact.
 */
enum class CfaPattern(
    val camera2Code: Int,
    /** Maps `cfaPos = (y&1)*2 + (x&1)` -> Camera2 `(0=R, 1=G_even, 2=G_odd, 3=B)`. */
    private val rggbMap: IntArray,
    /** Maps `cfaPos = (y&1)*2 + (x&1)` -> demosaic site `(0=R, 1=Gr, 2=Gb, 3=B)`. */
    private val siteMap: IntArray,
    /** Maps `cfaPos = (y&1)*2 + (x&1)` -> DNG `CFAPattern` color `(0=R, 1=G, 2=B)`. */
    val dngPattern: ByteArray
) {
    RGGB(0, intArrayOf(0, 1, 2, 3), intArrayOf(0, 1, 2, 3), byteArrayOf(0, 1, 1, 2)),
    GRBG(1, intArrayOf(1, 0, 3, 2), intArrayOf(1, 0, 3, 2), byteArrayOf(1, 0, 2, 1)),
    GBRG(2, intArrayOf(1, 3, 0, 2), intArrayOf(2, 3, 0, 1), byteArrayOf(1, 2, 0, 1)),
    BGGR(3, intArrayOf(3, 1, 2, 0), intArrayOf(3, 2, 1, 0), byteArrayOf(2, 1, 1, 0));

    /** CFA spatial index `0..3` matching `SENSOR_DYNAMIC_BLACK_LEVEL` and `SENSOR_NOISE_PROFILE`. */
    fun cfaPos(x: Int, y: Int): Int = ((y and 1) shl 1) or (x and 1)

    /** Camera2 `(R=0, G_even=1, G_odd=2, B=3)` channel index for WB gains and Lens Shading Map. */
    fun rggbChannel(x: Int, y: Int): Int = rggbMap[cfaPos(x, y)]

    /** Camera2 `(R=0, G_even=1, G_odd=2, B=3)` channel index for a 2x2 CFA position `0..3`. */
    fun rggbChannelAt(pos: Int): Int = rggbMap[pos and 3]

    /** Demosaic site `(R=0, Gr=1, Gb=2, B=3)` for pixel `(x, y)`. */
    fun bayerSite(x: Int, y: Int): Int = siteMap[cfaPos(x, y)]

    /** Demosaic site `(R=0, Gr=1, Gb=2, B=3)` for a 2x2 CFA position `0..3`. */
    fun bayerSiteAt(pos: Int): Int = siteMap[pos and 3]

    /** Primary RGB index `(0=R, 1=G, 2=B)` for pixel `(x, y)`. */
    fun rgbIndex(x: Int, y: Int): Int = dngPattern[cfaPos(x, y)].toInt()

    /** Primary RGB index `(0=R, 1=G, 2=B)` for a 2x2 CFA position `0..3`. */
    fun rgbIndexAt(pos: Int): Int = dngPattern[pos and 3].toInt()

    /** Returns the effective [CfaPattern] after cropping by top-left offset `(dx, dy)`. */
    fun shifted(dx: Int, dy: Int): CfaPattern {
        val sx = dx and 1
        val sy = dy and 1
        if (sx == 0 && sy == 0) return this
        val p = byteArrayOf(
            dngPattern[cfaPos(0 + sx, 0 + sy)],
            dngPattern[cfaPos(1 + sx, 0 + sy)],
            dngPattern[cfaPos(0 + sx, 1 + sy)],
            dngPattern[cfaPos(1 + sx, 1 + sy)]
        )
        return fromDngPattern(p)
    }

    companion object {
        fun fromCamera2(code: Int): CfaPattern = when (code) {
            0 -> RGGB
            1 -> GRBG
            2 -> GBRG
            3 -> BGGR
            else -> throw IllegalArgumentException("Unsupported Bayer CFA arrangement code: $code")
        }

        fun fromDngPattern(pattern: ByteArray): CfaPattern {
            require(pattern.size >= 4) { "DNG CFAPattern must have at least 4 entries" }
            val a = pattern[0].toInt() and 0xFF
            val b = pattern[1].toInt() and 0xFF
            val c = pattern[2].toInt() and 0xFF
            val d = pattern[3].toInt() and 0xFF
            return when {
                a == 0 && b == 1 && c == 1 && d == 2 -> RGGB
                a == 1 && b == 0 && c == 2 && d == 1 -> GRBG
                a == 1 && b == 2 && c == 0 && d == 1 -> GBRG
                a == 2 && b == 1 && c == 1 && d == 0 -> BGGR
                else -> throw IllegalArgumentException("Unsupported DNG CFAPattern: [$a, $b, $c, $d]")
            }
        }
    }
}

/**
 * Plain integer rectangle (no `android.graphics.Rect` dependency so JVM unit tests need no stubs).
 */
data class RawRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isValid: Boolean get() = left >= 0 && top >= 0 && right > left && bottom > top
}

/**
 * 4-channel Lens Shading Correction map in Android Camera2 `(R, G_even, G_odd, B)` channel order.
 *
 * Layout of [gains]: `gains[ch * cols * rows + row * cols + col]` for `ch in 0..3`.
 * Normalized domain `(originU..originU + (cols-1)*spacingU)` defaults to `[0, 1] x [0, 1]`.
 */
class LensShadingData(
    val cols: Int,
    val rows: Int,
    val gains: FloatArray,
    val originU: Float = 0f,
    val originV: Float = 0f,
    val spacingU: Float = if (cols > 1) 1f / (cols - 1).toFloat() else 1f,
    val spacingV: Float = if (rows > 1) 1f / (rows - 1).toFloat() else 1f
) {
    init {
        require(cols >= 2 && rows >= 2) { "LensShadingData requires at least 2x2 grid, got ${cols}x${rows}" }
        require(gains.size >= 4 * cols * rows) {
            "LensShadingData needs ${4 * cols * rows} floats, got ${gains.size}"
        }
    }

    /** Bilinearly samples the shading gain for channel `ch` (`0=R, 1=G_even, 2=G_odd, 3=B`) at normalized `(u, v)` in `[0, 1]`. */
    fun sample(ch: Int, u: Float, v: Float): Float {
        val gx = if (spacingU > 1e-9f) (u - originU) / spacingU else 0f
        val gy = if (spacingV > 1e-9f) (v - originV) / spacingV else 0f
        val cx = gx.coerceIn(0f, (cols - 1).toFloat())
        val cy = gy.coerceIn(0f, (rows - 1).toFloat())
        val x0 = min(cx.toInt(), cols - 2)
        val y0 = min(cy.toInt(), rows - 2)
        val fx = (cx - x0).coerceIn(0f, 1f)
        val fy = (cy - y0).coerceIn(0f, 1f)
        val base = ch * cols * rows
        val i00 = base + y0 * cols + x0
        val top = gains[i00] * (1f - fx) + gains[i00 + 1] * fx
        val bot = gains[i00 + cols] * (1f - fx) + gains[i00 + cols + 1] * fx
        return top * (1f - fy) + bot * fy
    }
}

/**
 * Plain-data metadata holder carrying everything needed from Camera2 `CaptureResult` /
 * `CameraCharacteristics` or a DNG file so the entire RAW pipeline is testable without a camera.
 *
 * Channel ordering contract:
 * - [blackLevel] (size 4): ordered by CFA 2x2 layout `((y&1)*2 + (x&1))`, matching
 *   `SENSOR_DYNAMIC_BLACK_LEVEL`, `SENSOR_BLACK_LEVEL_PATTERN`, and DNG `BlackLevel`.
 * - [noiseProfile] (size 8): 4 `(S, O)` pairs `[S0, O0, S1, O1, S2, O2, S3, O3]` ordered by CFA
 *   2x2 layout, where variance `sigma^2(x) = S * x + O` on normalized `[0, 1]` linear sensor data.
 * - [wbGains] (size 4, optional): ordered `(R, G_even, G_odd, B)`, matching `COLOR_CORRECTION_GAINS`.
 * - [lensShading] (optional): 4 channels ordered `(R, G_even, G_odd, B)`, matching
 *   `STATISTICS_LENS_SHADING_CORRECTION_MAP` and DNG `OpcodeList2` `GainMap`.
 */
data class RawMeta(
    val cfa: CfaPattern,
    /** Per-CFA-position black level (`[topLeft, topRight, bottomLeft, bottomRight]`). */
    val blackLevel: FloatArray,
    /** Sensor white saturation level in DN (e.g. 1023 for 10-bit, 4095 for 12-bit, 16383 for 14-bit). */
    val whiteLevel: Float,
    /** Optional Camera2 `COLOR_CORRECTION_GAINS` in `(R, G_even, G_odd, B)` order. */
    val wbGains: FloatArray? = null,
    /** Optional Camera2 `COLOR_CORRECTION_TRANSFORM` 3x3 row-major matrix (`CameraWB -> linear sRGB`). */
    val colorCorrectionTransform: FloatArray? = null,
    /** Optional DNG `ColorMatrix1` (3x3 row-major, `XYZ_illum1 -> Camera`). */
    val colorMatrix1: FloatArray? = null,
    /** Optional DNG `ColorMatrix2` (3x3 row-major, `XYZ_illum2 -> Camera`). */
    val colorMatrix2: FloatArray? = null,
    /** Optional DNG `CameraCalibration1` (3x3 row-major). */
    val cameraCalibration1: FloatArray? = null,
    /** Optional DNG `CameraCalibration2` (3x3 row-major). */
    val cameraCalibration2: FloatArray? = null,
    /** Optional DNG `ForwardMatrix1` (3x3 row-major, `CameraWB -> XYZ_D50`). */
    val forwardMatrix1: FloatArray? = null,
    /** Optional DNG `ForwardMatrix2` (3x3 row-major, `CameraWB -> XYZ_D50`). */
    val forwardMatrix2: FloatArray? = null,
    /** Optional DNG `AnalogBalance` (3 floats, default `(1, 1, 1)`). */
    val analogBalance: FloatArray? = null,
    /** EXIF/DNG `CalibrationIlluminant1` code (default 21 = D65). */
    val calibrationIlluminant1: Int = 21,
    /** EXIF/DNG `CalibrationIlluminant2` code (0 if single-illuminant; 17 = StdA). */
    val calibrationIlluminant2: Int = 0,
    /** Optional DNG `AsShotNeutral` / Camera2 `SENSOR_NEUTRAL_COLOR_POINT` (3 floats `(R, G, B)`). */
    val asShotNeutral: FloatArray? = null,
    /** Optional DNG `AsShotWhiteXY` (2 floats `(x, y)`). */
    val asShotWhiteXY: FloatArray? = null,
    /** Optional DNG `BaselineExposure` in EV stops (linear scale = `2^baselineExposure`). */
    val baselineExposure: Float = 0f,
    /**
     * Optional `SENSOR_NOISE_PROFILE` / DNG `NoiseProfile`: 8 floats `[S0, O0, S1, O1, S2, O2, S3, O3]`
     * in CFA 2x2 spatial order. If null, an ISO-derived fallback noise model is computed.
     */
    val noiseProfile: FloatArray? = null,
    /** Optional 4-channel Lens Shading Map in `(R, G_even, G_odd, B)` order. */
    val lensShading: LensShadingData? = null,
    /** True when the sensor/HAL already baked lens shading into the RAW pixels (do not apply twice). */
    val lensShadingApplied: Boolean = false,
    /** Optional DNG `LinearizationTable` mapping raw DN indices to linear DN values. */
    val linearizationTable: FloatArray? = null,
    /** Optional DNG `BlackLevelDeltaH` per active column. */
    val blackLevelDeltaH: FloatArray? = null,
    /** Optional DNG `BlackLevelDeltaV` per active row. */
    val blackLevelDeltaV: FloatArray? = null,
    /** Optional explicit bad/hot pixel coordinates packed as `[x0, y0, x1, y1, ...]` relative to active array. */
    val hotPixels: IntArray? = null,
    /** Optional DNG `FixBadPixelsConstant` sentinel DN value (`< 0` = disabled). */
    val badPixelConstant: Int = -1,
    /** Optional DNG `DefaultCropOrigin` + `DefaultCropSize` inside active array. */
    val defaultCrop: RawRect? = null,
    /** Raw sensor ISO sensitivity (`SENSOR_SENSITIVITY`, NOT including `postRawSensitivityBoost`; accepts values > declared max). */
    val iso: Float = 100f,
    /** Camera2 `CONTROL_POST_RAW_SENSITIVITY_BOOST` percentage (`100` = 1.0x, `200` = 2.0x; applied AFTER merge, not in RAW data). */
    val postRawSensitivityBoost: Int = 100,
    /** Exposure time in nanoseconds (`SENSOR_EXPOSURE_TIME`). */
    val exposureTimeNs: Long = 10_000_000L,
    /** Lens f-number (`LENS_APERTURE`). */
    val aperture: Float = 1.8f,
    /** Physical focal length in mm (`LENS_FOCAL_LENGTH`). */
    val focalLengthMm: Float = 0f,
    /** EXIF orientation (`1..8`; unknown values like vivo's `9` are normalized to `1`). */
    val orientation: Int = 1,
    /** Optional camera make/model metadata for DNG writing. */
    val make: String = "",
    val model: String = "",
    /** If true, prefer DNG ForwardMatrix/ColorMatrix over [colorCorrectionTransform] even if both are set. */
    val preferDngMatrices: Boolean = false
) {
    /**
     * Returns an 8-float `[S0, O0, S1, O1, S2, O2, S3, O3]` noise profile in CFA order,
     * falling back to a monotonic ISO-scaled Poisson-Gaussian model that accepts arbitrary high ISOs.
     */
    fun effectiveNoiseProfile(): FloatArray {
        val np = noiseProfile
        if (np != null && np.size >= 8 && np.all { it.isFinite() && it >= 0f } &&
            (np[0] > 0f || np[1] > 0f || np[2] > 0f || np[3] > 0f)
        ) {
            return np.copyOf(8)
        }
        val safeIso = if (iso.isFinite() && iso > 0f) iso else 100f
        // Calibrated fallback matching measured mobile 10/12-bit sensors (including ISO > 50,000)
        val shot = (safeIso * 2.3e-7f).coerceAtLeast(1e-6f)
        val read = (2.0e-7f + safeIso * 4.0e-12f).coerceAtLeast(1e-8f)
        return floatArrayOf(shot, read, shot, read, shot, read, shot, read)
    }

    /**
     * Raw sensor exposure product (`exposureSec * sensorIso`) for burst frame equalization.
     * Deliberately excludes [postRawSensitivityBoost] because RAW pixel data does not include post-RAW boost.
     */
    fun exposureProduct(): Double = RawExposureMath.sensorExposureProduct(exposureTimeNs, iso)

    /**
     * Effective ISO (`sensorIso * postRawSensitivityBoost / 100`) used for ISO-dependent noise reduction.
     */
    fun effectiveIso(): Float = RawExposureMath.effectiveIso(iso, postRawSensitivityBoost)

    /** Linear gain from [postRawSensitivityBoost] (`boost / 100`, applied after merge). */
    fun postRawLinearGain(): Float = RawExposureMath.postRawLinearGain(postRawSensitivityBoost)

    /** Returns normalized EXIF orientation in `1..8` (maps unknown values like `0` or `9` to `1`). */
    fun normalizedOrientation(): Int = if (orientation in 1..8) orientation else 1
}

/**
 * Plain, JVM-testable exposure and post-RAW boost arithmetic shared between Camera2 metadata,
 * HDR+ burst equalization, and post-merge gain application.
 */
object RawExposureMath {
    /** Raw sensor exposure product (`exposureSec * sensorIso`), ignoring `CONTROL_POST_RAW_SENSITIVITY_BOOST`. */
    fun sensorExposureProduct(exposureTimeNs: Long, sensorIso: Float): Double {
        val t = if (exposureTimeNs > 0L) exposureTimeNs * 1e-9 else 0.01
        val s = if (sensorIso.isFinite() && sensorIso > 0f) sensorIso.toDouble() else 100.0
        return t * s
    }

    /** Effective photographic ISO (`sensorIso * postRawSensitivityBoost / 100`) for ISO-dependent NR. */
    fun effectiveIso(sensorIso: Float, postRawSensitivityBoost: Int): Float {
        val s = if (sensorIso.isFinite() && sensorIso > 0f) sensorIso else 100f
        val b = if (postRawSensitivityBoost > 0) postRawSensitivityBoost else 100
        return max(1f, s * (b / 100.0f))
    }

    /** Linear digital gain represented by Camera2 `CONTROL_POST_RAW_SENSITIVITY_BOOST` (`100` -> `1.0f`). */
    fun postRawLinearGain(postRawSensitivityBoost: Int): Float {
        val b = if (postRawSensitivityBoost > 0) postRawSensitivityBoost else 100
        return b / 100.0f
    }

    /**
     * Combined post-merge linear exposure gain:
     * `2^baselineExposureEv * (postRawSensitivityBoost / 100) * burstExposureGain`.
     *
     * Applied after Bayer HDR+ merge (before denoising and tone mapping) so post-RAW boost and
     * underexposed HDR+ bursts (`HdrBurstPlan.hdrRatio`) restore target photographic brightness.
     */
    fun totalPostMergeLinearGain(
        baselineExposureEv: Float,
        postRawSensitivityBoost: Int,
        burstExposureGain: Float = 1.0f
    ): Float {
        val base = Math.pow(2.0, baselineExposureEv.toDouble()).toFloat()
        val boost = postRawLinearGain(postRawSensitivityBoost)
        val hdr = if (burstExposureGain.isFinite() && burstExposureGain > 0f) burstExposureGain else 1.0f
        return base * boost * hdr
    }
}

/**
 * Single raw Bayer sensor frame backed by a [ByteBuffer] (direct buffer or mapped file so full
 * resolution frames do not live on the Java heap).
 *
 * Always respects [rowStride] (in bytes), including padded `RAW10` and `RAW12` rows.
 */
class RawFrame(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val format: RawFormat,
    val buffer: ByteBuffer,
    val cfa: CfaPattern,
    val activeArray: RawRect = RawRect(0, 0, width, height),
    val meta: RawMeta,
    val bigEndian: Boolean = false,
    private val closeAction: (() -> Unit)? = null
) : AutoCloseable {
    init {
        require(width >= 2 && height >= 2) { "RawFrame dimensions must be >= 2x2, got ${width}x${height}" }
        val minStride = format.minRowBytes(width)
        require(rowStride >= minStride) {
            "RawFrame rowStride ($rowStride) < minimum ($minStride) for $format width=$width"
        }
        require(activeArray.isValid && activeArray.right <= width && activeArray.bottom <= height) {
            "Invalid activeArray $activeArray for ${width}x${height}"
        }
        val minBytes = rowStride.toLong() * (height - 1).toLong() + minStride.toLong()
        require(buffer.remaining().toLong() >= minBytes) {
            "RawFrame buffer has ${buffer.remaining()} bytes, need at least $minBytes"
        }
    }

    /** Even-aligned active width (Bayer 2x2 aligned). */
    val activeWidth: Int get() = activeArray.width and 1.inv()

    /** Even-aligned active height (Bayer 2x2 aligned). */
    val activeHeight: Int get() = activeArray.height and 1.inv()

    /** Effective CFA pattern at the top-left of [activeArray]. */
    val effectiveCfa: CfaPattern get() = cfa.shifted(activeArray.left, activeArray.top)

    /** Reads one raw unsigned DN pixel at full-buffer coordinates `(x, y)` without mutating [buffer] position. */
    fun readRawDn(x: Int, y: Int): Int {
        val basePos = buffer.position()
        val rowOff = basePos + y * rowStride
        return when (format) {
            RawFormat.RAW16 -> {
                val b0 = buffer.get(rowOff + x * 2).toInt() and 0xFF
                val b1 = buffer.get(rowOff + x * 2 + 1).toInt() and 0xFF
                if (bigEndian) (b0 shl 8) or b1 else b0 or (b1 shl 8)
            }
            RawFormat.RAW10 -> {
                val group = x shr 2
                val idx = x and 3
                val off = rowOff + group * 5
                val msb = buffer.get(off + idx).toInt() and 0xFF
                val lsbByte = buffer.get(off + 4).toInt() and 0xFF
                val lsb = (lsbByte ushr (idx * 2)) and 0x03
                (msb shl 2) or lsb
            }
            RawFormat.RAW12 -> {
                val group = x shr 1
                val idx = x and 1
                val off = rowOff + group * 3
                val msb = buffer.get(off + idx).toInt() and 0xFF
                val lsbByte = buffer.get(off + 2).toInt() and 0xFF
                val lsb = (lsbByte ushr (idx * 4)) and 0x0F
                (msb shl 4) or lsb
            }
        }
    }

    /** Creates a direct native-order slice covering rows `[startRow, startRow + rowCount)` for GPU SSBO upload. */
    fun sliceRowsForGpu(startRow: Int, rowCount: Int): ByteBuffer {
        val basePos = buffer.position()
        val byteStart = basePos + startRow * rowStride
        val rawBytes = if (rowCount <= 0) 0 else (rowCount - 1) * rowStride + format.minRowBytes(width)
        val alignedBytes = (rawBytes + 3) and 3.inv()
        val available = buffer.limit() - byteStart
        if (buffer.isDirect && available >= alignedBytes) {
            val dup = buffer.duplicate()
            dup.position(byteStart)
            dup.limit(byteStart + alignedBytes)
            return dup.slice().order(ByteOrder.nativeOrder())
        }
        val copy = ByteBuffer.allocateDirect(max(4, alignedBytes)).order(ByteOrder.nativeOrder())
        val dup = buffer.duplicate()
        val toCopy = min(rawBytes, available)
        dup.position(byteStart)
        dup.limit(byteStart + toCopy)
        copy.put(dup)
        while (copy.position() < alignedBytes) copy.put(0)
        copy.rewind()
        return copy
    }

    override fun close() {
        closeAction?.invoke()
    }
}

/**
 * Per-stage wall-clock timing breakdown (milliseconds) measured at runtime.
 */
data class RawTiming(
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val style: RawDevelopmentStyle,
    val usedStrips: Boolean,
    val unpackMs: Double = 0.0,
    val alignMs: Double = 0.0,
    val mergeMs: Double = 0.0,
    val correctDemosaicColorMs: Double = 0.0,
    val denoiseToneSharpenMs: Double = 0.0,
    val postOpMs: Double = 0.0,
    val totalMs: Double = 0.0
) {
    fun format(): String = buildString {
        append("RAW ${width}x${height} x$frameCount [$style")
        if (usedStrips) append(", strips")
        append("] total=${"%.1f".format(totalMs)} ms (")
        append("unpack=${"%.1f".format(unpackMs)} ")
        if (frameCount > 1) {
            append("align=${"%.1f".format(alignMs)} ")
            append("merge=${"%.1f".format(mergeMs)} ")
        }
        append("demosaic+color=${"%.1f".format(correctDemosaicColorMs)} ")
        append("style=${"%.1f".format(denoiseToneSharpenMs)} ")
        append("post=${"%.1f".format(postOpMs)} ms)")
    }
}

/**
 * Per-frame alignment diagnostic summary returned by HDR+ burst merge.
 */
data class FrameAlignmentStats(
    val frameIndex: Int,
    val meanDxFullPx: Float,
    val meanDyFullPx: Float,
    val medianDxFullPx: Float,
    val medianDyFullPx: Float
)

/**
 * Result returned by [RawDeveloper]. Callers own [image] and must close it.
 */
data class RawDevelopResult(
    val image: GpuImage,
    val timing: RawTiming,
    val referenceFrameIndex: Int = 0,
    val mergedFrames: Int = 1,
    val usedStrips: Boolean = false,
    val alignmentStats: List<FrameAlignmentStats> = emptyList()
) : AutoCloseable {
    override fun close() = image.close()
}
