package com.auri.camera.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.ml.MemoryModelResolver
import com.auri.camera.ml.OrtInferenceEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Instrumented verification of all 7 Lane 1 GLSL ES 3.10 compute shaders:
 * 1. `leica_film_input.comp`
 * 2. `leica_m9_apply_affine.comp`
 * 3. `leica_daylight_exact.comp`
 * 4. `leica_m3_mono_convert.comp`
 * 5. `leica_madrid_finish.comp`
 * 6. `leica_preview_lm_look.comp`
 * 7. `leica_m9_pixel_shading.comp`
 *
 * Each shader is checked against:
 * - An independent Kotlin CPU reference ported directly from Swift/Metal on a synthetic image
 *   covering gradients, noise, saturated/skin/foliage/sky patches, near-black, and near-white
 *   (max abs error <= 2/255, zero NaN/Inf, zero GPU texture pool leak).
 * - Multi-strip (>16 MP simulation) vs whole-image equivalence (max abs error <= 1/255),
 *   including halo rows for FilmInput, vignette, grain, affine grids, and radial shading.
 */
@RunWith(AndroidJUnit4::class)
class LeicaShadersInstrumentedTest {

    private lateinit var apkEngine: LeicaApkEngine
    private lateinit var shadingEngine: LeicaParamsShadingEngine
    private lateinit var syntheticRgba: FloatArray

