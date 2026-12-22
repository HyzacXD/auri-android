package com.auri.camera.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.GpuContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Instrumented OpenGL ES 3.1 compute & ML Kit verification for every Lane 2 shader and engine:
 * compares each GLSL compute shader against an independent Kotlin reference derived directly from
 * the Swift/Metal source on a synthetic test image containing gradient, noise, saturated patches,
 * near-black, and near-white (max error <= 2/255).
 */
@RunWith(AndroidJUnit4::class)
class Lane2ShadersInstrumentedTest {

    private val tol = 2.0f / 255.0f

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    /**
     * Generates a synthetic 64x48 RGBA float image covering all 5 required regimes:
     * gradient, deterministic noise, saturated patches (including skin tones), near-black, and near-white.
     */
    private fun makeSyntheticRgba(w: Int = 64, h: Int = 48): FloatArray {
        val data = FloatArray(w * h * 4)
        var rng = 0x12345678
        fun nextNoise(): Float {
            rng = rng xor (rng shl 13)
            rng = rng xor (rng ushr 17)
            rng = rng xor (rng shl 5)
            return ((rng and 0xFFFF) / 65535.0f - 0.5f) * 0.25f
        }

        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                val r: Float
                val g: Float
                val b: Float
                when {
                    // Region 1: Near-black (top-left)
                    y < 12 && x < 16 -> {
                        r = 0.005f + (x / 16.0f) * 0.03f
                        g = 0.004f + (y / 12.0f) * 0.025f
                        b = 0.006f
                    }
                    // Region 2: Near-white (top-right)
                    y < 12 && x >= w - 16 -> {
                        r = 0.94f + ((x - (w - 16)) / 16.0f) * 0.06f
                        g = 0.95f + (y / 12.0f) * 0.04f
                        b = 0.93f
                    }
                    // Region 3: Saturated RGB + skin-tone patches (upper middle)
                    y < 24 && x < 16 -> { r = 0.98f; g = 0.08f; b = 0.06f }
                    y < 24 && x < 32 -> { r = 0.06f; g = 0.96f; b = 0.12f }
                    y < 24 && x < 48 -> { r = 0.08f; g = 0.14f; b = 0.98f }
                    y < 24 -> { r = 0.82f; g = 0.58f; b = 0.44f } // skin tone
                    // Region 4: Deterministic noise (lower-left)
                    x < w / 2 -> {
                        val base = (y - 24) / 24.0f
                        r = (base + nextNoise()).coerceIn(0f, 1f)
                        g = (base * 0.85f + 0.1f + nextNoise()).coerceIn(0f, 1f)
                        b = (1.0f - base * 0.7f + nextNoise()).coerceIn(0f, 1f)
                    }
                    // Region 5: Smooth 2D color gradient (lower-right)
                    else -> {
                        r = (x - w / 2).toFloat() / (w / 2 - 1).toFloat()
                        g = (y - 24).toFloat() / (h - 25).toFloat()
                        b = 0.5f * (1.0f - r) + 0.5f * g
                    }
                }
                data[p] = r.coerceIn(0f, 1f)
                data[p + 1] = g.coerceIn(0f, 1f)
                data[p + 2] = b.coerceIn(0f, 1f)
                data[p + 3] = 1.0f
            }
        }
        return data
    }

    private fun assertMaxError(label: String, expected: FloatArray, actual: FloatArray, maxAllowed: Float = tol) {
        assertEquals("$label length", expected.size, actual.size)
        var maxErr = 0.0f
        var worstIdx = 0
        for (i in expected.indices) {
            val e = abs(expected[i] - actual[i])
            if (e > maxErr) {
                maxErr = e
                worstIdx = i
            }
        }
        assertTrue(
            "$label max error $maxErr (> $maxAllowed) at idx=$worstIdx (exp=${expected[worstIdx]}, got=${actual[worstIdx]})",
            maxErr <= maxAllowed
        )
    }

    private fun smoothstepRef(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // --- 1. cameralook_tone_film.comp ---

    @Test
    fun cameraLookToneFilmMatchesReferenceAndStripInvariance() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = CameraLookToneEngine.fromAssets(ctx.assets)
        val filterKey = "cl_ricoh_gr3" // has CLU1, strength=1.5, grain=20, vignette=-20
        val params = engine.params(filterKey)!!
        val table = engine.loadCLU1Table(filterKey)!!
        val strength = 0.85

        val w = 64
        val h = 48
        val src = makeSyntheticRgba(w, h)

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applyCameraLookTone(this, img, filterKey, strength, isPreview = false).use { out ->
                    downloadFloats(out)
                }
            }
        }

        // Independent Kotlin reference matching Metal `cameralook_tone_film`
        val lumaLut = CameraLookToneEngine.buildCurve256(params.luma)
        val rgbLut = CameraLookToneEngine.buildCurve256(params.rgb)
        val seed = CameraLookToneEngine.fnv1a32(filterKey)

        fun sampleLut256(lut: FloatArray, v: Float): Float {
            val pos = v.coerceIn(0f, 1f) * 255f
            val i0 = min(254, pos.toInt())
            val f = pos - i0
            return lut[i0] + (lut[i0 + 1] - lut[i0]) * f
        }

        fun toneHash(x: Int, y: Int, s: Int): Float {
            var hh = (x * 374761393) xor (y * 668265263) xor (s * 1442695041)
            hh = (hh xor (hh ushr 13)) * 1274126177
            hh = hh xor (hh ushr 16)
            return ((hh and 0x00FFFFFF).toFloat() / 8388607.5f) - 1.0f
        }

        fun toneNoise(gx: Int, gy: Int, s: Int, size: Float, rough: Float): Float {
            val sc = max(1.0f, size)
            val ix = floor(gx.toFloat() / sc).toInt()
            val iy = floor(gy.toFloat() / sc).toInt()
            val n1 = toneHash(ix, iy, s)
            val n2 = toneHash(gx, gy, s xor 0x517cc1b7)
            val t = (rough / 100.0f).coerceIn(0f, 1f)
            return n1 + (n2 - n1) * t
        }

        val expected = FloatArray(src.size)
        val cluTmp = FloatArray(3)
        val paramStr = params.strength.coerceIn(1.0f, 1.8f)
        val userStr = strength.toFloat()
        val grainSize = max(0.5f, params.grainSize)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                val or_ = src[p]; val og = src[p + 1]; val ob = src[p + 2]
                CameraLookToneEngine.sampleCLU1Tetrahedral(table, or_, og, ob, cluTmp)
                var cr = sampleLut256(rgbLut, cluTmp[0])
                var cg = sampleLut256(rgbLut, cluTmp[1])
                var cb = sampleLut256(rgbLut, cluTmp[2])
                var ly = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                val yCurved = sampleLut256(lumaLut, ly)
                if (ly > 1e-6f) {
                    val sc = yCurved / ly
                    cr = (cr * sc).coerceIn(0f, 1f)
                    cg = (cg * sc).coerceIn(0f, 1f)
                    cb = (cb * sc).coerceIn(0f, 1f)
                } else {
                    val v = yCurved.coerceIn(0f, 1f)
                    cr = v; cg = v; cb = v
                }
                cr = CameraLookToneEngine.toneIntensify(or_, cr, paramStr)
                cg = CameraLookToneEngine.toneIntensify(og, cg, paramStr)
                cb = CameraLookToneEngine.toneIntensify(ob, cb, paramStr)
                ly = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb

                val clr = params.clarity.coerceIn(-20f, 0f) / 100f
                val clrDelta = (ly - 1f) * clr

                val nx = (2f * x + 1f - w) / w.toFloat()
                val ny = (2f * y + 1f - h) / h.toFloat()
                val r2 = 0.5f * (nx * nx + ny * ny)
                val mp = (params.midpoint / 100f).coerceIn(0f, 0.85f)
                val vt = ((r2 - mp) / max(1e-4f, 1f - mp)).coerceIn(0f, 1f)
                val vs = vt * vt * (3f - 2f * vt)
                val vigGain = 2.0.pow(((params.vignette / 100f).coerceIn(-1.25f, 1.25f) * vs).toDouble()).toFloat()

                val bandW = if (ly < 0.5f) {
                    params.shadows + (params.midtones - params.shadows) * (ly * 2f)
                } else {
                    params.midtones + (params.highlights - params.midtones) * (ly * 2f - 1f)
                }
                val gAmp = params.grain.coerceIn(0f, 100f) / 100f * max(0f, bandW) / 100f * 0.06f
                val cv = (params.colorVariation / 100f).coerceIn(0f, 1f)
                val baseN = toneNoise(x, y, seed, grainSize, params.roughness) * gAmp
                val cNr = toneNoise(x, y, seed + 1, grainSize, params.roughness) * (gAmp * cv)
                val cNg = toneNoise(x, y, seed + 2, grainSize, params.roughness) * (gAmp * cv)
                val cNb = toneNoise(x, y, seed + 3, grainSize, params.roughness) * (gAmp * cv)

                val tr = ((cr + clrDelta) * vigGain + baseN + cNr).coerceIn(0f, 1f)
                val tg = ((cg + clrDelta) * vigGain + baseN + cNg).coerceIn(0f, 1f)
                val tb = ((cb + clrDelta) * vigGain + baseN + cNb).coerceIn(0f, 1f)

                expected[p] = or_ + (tr - or_) * userStr
                expected[p + 1] = og + (tg - og) * userStr
                expected[p + 2] = ob + (tb - ob) * userStr
                expected[p + 3] = 1.0f
            }
        }

        assertMaxError("cameralook_tone_film", expected, actual)

        // Verify >16 MP horizontal strip invariance (bottom half offsetY = h/2)
        val stripY = h / 2
        val stripH = h - stripY
        val stripSrc = src.copyOfRange(stripY * w * 4, h * w * 4)
        val stripActual = GpuContext.stills.run {
            uploadFloats(w, stripH, stripSrc, Fmt.RGBA16F).use { img ->
                engine.applyCameraLookTone(
                    this, img, filterKey, strength, isPreview = false,
                    fullWidth = w, fullHeight = h, offsetX = 0, offsetY = stripY
                ).use { out -> downloadFloats(out) }
            }
        }
        val expectedStrip = actual.copyOfRange(stripY * w * 4, h * w * 4)
        assertMaxError("cameralook_tone_film strip invariance", expectedStrip, stripActual, 1e-4f)

        engine.releaseGpuCache()
    }

    // --- 2. cameralook_night_shoulder.comp ---

    @Test
    fun cameraLookNightShoulderMatchesReference() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = CameraLookToneEngine.fromAssets(ctx.assets)
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applyNightHighlightsShoulder(this, img, LeicaSceneMetrics(p50 = 0.15f, estimatedLux = 20f)).use { out ->
                    downloadFloats(out)
                }
            }
        }

        val expected = FloatArray(src.size)
        for (i in 0 until w * h) {
            val p = i * 4
            var r = src[p]; var g = src[p + 1]; var b = src[p + 2]
            val mx = max(r, max(g, b))
            if (mx > 0.72f) {
                val u = (mx - 0.72f) / 0.28f
                val target = 0.72f + (0.28f * u) / (1.0f + 0.32f * u)
                val sc = target / mx
                r *= sc; g *= sc; b *= sc
            }
            expected[p] = r.coerceIn(0f, 1f)
            expected[p + 1] = g.coerceIn(0f, 1f)
            expected[p + 2] = b.coerceIn(0f, 1f)
            expected[p + 3] = 1.0f
        }
        assertMaxError("cameralook_night_shoulder", expected, actual)
    }

    // --- 3. quality80_chroma_lowlight.comp ---

    @Test
    fun quality80ChromaLowLightMatchesReferenceAndProtectsHighlights() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)
        val iso = 1600f
        val chromaSigma = 12.0f
        val metrics = LeicaSceneMetrics(p50 = 0.20f)

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applyChromaAndLowLightPass(
                    this, img, iso = iso, metrics = metrics, precomputedChromaSigma = chromaSigma
                ).use { out -> downloadFloats(out) }
            }
        }

        val isoNorm = ((iso - 320f) / 1600f).coerceIn(0f, 1f)
        val chromaMix = min(0.85f, max(0.25f, (chromaSigma - 2f) / 16f + isoNorm * 0.25f))
        val lumaMix = min(0.45f, isoNorm * 0.45f)
        val uChromaSigma = max(7.0f, chromaSigma * 2.8f) / 255.0f
        val uLumaSigma = max(5.0f, (3.0f + isoNorm * 10.0f) * 2.4f) / 255.0f

        val expected = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                val cr = src[p]; val cg = src[p + 1]; val cb = src[p + 2]
                val cy = 0.299f * cr + 0.587f * cg + 0.114f * cb
                val yGate = LeicaQuality80Engine.lowLightYGate(cy * 255f)
                if (yGate <= 0.001f) {
                    expected[p] = cr; expected[p + 1] = cg; expected[p + 2] = cb; expected[p + 3] = 1f
                    continue
                }
                val cCo = cr - cb
                val cCg = cg - 0.5f * (cr + cb)
                val effLS = max(0.004f, uLumaSigma * yGate)
                val effCS = max(0.004f, uChromaSigma * yGate)
                val invLS2 = 1f / max(1e-5f, 2f * effLS * effLS)
                val invCS2 = 1f / max(1e-5f, 2f * effCS * effCS)

                var sumY = 0f; var wY = 0f
                var sumCo = 0f; var sumCg = 0f; var wC = 0f
                for (dy in -2..2) {
                    val nyi = (y + dy).coerceIn(0, h - 1)
                    for (dx in -2..2) {
                        val nxi = (x + dx).coerceIn(0, w - 1)
                        val np = (nyi * w + nxi) * 4
                        val nr = src[np]; val ng = src[np + 1]; val nb = src[np + 2]
                        val ny = 0.299f * nr + 0.587f * ng + 0.114f * nb
                        val nCo = nr - nb
                        val nCg = ng - 0.5f * (nr + nb)
                        val dist2 = (dx * dx + dy * dy).toFloat()
                        val sp = exp(-dist2 / 4.5f)
                        val dY = ny - cy
                        val wy = sp * exp(-(dY * dY) * invLS2)
                        sumY += ny * wy; wY += wy
                        val dC2 = (nCo - cCo) * (nCo - cCo) + (nCg - cCg) * (nCg - cCg)
                        val wc = sp * exp(-(dY * dY) * invLS2 * 0.5f - dC2 * invCS2)
                        sumCo += nCo * wc; sumCg += nCg * wc; wC += wc
                    }
                }
                val fY = cy + (sumY / max(wY, 1e-6f) - cy) * (lumaMix * yGate)
                val fCo = cCo + (sumCo / max(wC, 1e-6f) - cCo) * (chromaMix * yGate)
                val fCg = cCg + (sumCg / max(wC, 1e-6f) - cCg) * (chromaMix * yGate)
                val t = fY - 0.5f * fCg
                expected[p] = (t + 0.5f * fCo).coerceIn(0f, 1f)
                expected[p + 1] = (fY + 0.5f * fCg).coerceIn(0f, 1f)
                expected[p + 2] = (t - 0.5f * fCo).coerceIn(0f, 1f)
                expected[p + 3] = 1f
            }
        }
        assertMaxError("quality80_chroma_lowlight", expected, actual)

        // Verify near-white pixels (y >= 176/255) were strictly untouched
        val nwIdx = (2 * w + (w - 4)) * 4
        assertEquals(src[nwIdx], actual[nwIdx], 1e-3f)
        assertEquals(src[nwIdx + 1], actual[nwIdx + 1], 1e-3f)
        assertEquals(src[nwIdx + 2], actual[nwIdx + 2], 1e-3f)
    }

    // --- 4. quality80_spatial_detail.comp ---

    @Test
    fun quality80SpatialDetailMatchesReference() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)
        val iso = 800f
        val strength = 0.65f

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applySpatialDetailRecover(this, img, iso = iso, strength = strength).use { out ->
                    downloadFloats(out)
                }
            }
        }

        val isoDamp = 1.0f - smoothstepRef(600f, 3200f, iso) * 0.45f
        val gain = 1.65f * strength * isoDamp
        val maxDelta = 16f / 255f
        val noiseFloor = (2.5f + smoothstepRef(400f, 2400f, iso) * 4.5f) / 255f

        fun lumaAt(xx: Int, yy: Int): Float {
            val p = (yy.coerceIn(0, h - 1) * w + xx.coerceIn(0, w - 1)) * 4
            return 0.2126f * src[p] + 0.7152f * src[p + 1] + 0.0722f * src[p + 2]
        }

        val expected = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                val cy = lumaAt(x, y)
                val blurY = 0.25f * cy +
                    0.125f * (lumaAt(x - 1, y) + lumaAt(x + 1, y) + lumaAt(x, y - 1) + lumaAt(x, y + 1)) +
                    0.0625f * (lumaAt(x - 1, y - 1) + lumaAt(x + 1, y - 1) + lumaAt(x - 1, y + 1) + lumaAt(x + 1, y + 1))
                val detail = cy - blurY
                val gate = smoothstepRef(noiseFloor, noiseFloor * 2.5f, abs(detail))
                val tierCap = if (cy >= 0.80f) 4f / 255f else if (cy >= 0.70f) 6f / 255f else maxDelta
                val tierBlend = if (cy >= 0.70f) 0.55f else 0.75f
                val delta = (detail * gain * tierBlend * gate).coerceIn(-tierCap, tierCap)
                expected[p] = (src[p] + delta).coerceIn(0f, 1f)
                expected[p + 1] = (src[p + 1] + delta).coerceIn(0f, 1f)
                expected[p + 2] = (src[p + 2] + delta).coerceIn(0f, 1f)
                expected[p + 3] = 1f
            }
        }
        assertMaxError("quality80_spatial_detail", expected, actual)
    }

    // --- 5. quality80_dynamic_range.comp ---

    @Test
    fun quality80DynamicRangeMatchesReference() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val ref = makeSyntheticRgba(w, h)
        // Graded image with deeper shadows and brighter highlights
        val graded = FloatArray(ref.size) { i ->
            if (i % 4 == 3) 1f else (ref[i] * 1.15f - 0.05f).coerceIn(0f, 1f)
        }
        val strength = 0.85f

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, graded, Fmt.RGBA16F).use { gImg ->
                uploadFloats(w, h, ref, Fmt.RGBA16F).use { rImg ->
                    engine.applyLeicaDynamicRange(this, gImg, rImg, strength = strength).use { out ->
                        downloadFloats(out)
                    }
                }
            }
        }

        val expected = FloatArray(graded.size)
        for (i in 0 until w * h) {
            val p = i * 4
            val gr = graded[p]; val gg = graded[p + 1]; val gb = graded[p + 2]
            val rr = ref[p]; val rg = ref[p + 1]; val rb = ref[p + 2]
            val yS = 0.2126f * gr + 0.7152f * gg + 0.0722f * gb
            val yH = 0.2126f * rr + 0.7152f * rg + 0.0722f * rb
            val w1 = (1.0f - abs(yH - 0.14f) / 0.14f).coerceIn(0f, 1f)
            var yT = yS + max(0f, yH - yS) * w1 * 0.35f
            val w2 = ((yH - 0.65f) / 0.25f).coerceIn(0f, 1f)
            yT -= max(0f, yT - yH) * w2 * 0.50f
            val maxC = max(gr, max(gg, gb))
            val gain = if (yS > 1e-4f) min(yT / yS, 1.0f / max(maxC, 1e-4f)) else 1.0f
            val pr = (gr * gain).coerceIn(0f, 1f)
            val pg = (gg * gain).coerceIn(0f, 1f)
            val pb = (gb * gain).coerceIn(0f, 1f)
            expected[p] = gr + (pr - gr) * strength
            expected[p + 1] = gg + (pg - gg) * strength
            expected[p + 2] = gb + (pb - gb) * strength
            expected[p + 3] = 1f
        }
        assertMaxError("quality80_dynamic_range", expected, actual)
    }

    // --- 6. palette_values_pixel.comp ---

    @Test
    fun paletteValuesPixelMatchesReferenceAndStripInvariance() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)

        val sat = 18f; val con = -14f; val temp = 25f; val tint = -15f; val vig = 40f; val grain = 30f
        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applyPaletteValues(this, img, sat, con, temp, tint, vig, grain).use { out ->
                    downloadFloats(out)
                }
            }
        }

        val expected = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                var r = src[p] * 255f
                var g = src[p + 1] * 255f
                var b = src[p + 2] * 255f
                val luma = 0.213f * r + 0.715f * g + 0.072f * b
                val satC = 1f + sat / 100f
                r = luma + (r - luma) * satC
                g = luma + (g - luma) * satC
                b = luma + (b - luma) * satC
                val conC = 1f + con / 200f
                r = 128f + (r - 128f) * conC
                g = 128f + (g - 128f) * conC
                b = 128f + (b - 128f) * conC
                val tempN = temp / 100f
                val tintN = tint / 100f
                r += 18f * tempN + 6f * tintN
                g -= 12f * tintN
                b += -18f * tempN + 6f * tintN
                val fx = (2f * x + 1f) / w.toFloat() - 1f
                val fy = (2f * y + 1f) / h.toFloat() - 1f
                val amt = (vig / 100f) * 0.45f * min(1f, (fx * fx + fy * fy) / 1.4f)
                r *= (1f - amt); g *= (1f - amt); b *= (1f - amt)
                var hh = (x * 73856093) xor (y * 19349663)
                hh = hh xor (hh ushr 13)
                hh *= 1274126177
                hh = hh xor (hh ushr 16)
                val n = ((hh and 65535).toFloat() / 32767.5f) - 1.0f
                val gn = (grain / 100f) * 10f * n
                expected[p] = ((r + gn) / 255f).coerceIn(0f, 1f)
                expected[p + 1] = ((g + gn) / 255f).coerceIn(0f, 1f)
                expected[p + 2] = ((b + gn) / 255f).coerceIn(0f, 1f)
                expected[p + 3] = 1f
            }
        }
        assertMaxError("palette_values_pixel", expected, actual)

        // Strip invariance check
        val stripY = 16
        val stripH = h - stripY
        val stripSrc = src.copyOfRange(stripY * w * 4, h * w * 4)
        val stripActual = GpuContext.stills.run {
            uploadFloats(w, stripH, stripSrc, Fmt.RGBA16F).use { img ->
                engine.applyPaletteValues(
                    this, img, sat, con, temp, tint, vig, grain,
                    fullWidth = w, fullHeight = h, offsetX = 0, offsetY = stripY
                ).use { out -> downloadFloats(out) }
            }
        }
        assertMaxError(
            "palette_values_pixel strip invariance",
            actual.copyOfRange(stripY * w * 4, h * w * 4),
            stripActual,
            1e-4f
        )
    }

    // --- 7. person_quality_finish.comp + ML Kit no-person parity ---

    @Test
    fun personQualityFinishMatchesReferenceAndNoPersonEqualsNoMaskBranch() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val orig = makeSyntheticRgba(w, h)
        val graded = FloatArray(orig.size) { i ->
            if (i % 4 == 3) 1f else (orig[i] * 0.90f + 0.05f).coerceIn(0f, 1f)
        }
        // Synthetic soft circular person mask centered in frame
        val mask = FloatArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - w * 0.5f) / (w * 0.3f)
                val dy = (y - h * 0.5f) / (h * 0.35f)
                val v = (1.0f - (dx * dx + dy * dy)).coerceIn(0f, 1f)
                val p = (y * w + x) * 4
                mask[p] = v; mask[p + 1] = v; mask[p + 2] = v; mask[p + 3] = 1f
            }
        }

        val lift = 0.08f
        val protect = 0.32f
        val bgDepth = 0.06f

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, orig, Fmt.RGBA16F).use { oImg ->
                uploadFloats(w, h, graded, Fmt.RGBA16F).use { gImg ->
                    uploadFloats(w, h, mask, Fmt.RGBA16F).use { mImg ->
                        engine.applyPersonMaskedFinishWithMask(this, oImg, gImg, mImg, lift, protect).use { out ->
                            downloadFloats(out)
                        }
                    }
                }
            }
        }

        val expected = FloatArray(orig.size)
        for (i in 0 until w * h) {
            val p = i * 4
            val or_ = orig[p]; val og = orig[p + 1]; val ob = orig[p + 2]
            val gr = graded[p]; val gg = graded[p + 1]; val gb = graded[p + 2]
            val pMask = mask[p].coerceIn(0f, 1f)
            val rg = og / max(or_, 1e-5f)
            val skin = smoothstepRef(0.32f, 0.58f, rg) * (1f - smoothstepRef(0.88f, 1.0f, rg)) *
                (if (og >= ob) 1f else 0f) * (if (or_ >= og) 1f else 0f)
            val prot = pMask * skin * protect
            var cr = gr + (or_ - gr) * prot
            var cg = gg + (og - gg) * prot
            var cb = gb + (ob - gb) * prot
            val ly = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
            val midWindow = smoothstepRef(0.05f, 0.25f, ly) * (1f - smoothstepRef(0.70f, 0.96f, ly))
            val subjectGain = 1f + lift * pMask * midWindow
            val bgGain = 1f - bgDepth * (1f - pMask) * smoothstepRef(0.10f, 0.55f, ly)
            val gTot = subjectGain * bgGain
            expected[p] = (cr * gTot).coerceIn(0f, 1f)
            expected[p + 1] = (cg * gTot).coerceIn(0f, 1f)
            expected[p + 2] = (cb * gTot).coerceIn(0f, 1f)
            expected[p + 3] = 1f
        }
        assertMaxError("person_quality_finish", expected, actual)

        // Real bundled ML Kit Selfie Segmentation on a non-person synthetic gradient image:
        // must detect NO person and match iOS "no mask" branch (exact unmodified graded output)!
        val mlKitMask = PersonMask(MlKitSelfieMaskBackend())
        val noPersonOut = GpuContext.stills.run {
            uploadFloats(w, h, orig, Fmt.RGBA16F).use { oImg ->
                uploadFloats(w, h, graded, Fmt.RGBA16F).use { gImg ->
                    val rawFullMask = mlKitMask.generateFullResMask(this, oImg)
                    assertNull("Bundled ML Kit must detect no person on synthetic geometric patches", rawFullMask)
                    engine.applyPersonMaskedFinish(this, oImg, gImg, isPreview = false, personMask = mlKitMask).use { out ->
                        downloadFloats(out)
                    }
                }
            }
        }
        // Must equal graded exactly (within half-float round-trip)
        assertMaxError("no-person equals iOS no-mask branch", graded, noPersonOut, 1e-3f)
    }

    @Test
    fun personMaskPreviewRefreshThrottlesAt450MsAndCaches() {
        val engine = LeicaQuality80Engine()
        val w = 64; val h = 48
        val orig = makeSyntheticRgba(w, h)
        val graded = FloatArray(orig.size) { i ->
            if (i % 4 == 3) 1f else (orig[i] * 0.85f + 0.08f).coerceIn(0f, 1f)
        }

        var fakeNow = 1_000_000_000L
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val firstDone = java.util.concurrent.CountDownLatch(1)
        val secondDone = java.util.concurrent.CountDownLatch(1)
        val backend = PersonMaskBackend { bmp, accurate ->
            assertTrue("Preview must request fast mode", !accurate)
            assertTrue("Preview snapshot long edge <= 256", max(bmp.width, bmp.height) <= 256)
            val c = calls.incrementAndGet()
            val data = PersonMaskData(16, 16, FloatArray(16 * 16) { 0.9f })
            if (c == 1) firstDone.countDown()
            if (c == 2) secondDone.countDown()
            data
        }
        val pm = PersonMask(backend = backend, clockNanos = { fakeNow })

        GpuContext.stills.run {
            uploadFloats(w, h, orig, Fmt.RGBA16F).use { oImg ->
                uploadFloats(w, h, graded, Fmt.RGBA16F).use { gImg ->
                    // Frame 1: triggers async refresh #1 immediately, returns without blocking
                    engine.applyPersonMaskedFinish(this, oImg, gImg, isPreview = true, personMask = pm).close()
                    assertTrue("First async mask should complete", firstDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(1, calls.get())

                    // Frame 2 (+200ms < 450ms): must reuse cached mask and NOT trigger a second call
                    fakeNow += 200_000_000L
                    val cachedOut = engine.applyPersonMaskedFinish(this, oImg, gImg, isPreview = true, personMask = pm).use {
                        downloadFloats(it)
                    }
                    assertEquals(1, calls.get())
                    // With 0.9 person mask, output should differ from graded (subject lift applied)
                    var diff = 0f
                    for (i in graded.indices) diff = max(diff, abs(cachedOut[i] - graded[i]))
                    assertTrue("Cached preview mask should apply subject lift", diff > 0.01f)

                    // Frame 3 (+300ms -> total 500ms >= 450ms): triggers refresh #2
                    fakeNow += 300_000_000L
                    engine.applyPersonMaskedFinish(this, oImg, gImg, isPreview = true, personMask = pm).close()
                    assertTrue("Second async mask should complete", secondDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(2, calls.get())
                }
            }
            pm.releaseGpuCache()
        }
    }

    // --- 8. ipe_gamma_cc.comp ---

    @Test
    fun ipeGammaCcMatchesReference() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LeicaIpeAeEngine.fromAssets(ctx.assets)
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)
        val metrics = LeicaSceneMetrics(estimatedLux = 320f, estimatedCCT = 4900f, dynamicRange = 4.0f)
        val zoom = 1.0f
        val strength = 0.55f
        val resolved = engine.resolveParams(metrics, zoom)!!

        val actual = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                engine.applyIpeColorAndGamma(this, img, metrics, zoom, strength).use { out ->
                    downloadFloats(out)
                }
            }
        }

        fun sampleGamma(v: Float): Float {
            val pos = v.coerceIn(0f, 1f) * 256f
            val i0 = min(255, pos.toInt())
            val f = pos - i0
            return resolved.gamma257[i0] + (resolved.gamma257[i0 + 1] - resolved.gamma257[i0]) * f
        }

        val expected = FloatArray(src.size)
        for (i in 0 until w * h) {
            val p = i * 4
            val or_ = src[p]; val og = src[p + 1]; val ob = src[p + 2]
            val lr = (if (or_ > 0f) or_.toDouble().pow(2.2).toFloat() else 0f) * resolved.aeEvMul
            val lg = (if (og > 0f) og.toDouble().pow(2.2).toFloat() else 0f) * resolved.aeEvMul
            val lb = (if (ob > 0f) ob.toDouble().pow(2.2).toFloat() else 0f) * resolved.aeEvMul
            val cr = (resolved.row0[0] * lr + resolved.row0[1] * lg + resolved.row0[2] * lb).coerceIn(0f, 1f)
            val cg = (resolved.row1[0] * lr + resolved.row1[1] * lg + resolved.row1[2] * lb).coerceIn(0f, 1f)
            val cb = (resolved.row2[0] * lr + resolved.row2[1] * lg + resolved.row2[2] * lb).coerceIn(0f, 1f)
            val gr = sampleGamma(cr)
            val gg = sampleGamma(cg)
            val gb = sampleGamma(cb)
            expected[p] = (or_ + (gr - or_) * strength).coerceIn(0f, 1f)
            expected[p + 1] = (og + (gg - og) * strength).coerceIn(0f, 1f)
            expected[p + 2] = (ob + (gb - ob) * strength).coerceIn(0f, 1f)
            expected[p + 3] = 1f
        }
        assertMaxError("ipe_gamma_cc", expected, actual)
    }

    // --- 9. native_light_apply.comp ---

    @Test
    fun nativeLightMatchesReferenceAndStripInvariance() {
        val engine = NativeLightEngine()
        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)

        // Compare against exact uploaded RGBA16F pixels (FP16 input quantization at the top3=1.0
        // highlight knee would otherwise amplify 2.5e-4 upload rounding through the 12.92x sRGB
        // shadow slope) AND verify exact FP32 input parity as well.
        val (field, fp16Src, actual) = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                val quantizedIn = downloadFloats(img)
                val f = engine.analyze(this, img)!!
                val outFloats = engine.apply(this, img, precomputedField = f).use { out ->
                    downloadFloats(out)
                }
                Triple(f, quantizedIn, outFloats)
            }
        }

        val expected = FloatArray(src.size)
        val tmp = FloatArray(3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                NativeLightField.applyPixelCpu(fp16Src[p], fp16Src[p + 1], fp16Src[p + 2], x, y, w, h, field, tmp)
                expected[p] = tmp[0]
                expected[p + 1] = tmp[1]
                expected[p + 2] = tmp[2]
                expected[p + 3] = 1f
            }
        }
        assertMaxError("native_light_apply (RGBA16F)", expected, actual)

        // Also verify exact FP32 input against unquantized `src`
        val actual32 = GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA32F).use { img ->
                engine.apply(this, img, precomputedField = field).use { out ->
                    downloadFloats(out)
                }
            }
        }
        val expected32 = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                NativeLightField.applyPixelCpu(src[p], src[p + 1], src[p + 2], x, y, w, h, field, tmp)
                expected32[p] = tmp[0]
                expected32[p + 1] = tmp[1]
                expected32[p + 2] = tmp[2]
                expected32[p + 3] = 1f
            }
        }
        assertMaxError("native_light_apply (RGBA32F)", expected32, actual32)

        // Strip invariance check
        val stripY = h / 2
        val stripH = h - stripY
        val stripSrc = src.copyOfRange(stripY * w * 4, h * w * 4)
        val stripActual = GpuContext.stills.run {
            uploadFloats(w, stripH, stripSrc, Fmt.RGBA16F).use { img ->
                engine.apply(
                    this, img, precomputedField = field,
                    fullWidth = w, fullHeight = h, offsetX = 0, offsetY = stripY
                ).use { out -> downloadFloats(out) }
            }
        }
        assertMaxError(
            "native_light_apply strip invariance",
            actual.copyOfRange(stripY * w * 4, h * w * 4),
            stripActual,
            1e-4f
        )
    }

    // --- End-to-end GPU smoke tests for SceneColorTransfer, Lm9Stats, and LunaAi ---

    @Test
    fun sceneColorTransferAndLunaAiAndLm9StatsRunCleanlyOnGpu() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val sct = SceneColorTransferAndReferenceEngine.fromAssets(ctx.assets)
        val q80 = LeicaQuality80Engine()
        val luna = LunaAiEngine()

        val w = 64; val h = 48
        val src = makeSyntheticRgba(w, h)

        GpuContext.stills.run {
            uploadFloats(w, h, src, Fmt.RGBA16F).use { img ->
                // SceneColorTransfer still + preview cache
                sct.applyAdaptiveReferenceTone(this, img, LeicaSceneMetrics(), strength = 0.6, isPreview = false).use { out ->
                    val floats = downloadFloats(out)
                    assertTrue(floats.all { it.isFinite() && it in -0.01f..1.01f })
                }
                sct.applyAdaptiveReferenceTone(this, img, LeicaSceneMetrics(), strength = 0.6, isPreview = true).use { out ->
                    val floats = downloadFloats(out)
                    assertTrue(floats.all { it.isFinite() && it in -0.01f..1.01f })
                }

                // Lm9Stats balance
                q80.applyLm9StatsBalance(this, img, strength = 0.25).use { out ->
                    val floats = downloadFloats(out)
                    assertTrue(floats.all { it.isFinite() })
                }

                // LunaAi GPU analyze + adaptive 17^3 Lut3D + CiOps.colorCube
                val stats = luna.analyze(this, img, iso = 200f)
                val lut = luna.buildAdaptiveLut3D(this, LunaAiEngine.MODE_CINEMA, stats)
                assertNotNull(lut)
                lut!!.use { l ->
                    CiOps.colorCube(this, img, l, 1.0f).use { graded ->
                        val floats = downloadFloats(graded)
                        assertTrue(floats.all { it.isFinite() && it in -0.01f..1.01f })
                    }
                }
            }
        }
        sct.releaseGpuCache()
    }

    // --- 4a. Bilinear probe vs independent CPU reference (non-square, non-integer ratio) ---

    @Test
    fun bilinearProbeMatchesCpuReferenceOnNonSquareNonIntegerRatio() {
        val srcW = 173
        val srcH = 119
        val dstW = 64
        val dstH = 48
        val src = makeSyntheticRgba(srcW, srcH)

        // Independent CPU bilinear reference at uv = (i + 0.5) / outSize, clamped edges
        fun cpuBilinearRgbBytes(source: FloatArray): ByteArray {
            val out = ByteArray(dstW * dstH * 4)
            for (y in 0 until dstH) {
                val sy = ((y + 0.5f) / dstH.toFloat()) * srcH.toFloat() - 0.5f
                val y0 = floor(sy).toInt()
                val fy = sy - y0
                val cy0 = y0.coerceIn(0, srcH - 1)
                val cy1 = (y0 + 1).coerceIn(0, srcH - 1)
                for (x in 0 until dstW) {
                    val sx = ((x + 0.5f) / dstW.toFloat()) * srcW.toFloat() - 0.5f
                    val x0 = floor(sx).toInt()
                    val fx = sx - x0
                    val cx0 = x0.coerceIn(0, srcW - 1)
                    val cx1 = (x0 + 1).coerceIn(0, srcW - 1)

                    val i00 = (cy0 * srcW + cx0) * 4
                    val i10 = (cy0 * srcW + cx1) * 4
                    val i01 = (cy1 * srcW + cx0) * 4
                    val i11 = (cy1 * srcW + cx1) * 4
                    val dstIdx = (y * dstW + x) * 4
                    for (c in 0 until 3) {
                        val top = source[i00 + c] + (source[i10 + c] - source[i00 + c]) * fx
                        val bot = source[i01 + c] + (source[i11 + c] - source[i01 + c]) * fx
                        val v = (top + (bot - top) * fy).coerceIn(0f, 1f)
                        out[dstIdx + c] = (v * 255.0f).roundToInt().coerceIn(0, 255).toByte()
                    }
                    out[dstIdx + 3] = 255.toByte()
                }
            }
            return out
        }

        val expected = cpuBilinearRgbBytes(src)

        // Test BOTH RGBA16F (linear default) and RGBA32F (GL_NEAREST default) to prove the probe
        // always evaluates genuine bilinear filtering regardless of input sampler state.
        for (fmt in listOf(Fmt.RGBA16F, Fmt.RGBA32F)) {
            val actual = GpuContext.stills.run {
                uploadFloats(srcW, srcH, src, fmt).use { img ->
                    probeBilinearToRgbaBytes(this, img, dstW, dstH)
                }
            }
            assertEquals(expected.size, actual.size)
            var maxByteErr = 0
            var worstIdx = 0
            for (i in expected.indices) {
                if (i % 4 == 3) continue
                val e = abs((expected[i].toInt() and 0xFF) - (actual[i].toInt() and 0xFF))
                if (e > maxByteErr) {
                    maxByteErr = e
                    worstIdx = i
                }
            }
            assertTrue(
                "Bilinear probe ($fmt) max error $maxByteErr/255 (> 1/255) at idx=$worstIdx " +
                    "(exp=${expected[worstIdx].toInt() and 0xFF}, got=${actual[worstIdx].toInt() and 0xFF})",
                maxByteErr <= 1
            )
        }
    }

    // --- 4b. High-res (>= 2048x1536) noisy vs clean chroma sigma + dark-area denoise ---

    @Test
    fun highResNoisyImageChromaSigmaAndLowLightDenoise() {
        val w = 2048
        val h = 1536
        val engine = LeicaQuality80Engine()

        // Direct off-heap RGBA8 buffer (~12 MB) — never allocate a full-res FloatArray on Java heap.
        val cleanBuf = ByteBuffer.allocateDirect(w * h * 4)
        val noisyBuf = ByteBuffer.allocateDirect(w * h * 4)

        var rng = 0x5A17C3D1
        fun nextUnitGaussian(): Float {
            // Irwin-Hall (sum of 12 uniforms - 6): exact mean 0, exact sd 1.0
            var sum = -6.0f
            for (k in 0 until 12) {
                rng = rng xor (rng shl 13)
                rng = rng xor (rng ushr 17)
                rng = rng xor (rng shl 5)
                sum += (rng and 0xFFFF) * (1.0f / 65536.0f)
            }
            return sum
        }

        val noiseSd = 15.0f
        for (y in 0 until h) {
            val isDarkHalf = y < h / 2
            val baseR = if (isDarkHalf) 38 + (y * 10 / (h / 2)) else 218
            val baseG = if (isDarkHalf) 34 + (y * 10 / (h / 2)) else 214
            val baseB = if (isDarkHalf) 42 + (y * 10 / (h / 2)) else 210
            for (x in 0 until w) {
                val rClean = (baseR + (x * 8 / w)).coerceIn(0, 255)
                val gClean = (baseG + (x * 6 / w)).coerceIn(0, 255)
                val bClean = (baseB + (x * 8 / w)).coerceIn(0, 255)

                cleanBuf.put(rClean.toByte())
                cleanBuf.put(gClean.toByte())
                cleanBuf.put(bClean.toByte())
                cleanBuf.put(255.toByte())

                val rNoisy = (rClean + nextUnitGaussian() * noiseSd).roundToInt().coerceIn(0, 255)
                val gNoisy = (gClean + nextUnitGaussian() * noiseSd).roundToInt().coerceIn(0, 255)
                val bNoisy = (bClean + nextUnitGaussian() * noiseSd).roundToInt().coerceIn(0, 255)

                noisyBuf.put(rNoisy.toByte())
                noisyBuf.put(gNoisy.toByte())
                noisyBuf.put(bNoisy.toByte())
                noisyBuf.put(255.toByte())
            }
        }
        cleanBuf.rewind()
        noisyBuf.rewind()

        fun chromaVariance(rgba: FloatArray): Double {
            val n = rgba.size / 4
            var sumCo = 0.0
            var sumCg = 0.0
            for (i in 0 until n) {
                val p = i * 4
                val r = rgba[p].toDouble()
                val g = rgba[p + 1].toDouble()
                val b = rgba[p + 2].toDouble()
                sumCo += (r - b)
                sumCg += (g - 0.5 * (r + b))
            }
            val meanCo = sumCo / n
            val meanCg = sumCg / n
            var varCo = 0.0
            var varCg = 0.0
            for (i in 0 until n) {
                val p = i * 4
                val r = rgba[p].toDouble()
                val g = rgba[p + 1].toDouble()
                val b = rgba[p + 2].toDouble()
                val dCo = (r - b) - meanCo
                val dCg = (g - 0.5 * (r + b)) - meanCg
                varCo += dCo * dCo
                varCg += dCg * dCg
            }
            return (varCo + varCg) / n
        }

        val cleanSigma = GpuContext.stills.run {
            upload(w, h, Fmt.RGBA8, cleanBuf).use { cleanImg ->
                engine.estimateChromaNoise(this, cleanImg)
            }
        }
        assertTrue("Clean 2048x1536 image must have chroma sigma < 3.0, got $cleanSigma", cleanSigma < 3.0f)

        val (noisySigma, darkVarBefore, darkVarAfter, brightVarBefore, brightVarAfter) = GpuContext.stills.run {
            upload(w, h, Fmt.RGBA8, noisyBuf).use { noisyImg ->
                val sigma = engine.estimateChromaNoise(this, noisyImg)
                val darkBefore = CiOps.crop(this, noisyImg, 128, 128, 256, 256).use { downloadFloats(it) }
                val brightBefore = CiOps.crop(this, noisyImg, 128, 1024, 128, 128).use { downloadFloats(it) }

                engine.applyChromaAndLowLightPass(
                    gpu = this,
                    input = noisyImg,
                    iso = 1600f,
                    metrics = LeicaSceneMetrics(p50 = 0.20f)
                ).use { denoisedImg ->
                    val darkAfter = CiOps.crop(this, denoisedImg, 128, 128, 256, 256).use { downloadFloats(it) }
                    val brightAfter = CiOps.crop(this, denoisedImg, 128, 1024, 128, 128).use { downloadFloats(it) }
                    doubleArrayOf(
                        sigma.toDouble(),
                        chromaVariance(darkBefore),
                        chromaVariance(darkAfter),
                        chromaVariance(brightBefore),
                        chromaVariance(brightAfter)
                    )
                }
            }
        }

        assertTrue("Noisy 2048x1536 image (sd=15) must have chroma sigma >= 3.0, got $noisySigma", noisySigma >= 3.0)
        assertTrue(
            "applyChromaAndLowLightPass at ISO 1600 must measurably lower dark chroma variance " +
                "(before=$darkVarBefore, after=$darkVarAfter)",
            darkVarAfter < darkVarBefore * 0.65
        )
        // Bright region (luma ~215/255 >= 176) must remain unblurred by the Y-gate
        assertEquals(
            "Bright highlights (>=176) must not be blurred",
            brightVarBefore,
            brightVarAfter,
            brightVarBefore * 0.05
        )
    }

    // --- 4c. applyLeicaDynamicRange with mismatched reference size ---

    @Test
    fun quality80DynamicRangeMismatchedReferenceSizeMatchesReference() {
        val engine = LeicaQuality80Engine()
        val w = 64
        val h = 48
        val refW = 45
        val refH = 31
        val strength = 0.85f

        val graded = makeSyntheticRgba(w, h)
        val ref = makeSyntheticRgba(refW, refH)

        // Independent CPU reference: bilinear stretch of `ref` (45x31 -> 64x48) + LeicaDynamicRange
        val expected = FloatArray(graded.size)
        for (y in 0 until h) {
            val sy = ((y + 0.5f) / h.toFloat()) * refH.toFloat() - 0.5f
            val y0 = floor(sy).toInt()
            val fy = sy - y0
            val cy0 = y0.coerceIn(0, refH - 1)
            val cy1 = (y0 + 1).coerceIn(0, refH - 1)
            for (x in 0 until w) {
                val sx = ((x + 0.5f) / w.toFloat()) * refW.toFloat() - 0.5f
                val x0 = floor(sx).toInt()
                val fx = sx - x0
                val cx0 = x0.coerceIn(0, refW - 1)
                val cx1 = (x0 + 1).coerceIn(0, refW - 1)

                val i00 = (cy0 * refW + cx0) * 4
                val i10 = (cy0 * refW + cx1) * 4
                val i01 = (cy1 * refW + cx0) * 4
                val i11 = (cy1 * refW + cx1) * 4

                fun sampleCh(c: Int): Float {
                    val top = ref[i00 + c] + (ref[i10 + c] - ref[i00 + c]) * fx
                    val bot = ref[i01 + c] + (ref[i11 + c] - ref[i01 + c]) * fx
                    return top + (bot - top) * fy
                }

                val rr = sampleCh(0)
                val rg = sampleCh(1)
                val rb = sampleCh(2)

                val p = (y * w + x) * 4
                val gr = graded[p]
                val gg = graded[p + 1]
                val gb = graded[p + 2]

                val yS = 0.2126f * gr + 0.7152f * gg + 0.0722f * gb
                val yH = 0.2126f * rr + 0.7152f * rg + 0.0722f * rb
                val w1 = (1.0f - abs(yH - 0.14f) / 0.14f).coerceIn(0f, 1f)
                var yT = yS + max(0f, yH - yS) * w1 * 0.35f
                val w2 = ((yH - 0.65f) / 0.25f).coerceIn(0f, 1f)
                yT -= max(0f, yT - yH) * w2 * 0.50f
                val maxC = max(gr, max(gg, gb))
                val gain = if (yS > 1e-4f) min(yT / yS, 1.0f / max(maxC, 1e-4f)) else 1.0f
                val pr = (gr * gain).coerceIn(0f, 1f)
                val pg = (gg * gain).coerceIn(0f, 1f)
                val pb = (gb * gain).coerceIn(0f, 1f)

                expected[p] = gr + (pr - gr) * strength
                expected[p + 1] = gg + (pg - gg) * strength
                expected[p + 2] = gb + (pb - gb) * strength
                expected[p + 3] = 1f
            }
        }

        // Verify with BOTH RGBA16F and RGBA32F reference textures
        for (refFmt in listOf(Fmt.RGBA16F, Fmt.RGBA32F)) {
            val actual = GpuContext.stills.run {
                uploadFloats(w, h, graded, Fmt.RGBA16F).use { gImg ->
                    uploadFloats(refW, refH, ref, refFmt).use { rImg ->
                        engine.applyLeicaDynamicRange(this, gImg, rImg, strength = strength).use { out ->
                            downloadFloats(out)
                        }
                    }
                }
            }
            assertMaxError("quality80_dynamic_range mismatched ref ($refFmt)", expected, actual)
        }
    }
}
