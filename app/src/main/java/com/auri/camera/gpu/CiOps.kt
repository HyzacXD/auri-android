package com.auri.camera.gpu

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * OpenGL ES 3.1 compute equivalents of all Apple Core Image filters used by the iOS app.
 *
 * Every function:
 * - Runs on the active [Gpu] thread (call inside `GpuContext.run { ... }` or `submit { ... }`).
 * - Leaves its input [GpuImage] untouched and returns a newly acquired pooled [Fmt.RGBA16F]
 *   [GpuImage] (caller owns and must close it).
 * - Operates in Auri's pixel contract: origin top-left, row 0 = top, straight (unpremultiplied)
 *   alpha, extended-range half float (`linear = false` sRGB-encoded unless specified otherwise).
 * - Uses the documented Core Image or industry-standard specification where published; where Apple
 *   does not publish the exact Core Image formula, the implementation is explicitly marked as an
 *   approximation, not verified against Core Image.
 */
object CiOps {

    /**
     * `CIColorControls` — saturation, brightness, and contrast.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * channel weights or operation order of `CIColorControls`):
     * 1. `luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722))` (ITU-R BT.709)
     * 2. `rgb = mix(vec3(luma), rgb, saturation)`
     * 3. `rgb = (rgb - 0.5) * contrast + 0.5 + brightness`
     *
     * Identity: `saturation = 1f, brightness = 0f, contrast = 1f`.
     * iOS call-site ranges: `saturation in [0, 1.4]`, `brightness in [-0.18, 0.05]`, `contrast in [1.0, 1.26]`.
     */
    fun colorControls(
        gpu: Gpu,
        input: GpuImage,
        saturation: Float = 1f,
        brightness: Float = 0f,
        contrast: Float = 1f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_color_controls.comp", listOf(out), listOf(input)) {
            float("uSaturation", saturation)
            float("uBrightness", brightness)
            float("uContrast", contrast)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIColorMatrix` — 4×4 affine RGBA transform with bias vector.
     *
     * Formula (documented Apple Core Image `CIColorMatrix`):
     * `out = vec4(dot(c, rVector), dot(c, gVector), dot(c, bVector), dot(c, aVector)) + biasVector`
     * Negative RGB outputs are clamped to `>= 0.0` (required by iOS `ImagePipeline.applyHalation`
     * which uses `gain = 2.8, bias = -1.85` directly before Gaussian blur to threshold highlights),
     * while extended-range values `> 1.0` are preserved (used by `LeicaReferenceAndTone` white
     * balance gains `nr/ng/nb > 1`). Alpha is clamped to `[0, 1]`.
     *
     * Identity: diagonal `(1,0,0,0), (0,1,0,0), (0,0,1,0), (0,0,0,1)`, bias `(0,0,0,0)`.
     */
    fun colorMatrix(
        gpu: Gpu,
        input: GpuImage,
        rVector: FloatArray = floatArrayOf(1f, 0f, 0f, 0f),
        gVector: FloatArray = floatArrayOf(0f, 1f, 0f, 0f),
        bVector: FloatArray = floatArrayOf(0f, 0f, 1f, 0f),
        aVector: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
        biasVector: FloatArray = floatArrayOf(0f, 0f, 0f, 0f)
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_color_matrix.comp", listOf(out), listOf(input)) {
            vec4("uR", rVector)
            vec4("uG", gVector)
            vec4("uB", bVector)
            vec4("uA", aVector)
            vec4("uBias", biasVector)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIExposureAdjust` — photographic EV gain.
     *
     * Formula (documented Apple Core Image `CIExposureAdjust`):
     * `out.rgb = in.rgb * exp2(ev)` (unbounded extended float; alpha unchanged).
     *
     * Identity: `ev = 0f`.
     * iOS call-site ranges: `ev in [-3.0, +4.0]` (Lab exposure in linear light, alignment proxy).
     */
    fun exposureAdjust(
        gpu: Gpu,
        input: GpuImage,
        ev: Float = 0f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_exposure_adjust.comp", listOf(out), listOf(input)) {
            float("uEv", ev)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIGammaAdjust` — power-law gamma adjustment.
     *
     * Formula (documented Apple Core Image `CIGammaAdjust`):
     * `out.rgb = sign(in.rgb) * pow(abs(in.rgb), power)` (guarded at `0.0` to avoid ES `pow(0, p)` NaN).
     *
     * Identity: `power = 1f`.
     * iOS call-site ranges: `power = 2^(-0.5 * toneNorm) in [0.707, 1.414]`.
     */
    fun gammaAdjust(
        gpu: Gpu,
        input: GpuImage,
        power: Float = 1f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_gamma_adjust.comp", listOf(out), listOf(input)) {
            float("uPower", power)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIVibrance` — saturation-adaptive color boost with gentle skin-tone protection.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * `CIVibrance` kernel):
     * Scales chroma proportionally to `(1 - currentChroma)` so muted colors gain richness without
     * clipping already-saturated hues, with soft attenuation on warm skin hues for positive [amount].
     *
     * Identity: `amount = 0f`.
     * iOS call-site ranges: `amount in [-0.65, +0.65]`.
     */
    fun vibrance(
        gpu: Gpu,
        input: GpuImage,
        amount: Float = 0f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_vibrance.comp", listOf(out), listOf(input)) {
            float("uAmount", amount)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIToneCurve` — 5-point natural cubic spline applied per RGB channel.
     *
     * Formula (documented Apple Core Image `CIToneCurve`):
     * Natural cubic spline (`S''(x0) = S''(x4) = 0`) through the 5 control points; inputs outside
     * `[p0.x, p4.x]` clamp to `[p0.y, p4.y]`.
     *
     * Identity: `(0,0), (0.25,0.25), (0.5,0.5), (0.75,0.75), (1,1)`.
     * iOS call-site: RAW Process Zero analog highlight shoulder `(0,0), (0.25,0.245), (0.5,0.51), (0.78,0.79), (1,0.992)`.
     */
    fun toneCurve(
        gpu: Gpu,
        input: GpuImage,
        p0: Point2F = Point2F(0f, 0f),
        p1: Point2F = Point2F(0.25f, 0.25f),
        p2: Point2F = Point2F(0.5f, 0.5f),
        p3: Point2F = Point2F(0.75f, 0.75f),
        p4: Point2F = Point2F(1f, 1f)
    ): GpuImage {
        val spline = ToneCurveSpline.solve(p0, p1, p2, p3, p4)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_tone_curve.comp", listOf(out), listOf(input)) {
            floatArray("uX", spline.x)
            floatArray("uY", spline.y)
            vec4Array("uCoeff", spline.coeffs)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CITemperatureAndTint` — Bradford chromatic adaptation between source and target white points.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * CCT/tint chromaticity mapping of `CITemperatureAndTint`): uses Kang et al. (2002) Planckian
     * locus + CIE 1960 UCS perpendicular Duv shift for tint + ICC Bradford LMS adaptation in linear
     * sRGB (IEC 61966-2-1 D65), converting working sRGB to linear light and back.
     *
     * Identity: `neutralTemp == targetNeutralTemp && neutralTint == targetNeutralTint` (default `6500K, 0`).
     * iOS call-site: `leica_blue` uses `neutral = (6500, 0)`, `targetNeutral = (6500 + 2800*t, 0)` (cooler/bluer).
     */
    fun temperatureAndTint(
        gpu: Gpu,
        input: GpuImage,
        neutralTemp: Float = 6500f,
        neutralTint: Float = 0f,
        targetNeutralTemp: Float = 6500f,
        targetNeutralTint: Float = 0f
    ): GpuImage {
        val mat = TemperatureTintMath.adaptationMatrixColumnMajor(
            neutralTemp, neutralTint, targetNeutralTemp, targetNeutralTint
        )
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_temperature_tint.comp", listOf(out), listOf(input)) {
            mat3("uAdaptMat", mat)
            bool("uInputLinear", input.linear)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CISepiaTone` — warm monochrome sepia matrix blended by [intensity].
     *
     * Formula (W3C Filter Effects Level 1 `sepia()` matrix; approximation, not verified against
     * Core Image):
     * `sepia = (0.393R+0.769G+0.189B, 0.349R+0.686G+0.168B, 0.272R+0.534G+0.131B)`
     * `out.rgb = mix(rgb, sepia, clamp(intensity, 0, 1))`.
     *
     * Identity: `intensity = 0f`.
     * iOS call-site: `leica_sepia` uses `intensity = 0.78 * t` (`0..0.78`).
     */
    fun sepiaTone(
        gpu: Gpu,
        input: GpuImage,
        intensity: Float = 1f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_sepia_tone.comp", listOf(out), listOf(input)) {
            float("uIntensity", intensity)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CISharpenLuminance` — luminance-only unsharp mask preserving hue/chroma.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * radius-to-sigma mapping or kernel of `CISharpenLuminance`):
     * Blurs input with `sigma = max(0.35, radius * 0.5)` and adds
     * `sharpness * (luma(src) - luma(blurred))` equally to R, G, and B.
     *
     * Identity: `sharpness = 0f`.
     * iOS call-site ranges: `sharpness in [0.18, 1.1]`, `radius in [1.0, 1.6]`.
     */
    fun sharpenLuminance(
        gpu: Gpu,
        input: GpuImage,
        sharpness: Float = 0.4f,
        radius: Float = 1.6f
    ): GpuImage {
        if (abs(sharpness) < 1e-6f || radius <= 0f) {
            return copy(gpu, input)
        }
        val sigma = max(0.35f, radius * 0.5f)
        return gaussianBlur(gpu, input, sigma).use { blurred ->
            val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
            gpu.dispatch("ci_sharpen_luminance.comp", listOf(out), listOf(input, blurred)) {
                float("uSharpness", sharpness)
            }
            gpu.barrier()
            out
        }
    }

    /**
     * `CIGaussianBlur` — separable 2-pass Gaussian blur with clamped-to-edge boundary.
     *
     * Formula (documented Apple Core Image `CIGaussianBlur`):
     * `radius` is Gaussian standard deviation σ in pixels (`exp(-x^2 / (2 * radius^2))`, normalized).
     * For `radius <= 12f`, runs exact full-resolution separable 2-pass blur using bilinear tap
     * pairing. Larger radii (halation, up to 135 px) are blurred on block averages small enough for that, with a
     * margin that repeats the edge pixels, and enlarged again.
     *
     * Identity: `radius <= 0f`.
     * iOS call-site ranges: `radius in [3.0, 135.0]`.
     */
    fun gaussianBlur(
        gpu: Gpu,
        input: GpuImage,
        radius: Float = 10f
    ): GpuImage {
        if (radius <= 0f) {
            return copy(gpu, input)
        }
        if (radius <= 12f || (input.width <= 16 && input.height <= 16)) {
            return separableGaussianDirect(gpu, input, radius)
        }

        var factor = 2
        while (radius / factor > 12f) factor *= 2
        val pad = ceil(3f * radius / factor).toInt() + 1
        return reduceBlocks(gpu, input, factor, pad).use { small ->
            separableGaussianDirect(gpu, small, radius / factor).use { blurred ->
                expandBlocks(gpu, blurred, input.width, input.height, factor, pad)
            }
        }
    }

    /**
     * Averages blocks of [factor] pixels, with [pad] more blocks on every side that repeat the edge pixels. A blur of
     * the result then sees the same surroundings as a blur of the endlessly continued picture.
     */
    fun reduceBlocks(gpu: Gpu, input: GpuImage, factor: Int, pad: Int): GpuImage {
        val out = gpu.image(
            (input.width + factor - 1) / factor + 2 * pad, (input.height + factor - 1) / factor + 2 * pad,
            Fmt.RGBA16F, linear = input.linear
        )
        reduceBlocks(gpu, input, out, factor, pad, input.width, input.height, 0, 0, input.height)
        return out
    }

    /** Adds the blocks that start in rows `[coreY0, coreY1)` of a larger picture; [strip] begins at row [stripY] of it. */
    internal fun reduceBlocks(
        gpu: Gpu, strip: GpuImage, out: GpuImage, factor: Int, pad: Int,
        fullWidth: Int, fullHeight: Int, stripY: Int, coreY0: Int, coreY1: Int
    ) {
        gpu.dispatch("block_reduce.comp", listOf(out), listOf(strip)) {
            ivec2("uFullSize", fullWidth, fullHeight)
            int("uStripY", stripY)
            int("uCoreY0", coreY0)
            int("uCoreY1", coreY1)
            int("uFactor", factor)
            int("uPad", pad)
        }
        gpu.barrier()
    }

    /** Smoothly enlarges a [reduceBlocks] result to [width] x [height], starting at row [stripY] of the full picture. */
    fun expandBlocks(gpu: Gpu, small: GpuImage, width: Int, height: Int, factor: Int, pad: Int, stripY: Int = 0): GpuImage {
        val out = gpu.image(width, height, Fmt.RGBA16F, linear = small.linear)
        gpu.dispatch("block_expand.comp", listOf(out), listOf(small)) {
            int("uStripY", stripY)
            int("uFactor", factor)
            int("uPad", pad)
        }
        gpu.barrier()
        return out
    }

    private fun separableGaussianDirect(gpu: Gpu, input: GpuImage, sigma: Float): GpuImage {
        val src = if (input.format.supportsLinearFilter) input else copy(gpu, input)
        val ownsSrc = src !== input
        val taps = GaussianKernel.linearTaps(sigma)
        val tmp = gpu.image(src.width, src.height, Fmt.RGBA16F, linear = src.linear)
        val out = gpu.image(src.width, src.height, Fmt.RGBA16F, linear = src.linear)
        try {
            // Horizontal pass
            gpu.dispatch("ci_gaussian_blur_1d.comp", listOf(tmp), listOf(src)) {
                vec2("uDir", 1f / src.width.toFloat(), 0f)
                int("uTapCount", taps.count)
                floatArray("uOffsets", taps.offsets)
                floatArray("uWeights", taps.weights)
            }
            gpu.barrier()
            // Vertical pass
            gpu.dispatch("ci_gaussian_blur_1d.comp", listOf(out), listOf(tmp)) {
                vec2("uDir", 0f, 1f / src.height.toFloat())
                int("uTapCount", taps.count)
                floatArray("uOffsets", taps.offsets)
                floatArray("uWeights", taps.weights)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        } finally {
            tmp.close()
            if (ownsSrc) src.close()
        }
    }

    /**
     * `CIBloom` — Summilux-style highlight glow bloom.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * `CIBloom` kernel):
     * Blurs the image with Gaussian `sigma = radius`, squares the blurred highlights (`b * b * intensity`)
     * so deep shadows stay clean, and screens the glow over the original image while preserving
     * extended-range highlights above `1.0`.
     *
     * Identity: `intensity == 0f` (or `radius <= 0f`).
     * iOS call-site: `intensity in [0.006, 0.65]`, `radius = longEdge * 0.014`.
     */
    fun bloom(
        gpu: Gpu,
        input: GpuImage,
        radius: Float = 10f,
        intensity: Float = 0.5f
    ): GpuImage {
        if (intensity <= 0f || radius <= 0f) {
            return copy(gpu, input)
        }
        return gaussianBlur(gpu, input, radius).use { bloomWithBlur(gpu, input, it, intensity) }
    }

    /** [bloom] with a blur of [input] that the caller already has. */
    fun bloomWithBlur(gpu: Gpu, input: GpuImage, blurred: GpuImage, intensity: Float): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_bloom.comp", listOf(out), listOf(input, blurred)) {
            float("uIntensity", intensity)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIHighlightShadowAdjust` — tonal shadow lift and highlight recovery.
     *
     * Formula (approximation, not verified against Core Image — Apple does not publish the exact
     * `CIHighlightShadowAdjust` kernel; parameter ranges match Apple's documented semantics):
     * - [shadowAmount] in `[-1, 1]`: `0f` = identity, `> 0` lifts shadows via smooth `(1 - L)^2`
     *   exponential gain (`2^(shadowAmount * 1.2 * (1 - L)^2)`).
     * - [highlightAmount] in `[0, 1]`: **`1f` = identity**, `< 1` recovers/compresses highlights via
     *   `2^(-(1 - highlightAmount) * 0.85 * L^2)` plus smooth shoulder compression for HDR `L > 1`.
     * - Optional [radius] `> 0` uses a locally blurred luminance guide for local tone mapping.
     *
     * Identity: `shadowAmount = 0f, highlightAmount = 1f`.
     * iOS call-sites: `(0.18, 0.86)` for RAW HDR polish; `(0.0, 0.55)` for alignment proxy rolloff.
     */
    fun highlightShadowAdjust(
        gpu: Gpu,
        input: GpuImage,
        shadowAmount: Float = 0f,
        highlightAmount: Float = 1f,
        radius: Float = 0f
    ): GpuImage {
        if (abs(shadowAmount) < 1e-6f && abs(highlightAmount - 1f) < 1e-6f) {
            return copy(gpu, input)
        }
        val localGuide: GpuImage? = if (radius > 0f) gaussianBlur(gpu, input, radius) else null
        try {
            val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
            val inputs = if (localGuide != null) listOf(input, localGuide) else listOf(input, input)
            gpu.dispatch("ci_highlight_shadow.comp", listOf(out), inputs) {
                float("uShadowAmount", shadowAmount)
                float("uHighlightAmount", highlightAmount)
                bool("uUseLocalMask", localGuide != null)
            }
            gpu.barrier()
            return out
        } finally {
            localGuide?.close()
        }
    }

    /**
     * `CIScreenBlendMode` — W3C/PDF Screen blend compositing [foreground] over [background].
     *
     * Formula (documented W3C / Core Image `CIScreenBlendMode`):
     * `B(cb, cs) = 1 - (1 - cb) * (1 - cs)` with straight-alpha Porter-Duff compositing and
     * extended-range highlight preservation (`max(blended, bg)`).
     *
     * Identity: `foreground = (0, 0, 0, a)` or `foreground.a = 0`.
     */
    fun screenBlend(
        gpu: Gpu,
        foreground: GpuImage,
        background: GpuImage
    ): GpuImage {
        val out = gpu.image(background.width, background.height, Fmt.RGBA16F, linear = background.linear)
        gpu.dispatch("ci_screen_blend.comp", listOf(out), listOf(foreground, background))
        gpu.barrier()
        return out
    }

    /**
     * `CISoftLightBlendMode` — W3C/ISO 32000-1 Soft Light compositing [foreground] over [background].
     *
     * Formula (documented W3C / PDF / Core Image `CISoftLightBlendMode`):
     * - `D(cb) = ((16*cb - 12)*cb + 4)*cb` if `cb <= 0.25`, else `sqrt(cb)`
     * - `B(cb, cs) = cb - (1 - 2*cs)*cb*(1 - cb)` if `cs <= 0.5`, else `cb + (2*cs - 1)*(D(cb) - cb)`
     * Composited with straight-alpha Porter-Duff over [background].
     *
     * Identity: `foreground = (0.5, 0.5, 0.5, a)` or `foreground.a = 0`.
     */
    fun softLightBlend(
        gpu: Gpu,
        foreground: GpuImage,
        background: GpuImage
    ): GpuImage {
        val out = gpu.image(background.width, background.height, Fmt.RGBA16F, linear = background.linear)
        gpu.dispatch("ci_soft_light_blend.comp", listOf(out), listOf(foreground, background))
        gpu.barrier()
        return out
    }

    /**
     * `CIDissolveTransition` — linear cross-dissolve between [input] and [target].
     *
     * Formula (documented Core Image `CIDissolveTransition`):
     * `out = mix(input, target, clamp(time, 0, 1))`.
     *
     * Identity: `time = 0f` returns [input]; `time = 1f` returns [target].
     */
    fun dissolve(
        gpu: Gpu,
        input: GpuImage,
        target: GpuImage,
        time: Float = 0.5f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_dissolve.comp", listOf(out), listOf(input, target)) {
            float("uTime", time)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIAdditionCompositing` — additive blend of [foreground] and [background].
     *
     * Formula (documented Core Image `CIAdditionCompositing`):
     * `out.rgb = fg.rgb * fg.a + bg.rgb * bg.a`, `out.a = clamp(fg.a + bg.a * (1 - fg.a), 0, 1)`.
     *
     * Identity: `foreground = (0, 0, 0, a)`.
     */
    fun addition(
        gpu: Gpu,
        foreground: GpuImage,
        background: GpuImage
    ): GpuImage {
        val out = gpu.image(background.width, background.height, Fmt.RGBA16F, linear = background.linear)
        gpu.dispatch("ci_addition.comp", listOf(out), listOf(foreground, background))
        gpu.barrier()
        return out
    }

    /**
     * `CIColorCubeWithColorSpace` — hardware-trilinear 3D LUT lookup with optional [strength] mix.
     *
     * Formula (documented Core Image `CIColorCube`):
     * Half-texel inset sampling `coord = clamp(rgb, 0, 1) * (N - 1) / N + 0.5 / N` into `GL_TEXTURE_3D`,
     * mixed with input by `clamp(strength, 0, 1)`.
     *
     * Identity: identity 3D LUT (at any [strength]) or `strength = 0f`.
     */
    fun colorCube(
        gpu: Gpu,
        input: GpuImage,
        lut: Lut3D,
        strength: Float = 1f
    ): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_color_cube.comp", listOf(out), listOf(input, lut)) {
            int("uLutSize", lut.size)
            float("uStrength", strength)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CILanczosScaleTransform` — separable 2-pass Lanczos-3 resampling.
     *
     * Formula (documented Apple Core Image `CILanczosScaleTransform`):
     * `scaleY = scale`, `scaleX = scale * aspectRatio`, kernel `L(x) = sinc(x) * sinc(x / 3)`
     * with anti-aliased support widening (`support = 3 / min(1, axisScale)`) and normalized weights.
     * Multi-stage halving is automatically used for extreme downscales (`scale < 0.25`, e.g.
     * `NativeLightEngine` downscaling 12MP/48MP to 64×48) so tap counts stay bounded with full
     * anti-aliasing.
     *
     * Identity: `scale = 1f, aspectRatio = 1f` (and unchanged dimensions).
     */
    fun lanczosScale(
        gpu: Gpu,
        input: GpuImage,
        scale: Float = 1f,
        aspectRatio: Float = 1f,
        outputWidth: Int? = null,
        outputHeight: Int? = null
    ): GpuImage {
        require(scale > 0f && aspectRatio > 0f) {
            "lanczosScale requires positive scale ($scale) and aspectRatio ($aspectRatio)"
        }
        val targetW = outputWidth ?: max(1, (input.width * scale * aspectRatio).roundToInt())
        val targetH = outputHeight ?: max(1, (input.height * scale).roundToInt())

        if (targetW == input.width && targetH == input.height) {
            return copy(gpu, input)
        }

        // Progressive anti-aliased downscale stages if shrinking more than 4x along either axis
        var current = input
        var ownsCurrent = false
        try {
            while (current.width > targetW * 4 || current.height > targetH * 4) {
                val nextW = max(targetW, (current.width + 1) / 2)
                val nextH = max(targetH, (current.height + 1) / 2)
                val stepped = lanczos2Pass(gpu, current, nextW, nextH)
                if (ownsCurrent) current.close()
                current = stepped
                ownsCurrent = true
            }
            val result = lanczos2Pass(gpu, current, targetW, targetH)
            if (ownsCurrent) current.close()
            return result
        } catch (t: Throwable) {
            if (ownsCurrent) current.close()
            throw t
        }
    }

    private fun lanczos2Pass(gpu: Gpu, input: GpuImage, dstW: Int, dstH: Int): GpuImage {
        val mid = gpu.image(dstW, input.height, Fmt.RGBA16F, linear = input.linear)
        val out = gpu.image(dstW, dstH, Fmt.RGBA16F, linear = input.linear)
        try {
            // Horizontal pass: input.width -> dstW
            gpu.dispatch("ci_lanczos_1d.comp", listOf(mid), listOf(input)) {
                int("uAxis", 0)
                ivec2("uSrcSize", input.width, input.height)
                ivec2("uDstSize", dstW, input.height)
            }
            gpu.barrier()
            // Vertical pass: input.height -> dstH
            gpu.dispatch("ci_lanczos_1d.comp", listOf(out), listOf(mid)) {
                int("uAxis", 1)
                ivec2("uSrcSize", dstW, input.height)
                ivec2("uDstSize", dstW, dstH)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        } finally {
            mid.close()
        }
    }

    /**
     * `CIPerspectiveTransform` — finite-extent projective quadrilateral warp.
     *
     * Formula (documented projective homography in Auri's top-left pixel coordinates):
     * Maps source corners `(0, 0) -> topLeft`, `(w, 0) -> topRight`, `(0, h) -> bottomLeft`,
     * `(w, h) -> bottomRight`. Out-of-frame pixels write transparent black `(0, 0, 0, 0)` (finite
     * extent, matching `ImagePipeline.swift` homography alignment requirements).
     *
     * Identity: `topLeft=(0,0), topRight=(w,0), bottomLeft=(0,h), bottomRight=(w,h)`.
     */
    fun perspectiveTransform(
        gpu: Gpu,
        input: GpuImage,
        topLeft: Point2F = Point2F(0f, 0f),
        topRight: Point2F = Point2F(input.width.toFloat(), 0f),
        bottomLeft: Point2F = Point2F(0f, input.height.toFloat()),
        bottomRight: Point2F = Point2F(input.width.toFloat(), input.height.toFloat()),
        outputWidth: Int = input.width,
        outputHeight: Int = input.height
    ): GpuImage {
        val invH = PerspectiveHomography.inverseQuadToUnitSquareColumnMajor(
            topLeft = topLeft,
            topRight = topRight,
            bottomLeft = bottomLeft,
            bottomRight = bottomRight
        )
        val out = gpu.image(outputWidth, outputHeight, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("ci_perspective_transform.comp", listOf(out), listOf(input)) {
            mat3("uInvH", invH)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CIRandomGenerator` — independent uniform `[0, 1)` RGB noise with `alpha = 1.0`.
     *
     * Uses pure uint32 PCG3D (Jarzynski & Olano 2020) so output is artifact-free and bit-identical
     * across Adreno, Mali, SwiftShader, and [PcgRandom.hashRgb] on CPU for a given [seed].
     */
    fun randomNoise(
        gpu: Gpu,
        width: Int,
        height: Int,
        seed: Int = 0
    ): GpuImage {
        val out = gpu.image(width, height, Fmt.RGBA16F, linear = false)
        gpu.dispatch("ci_random_noise.comp", listOf(out), emptyList()) {
            uint("uSeed", seed)
        }
        gpu.barrier()
        return out
    }

    // --- Documented Core Image transfer & utility additions used by iOS ImagePipeline ---

    /**
     * `CISRGBToneCurveToLinear` — IEC 61966-2-1 sRGB transfer curve to linear light (`linear = true`).
     * Used by `ImagePipeline.applyExposure` to apply photographic stops in linear light.
     */
    fun srgbToLinear(gpu: Gpu, input: GpuImage): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = true)
        gpu.dispatch("ci_srgb_transfer.comp", listOf(out), listOf(input)) {
            int("uDirection", 0)
        }
        gpu.barrier()
        return out
    }

