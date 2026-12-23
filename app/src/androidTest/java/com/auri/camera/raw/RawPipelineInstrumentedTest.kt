package com.auri.camera.raw

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Instrumented OpenGL ES 3.1 verification of Lane 4 (RAW development, HDR+ merge, DNG, strips):
 * 1. GPU shaders vs independent Kotlin CPU reference (`<= 2/255` on gradient, noise, saturated, near-black, near-white).
 * 2. All 4 CFA layouts (`RGGB`, `GRBG`, `GBRG`, `BGGR`), `RAW10` padded row stride, `RAW16`, CFA black levels, `(R, G_even, G_odd, B)` LSC & WB.
 * 3. Synthetic color chart (Camera2 CCM + DNG dual-illuminant ForwardMatrix): neutral stays neutral, primaries within `2/255`.
 * 4. Highlight recovery (1-channel and 2-channel clip) + edge-directed demosaic (zero zippering on resolution bars).
 * 5. HDR+ burst merge on GPU: sharpest reference selection, N-frame static noise reduction >= `0.8 * sqrt(N)`,
 *    moving square zero ghost, sub-pixel shift recovery within `0.15 px`, underexposed/varying burst.
 * 6. All 4 styles (`RAW_HDR`, `NATIVE_LIGHT`, `PROCESS_ZERO`, `NIGHT_RAW`) + high ISO (`59816`) + DNG from storage + strip parity (> 16 MP path).
 */
@RunWith(AndroidJUnit4::class)
class RawPipelineInstrumentedTest {

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    @Test
    fun gpuShadersMatchKotlinCpuReferenceWithinTwoOver255() {
        val w = 64
        val h = 64
        val rng = Random(2026L)
        val wb = floatArrayOf(1.85f, 1.00f, 1.06f, 1.60f)
        val ccm = floatArrayOf(
            1.35f, -0.25f, -0.10f,
            -0.12f, 1.24f, -0.12f,
            0.04f, -0.34f, 1.30f
        )
        val lscGains = FloatArray(4 * 4 * 4) { idx ->
            val ch = idx / 16
            val r = (idx % 16) / 4; val c = (idx % 16) % 4
            val d2 = ((c - 1.5f) / 1.5f) * ((c - 1.5f) / 1.5f) + ((r - 1.5f) / 1.5f) * ((r - 1.5f) / 1.5f)
            1.0f + (0.15f + 0.04f * ch) * d2
        }
        val meta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(60f, 64f, 68f, 72f),
            whiteLevel = 4095f,
            wbGains = wb,
            colorCorrectionTransform = ccm,
            lensShading = LensShadingData(4, 4, lscGains),
            noiseProfile = floatArrayOf(2e-4f, 5e-5f, 2e-4f, 5e-5f, 2e-4f, 5e-5f, 2e-4f, 5e-5f),
            iso = 800f
        )