    private val imgW = 64
    private val imgH = 48

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        GpuContext.init(ctx)
        shadingEngine = LeicaParamsShadingEngine(ctx.assets)
        val dummyInf = OrtInferenceEngine(MemoryModelResolver())
        apkEngine = LeicaApkEngine(ctx.assets, dummyInf, shadingEngine)
        syntheticRgba = buildSyntheticTestImage(imgW, imgH)
    }

    @After
    fun tearDown() {
        apkEngine.close()
    }

    /**
     * Builds a 64x48 synthetic RGBA float image containing:
     * - Top-left (0..31, 0..23): smooth RGB gradient
     * - Top-right (32..63, 0..23): deterministic pseudo-random noise
     * - Bottom-left (0..31, 24..39): saturated primaries, secondaries, skin tone, foliage, sky blue
     * - Bottom-right (32..63, 24..39): midtone & highlight neutral ramps
     * - Bottom strip (0..63, 40..47): near-black (0,0,0), (1,2,3)/255 and near-white (1,1,1), (254,253,252)/255
     */
    private fun buildSyntheticTestImage(w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h * 4)
        var state = 0x12345678u
        fun nextRand(): Float {
            state = state xor (state shl 13)
            state = state xor (state shr 17)
            state = state xor (state shl 5)
            return (state and 0x00FFFFFFu).toFloat() / 16777215.0f
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                val r: Float
                val g: Float
                val b: Float
                when {
                    y >= 40 && x < 16 -> {
                        r = 0.0f; g = 0.0f; b = 0.0f
                    }
                    y >= 40 && x < 32 -> {
                        r = 1f / 255f; g = 2f / 255f; b = 3f / 255f
                    }
                    y >= 40 && x < 48 -> {
                        r = 254f / 255f; g = 253f / 255f; b = 252f / 255f
                    }
                    y >= 40 -> {
                        r = 1.0f; g = 1.0f; b = 1.0f
                    }
                    y < 24 && x < 32 -> {
                        r = x / 31.0f
                        g = y / 23.0f
                        b = 1.0f - 0.5f * (x / 31.0f + y / 23.0f)
                    }
                    y < 24 -> {
                        r = nextRand()
                        g = nextRand()
                        b = nextRand()
                    }
                    x < 32 -> {
                        // 8 distinct patches (4x2)
                        val px = x / 8
                        val py = (y - 24) / 8
                        when (py * 4 + px) {
                            0 -> { r = 0.95f; g = 0.08f; b = 0.06f } // saturated red
                            1 -> { r = 0.12f; g = 0.62f; b = 0.18f } // foliage green
                            2 -> { r = 0.14f; g = 0.36f; b = 0.88f } // sky blue
                            3 -> { r = 0.78f; g = 0.55f; b = 0.42f } // skin tone
                            4 -> { r = 0.92f; g = 0.82f; b = 0.10f } // yellow
                            5 -> { r = 0.10f; g = 0.78f; b = 0.82f } // cyan
                            6 -> { r = 0.82f; g = 0.15f; b = 0.72f } // magenta
                            else -> { r = 0.18f; g = 0.24f; b = 0.48f } // deep blue shadow
                        }
                    }
                    else -> {
                        val v = ((x - 32) + (y - 24) * 0.5f) / 40.0f
                        r = v.coerceIn(0.05f, 0.98f)
                        g = v.coerceIn(0.05f, 0.98f)
                        b = v.coerceIn(0.05f, 0.98f)
                    }
                }
                out[p + 0] = r
                out[p + 1] = g
                out[p + 2] = b
                out[p + 3] = 1.0f
            }
        }
        return out
    }

    private fun assertImagesMatch(
        label: String,
        expected: FloatArray,
        actual: FloatArray,
        maxTol: Float
    ) {
        assertEquals("$label size mismatch", expected.size, actual.size)
        var maxErr = 0.0f
        var worstIdx = -1
        for (i in expected.indices) {
            val a = actual[i]
            assertTrue("$label produced non-finite value $a at $i", a.isFinite())
            val err = abs(expected[i] - a)
            if (err > maxErr) {
                maxErr = err
                worstIdx = i
            }
        }
        assertTrue(
            "$label max abs error $maxErr (> $maxTol) at idx=$worstIdx (px=${worstIdx / 4} ch=${worstIdx % 4}): " +
                "expected=${expected.getOrNull(worstIdx)} actual=${actual.getOrNull(worstIdx)}",
            maxErr <= maxTol
        )
    }

    // ============================================================================================
    // 1. leica_film_input.comp
    // ============================================================================================

    @Test
    fun filmInputMatchesIndependentKotlinReferenceAndStrips() {
        val cases = listOf(
            Triple("normal_iso100", LeicaSceneMetrics(p10 = 0.08f, p50 = 0.42f, p998 = 0.92f, estimatedCCT = 5200f, wbGainR = 1.04f, wbGainB = 0.96f), 100f to false),
            Triple("high_iso1600_denoise", LeicaSceneMetrics(p10 = 0.05f, p50 = 0.25f, p998 = 0.95f, estimatedCCT = 4600f, wbGainR = 0.97f, wbGainB = 1.05f), 1600f to false),
            Triple("warm_tungsten_3000K", LeicaSceneMetrics(p10 = 0.10f, p50 = 0.45f, p998 = 0.90f, estimatedCCT = 3000f, wbGainR = 0.93f, wbGainB = 1.07f), 200f to false),
            Triple("mono_iso800", LeicaSceneMetrics(p10 = 0.08f, p50 = 0.35f, p998 = 0.94f, estimatedCCT = 5500f, wbGainR = 1.0f, wbGainB = 1.0f), 800f to true)
        )

        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for ((name, metrics, isoMono) in cases) {
            val (iso, mono) = isoMono
            val expected = refFilmInput(syntheticRgba, imgW, imgH, metrics, iso, mono)
            val actual = GpuContext.stills.run {
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.applyFilmInput(this, src, metrics, iso, mono).use { out ->
                        downloadFloats(out)
                    }
                }
            }
            assertImagesMatch("FilmInput/$name", expected, actual, TOL_2_255)
        }

        // Strip vs whole-image equivalence with halo = FILM_INPUT_HALO (4) on high-ISO 9x9 denoise
        val stripMetrics = LeicaSceneMetrics(p10 = 0.05f, p50 = 0.30f, p998 = 0.93f, estimatedCCT = 4800f, wbGainR = 1.03f, wbGainB = 0.97f)
        verifyStripEquivalence("FilmInput/strips_halo4", haloRows = LeicaApkEngine.FILM_INPUT_HALO) { gpu, img, strip ->
            apkEngine.applyFilmInput(gpu, img, stripMetrics, iso = 1800f, mono = false, strip = strip)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 2. leica_m9_apply_affine.comp
    // ============================================================================================

    @Test
    fun m9ApplyAffineMatchesIndependentKotlinReferenceAndStrips() {
        val midW = 16
        val midH = 12
        val plane = midW * midH
        val a0 = FloatArray(plane * 4)
        val a1 = FloatArray(plane * 4)
        val a2 = FloatArray(plane * 4)
        val res = FloatArray(plane * 4)
        for (y in 0 until midH) {
            for (x in 0 until midW) {
                val p = (y * midW + x) * 4
                val u = x / (midW - 1f)
                val v = y / (midH - 1f)
                // Spatially varying 3x4 color-affine matrix + residual
                a0[p + 0] = 0.95f + 0.15f * u; a0[p + 1] = 0.06f * v; a0[p + 2] = -0.04f; a0[p + 3] = 0.02f * (u - 0.5f)
                a1[p + 0] = -0.03f * u; a1[p + 1] = 0.98f + 0.10f * v; a1[p + 2] = 0.05f; a1[p + 3] = -0.01f
                a2[p + 0] = 0.04f; a2[p + 1] = -0.05f * v; a2[p + 2] = 0.92f + 0.18f * (1f - u); a2[p + 3] = 0.03f * v
                res[p + 0] = 0.08f * (u - 0.5f)
                res[p + 1] = -0.06f * (v - 0.5f)
                res[p + 2] = 0.05f * (u + v - 1.0f)
                res[p + 3] = 0.0f
            }
        }
        val gridData = M9GridData(M9ShapeKey(64, 48), midW, midH, a0, a1, a2, res)
        val expected = refM9ApplyAffine(syntheticRgba, imgW, imgH, gridData)

        val startInUse = GpuContext.stills.run { poolInUseBytes }
        val actual = GpuContext.stills.run {
            apkEngine.m9Distill.uploadGrids(this, gridData).use { grids ->
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.m9Distill.applyGrids(this, src, grids).use { out ->
                        downloadFloats(out)
                    }
                }
            }
        }
        assertImagesMatch("M9ApplyAffine", expected, actual, TOL_2_255)

        // Strip equivalence
        GpuContext.stills.run {
            apkEngine.m9Distill.uploadGrids(this, gridData).use { grids ->
                verifyStripEquivalenceOnCurrentGpu(this, "M9ApplyAffine/strips", haloRows = 0) { img, strip ->
                    apkEngine.m9Distill.applyGrids(this, img, grids, strip)
                }
            }
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 3. leica_daylight_exact.comp
    // ============================================================================================

    @Test
    fun leicaDaylightExactMatchesIndependentKotlinReferenceAndStrips() {
        val cases = listOf(
            Triple("daylight_legendary", LeicaSceneMetrics(isDaylight = true, isIndoor = false, estimatedCCT = 4400f), false),
            Triple("daylight_vibrant", LeicaSceneMetrics(isDaylight = true, isIndoor = false, estimatedCCT = 3800f), true),
            Triple("indoor_tungsten", LeicaSceneMetrics(isDaylight = false, isIndoor = true, estimatedCCT = 3200f), false),
            Triple("indoor_vibrant", LeicaSceneMetrics(isDaylight = false, isIndoor = true, estimatedCCT = 6800f), true)
        )

        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for ((name, metrics, isVibrant) in cases) {
            val expected = refLeicaDaylight(syntheticRgba, imgW, imgH, metrics, isVibrant)
            val actual = GpuContext.stills.run {
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.applyLeicaDaylight(this, src, metrics, isVibrant).use { out ->
                        downloadFloats(out)
                    }
                }
            }
            assertImagesMatch("LeicaDaylight/$name", expected, actual, TOL_2_255)
        }

        // Indoor branch has radial edge vignette — verify strip coordinates match whole image
        val indoorMetrics = LeicaSceneMetrics(isDaylight = false, isIndoor = true, estimatedCCT = 3500f)
        verifyStripEquivalence("LeicaDaylight/strips_indoor", haloRows = 0) { gpu, img, strip ->
            apkEngine.applyLeicaDaylight(gpu, img, indoorMetrics, isVibrant = false, strip = strip)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 4. leica_m3_mono_convert.comp
    // ============================================================================================

    @Test
    fun m3MonoConvertMatchesIndependentKotlinReferenceAndStrips() {
        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for (grainScale in floatArrayOf(0.0f, 0.55f, 1.0f)) {
            val expected = refM3MonoConvert(syntheticRgba, imgW, imgH, grainScale)
            val actual = GpuContext.stills.run {
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.applyM3Mono(this, src, grainScale).use { out ->
                        downloadFloats(out)
                    }
                }
            }
            assertImagesMatch("M3Mono/grain=$grainScale", expected, actual, TOL_2_255)
        }

        verifyStripEquivalence("M3Mono/strips_grain1", haloRows = 0) { gpu, img, strip ->
            apkEngine.applyM3Mono(gpu, img, grainScale = 1.0f, strip = strip)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 5. leica_madrid_finish.comp
    // ============================================================================================

    @Test
    fun madridFinishMatchesIndependentKotlinReferenceAndStrips() {
        val startInUse = GpuContext.stills.run { poolInUseBytes }
        val frameSeed = 7.0f

        // 1. Deterministic optical density vignette (noiseDensity = 0): exact pixel-by-pixel <= 2/255
        val vigExpected = refMadridFinish(syntheticRgba, imgW, imgH, 0.72f, 0.0f, frameSeed)
        val vigActual = GpuContext.stills.run {
            uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                apkEngine.applyMadridFinish(
                    gpu = this,
                    input = src,
                    vignetteStrength = 0.72f,
                    noiseDensity = 0.0f,
                    frameNumberOverride = frameSeed
                ).use { out -> downloadFloats(out) }
            }
        }
        assertImagesMatch("MadridFinish/vignette_only", vigExpected, vigActual, TOL_2_255)

        // 2. 6-tap sin-hash grain (noise_only & vignette_and_noise):
        // GLSL float32 sin() range reduction at dot(uv, (12.9898, 78.233)) ~ 60 rad differs from
        // double-precision libm sin() by ~5e-6 rad, which * 43758.5453 wraps across fract() integer
        // boundaries on a small fraction of pixels. Verify:
        //  (a) Every pixel lies within the exact analytical [its in [0, 2]] envelope (tol 2/255),
        //  (b) Spatial mean error against Kotlin reference is < 1/255,
        //  (c) Non-zero grain variance matches the Kotlin reference within 15%.
        val noisyCases = listOf(
            Triple("noise_only", 0.0f, 0.042f),
            Triple("vignette_and_noise", 0.72f, 0.042f)
        )
        for ((name, vig, noise) in noisyCases) {
            val refOut = refMadridFinish(syntheticRgba, imgW, imgH, vig, noise, frameSeed)
            val detBase = if (vig > 0f) vigExpected else syntheticRgba
            val actual = GpuContext.stills.run {
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.applyMadridFinish(
                        gpu = this,
                        input = src,
                        vignetteStrength = vig,
                        noiseDensity = noise,
                        frameNumberOverride = frameSeed
                    ).use { out -> downloadFloats(out) }
                }
            }

            var sumSignedErr = 0.0
            var refVarSum = 0.0
            var actVarSum = 0.0
            var rgbCount = 0
            for (py in 0 until imgH) {
                for (px in 0 until imgW) {
                    val idx = (py * imgW + px) * 4
                    // Exact analytical bounds for its in [0, 2] before vignette
                    val r0 = syntheticRgba[idx]; val g0 = syntheticRgba[idx + 1]; val b0 = syntheticRgba[idx + 2]
                    val brightness = r0 * 0.299f + g0 * 0.114f + b0 * 0.587f
                    val ns = max(0f, noise * (1f - brightness))
                    val uvx = (px + 0.5f) / imgW.toFloat()
                    val uvy = (py + 0.5f) / imgH.toFloat()
                    val lowRgb = evalMadridVignette(r0 * (1f - ns), g0 * (1f - ns), b0 * (1f - ns), uvx, uvy, vig)
                    val highRgb = evalMadridVignette(r0 * (1f + ns), g0 * (1f + ns), b0 * (1f + ns), uvx, uvy, vig)
                    for (c in 0..2) {
                        val a = actual[idx + c]
                        assertTrue("MadridFinish/$name non-finite at ${idx + c}", a.isFinite())
                        val lo = min(lowRgb[c], highRgb[c]) - TOL_2_255
                        val hi = max(lowRgb[c], highRgb[c]) + TOL_2_255
                        assertTrue(
                            "MadridFinish/$name pixel ($px,$py) ch=$c actual=$a outside [$lo, $hi]",
                            a in lo..hi
                        )
                        sumSignedErr += (a - refOut[idx + c]).toDouble()
                        val rd = (refOut[idx + c] - detBase[idx + c]).toDouble()
                        val ad = (a - detBase[idx + c]).toDouble()
                        refVarSum += rd * rd
                        actVarSum += ad * ad
                        rgbCount++
                    }
                    assertEquals(syntheticRgba[idx + 3], actual[idx + 3], TOL_2_255)
                }
            }
            val meanErr = abs(sumSignedErr / rgbCount)
            assertTrue("MadridFinish/$name mean bias $meanErr >= 1/255", meanErr < TOL_1_255)
            val refRms = sqrt(refVarSum / rgbCount)
            val actRms = sqrt(actVarSum / rgbCount)
            assertTrue("MadridFinish/$name grain RMS mismatch: ref=$refRms act=$actRms", abs(refRms - actRms) < refRms * 0.15 + 1e-4)
        }

        // 3. Verify strips match whole image pixel-for-pixel within 1/255 for BOTH vignette AND grain!
        verifyStripEquivalence("MadridFinish/strips_vig_and_grain", haloRows = 0) { gpu, img, strip ->
            apkEngine.applyMadridFinish(
                gpu = gpu,
                input = img,
                vignetteStrength = 0.72f,
                noiseDensity = 0.042f,
                strip = strip,
                frameNumberOverride = frameSeed
            )
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    @Test
    fun madridVignetteMatchesCpuReferenceAtCentreMidRadiusAndCorner() {
        val w = 128
        val h = 128
        // Non-gray constant color so Y = 0.2125*R + 0.7154*G + 0.0721*B is exercised accurately
        val rIn = 0.50f
        val gIn = 0.40f
        val bIn = 0.30f
        val uniform = FloatArray(w * h * 4)
        for (i in 0 until w * h) {
            uniform[i * 4 + 0] = rIn
            uniform[i * 4 + 1] = gIn
            uniform[i * 4 + 2] = bIn
            uniform[i * 4 + 3] = 1.0f
        }

        // Independent analytical expected color for (px, py) at vignetteStrength s
        fun expectedAt(px: Int, py: Int, strength: Float): FloatArray {
            val uvx = (px + 0.5f) / w.toFloat()
            val uvy = (py + 0.5f) / h.toFloat()
            val y = rIn * 0.2125f + gIn * 0.7154f + bIn * 0.0721f // 0.41404
            val dx = (uvx - 0.5f) * 0.75f
            val dy = uvy - 0.5f
            val dist = sqrt(dx * dx + dy * dy)
            val p = 1.0f / 100.0f.pow(1.0f - y)
            val falloff = 1.0f - smoothstep(0.2f, 1.4f, dist)
            val gain = (1.0f - p) * falloff + p
            val vs = min(1.0f, strength)
            return floatArrayOf(
                clamp(mix(rIn, rIn * gain, vs), 0f, 1f),
                clamp(mix(gIn, gIn * gain, vs), 0f, 1f),
                clamp(mix(bIn, bIn * gain, vs), 0f, 1f)
            )
        }

        val probes = listOf(
            "centre" to (64 to 64),          // dist ~ 0.005 (< 0.2 -> zero darkening)
            "mid_horiz" to (127 to 64),      // dist ~ 0.372 (mid-radius)
            "mid_vert" to (64 to 0),         // dist ~ 0.496 (mid-radius)
            "corner_tl" to (0 to 0),         // dist ~ 0.620 (corner)
            "corner_br" to (127 to 127)      // dist ~ 0.620 (corner)
        )

        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for (vigStrength in floatArrayOf(0.72f, 1.0f)) {
            val actual = GpuContext.stills.run {
                uploadFloats(w, h, uniform, Fmt.RGBA16F).use { src ->
                    apkEngine.applyMadridFinish(
                        gpu = this,
                        input = src,
                        vignetteStrength = vigStrength,
                        noiseDensity = 0.0f,
                        frameNumberOverride = 1.0f
                    ).use { out -> downloadFloats(out) }
                }
            }

            val probeR = LinkedHashMap<String, Float>()
            for ((label, coord) in probes) {
                val (px, py) = coord
                val expRgb = expectedAt(px, py, vigStrength)
                val idx = (py * w + px) * 4
                for (c in 0..2) {
                    val got = actual[idx + c]
                    assertTrue("Madrid/$label(s=$vigStrength) non-finite", got.isFinite())
                    assertEquals(
                        "Madrid/$label(s=$vigStrength) ch=$c",
                        expRgb[c],
                        got,
                        TOL_1_255
                    )
                }
                probeR[label] = actual[idx]
            }

            // Centre must be untouched (within half-float rounding); darkening increases monotonically to corners
            assertEquals(rIn, probeR["centre"]!!, TOL_1_255)
            assertTrue("Expected centre > mid_horiz", probeR["centre"]!! > probeR["mid_horiz"]!! + 0.005f)
            assertTrue("Expected mid_horiz > mid_vert", probeR["mid_horiz"]!! > probeR["mid_vert"]!! + 0.005f)
            assertTrue("Expected mid_vert > corner_tl", probeR["mid_vert"]!! > probeR["corner_tl"]!! + 0.005f)
            assertEquals(probeR["corner_tl"]!!, probeR["corner_br"]!!, TOL_1_255)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 6. leica_preview_lm_look.comp
    // ============================================================================================

    @Test
    fun previewLmLookAll7ModesMatchIndependentKotlinReferenceAndStrips() {
        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for (mode in 1..7) {
            val strength = if (mode == 3) 0.45f else 1.0f
            val expected = refPreviewLmLook(syntheticRgba, imgW, imgH, mode, strength)
            val actual = GpuContext.stills.run {
                uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                    apkEngine.applyPreviewLmLook(this, src, mode, strength).use { out ->
                        downloadFloats(out)
                    }
                }
            }
            assertImagesMatch("PreviewLmLook/mode=$mode", expected, actual, TOL_2_255)
        }

        // Mode 4 has a radial vignette — verify strip coordinates match whole image
        verifyStripEquivalence("PreviewLmLook/strips_mode4", haloRows = 0) { gpu, img, strip ->
            apkEngine.applyPreviewLmLook(gpu, img, mode = 4, strength = 1.0f, strip = strip)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // 7. leica_m9_pixel_shading.comp
    // ============================================================================================

    @Test
    fun m9PixelShadingMatchesIndependentKotlinReferenceAndStrips() {
        val startInUse = GpuContext.stills.run { poolInUseBytes }
        val m9Params = shadingEngine.blendedShadingParams(
            LeicaParamsShadingEngine.ParamProfile.M9,
            zoom = 1.0f,
            lux = 350,
            cct = 5200
        )

        // 1. Deterministic shading check (p2 = 0 disables sin-hash radial dither): exact pixel-by-pixel <= 2/255
        val detParams = m9Params.copyOf().also { it[2] = 0.0f }
        val detExpected = refM9PixelShading(syntheticRgba, imgW, imgH, detParams, strength = 0.72f)
        val detActual = GpuContext.stills.run {
            uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                shadingEngine.applyPixelShading(this, src, detParams, strength = 0.72f).use { out ->
                    downloadFloats(out)
                }
            }
        }
        assertImagesMatch("M9PixelShading/m9_deterministic", detExpected, detActual, TOL_2_255)

        // 2. Full M9 params with p2 radial sin-hash dither: verify every pixel lies inside the exact
        // analytical [noise=0, noise=1] envelope (within 2/255) and mean bias < 1/255.
        val fullRef = refM9PixelShading(syntheticRgba, imgW, imgH, m9Params, strength = 0.72f)
        val loEnv = refM9PixelShadingFixedNoise(syntheticRgba, imgW, imgH, m9Params, strength = 0.72f, fixedNoise = 0.0f)
        val hiEnv = refM9PixelShadingFixedNoise(syntheticRgba, imgW, imgH, m9Params, strength = 0.72f, fixedNoise = 1.0f)
        val fullActual = GpuContext.stills.run {
            uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
                shadingEngine.applyPixelShading(this, src, m9Params, strength = 0.72f).use { out ->
                    downloadFloats(out)
                }
            }
        }
        var sumErr = 0.0
        for (i in fullActual.indices) {
            val a = fullActual[i]
            assertTrue("M9PixelShading/m9 non-finite at $i", a.isFinite())
            val lo = min(loEnv[i], hiEnv[i]) - TOL_2_255
            val hi = max(loEnv[i], hiEnv[i]) + TOL_2_255
            assertTrue("M9PixelShading/m9 actual=$a outside [$lo, $hi] at $i", a in lo..hi)
            sumErr += (a - fullRef[i]).toDouble()
        }
        val meanBias = abs(sumErr / fullActual.size)
        assertTrue("M9PixelShading/m9 mean bias $meanBias >= 1/255", meanBias < TOL_1_255)

        // 3. Strip equivalence for full radial shading + dither: pixel-by-pixel <= 1/255
        verifyStripEquivalence("M9PixelShading/strips", haloRows = 0) { gpu, img, strip ->
            shadingEngine.applyPixelShading(gpu, img, m9Params, strength = 0.72f, strip = strip)
        }
        assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    // ============================================================================================
    // Strip vs Whole-Image Test Helper (3 uneven horizontal strips with optional halo)
    // ============================================================================================

    private fun verifyStripEquivalence(
        label: String,
        haloRows: Int,
        stage: (com.auri.camera.gpu.Gpu, GpuImage, StripRegion) -> GpuImage
    ) {
        GpuContext.stills.run {
            verifyStripEquivalenceOnCurrentGpu(this, label, haloRows) { img, strip ->
                stage(this, img, strip)
            }
        }
    }

    private fun verifyStripEquivalenceOnCurrentGpu(
        gpu: com.auri.camera.gpu.Gpu,
        label: String,
        haloRows: Int,
        stage: (GpuImage, StripRegion) -> GpuImage
    ) {
        val wholeOut = gpu.uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { src ->
            stage(src, StripRegion(0, 0, imgW, imgH)).use { out -> gpu.downloadFloats(out) }
        }

        // Split 48 rows into 3 uneven strips: [0, 17), [17, 35), [35, 48)
        val ranges = listOf(0 until 17, 17 until 35, 35 until imgH)
        val stitched = FloatArray(imgW * imgH * 4)

        gpu.uploadFloats(imgW, imgH, syntheticRgba, Fmt.RGBA16F).use { fullSrc ->
            for (r in ranges) {
                val coreStart = r.first
                val coreEnd = r.last + 1
                val extStart = max(0, coreStart - haloRows)
                val extEnd = min(imgH, coreEnd + haloRows)
                val extH = extEnd - extStart

                CiOps.crop(gpu, fullSrc, x = 0, y = extStart, width = imgW, height = extH).use { stripIn ->
                    val region = StripRegion(0, extStart, imgW, imgH)
                    stage(stripIn, region).use { stripOut ->
                        val stripFloats = gpu.downloadFloats(stripOut)
                        val dropTop = coreStart - extStart
                        val coreH = coreEnd - coreStart
                        System.arraycopy(
                            stripFloats,
                            dropTop * imgW * 4,
                            stitched,
                            coreStart * imgW * 4,
                            coreH * imgW * 4
                        )
                    }
                }
            }
        }

        assertImagesMatch(label, wholeOut, stitched, TOL_1_255)
    }

    // ============================================================================================
    // Independent Kotlin CPU References (written directly from Swift/Metal source)
    // ============================================================================================

    private fun clamp(v: Float, lo: Float, hi: Float): Float = max(lo, min(hi, v))
    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    private fun step(edge: Float, x: Float): Float = if (x < edge) 0.0f else 1.0f
    private fun fract(x: Float): Float = x - floor(x)
    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = clamp((x - e0) / (e1 - e0), 0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }
    private fun dlFade(a: Float, b: Float, x: Float): Float {
        val t = clamp((x - a) / max(1e-6f, b - a), 0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }
    private fun srgbToLin(c: Float): Float =
        if (c < 0.04045f) c / 12.92f else max((c + 0.055f) / 1.055f, 0.0f).pow(2.4f)
    private fun linToSrgb(c: Float): Float =
        if (c < 0.0031308f) c * 12.92f else 1.055f * max(c, 0.0f).pow(1.0f / 2.4f) - 0.055f

    private fun refFilmInput(
        src: FloatArray,
        w: Int,
        h: Int,
        metrics: LeicaSceneMetrics,
        iso: Float,
        mono: Boolean
    ): FloatArray {
        val out = FloatArray(src.size)
        val warmInput = if (metrics.estimatedCCT < 3600.0f) 1.0f else 0.0f
        val gamma = LeicaSceneMetrics.filmGamma(metrics.p50, iso)
        val whitePoint = LeicaSceneMetrics.filmWhitePoint(metrics.p10, metrics.p998)
        val detailStrength = LeicaSceneMetrics.filmDetailStrength(metrics.p50, iso)
        val denoise = LeicaSceneMetrics.filmDenoise(iso)
        val bilateralRange = if (warmInput > 0.5f) 0.0256f else 0.0144f
        val bilateralMix = if (warmInput > 0.5f) 0.75f else 0.55f

        for (py in 0 until h) {
            for (px in 0 until w) {
                val idx = (py * w + px) * 4
                val pr = src[idx]; val pg = src[idx + 1]; val pb = src[idx + 2]; val pa = src[idx + 3]
                var cr = pr; var cg = pg; var cb = pb

                var sumR = 0f; var sumG = 0f; var sumB = 0f; var total = 0f
                for (dy in -2..2) {
                    val sy = (py + dy).coerceIn(0, h - 1)
                    for (dx in -2..2) {
                        val sx = (px + dx).coerceIn(0, w - 1)
                        val si = (sy * w + sx) * 4
                        val nr = src[si]; val ng = src[si + 1]; val nb = src[si + 2]
                        val dr = nr - cr; val dg = ng - cg; val db = nb - cb
                        val wt = exp(-(dx * dx + dy * dy).toFloat() / 2.88f - (dr * dr + dg * dg + db * db) / bilateralRange)
                        sumR += nr * wt; sumG += ng * wt; sumB += nb * wt; total += wt
                    }
                }
                val invTot = 1.0f / max(total, 1e-6f)
                cr = mix(cr, sumR * invTot, bilateralMix)
                cg = mix(cg, sumG * invTot, bilateralMix)
                cb = mix(cb, sumB * invTot, bilateralMix)

                if (denoise > 0.001f) {
                    var accR = 0f; var accG = 0f; var accB = 0f; var cnt = 0f
                    for (j in -4..4) {
                        val sy = (py + j).coerceIn(0, h - 1)
                        for (i in -4..4) {
                            val sx = (px + i).coerceIn(0, w - 1)
                            val si = (sy * w + sx) * 4
                            val nr = src[si]; val ng = src[si + 1]; val nb = src[si + 2]
                            val dr = nr - cr; val dg = ng - cg; val db = nb - cb
                            val dy = 0.25f * dr + 0.65f * dg + 0.10f * db
                            val chrR = dr - dy; val chrG = dg - dy; val chrB = db - dy
                            val wt = exp(-(i * i + j * j).toFloat() / 10.0f - (dy * dy) / 0.0036f - (chrR * chrR + chrG * chrG + chrB * chrB) / 0.08f)
                            accR += nr * wt; accG += ng * wt; accB += nb * wt; cnt += wt
                        }
                    }
                    val invC = 1.0f / max(cnt, 1e-6f)
                    val fr = accR * invC; val fg = accG * invC; val fb = accB * invC
                    val cy = 0.25f * cr + 0.65f * cg + 0.10f * cb
                    val fy = 0.25f * fr + 0.65f * fg + 0.10f * fb
                    val yMix = mix(cy, fy, 0.85f * denoise)
                    cr = yMix + mix(cr - cy, fr - fy, 0.98f * denoise)
                    cg = yMix + mix(cg - cy, fg - fy, 0.98f * denoise)
                    cb = yMix + mix(cb - cy, fb - fy, 0.98f * denoise)
                }

                var rr = srgbToLin(cr); var rg = srgbToLin(cg); var rb = srgbToLin(cb)
                val y = 0.2126f * rr + 0.7152f * rg + 0.0722f * rb
                var l = linToSrgb(y)
                val pixY = 0.2126f * srgbToLin(pr) + 0.7152f * srgbToLin(pg) + 0.0722f * srgbToLin(pb)
                val detail = linToSrgb(pixY) - l

                val stretched = 0.65f + (l - 0.65f) * 0.35f / max(0.20f, whitePoint - 0.65f)
                l = mix(l, min(1.0f, stretched), smoothstep(0.65f, 0.85f, l))

                var mask = smoothstep(0.06f, 0.25f, l) * (1.0f - smoothstep(0.65f, 0.94f, l))
                val uvx = (px + 0.5f) / w.toFloat()
                val uvy = (py + 0.5f) / h.toFloat()
                val cx = (uvx - 0.5f) * 2.0f
                val cy2 = (uvy - 0.5f) * 2.0f
                val center = max(0.0f, 1.0f - (cx * cx + cy2 * cy2)).pow(2.0f)
                l *= (1.0f + 0.12f * center * mask)

                mask = smoothstep(0.06f, 0.25f, l) * (1.0f - smoothstep(0.65f, 0.94f, l))
                val base = mix(max(l, 0.0f).pow(1.12f), l, smoothstep(0.035f, 0.16f, l))
                var t = base + (max(l, 0.0f).pow(1.0f / max(0.5f, gamma)) - l) * mask
                t += clamp(detail, -0.02f, 0.02f) * detailStrength * mask
                if (warmInput > 0.5f) t = linToSrgb(y)

                val gain = min(
                    srgbToLin(clamp(t, 0.0f, 1.0f)) / max(y, 1e-6f),
                    1.0f / max(max(rr, max(rg, rb)), 1e-6f)
                )
                rr *= gain; rg *= gain; rb *= gain

                val before = 0.2126f * rr + 0.7152f * rg + 0.0722f * rb
                val neutral = 1.0f - smoothstep(0.015f, 0.12f, max(rr, max(rg, rb)) - min(rr, min(rg, rb)))
                val rgRatio = rg / max(rr, 1e-6f)
                val skin = smoothstep(0.30f, 0.55f, rgRatio) * (1.0f - smoothstep(0.90f, 1.0f, rgRatio)) *
                    step(rb, rg) * step(rg, rr)
                val wbFade = smoothstep(0.01f, 0.08f, before) * (1.0f - smoothstep(0.75f, 0.98f, before))
                val prot = max(0.65f * neutral, 0.45f * skin)
                var br = rr * mix(1.0f, mix(metrics.wbGainR, 1.0f, prot), wbFade)
                var bg = rg * mix(1.0f, mix(metrics.wbGainG, 1.0f, prot), wbFade)
                var bb = rb * mix(1.0f, mix(metrics.wbGainB, 1.0f, prot), wbFade)
                val lumaScale = before / max(0.2126f * br + 0.7152f * bg + 0.0722f * bb, 1e-6f)
                br *= lumaScale; bg *= lumaScale; bb *= lumaScale
                val maxCh = max(1.0f, max(br, max(bg, bb)))
                br /= maxCh; bg /= maxCh; bb /= maxCh

                var or = linToSrgb(br); var og = linToSrgb(bg); var ob = linToSrgb(bb)
                if (mono) {
                    val m = 0.46f * or + 0.48f * og + 0.06f * ob
                    or = m; og = m; ob = m
                }
                out[idx] = clamp(or, 0.0f, 1.0f)
                out[idx + 1] = clamp(og, 0.0f, 1.0f)
                out[idx + 2] = clamp(ob, 0.0f, 1.0f)
                out[idx + 3] = pa
            }
        }
        return out
    }

    private fun refM9ApplyAffine(src: FloatArray, w: Int, h: Int, grid: M9GridData): FloatArray {
        val out = FloatArray(src.size)
        fun sample(tex: FloatArray, uvx: Float, uvy: Float): FloatArray {
            val fx = uvx * grid.midW - 0.5f
            val fy = uvy * grid.midH - 0.5f
            val bx = floor(fx).toInt()
            val by = floor(fy).toInt()
            val tx = fx - bx
            val ty = fy - by
            val x0 = bx.coerceIn(0, grid.midW - 1)
            val x1 = (bx + 1).coerceIn(0, grid.midW - 1)
            val y0 = by.coerceIn(0, grid.midH - 1)
            val y1 = (by + 1).coerceIn(0, grid.midH - 1)
            val res = FloatArray(4)
            for (c in 0..3) {
                val v00 = tex[(y0 * grid.midW + x0) * 4 + c]
                val v10 = tex[(y0 * grid.midW + x1) * 4 + c]
                val v01 = tex[(y1 * grid.midW + x0) * 4 + c]
                val v11 = tex[(y1 * grid.midW + x1) * 4 + c]
                res[c] = mix(mix(v00, v10, tx), mix(v01, v11, tx), ty)
            }
            return res
        }
        for (y in 0 until h) {
            val uvy = (y + 0.5f) / h.toFloat()
            for (x in 0 until w) {
                val uvx = (x + 0.5f) / w.toFloat()
                val idx = (y * w + x) * 4
                val r = src[idx]; val g = src[idx + 1]; val b = src[idx + 2]; val a = src[idx + 3]
                val r0 = sample(grid.a0, uvx, uvy)
                val r1 = sample(grid.a1, uvx, uvy)
                val r2 = sample(grid.a2, uvx, uvy)
                val rs = sample(grid.res, uvx, uvy)
                out[idx] = clamp(r0[0] * r + r0[1] * g + r0[2] * b + r0[3] + rs[0], 0f, 1f)
                out[idx + 1] = clamp(r1[0] * r + r1[1] * g + r1[2] * b + r1[3] + rs[1], 0f, 1f)
                out[idx + 2] = clamp(r2[0] * r + r2[1] * g + r2[2] * b + r2[3] + rs[2], 0f, 1f)
                out[idx + 3] = a
            }
        }
        return out
    }

    private fun refLeicaDaylight(
        src: FloatArray,
        w: Int,
        h: Int,
        metrics: LeicaSceneMetrics,
        isVibrant: Boolean
    ): FloatArray {
        val u = LeicaDaylightParams.from(metrics, isVibrant)
        val out = FloatArray(src.size)
        for (py in 0 until h) {
            for (px in 0 until w) {
                val idx = (py * w + px) * 4
                val r0 = src[idx] * 255f
                val g0 = src[idx + 1] * 255f
                val b0 = src[idx + 2] * 255f
                val a = src[idx + 3]

                var r = r0 * u.redGain
                var b = b0 * u.blueGain
                val lumaComp = (r0 - r) * 0.2126f + (b0 - b) * 0.0722f
                r += lumaComp
                var g = g0 + lumaComp
                b += lumaComp

                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val wSh = max(0f, 1f - y / 80f)
                val wHi = max(0f, (y - 175f) / 80f)
                val d115 = (y - 115f) / 115f
                val d78 = (y - 78f) / 78f
                val d172 = (y - 172f) / 100f
                val wMid = max(0f, 1f - d115 * d115)
                val wLow = max(0f, 1f - d78 * d78)
                val wUp = max(0f, 1f - d172 * d172)

                var yOut = y + 10f * wSh * wSh - 6f * wLow * wLow + 3f * wUp * wUp - 22f * wHi * wHi
                if (u.isDaylight) {
                    yOut += 4f * wLow * wLow + 5f * wUp * wUp + 20f * wHi * wHi
                    yOut = yOut * (0.58f + 0.40f * yOut / 255f) + 5f
                }

                val cMax = max(r, max(g, b))
                val cMin = min(r, min(g, b))
                val sat = dlFade(18f, 88f, cMax - cMin)
                val hiKeep = 1f - dlFade(120f, 220f, y)
                val hiWarm = dlFade(80f, 180f, y)
                val rgWarm = dlFade(20f, 100f, r - g)
                val blueMask = clamp((b - r - 14f) / 80f, 0f, 1f) * clamp((b - g - 4f) / 75f, 0f, 1f)
                val clipMask = dlFade(220f, 255f, cMax)

                var satScale = 1.01f + 0.06f * wMid * sat * hiKeep -
                    0.16f * hiWarm * sat * (1f - 0.75f * rgWarm) -
                    0.18f * blueMask - 0.07f * clipMask * sat

                if (u.isDaylight) {
                    satScale *= max(0.88f, yOut / max(1f, y))
                } else {
                    yOut += dlFade(48f, 98f, y) * 1.6f
                    yOut -= dlFade(74f, 198f, y) * 5.4f
                    yOut -= dlFade(178f, 246f, y) * 2.4f

                    var midWin = dlFade(46f, 108f, y) * (1f - dlFade(170f, 242f, y))
                    val estMin = (cMin - y) * satScale + yOut
                    val estMax = (cMax - y) * satScale + yOut
                    midWin *= dlFade(6f, 40f, estMin) * (1f - dlFade(223f, 251f, estMax))

                    val skin = dlFade(5f, 62f, r - g) * dlFade(4f, 54f, g - b) * dlFade(38f, 220f, y)
                    midWin *= (1f - 0.55f * skin)
                    satScale *= (1f - 0.12f * skin)

                    val neuHi = dlFade(82f, 238f, y) * (1f - dlFade(10f, 42f, cMax - cMin))
                    midWin *= (1f - 0.45f * neuHi)

                    satScale *= (1f + (1f - 0.62f * sat) * 0.22f * midWin)
                    yOut -= midWin * sat * 7.5f

                    val greenF = dlFade(-8f, 44f, g - r) * dlFade(8f, 62f, g - b) * midWin
                    r -= greenF * 3.4f
                    g += greenF * 0.929922f
                    b += greenF * 0.8f
                    yOut -= greenF * 1.7f

                    val blueF = dlFade(8f, 76f, b - r) * dlFade(-8f, 32f, b - g) * midWin
                    yOut -= blueF * 2.0f
                    r += blueF * 1.4f
                    g -= blueF * 0.45f
                    b += blueF * 0.33518f

                    val cMax2 = max(r, max(g, b))
                    val cMin2 = min(r, min(g, b))
                    val hiNeu = (1f - dlFade(10f, 34f, cMax2 - cMin2)) * dlFade(198f, 242f, y)
                    yOut += hiNeu * 1.5f
                    satScale *= (1f - 0.07f * hiNeu)

                    val shBlue = dlFade(12f, 52f, b - r) * dlFade(-2f, 18f, b - g) *
                        dlFade(42f, 68f, y) * (1f - dlFade(96f, 128f, y))
                    yOut += shBlue * 0.85f
                    satScale *= (1f - 0.10f * shBlue)

                    val nx = ((px + 0.5f) / w.toFloat()) * 2f - 1f
                    val ny = ((py + 0.5f) / h.toFloat()) * 2f - 1f
                    val r2 = 0.5f * (nx * nx + ny * ny)
                    val edgeVig = 1f - 0.04f * dlFade(0.16f, 1f, r2) * (1f - 0.38f * dlFade(170f, 255f, y))
                    yOut *= edgeVig
                    satScale *= edgeVig
                }

                var oR = clamp((r - y) * satScale + yOut, 0f, 255f)
                var oG = clamp((g - y) * satScale + yOut, 0f, 255f)
                var oB = clamp((b - y) * satScale + yOut, 0f, 255f)

                if (u.isDaylight) {
                    val cSpan = max(oR, max(oG, oB)) - min(oR, min(oG, oB))
                    val neuM = (1f - dlFade(20f, 55f, cSpan)) *
                        (1f - dlFade(7f, 25f, abs(oR - oG))) *
                        dlFade(50f, 170f, yOut) * (1f - dlFade(215f, 250f, yOut)) * 5f
                    oR = clamp(oR + 0.55f * neuM, 0f, 255f)
                    oG = clamp(oG + 0.10f * neuM, 0f, 255f)
                    oB = clamp(oB - 0.65f * neuM, 0f, 255f)

                    val y2 = 0.2126f * oR + 0.7152f * oG + 0.0722f * oB
                    val cSpan2 = max(oR, max(oG, oB)) - min(oR, min(oG, oB))
                    var wTint = (1f - dlFade(16f, 56f, cSpan2)) *
                        dlFade(38f, 95f, y2) * (1f - dlFade(185f, 243f, y2)) * u.neutralWarmAmp
                    wTint = max(0f, min(wTint, min(254f - oR, min(oB - 1f, (oG - 1f) / 0.196309f))))
                    oR = clamp(oR + wTint, 0f, 255f)
                    oG = clamp(oG - wTint * 0.196309f, 0f, 255f)
                    oB = clamp(oB - wTint, 0f, 255f)
                }

                val y3 = 0.2126f * oR + 0.7152f * oG + 0.0722f * oB
                val densMask = dlFade(24f, 104f, y3) * (1f - 0.78f * dlFade(184f, 255f, y3))
                val densGain = 1f - densMask * (if (u.isDaylight) 0.18f else 0.06f)
                var fR = clamp(oR * densGain / 255f, 0f, 1f)
                var fG = clamp(oG * densGain / 255f, 0f, 1f)
                var fB = clamp(oB * densGain / 255f, 0f, 1f)

                if (u.vibranceBoost > 0.001f) {
                    val oy = 0.2126f * fR + 0.7152f * fG + 0.0722f * fB
                    val satW = 1f - (max(fR, max(fG, fB)) - min(fR, min(fG, fB)))
                    val sMul = 1f + u.vibranceBoost * satW
                    fR = clamp(mix(oy, fR, sMul), 0f, 1f)
                    fG = clamp(mix(oy, fG, sMul), 0f, 1f)
                    fB = clamp(mix(oy, fB, sMul), 0f, 1f)
                }

                out[idx] = fR; out[idx + 1] = fG; out[idx + 2] = fB; out[idx + 3] = a
            }
        }
        return out
    }

    private fun refM3MonoConvert(src: FloatArray, w: Int, h: Int, grainScale: Float): FloatArray {
        val out = FloatArray(src.size)
        val cellScale = max(1.0f, w.toFloat() / 1400.0f)
        val grainStrength = grainScale.coerceIn(0f, 1.5f)
        val seed = 0x9e3779b9u

        fun cellNoise(gx: Int, gy: Int): Float {
            var hh = (gx.toUInt() * 374761393u) xor (gy.toUInt() * 668265263u) xor seed
            hh = hh xor (hh shl 13)
            hh = hh xor (hh shr 17)
            hh = hh xor (hh shl 5)
            return ((hh and 0x00FFFFFFu).toFloat() / 8388607.5f) - 1.0f
        }

        for (py in 0 until h) {
            for (px in 0 until w) {
                val idx = (py * w + px) * 4
                val y = clamp(0.54f * src[idx] * 255f + 0.40f * src[idx + 1] * 255f + 0.06f * src[idx + 2] * 255f, 0f, 255f)
                val t = clamp((y - 10f) / 236f, 0f, 1f)
                val s = t * t * (3f - 2f * t)
                val base = 10f + 236f * (t + 0.42f * (s - t))

                val fx = px.toFloat() / cellScale
                val fy = py.toFloat() / cellScale
                val x0 = floor(fx).toInt()
                val y0 = floor(fy).toInt()
                val tx = fx - x0
                val ty = fy - y0
                val grain = mix(
                    mix(cellNoise(x0, y0), cellNoise(x0 + 1, y0), tx),
                    mix(cellNoise(x0, y0 + 1), cellNoise(x0 + 1, y0 + 1), tx),
                    ty
                )
                val v = base / 255f
                val midPeak = clamp(4f * v * (1f - v), 0f, 1f)
                val amp = 13f * (0.30f + 0.70f * midPeak) * grainStrength
                val outY = clamp(base + grain * amp, 0f, 255f) / 255f
                out[idx] = outY; out[idx + 1] = outY; out[idx + 2] = outY; out[idx + 3] = src[idx + 3]
            }
        }
        return out
    }

    private fun refMadridFinish(
        src: FloatArray,
        w: Int,
        h: Int,
        vignetteStrength: Float,
        noiseDensity: Float,
        frameNumberCount: Float
    ): FloatArray {
        val out = FloatArray(src.size)
        fun nrand(x: Float, y: Float): Float =
            fract(sin((x * 12.9898f + y * 78.233f).toDouble()).toFloat() * 43758.5453f)
        fun n6rand(x: Float, y: Float): Float {
            val t = frameNumberCount * (30f / 60f) / 100f
            return (nrand(x + 0.07f * t, y + 0.07f * t) +
                nrand(x + 0.11f * t, y + 0.11f * t) +
                nrand(x + 0.13f * t, y + 0.13f * t) +
                nrand(x + 0.17f * t, y + 0.17f * t) +
                nrand(x + 0.19f * t, y + 0.19f * t) +
                nrand(x + 0.23f * t, y + 0.23f * t)) / 6f
        }

        for (py in 0 until h) {
            val uvy = (py + 0.5f) / h.toFloat()
            for (px in 0 until w) {
                val uvx = (px + 0.5f) / w.toFloat()
                val idx = (py * w + px) * 4
                var r = src[idx]; var g = src[idx + 1]; var b = src[idx + 2]
                if (noiseDensity > 0.001f) {
                    val its = n6rand(uvx, uvy) * 2f
                    val brightness = r * 0.299f + g * 0.114f + b * 0.587f
                    val ns = max(0f, noiseDensity * (1f - brightness))
                    r = mix(r, r * its, ns)
                    g = mix(g, g * its, ns)
                    b = mix(b, b * its, ns)
                }
                if (vignetteStrength > 0.001f) {
                    val y = r * 0.2125f + g * 0.7154f + b * 0.0721f
                    val vx = (uvx - 0.5f) * 0.75f + 0.5f
                    val dx = vx - 0.5f
                    val dy = uvy - 0.5f
                    val dist = sqrt(dx * dx + dy * dy)
                    val p = 1f / 100.0f.pow(1f - y)
                    val ss = 1f - smoothstep(0.2f, 1.4f, dist)
                    val dR = r * (1f - p) * ss + r * p
                    val dG = g * (1f - p) * ss + g * p
                    val dB = b * (1f - p) * ss + b * p
                    val vs = min(1f, vignetteStrength)
                    r = mix(r, dR, vs); g = mix(g, dG, vs); b = mix(b, dB, vs)
                }
                out[idx] = clamp(r, 0f, 1f)
                out[idx + 1] = clamp(g, 0f, 1f)
                out[idx + 2] = clamp(b, 0f, 1f)
                out[idx + 3] = src[idx + 3]
            }
        }
        return out
    }

    private fun refPreviewLmLook(
        src: FloatArray,
        w: Int,
        h: Int,
        mode: Int,
        strength: Float
    ): FloatArray {
        val out = FloatArray(src.size)
        fun lmSat(r: Float, g: Float, b: Float, s: Float): Triple<Float, Float, Float> {
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            return Triple(mix(y, r, s), mix(y, g, s), mix(y, b, s))
        }
        for (py in 0 until h) {
            val uvy = (py + 0.5f) / h.toFloat()
            for (px in 0 until w) {
                val uvx = (px + 0.5f) / w.toFloat()
                val idx = (py * w + px) * 4
                val or = src[idx]; val og = src[idx + 1]; val ob = src[idx + 2]
                var r = or; var g = og; var b = ob
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                when (mode) {
                    1 -> {
                        val v = clamp((y - 0.5f) * 1.08f + 0.5f, 0f, 1f)
                        r = v; g = v; b = v
                    }
                    2, 3 -> {
                        val warmth = 1f - smoothstep(0.65f, 1f, y)
                        r += 0.010f * warmth; g += 0.003f * warmth; b -= 0.007f * warmth
                        val s1 = lmSat(r, g, b, 1.06f)
                        r = s1.first; g = s1.second; b = s1.third
                        if (mode == 3) {
                            val s2 = lmSat(r, g, b, 1.25f)
                            r = (s2.first - 0.5f) * 1.10f + 0.5f + 0.016f * warmth
                            g = (s2.second - 0.5f) * 1.10f + 0.5f + 0.005f * warmth
                            b = (s2.third - 0.5f) * 1.10f + 0.5f - 0.012f * warmth
                        }
                    }
                    4 -> {
                        val s1 = lmSat(r, g, b, 0.96f)
                        r = (s1.first - 0.5f) * 1.03f + 0.5f
                        g = (s1.second - 0.5f) * 1.03f + 0.5f
                        b = (s1.third - 0.5f) * 1.03f + 0.5f
                        val dx = uvx - 0.5f; val dy = uvy - 0.5f
                        val v = smoothstep(0.25f, 0.78f, sqrt(dx * dx + dy * dy))
                        val mul = 1f - 0.12f * v
                        r *= mul; g *= mul; b *= mul
                    }
                    5 -> {
                        val sh = 1f - smoothstep(0.15f, 0.65f, y)
                        val hi = smoothstep(0.35f, 0.85f, y)
                        r += -0.018f * sh + 0.022f * hi
                        g += 0.012f * sh + 0.008f * hi
                        b += 0.024f * sh - 0.018f * hi
                        val s1 = lmSat(r, g, b, 0.96f)
                        r = (s1.first - 0.5f) * 1.04f + 0.5f
                        g = (s1.second - 0.5f) * 1.04f + 0.5f
                        b = (s1.third - 0.5f) * 1.04f + 0.5f
                    }
                    6 -> {
                        val f = 1f - smoothstep(0.85f, 1f, y)
                        r += -0.008f * f; g += 0.002f * f; b += 0.014f * f
                        val s1 = lmSat(r, g, b, 1.035f)
                        r = (s1.first - 0.5f) * 0.98f + 0.5f
                        g = (s1.second - 0.5f) * 0.98f + 0.5f
                        b = (s1.third - 0.5f) * 0.98f + 0.5f
                    }
                    7 -> {
                        val f = 0.012f * (1f - smoothstep(0.05f, 0.4f, y))
                        val s1 = lmSat(r + f, g + f, b + f, 1.025f)
                        r = s1.first; g = s1.second; b = s1.third
                    }
                }
                out[idx] = clamp(mix(or, clamp(r, 0f, 1f), strength), 0f, 1f)
                out[idx + 1] = clamp(mix(og, clamp(g, 0f, 1f), strength), 0f, 1f)
                out[idx + 2] = clamp(mix(ob, clamp(b, 0f, 1f), strength), 0f, 1f)
                out[idx + 3] = src[idx + 3]
            }
        }
        return out
    }

    private fun evalMadridVignette(
        r: Float,
        g: Float,
        b: Float,
        uvx: Float,
        uvy: Float,
        vignetteStrength: Float
    ): FloatArray {
        if (vignetteStrength <= 0.001f) {
            return floatArrayOf(clamp(r, 0f, 1f), clamp(g, 0f, 1f), clamp(b, 0f, 1f))
        }
        val y = r * 0.2125f + g * 0.7154f + b * 0.0721f
        val vx = (uvx - 0.5f) * 0.75f + 0.5f
        val dx = vx - 0.5f
        val dy = uvy - 0.5f
        val dist = sqrt(dx * dx + dy * dy)
        val p = 1f / 100.0f.pow(1f - y)
        val ss = 1f - smoothstep(0.2f, 1.4f, dist)
        val vs = min(1f, vignetteStrength)
        return floatArrayOf(
            clamp(mix(r, r * (1f - p) * ss + r * p, vs), 0f, 1f),
            clamp(mix(g, g * (1f - p) * ss + g * p, vs), 0f, 1f),
            clamp(mix(b, b * (1f - p) * ss + b * p, vs), 0f, 1f)
        )
    }

    private fun refM9PixelShadingFixedNoise(
        src: FloatArray,
        w: Int,
        h: Int,
        p: FloatArray,
        strength: Float,
        fixedNoise: Float
    ): FloatArray {
        val out = FloatArray(src.size)
        for (py in 0 until h) {
            val uvy = (py + 0.5f) / h.toFloat()
            for (px in 0 until w) {
                val uvx = (px + 0.5f) / w.toFloat()
                val idx = (py * w + px) * 4
                val r0 = src[idx]; val g0 = src[idx + 1]; val b0 = src[idx + 2]
                val cx = (uvx - 0.5f) * 2f; val cy = (uvy - 0.5f) * 2f
                val rad = sqrt(cx * cx + cy * cy) + fixedNoise * 0.04f * p[2]
                val denom = p[1] - p[0]
                val t = clamp((rad - p[0]) / (if (abs(denom) > 1e-5f) denom else -1f), 0f, 1f)
                val s = t * t * (3f - 2f * t)
                val yCtrl = 0.499f * r0 + 0.387f * g0 + 0.114f * b0
                val yLuma = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
                val sig = p[7] + p[6] / (1f + exp(p[4] * (p[5] - yCtrl)))
                val factor = p[3] * (sig + s * (1f - sig)) - 1f
                val st = clamp(strength, 0f, 1f)
                out[idx] = mix(r0, clamp(r0 + yLuma * factor, 0f, 1f), st)
                out[idx + 1] = mix(g0, clamp(g0 + yLuma * factor, 0f, 1f), st)
                out[idx + 2] = mix(b0, clamp(b0 + yLuma * factor, 0f, 1f), st)
                out[idx + 3] = src[idx + 3]
            }
        }
        return out
    }

    private fun refM9PixelShading(
        src: FloatArray,
        w: Int,
        h: Int,
        p: FloatArray,
        strength: Float
    ): FloatArray {
        val out = FloatArray(src.size)
        for (py in 0 until h) {
            val uvy = (py + 0.5f) / h.toFloat()
            for (px in 0 until w) {
                val uvx = (px + 0.5f) / w.toFloat()
                val idx = (py * w + px) * 4
                val r0 = src[idx]; val g0 = src[idx + 1]; val b0 = src[idx + 2]
                val cx = (uvx - 0.5f) * 2f; val cy = (uvy - 0.5f) * 2f
                val noise = fract(sin((uvx * 12.9898f + uvy * 78.233f).toDouble()).toFloat() * 43758.5453f) * 0.04f * p[2]
                val rad = sqrt(cx * cx + cy * cy) + noise
                val denom = p[1] - p[0]
                val t = clamp((rad - p[0]) / (if (abs(denom) > 1e-5f) denom else -1f), 0f, 1f)
                val s = t * t * (3f - 2f * t)
                val yCtrl = 0.499f * r0 + 0.387f * g0 + 0.114f * b0
                val yLuma = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
                val sig = p[7] + p[6] / (1f + exp(p[4] * (p[5] - yCtrl)))
                val factor = p[3] * (sig + s * (1f - sig)) - 1f
                val st = clamp(strength, 0f, 1f)
                out[idx] = mix(r0, clamp(r0 + yLuma * factor, 0f, 1f), st)
                out[idx + 1] = mix(g0, clamp(g0 + yLuma * factor, 0f, 1f), st)
                out[idx + 2] = mix(b0, clamp(b0 + yLuma * factor, 0f, 1f), st)
                out[idx + 3] = src[idx + 3]
            }
        }
        return out
    }

    companion object {
        private const val TOL_2_255 = 2.0f / 255.0f
        private const val TOL_1_255 = 1.0f / 255.0f
    }
}