    /**
     * `CILinearToSRGBToneCurve` — linear light to IEC 61966-2-1 sRGB (`linear = false`).
     * Used by `ImagePipeline.applyExposure` after applying linear-light exposure gain.
     */
    fun linearToSrgb(gpu: Gpu, input: GpuImage): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        gpu.dispatch("ci_srgb_transfer.comp", listOf(out), listOf(input)) {
            int("uDirection", 1)
        }
        gpu.barrier()
        return out
    }

    /** An 8-bit copy without steps in smooth areas, for finished photos; [input] begins at row [y0] of the photo. */
    fun dither(gpu: Gpu, input: GpuImage, y0: Int = 0): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA8, linear = input.linear)
        gpu.dispatch("dither.comp", listOf(out), listOf(input)) { int("uY0", y0) }
        gpu.barrier()
        return out
    }

    /**
     * Extracts a rectangular crop `[x, x + width) × [y, y + height)` (top-left origin) into a new
     * pooled [Fmt.RGBA16F] [GpuImage].
     */
    fun crop(
        gpu: Gpu,
        input: GpuImage,
        x: Int,
        y: Int,
        width: Int,
        height: Int
    ): GpuImage {
        val out = gpu.image(width, height, Fmt.RGBA16F, linear = input.linear)
        gpu.dispatch("gpu_copy_crop.comp", listOf(out), listOf(input)) {
            ivec2("uOffset", x, y)
        }
        gpu.barrier()
        return out
    }

    /**
     * Returns an independent pooled [Fmt.RGBA16F] copy of [input].
     */
    fun copy(gpu: Gpu, input: GpuImage, linear: Boolean = input.linear): GpuImage {
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = linear)
        gpu.dispatch("gpu_copy_crop.comp", listOf(out), listOf(input)) {
            ivec2("uOffset", 0, 0)
        }
        gpu.barrier()
        return out
    }
}