        // Synthetic test image combining: gradient, noise, saturated patches, near-black, near-white
        val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, ch, _ ->
            val base = when {
                y < 16 && x < 32 -> 0.015f // near-black
                y < 16 && x >= 32 -> 0.85f / wb[ch] // near-white
                y in 16..31 && x < 32 -> (if (ch == 0) 0.70f else 0.05f) / wb[ch] // saturated red
                y in 16..31 && x >= 32 -> (if (ch == 3) 0.70f else 0.05f) / wb[ch] // saturated blue
                y in 32..47 -> (0.05f + 0.75f * (x / 63f)) / wb[ch] // smooth gradient
                else -> (0.35f + rng.nextGaussian().toFloat() * 0.02f) / wb[ch] // noisy region
            }
            base.coerceIn(0f, 1f)
        }

        val resolved = RawColorScience.resolveColor(meta)
        val cpuBayer = RawReferenceCpu.unpackNormalizedBayer(frame)
        val cpuCorr = RawReferenceCpu.correctBayer(cpuBayer, w, h, CfaPattern.BGGR, meta, resolved)
        val cpuDemosaic = RawReferenceCpu.demosaic(cpuCorr, w, h, CfaPattern.BGGR)

        val stylesToCompare = listOf(
            "PROCESS_ZERO" to RawStyleParams.fromStyle(RawDevelopmentStyle.PROCESS_ZERO, 800f),
            "NIGHT_RAW" to RawStyleParams.fromStyle(RawDevelopmentStyle.NIGHT_RAW, 800f),
            "NEUTRAL_SRGB" to RawStyleParams.NEUTRAL_SRGB
        )

        val startInUse = GpuContext.stills.run { poolInUseBytes }
        for ((label, sp) in stylesToCompare) {
            val cpuLin = RawReferenceCpu.colorAndHighlight(cpuDemosaic, w, h, meta, resolved, sp.gamutMappingEnabled)
            val cpuOut = RawReferenceCpu.denoiseAndGlobalTone(cpuLin, w, h, meta, sp)

            val gpuOut = GpuContext.stills.run {
                RawDeveloper.developSingle(
                    gpu = this,
                    frame = frame,
                    style = if (sp.outputLinear) RawDevelopmentStyle.NIGHT_RAW else RawDevelopmentStyle.PROCESS_ZERO,
                    styleParamsOverride = sp,
                    printTiming = false
                ).use { res ->
                    assertEquals("$label linear flag", sp.outputLinear, res.image.linear)
                    downloadFloats(res.image)
                }
            }

            var maxErr = 0f
            for (y in 2 until h - 2) {
                for (x in 2 until w - 2) {
                    val idx = (y * w + x) * 4
                    for (c in 0 until 3) {
                        maxErr = max(maxErr, abs(cpuOut[idx + c] - gpuOut[idx + c]))
                    }
                }
            }
            assertTrue("$label GPU vs Kotlin CPU maxErr=$maxErr > 2/255", maxErr <= 2f / 255f)
        }
        assertEquals("No pooled GPU texture leak", startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    @Test
    fun allFourCfasRaw10StrideColorChartAndHighlightRecoveryOnGpu() {
        val w = 64
        val h = 32
        val wb = floatArrayOf(1.90f, 1.00f, 1.08f, 1.65f)
        val ccm = floatArrayOf(
            1.40f, -0.30f, -0.10f,
            -0.15f, 1.25f, -0.10f,
            0.05f, -0.35f, 1.30f
        )
        val invCcm = RawColorScience.invert3(DoubleArray(9) { ccm[it].toDouble() })!!
        val patches = arrayOf(
            doubleArrayOf(0.45, 0.45, 0.45), // neutral
            doubleArrayOf(0.75, 0.08, 0.08), // red
            doubleArrayOf(0.08, 0.75, 0.08), // green
            doubleArrayOf(0.08, 0.08, 0.75)  // blue
        )

        for (cfa in CfaPattern.entries) {
            val meta = RawMeta(
                cfa = cfa,
                blackLevel = floatArrayOf(58f, 62f, 66f, 70f), // CFA order!
                whiteLevel = 1023f,
                wbGains = wb,
                colorCorrectionTransform = ccm
            )
            // Test RAW10 with 11 bytes of extra row padding!
            val frame = RawReferenceCpu.packSyntheticFrame(
                w = w, h = h, cfa = cfa, format = RawFormat.RAW10, meta = meta,
                extraRowPaddingBytes = 11
            ) { x, _, chRggb, _ ->
                val p = (x / 16).coerceIn(0, 3)
                val camWb = RawColorScience.mulVec3(invCcm, patches[p])
                val rgbIdx = when (chRggb) { 0 -> 0; 3 -> 2; else -> 1 }
                (camWb[rgbIdx] / wb[chRggb]).toFloat()
            }

            val out = GpuContext.stills.run {
                RawDeveloper.developSingle(
                    gpu = this,
                    frame = frame,
                    style = RawDevelopmentStyle.PROCESS_ZERO,
                    styleParamsOverride = RawStyleParams.NEUTRAL_SRGB,
                    printTiming = false
                ).use { downloadFloats(it.image) }
            }

            for (p in 0 until 4) {
                val i = (16 * w + p * 16 + 8) * 4
                for (c in 0 until 3) {
                    val expSrgb = RawColorScience.linearToSrgb(patches[p][c].toFloat())
                    assertEquals("$cfa RAW10+pad patch=$p ch=$c", expSrgb, out[i + c], 2f / 255f)
                }
                if (p == 0) {
                    assertEquals("$cfa neutral R==G", out[i], out[i + 1], 1f / 255f)
                    assertEquals("$cfa neutral B==G", out[i + 2], out[i + 1], 1f / 255f)
                }
            }
        }

        // Highlight recovery on GPU (1-channel G clipped and 2-channel G+B clipped)
        val hlMeta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = floatArrayOf(2.0f, 1.0f, 1.0f, 1.5f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        )
        val hlFrame = RawReferenceCpu.packSyntheticFrame(32, 32, CfaPattern.RGGB, RawFormat.RAW16, hlMeta) { x, _, ch, _ ->
            val target = if (x < 16) 1.35f else 1.75f
            (target / hlMeta.wbGains!![ch]).coerceAtMost(1.0f)
        }
        val hlOut = GpuContext.stills.run {
            RawDeveloper.developSingle(
                gpu = this,
                frame = hlFrame,
                style = RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR,
                printTiming = false
            ).use { downloadFloats(it.image) }
        }
        val i1 = (16 * 32 + 8) * 4  // 1-channel clip (G clipped at 1.0, R=B=1.35)
        val i2 = (16 * 32 + 24) * 4 // 2-channel clip (G=1.0, B=1.5 clipped, R=1.75)
        assertEquals("GPU 1-clip G recovered", 1.35f, hlOut[i1 + 1], 0.03f)
        assertEquals("GPU 2-clip G recovered", 1.75f, hlOut[i2 + 1], 0.03f)
        assertEquals("GPU 2-clip B recovered", 1.75f, hlOut[i2 + 2], 0.03f)
    }

    @Test
    fun hdrBurstNoiseReductionSubpixelAlignmentAndNoGhostOnGpu() {
        val w = 128
        val h = 128
        val shotS = 0.0008f
        val readO = 0.0002f
        val np = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO)
        val meta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = np
        )

        fun scene(fx: Double, fy: Double): Double =
            (0.25 + 0.12 * sin(fx * 0.14) * cos(fy * 0.11) +
                0.08 * cos((fx + fy) * 0.21) + 0.06 * sin((fx - 0.7 * fy) * 0.17)).coerceIn(0.05, 0.85)

        // 1. N = 8 static noisy frames -> noise lowers by >= 0.8 * sqrt(N)
        val nFrames = 8
        val rng = Random(31415L)
        val staticFrames = List(nFrames) {
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { _, _, _, _ ->
                val clean = 0.35
                (clean + rng.nextGaussian() * sqrt(shotS * clean + readO)).toFloat()
            }
        }
        val (singleStd, mergedStd) = GpuContext.stills.run {
            val s1 = RawDeveloper.developSingle(
                this, staticFrames[0], RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, printTiming = false
            ).use { downloadFloats(it.image) }
            val sN = RawDeveloper.developBurst(
                this, staticFrames, RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, preferredRefIndex = 0, printTiming = true
            ).use { downloadFloats(it.image) }

            fun stdLuma(rgba: FloatArray): Double {
                var sum = 0.0; var sum2 = 0.0; var cnt = 0
                for (y in 12 until h - 12) for (x in 12 until w - 12) {
                    val i = (y * w + x) * 4
                    val yv = 0.2126 * rgba[i] + 0.7152 * rgba[i + 1] + 0.0722 * rgba[i + 2]
                    sum += yv; sum2 += yv * yv; cnt++
                }
                val m = sum / cnt
                return sqrt(max(0.0, sum2 / cnt - m * m))
            }
            stdLuma(s1) to stdLuma(sN)
        }
        val ratio = singleStd / mergedStd
        val minReq = 0.8 * sqrt(nFrames.toDouble())
        assertTrue(
            "GPU HDR+ noise ratio $ratio < 0.8*sqrt($nFrames)=$minReq (single=$singleStd, merged=$mergedStd)",
            ratio >= minReq
        )

        // 2. Sub-pixel shift recovery within 0.15 px on GPU
        val shiftX = 1.35
        val shiftY = -0.60
        val rngSub = Random(88L)
        val refSub = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            (scene(x.toDouble(), y.toDouble()) + rngSub.nextGaussian() * 0.004).toFloat()
        }
        val altSub = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            (scene(x - shiftX, y - shiftY) + rngSub.nextGaussian() * 0.004).toFloat()
        }
        val stats = GpuContext.stills.run {
            RawDeveloper.developBurst(
                this, listOf(refSub, altSub), RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, preferredRefIndex = 0,
                collectAlignmentStats = true, printTiming = false
            ).use { it.alignmentStats }
        }
        assertEquals(1, stats.size)
        assertEquals("GPU sub-pixel X shift", shiftX.toFloat(), stats[0].medianDxFullPx, 0.15f)
        assertEquals("GPU sub-pixel Y shift", shiftY.toFloat(), stats[0].medianDyFullPx, 0.15f)

        // 3. Moving square shows NO ghost on GPU
        val rngMov = Random(99L)
        val movFrames = List(4) { fi ->
            val sqX0 = 24 + fi * 22
            val sqY0 = 44
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
                val clean = if (x in sqX0 until (sqX0 + 24) && y in sqY0 until (sqY0 + 24)) 0.80 else 0.20
                (clean + rngMov.nextGaussian() * sqrt(shotS * clean + readO) * 0.5).toFloat()
            }
        }
        val movRgb = GpuContext.stills.run {
            RawDeveloper.developBurst(
                this, movFrames, RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, preferredRefIndex = 0, printTiming = false
            ).use { downloadFloats(it.image) }
        }
        var maxGhost = 0f
        for (y in 48 until 64) {
            for (x in 52 until 66) {
                maxGhost = max(maxGhost, abs(movRgb[(y * w + x) * 4 + 1] - 0.20f))
            }
        }
        assertTrue("GPU moving square ghost=$maxGhost", maxGhost < 0.08f)

        // 4. Sharpest reference selection on GPU
        val sharp = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            scene(x.toDouble(), y.toDouble()).toFloat()
        }
        val blur = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            var s = 0.0
            for (dy in -3..3) for (dx in -3..3) s += scene((x + dx).toDouble(), (y + dy).toDouble())
            (s / 49.0).toFloat()
        }
        val pickedRef = GpuContext.stills.run {
            RawDeveloper.developBurst(
                this, listOf(blur, sharp, blur), RawDevelopmentStyle.NIGHT_RAW, printTiming = false
            ).use { it.referenceFrameIndex }
        }
        assertEquals("GPU sharpest ref index", 1, pickedRef)
    }

    /** As the vivo X300 Pro at ISO 5218, which promises half the noise it has and a tenth in the dark. */
    @Test
    fun burstsOfAPhoneThatPromisesTooLittleNoiseStillMerge() {
        val w = 512
        val h = 512
        val s = 2.9e-3
        val o = 1.05e-5
        val told = FloatArray(8) { if (it % 2 == 0) 1.35e-3f else 3.9e-7f }
        val meta = RawMeta(
            cfa = CfaPattern.BGGR, blackLevel = FloatArray(4) { 64f }, whiteLevel = 1023f, wbGains = FloatArray(4) { 1f },
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), noiseProfile = told, iso = 5218f
        )
        // Dark to bright from left to right, detail in the lower half, and a square that moves on in each frame
        fun clean(x: Double, y: Double, square: Int?): Double {
            val base = 0.004 * Math.exp(4.0 * x / w)
            if (square != null && x >= square && x < square + 40 && y >= 60 && y < 100) return base * 2.2
            return if (y < h / 2) base else base * (1 + 0.25 * sin(x * 0.35) * cos(y * 0.28))
        }
        fun burst(square: Boolean) = List(5) { i ->
            val r = Random(70L + i)
            val (dx, dy) = listOf(0.0 to 0.0, 3.4 to -2.2, 5.1 to 1.3, -2.7 to 4.6, 7.9 to 6.2)[i]
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
                val v = clean(x + dx, y + dy, if (square) 200 + 60 * i else null)
                (v + r.nextGaussian() * sqrt(s * v + o)).toFloat()
            }
        }
        fun merged(frames: List<RawFrame>) = GpuContext.stills.run {
            RawHdrMerger.mergeBurst(this, frames, preferredRefIndex = 0).use { m -> downloadFloats(m.bayerR32f) }
        }

        val still = burst(false)
        val measured = GpuContext.stills.run { RawHdrMerger.alignBurst(this, still, 0).use { it.noise } }
        for (c in 0..3) for (x in doubleArrayOf(0.01, 0.05, 0.15)) {
            assertEquals("noise of plane $c at $x", 1.0, (measured[c * 2] * x + measured[c * 2 + 1]) / (s * x + o), 0.25)
        }

        fun error(p: FloatArray): Double {
            var sum = 0.0
            var n = 0
            for (y in 24 until h - 24) for (x in 24 until w - 24) {
                val v = clean(x.toDouble(), y.toDouble(), null)
                val e = p[(y * w + x) * 4] - v
                sum += e * e / (s * v + o)
                n++
            }
            return sum / n
        }
        val photo = merged(still)
        val frames = error(merged(still.take(1))) / error(photo)
        android.util.Log.i("AuriRaw", "[TEST] five frames act like $frames, noise ${measured.toList()}")
        assertTrue("five frames act like $frames", frames > 4.6)
        // Refusing bright pixels more often than dark ones would darken shadows
        var dark = 0.0
        var expectedDark = 0.0
        for (y in 24 until h - 24) for (x in 24 until 200) {
            dark += photo[(y * w + x) * 4]
            expectedDark += clean(x.toDouble(), y.toDouble(), null)
        }
        assertEquals("brightness of shadows", 1.0, dark / expectedDark, 0.012)

        val moving = merged(burst(true))
        // Told to the noise reduction: all frames count where nothing moved, and hardly more than one where the square was
        val counts = GpuContext.stills.run {
            RawHdrMerger.mergeBurst(this, burst(true), preferredRefIndex = 0).use { m -> downloadFloats(m.counts!!) }
        }
        fun count(xs: IntRange, ys: IntRange) = ys.flatMap { y -> xs.map { x -> counts[(y / 2 * (w / 2) + x / 2) * 4].toDouble() } }.average()
        assertTrue("still ${count(40..180, 150..240)}", count(40..180, 150..240) > 4.2)
        assertTrue("moved ${count(204..234, 64..94)}", count(204..234, 64..94) < 1.8)
        // Where the square is in the other frames only
        var ghost = 0.0
        for (i in 1..4) {
            var sum = 0.0
            var expected = 0.0
            for (y in 66 until 90) for (x in 200 + 60 * i + 10 until 200 + 60 * i + 26) if (x < w - 24) {
                sum += moving[(y * w + x) * 4]
                expected += clean(x.toDouble(), y.toDouble(), null)
            }
            if (expected > 0) ghost = max(ghost, abs(sum / expected - 1))
        }
        android.util.Log.i("AuriRaw", "[TEST] ghost $ghost of a square 1.2 times brighter than its ground")
        assertTrue("ghost $ghost", ghost < 0.08)
    }

    @Test
    fun rawPhotosGetTheirDepthBack() = GpuContext.stills.run {
        // A grey ramp with a strong red strip below
        fun tones(from: Double, to: Double): FloatArray {
            val w = 256
            val data = FloatArray(w * 64 * 4) { i ->
                val x = i / 4 % w
                val v = (from + (to - from) * x / (w - 1)).toFloat()
                when (i % 4) { 3 -> 1f; 0 -> v; else -> if (i / 4 / w < 48) v else v * 0.2f }
            }
            return uploadFloats(w, 64, data).use { a -> RawDepth.apply(this, a).use { downloadFloats(it) } }
        }
        val day = tones(0.0, 1.0)
        fun grey(p: FloatArray, x: Int) = p[(10 * 256 + x) * 4]
        assertEquals(0f, grey(day, 0), 0.002f)
        assertEquals(1f, grey(day, 255), 0.002f)
        assertEquals("shadows are deeper", 0.050f, grey(day, 25), 0.004f)
        assertEquals("the bright half stays", 0.85f, grey(day, 204), 0.01f)
        for (x in 1..255) assertTrue("detail at $x", grey(day, x) - grey(day, x - 1) > 0.3f / 255 - 0.0006f)
        val red = (56 * 256 + 128) * 4
        assertEquals("strong colours stay as strong", 5f, day[red] / day[red + 1], 0.1f)
        val night = tones(0.0, 0.1)
        assertTrue("a dark scene is hardly darkened", grey(night, 200) > 0.078f * 0.8f)
    }

    /** Four frames at a quarter of the light and one with all of it, handheld: highlights of the dark ones, shadows of the long one. */
    @Test
    fun aLongerFrameHelpsTheShadowsOnly() {
        val w = 512
        val h = 512
        val s = 8e-4
        val o = 6e-6
        val told = FloatArray(8) { if (it % 2 == 0) s.toFloat() else o.toFloat() }
        fun meta(ms: Double) = RawMeta(
            cfa = CfaPattern.RGGB, blackLevel = FloatArray(4) { 64f }, whiteLevel = 4095f, wbGains = FloatArray(4) { 1f },
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), noiseProfile = told, iso = 400f, exposureTimeNs = (ms * 1e6).toLong()
        )
        // As the dark frames see it, 0.002 to 0.8: everything right of the middle burns out in the long one
        fun clean(x: Double, y: Double, square: Int?): Double {
            val base = 0.002 * Math.exp(6.0 * x / w)
            if (square != null && x >= square && x < square + 40 && y >= 60 && y < 100) return base * 2.2
            return base * (1 + 0.2 * sin(x * 0.31) * cos(y * 0.23))
        }
        fun burst(square: Boolean, long: Boolean) = List(5) { i ->
            val r = Random(170L + i)
            val (dx, dy) = listOf(0.0 to 0.0, 3.4 to -2.2, 5.1 to 1.3, -2.7 to 4.6, 7.9 to 6.2)[i]
            val k = if (long && i == 4) 4.0 else 1.0
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta(2.5 * k)) { x, y, _, _ ->
                val v = clean(x + dx, y + dy, if (square) 60 + 40 * i else null) * k
                min(1.0, v + r.nextGaussian() * sqrt(s * v + o)).toFloat()
            }
        }
        fun merged(frames: List<RawFrame>) = GpuContext.stills.run { RawHdrMerger.mergeBurst(this, frames).use { m -> m.referenceFrameIndex to downloadFloats(m.bayerR32f) } }
        fun error(p: FloatArray, xs: IntRange): Double {
            var sum = 0.0
            for (y in 24 until h - 24) for (x in xs) {
                val v = clean(x.toDouble(), y.toDouble(), null)
                sum += (p[(y * w + x) * 4] - v).let { it * it } / (s * v + o)
            }
            return sum
        }
        fun light(p: FloatArray, xs: IntRange) = (24 until h - 24).sumOf { y -> xs.sumOf { x -> p[(y * w + x) * 4].toDouble() } } /
            (24 until h - 24).sumOf { y -> xs.sumOf { x -> clean(x.toDouble(), y.toDouble(), null) } }
        val shadows = 24..200
        val lights = 380..487
        val reference = merged(burst(false, true))
        assertTrue("the long frame is the reference", reference.first < 4)
        val one = burst(false, true).take(4)
        // Whichever is the reference, the others are lined up with it, so compare in its place
        fun inPlace(frames: List<RawFrame>) = GpuContext.stills.run { RawHdrMerger.mergeBurst(this, frames, preferredRefIndex = 0).use { downloadFloats(it.bayerR32f) } }
        val single = inPlace(one.take(1))
        val equal = inPlace(burst(false, false))
        val mixed = inPlace(burst(false, true))
        val gains = listOf(shadows, lights).map { xs -> listOf(equal, mixed).map { error(single, xs) / error(it, xs) } }
        android.util.Log.i("AuriRaw", "[TEST] bracketing: shadows and lights act like $gains frames, light ${light(mixed, shadows)} ${light(mixed, lights)}")
        assertTrue("shadows $gains", gains[0][1] > gains[0][0] * 1.5)
        assertTrue("lights $gains", gains[1][1] > 3.6)
        assertEquals("shadows", 1.0, light(mixed, shadows), 0.012)
        assertEquals("lights", 1.0, light(mixed, lights), 0.005)

        val moving = inPlace(burst(true, true))
        var ghost = 0.0
        for (i in 1..4) {
            var sum = 0.0
            var expected = 0.0
            val at = 60 + 40 * i
            for (y in 66 until 88) for (x in at + 8 until at + 32) {
                sum += moving[(y * w + x) * 4]
                expected += clean(x.toDouble(), y.toDouble(), null)
            }
            ghost = max(ghost, abs(sum / expected - 1))
        }
        android.util.Log.i("AuriRaw", "[TEST] bracketing ghost $ghost")
        assertTrue("ghost $ghost", ghost < 0.1)
    }

    @Test
    fun allFourStylesDngFromStorageAndStripParityOnGpu() {
        val w = 256
        val h = 256
        val lscGains = FloatArray(4 * 5 * 5) { idx ->
            val r = (idx % 25) / 5; val c = (idx % 25) % 5
            val d2 = ((c - 2f) / 2f) * ((c - 2f) / 2f) + ((r - 2f) / 2f) * ((r - 2f) / 2f)
            1.0f + 0.30f * d2
        }
        val meta = RawMeta(
            cfa = CfaPattern.GRBG,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 1023f,
            colorMatrix1 = floatArrayOf(1.49f, -0.55f, -0.23f, -0.33f, 1.25f, 0.06f, 0.03f, 0.17f, 0.43f),
            forwardMatrix1 = floatArrayOf(0.48f, 0.32f, 0.17f, 0.14f, 0.90f, -0.04f, -0.06f, -0.28f, 1.16f),
            calibrationIlluminant1 = 21,
            asShotNeutral = floatArrayOf(0.658f, 1.0f, 0.610f),
            lensShading = LensShadingData(5, 5, lscGains),
            defaultCrop = RawRect(8, 8, 248, 248),
            iso = 59816f, // Accept ISO above declared camera range!
            orientation = 6
        )

        // High-dynamic-range scene: dark shadow strip on left, bright highlight strip on right
        val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.GRBG, RawFormat.RAW16, meta) { x, y, _, _ ->
            val u = x / (w - 1).toFloat()
            val v = y / (h - 1).toFloat()
            val base = when {
                x < 80 -> 0.035f
                x > 176 -> 0.78f
                else -> 0.035f + (u - 0.31f) * 1.1f + 0.04f * sin(v * 20f)
            }
            base.coerceIn(0.01f, 0.95f)
        }

        val startInUse = GpuContext.stills.run { poolInUseBytes }

        // 1. Verify distinct style semantics on GPU
        GpuContext.stills.run {
            val hdrRes = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.RAW_HDR, printTiming = true)
            val nlRes = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.NATIVE_LIGHT, printTiming = false)
            val pzRes = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.PROCESS_ZERO, printTiming = false)
            val nrRes = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.NIGHT_RAW, printTiming = false)
            try {
                assertFalse("RAW_HDR must be encoded sRGB", hdrRes.image.linear)
                assertFalse("NATIVE_LIGHT must be encoded sRGB", nlRes.image.linear)
                assertFalse("PROCESS_ZERO must be encoded sRGB", pzRes.image.linear)
                assertTrue("NIGHT_RAW must be linear", nrRes.image.linear)

                val hdrPx = downloadFloats(hdrRes.image)
                val nlPx = downloadFloats(nlRes.image)
                // Dark shadow region (x=40, y=128) must be brighter in RAW_HDR than NATIVE_LIGHT
                val shIdx = (128 * w + 40) * 4
                val hdrShadowY = 0.2126f * hdrPx[shIdx] + 0.7152f * hdrPx[shIdx + 1] + 0.0722f * hdrPx[shIdx + 2]
                val nlShadowY = 0.2126f * nlPx[shIdx] + 0.7152f * nlPx[shIdx + 1] + 0.0722f * nlPx[shIdx + 2]
                assertTrue("RAW_HDR shadow ($hdrShadowY) must lift above NATIVE_LIGHT ($nlShadowY)", hdrShadowY > nlShadowY + 0.05f)
            } finally {
                hdrRes.close(); nlRes.close(); pzRes.close(); nrRes.close()
            }

            // 2. Verify strip mode (> 16 MP path forced via stripThresholdPixels = 16_384) matches whole-image!
            val wholePx = RawDeveloper.developSingle(
                this, frame, RawDevelopmentStyle.RAW_HDR, stripThresholdPixels = 16_000_000L, printTiming = false
            ).use {
                assertFalse(it.usedStrips)
                downloadFloats(it.image)
            }
            val stripPx = RawDeveloper.developSingle(
                this, frame, RawDevelopmentStyle.RAW_HDR, stripThresholdPixels = 16_384L, stripHeight = 128, printTiming = true
            ).use {
                assertTrue(it.usedStrips)
                downloadFloats(it.image)
            }
            var maxStripDiff = 0f
            for (i in wholePx.indices) {
                maxStripDiff = max(maxStripDiff, abs(wholePx[i] - stripPx[i]))
            }
            assertTrue("Strip vs whole-image maxDiff=$maxStripDiff > 2/255", maxStripDiff <= 2f / 255f)

            // 3. Verify developDng from storage file (with DefaultCrop + Orientation=6)
            val tmpFile = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test_lane4.dng")
            try {
                DngWriter.write(frame, tmpFile)
                RawDeveloper.developDng(this, tmpFile, RawDevelopmentStyle.RAW_HDR, printTiming = true).use { dngRes ->
                    // DefaultCrop 240x240, Orientation=6 swaps W/H (still 240x240)
                    assertEquals(240, dngRes.image.width)
                    assertEquals(240, dngRes.image.height)
                    assertFalse(dngRes.image.linear)
                }
            } finally {
                tmpFile.delete()
            }
        }

        assertEquals("No pooled GPU texture leak", startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    @Test
    fun gpuEdgeDirectedDemosaicNoZipperingAndUnderexposedBurstAndDngDualIlluminant() {
        val w = 64
        val h = 64
        val startInUse = GpuContext.stills.run { poolInUseBytes }

        // 1. Edge-directed demosaic on GPU: vertical, horizontal, and 45-degree diagonal bars (all 4 CFAs)
        for (cfa in CfaPattern.entries) {
            val meta = RawMeta(
                cfa = cfa,
                blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
                whiteLevel = 4095f,
                wbGains = floatArrayOf(1f, 1f, 1f, 1f),
                colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            )
            val chart = RawReferenceCpu.packSyntheticFrame(w, h, cfa, RawFormat.RAW16, meta) { x, y, _, _ ->
                when {
                    y < 32 && x < 32 -> if ((x / 4) % 2 == 0) 0.1f else 0.9f
                    y < 32 && x >= 32 -> if ((y / 4) % 2 == 0) 0.1f else 0.9f
                    y >= 32 && x < 32 -> if (((x + y) / 4) % 2 == 0) 0.1f else 0.9f
                    else -> 0.5f
                }
            }
            val rgb = GpuContext.stills.run {
                RawDeveloper.developSingle(
                    this, chart, RawDevelopmentStyle.NIGHT_RAW,
                    styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, printTiming = false
                ).use { downloadFloats(it.image) }
            }
            var sumV = 0.0; var cntV = 0
            var sumH = 0.0; var cntH = 0
            var sumD = 0.0; var cntD = 0
            for (y in 4 until h - 4) for (x in 4 until w - 4) {
                val i = (y * w + x) * 4
                val chroma = max(abs(rgb[i] - rgb[i + 1]), abs(rgb[i + 2] - rgb[i + 1]))
                when {
                    y in 4..27 && x in 4..27 -> { sumV += chroma; cntV++ }
                    y in 4..27 && x in 36..59 -> { sumH += chroma; cntH++ }
                    y in 36..59 && x in 4..27 -> { sumD += chroma; cntD++ }
                }
            }
            assertTrue("GPU $cfa vertical zippering=${sumV / cntV}", sumV / cntV < 0.015)
            assertTrue("GPU $cfa horizontal zippering=${sumH / cntH}", sumH / cntH < 0.015)
            assertTrue("GPU $cfa diagonal zippering=${sumD / cntD}", sumD / cntD < 0.03)
        }

        // 2. Underexposed / mixed-exposure burst on GPU: ref at 10ms, 3 alternates at 5ms (0.5x signal)
        val shotS = 0.0004f
        val readO = 0.0001f
        val np = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO)
        val baseMeta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = np,
            exposureTimeNs = 10_000_000L,
            iso = 200f
        )
        val underMeta = baseMeta.copy(exposureTimeNs = 5_000_000L)
        val rng = Random(555L)
        val refF = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, baseMeta) { _, _, _, _ ->
            (0.40 + rng.nextGaussian() * 0.012).toFloat()
        }
        val altFs = List(3) {
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, underMeta) { _, _, _, _ ->
                (0.20 + rng.nextGaussian() * 0.009).toFloat()
            }
        }
        val mergedUnder = GpuContext.stills.run {
            RawDeveloper.developBurst(
                this, listOf(refF) + altFs, RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, preferredRefIndex = 0, printTiming = false
            ).use { downloadFloats(it.image) }
        }
        var sumY = 0.0; var cnt = 0
        for (y in 8 until h - 8) for (x in 8 until w - 8) {
            sumY += mergedUnder[(y * w + x) * 4 + 1]; cnt++
        }
        assertEquals("Underexposed burst equalized mean", 0.40, sumY / cnt, 0.015)

        // 3. DNG dual-illuminant ForwardMatrix color chart on GPU (D50 interpolated between D65 and StdA)
        val cmD65 = floatArrayOf(0.66679f, -0.15889f, -0.08574f, -0.57394f, 1.38979f, 0.14302f, -0.13788f, 0.26515f, 0.60362f)
        val cmStdA = floatArrayOf(1.53146f, -0.46960f, -0.21506f, -0.47623f, 1.44533f, 0.00670f, -0.07175f, 0.23872f, 0.23296f)
        val fmD65 = floatArrayOf(0.67314f, 0.19504f, 0.09602f, 0.27618f, 0.81821f, -0.09441f, 0.02165f, -0.23245f, 1.03601f)
        val fmStdA = floatArrayOf(0.57449f, 0.18401f, 0.20570f, 0.19382f, 0.74538f, 0.06079f, -0.01450f, -0.52869f, 1.36841f)
        val gMired = RawColorScience.miredWeight(5003.0, 6504.0, 2856.0)
        val cmD50 = RawColorScience.lerpMat3(DoubleArray(9) { cmStdA[it].toDouble() }, DoubleArray(9) { cmD65[it].toDouble() }, gMired)
        val fmD50 = RawColorScience.lerpMat3(DoubleArray(9) { fmStdA[it].toDouble() }, DoubleArray(9) { fmD65[it].toDouble() }, gMired)
        val invFmD50 = RawColorScience.invert3(fmD50)!!
        val camNeut = RawColorScience.mulVec3(cmD50, RawColorScience.XYZ_D50)
        val asShotN = floatArrayOf((camNeut[0] / camNeut[1]).toFloat(), 1.0f, (camNeut[2] / camNeut[1]).toFloat())
        val maxN = max(asShotN[0], max(asShotN[1], asShotN[2])).toDouble()

        val dngMeta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            colorMatrix1 = cmD65,
            colorMatrix2 = cmStdA,
            forwardMatrix1 = fmD65,
            forwardMatrix2 = fmStdA,
            calibrationIlluminant1 = 21,
            calibrationIlluminant2 = 17,
            asShotNeutral = asShotN,
            preferDngMatrices = true
        )
        val targets = arrayOf(
            doubleArrayOf(0.35, 0.35, 0.35),
            doubleArrayOf(0.75, 0.06, 0.06),
            doubleArrayOf(0.06, 0.75, 0.06),
            doubleArrayOf(0.06, 0.06, 0.75)
        )
        val dngChartFrame = RawReferenceCpu.packSyntheticFrame(64, 32, CfaPattern.BGGR, RawFormat.RAW16, dngMeta) { x, _, chRggb, _ ->
            val p = (x / 16).coerceIn(0, 3)
            val xyz50 = RawColorScience.mulVec3(RawColorScience.LINEAR_SRGB_TO_XYZ_D50, targets[p])
            val camWb = RawColorScience.mulVec3(invFmD50, xyz50)
            val rgbIdx = when (chRggb) { 0 -> 0; 3 -> 2; else -> 1 }
            (camWb[rgbIdx] * (asShotN[rgbIdx] / maxN)).toFloat()
        }
        val dngOut = GpuContext.stills.run {
            RawDeveloper.developDng(
                this, DngWriter.writeToBytes(dngChartFrame), RawDevelopmentStyle.PROCESS_ZERO,
                styleParamsOverride = RawStyleParams.NEUTRAL_SRGB, printTiming = false
            ).use { downloadFloats(it.image) }
        }
        for (p in 0 until 4) {
            val i = (16 * 64 + p * 16 + 8) * 4
            for (c in 0 until 3) {
                val expSrgb = RawColorScience.linearToSrgb(targets[p][c].toFloat())
                assertEquals("GPU DNG dual-illum patch=$p ch=$c", expSrgb, dngOut[i + c], 2f / 255f)
            }
            if (p == 0) {
                assertEquals("GPU DNG neutral R==G", dngOut[i], dngOut[i + 1], 1f / 255f)
                assertEquals("GPU DNG neutral B==G", dngOut[i + 2], dngOut[i + 1], 1f / 255f)
            }
        }

        // 4. Print measured end-to-end GPU-flushed emulator timing on 1024x768 single frame and 4-frame burst
        val benchFrame = RawReferenceCpu.packSyntheticFrame(1024, 768, CfaPattern.BGGR, RawFormat.RAW16, baseMeta) { x, y, _, _ ->
            (0.25 + 0.15 * sin(x * 0.05) * cos(y * 0.05)).toFloat()
        }
        GpuContext.stills.run {
            val t1 = System.nanoTime()
            RawDeveloper.developSingle(this, benchFrame, RawDevelopmentStyle.RAW_HDR, printTiming = true).use { res ->
                com.auri.camera.gpu.CiOps.crop(this, res.image, 0, 0, 1, 1).use { downloadFloats(it) }
                val e2eMs = (System.nanoTime() - t1) / 1e6
                assertTrue(e2eMs > 0.0)
                reportTiming("emulator-single-1024x768 (e2e=${"%.1f".format(e2eMs)} ms)", res.timing)
            }
            val t4 = System.nanoTime()
            RawDeveloper.developBurst(this, List(4) { benchFrame }, RawDevelopmentStyle.RAW_HDR, printTiming = true).use { res ->
                com.auri.camera.gpu.CiOps.crop(this, res.image, 0, 0, 1, 1).use { downloadFloats(it) }
                val e2eMs = (System.nanoTime() - t4) / 1e6
                assertTrue(e2eMs > 0.0)
                reportTiming("emulator-burst4-1024x768 (e2e=${"%.1f".format(e2eMs)} ms)", res.timing)
            }
        }

        assertEquals("No pooled GPU texture leak", startInUse, GpuContext.stills.run { poolInUseBytes })
    }

    private fun reportTiming(label: String, timing: RawTiming) {
        val bundle = android.os.Bundle().apply {
            putString(android.app.Instrumentation.REPORT_KEY_STREAMRESULT, "\n[$label] ${timing.format()}\n")
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(android.app.Activity.RESULT_FIRST_USER, bundle)
    }
}
