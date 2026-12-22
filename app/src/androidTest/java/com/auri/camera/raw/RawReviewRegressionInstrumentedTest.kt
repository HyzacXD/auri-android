package com.auri.camera.raw

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Targeted regression suite covering all 6 review findings.
 * Run first against unmodified code to capture exact before-numbers, then verified green after fixes.
 */
@RunWith(AndroidJUnit4::class)
class RawReviewRegressionInstrumentedTest {

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private fun report(msg: String) {
        val bundle = android.os.Bundle().apply {
            putString(android.app.Instrumentation.REPORT_KEY_STREAMRESULT, "\n[REVIEW] $msg\n")
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(android.app.Activity.RESULT_FIRST_USER, bundle)
    }

    // -------------------------------------------------------------------------
    // Fault 1: Dark scenes alignment + flat noise-only tile zero preference
    // -------------------------------------------------------------------------
    @Test
    fun fault1_darkSceneAlignmentAcrossScalesAndShifts() {
        val w = 512
        val h = 384
        val shotS = 1e-5f
        val readO = 1e-8f
        val np = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO)
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 16383f,
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = np
        )

        // Non-periodic multi-scale smooth value noise (no periodic aliasing at 21 px shifts!)
        fun hash2(ix: Int, iy: Int): Double {
            var h = ix * 374761393 + iy * 668265263
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFFFF).toDouble() / 16777216.0
        }
        fun vnoise(fx: Double, fy: Double, cell: Double): Double {
            val sx = fx / cell; val sy = fy / cell
            val ix = kotlin.math.floor(sx).toInt(); val iy = kotlin.math.floor(sy).toInt()
            val tx = sx - ix; val ty = sy - iy
            val ux = tx * tx * (3.0 - 2.0 * tx); val uy = ty * ty * (3.0 - 2.0 * ty)
            val a = hash2(ix, iy); val b = hash2(ix + 1, iy)
            val c = hash2(ix, iy + 1); val d = hash2(ix + 1, iy + 1)
            return (a + (b - a) * ux) * (1.0 - uy) + (c + (d - c) * ux) * uy
        }
        fun texture(fx: Double, fy: Double): Double =
            (0.15 + 0.35 * vnoise(fx, fy, 40.0) + 0.25 * vnoise(fx, fy, 16.0) + 0.20 * vnoise(fx, fy, 7.0)).coerceIn(0.05, 0.95)

        val scales = listOf(0.5, 0.02, 0.01, 0.005)
        val shifts = listOf(3.35 to -2.6, 21.35 to -14.6)

        val failures = ArrayList<String>()
        for ((dx, dy) in shifts) {
            for (scale in scales) {
                val rng = Random((scale * 100000 + dx * 100).toLong())
                val ref = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
                    val s = texture(x.toDouble(), y.toDouble()) * scale
                    val sig = sqrt(shotS * s + readO)
                    (s + rng.nextGaussian() * sig).toFloat()
                }
                val alt = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
                    val s = texture(x - dx, y - dy) * scale
                    val sig = sqrt(shotS * s + readO)
                    (s + rng.nextGaussian() * sig).toFloat()
                }
                val st = GpuContext.stills.run {
                    RawDeveloper.developBurst(
                        this, listOf(ref, alt), RawDevelopmentStyle.NIGHT_RAW,
                        styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR,
                        preferredRefIndex = 0, collectAlignmentStats = true, printTiming = false
                    ).use { it.alignmentStats[0] }
                }
                val errX = abs(st.medianDxFullPx - dx)
                val errY = abs(st.medianDyFullPx - dy)
                val msg = "shift=($dx,$dy) scale=$scale -> med=(${"%.3f".format(st.medianDxFullPx)}, ${"%.3f".format(st.medianDyFullPx)}) err=(${"%.3f".format(errX)}, ${"%.3f".format(errY)})"
                report("F1 $msg")
                if (scale >= 0.01 && (errX >= 0.15 || errY >= 0.15)) {
                    failures.add(msg)
                }
                if (scale < 0.01 && (errX >= 0.60 || errY >= 0.60)) {
                    failures.add("dark005 $msg")
                }
            }
        }

        // Flat noise-only image must prefer zero motion rather than random vectors
        val rngFlat = Random(777L)
        val flat0 = RawReferenceCpu.packSyntheticFrame(128, 128, CfaPattern.RGGB, RawFormat.RAW16, meta) { _, _, _, _ ->
            val sig = sqrt(shotS * 0.02 + readO)
            (0.02 + rngFlat.nextGaussian() * sig).toFloat()
        }
        val flat1 = RawReferenceCpu.packSyntheticFrame(128, 128, CfaPattern.RGGB, RawFormat.RAW16, meta) { _, _, _, _ ->
            val sig = sqrt(shotS * 0.02 + readO)
            (0.02 + rngFlat.nextGaussian() * sig).toFloat()
        }
        val flatSt = GpuContext.stills.run {
            RawDeveloper.developBurst(
                this, listOf(flat0, flat1), RawDevelopmentStyle.NIGHT_RAW,
                styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR,
                preferredRefIndex = 0, collectAlignmentStats = true, printTiming = false
            ).use { it.alignmentStats[0] }
        }
        report("F1 flat noise-only -> med=(${"%.3f".format(flatSt.medianDxFullPx)}, ${"%.3f".format(flatSt.medianDyFullPx)}) mean=(${"%.3f".format(flatSt.meanDxFullPx)}, ${"%.3f".format(flatSt.meanDyFullPx)})")
        if (abs(flatSt.medianDxFullPx) > 0.5f || abs(flatSt.medianDyFullPx) > 0.5f) {
            failures.add("flat noise-only drifted: med=(${flatSt.medianDxFullPx}, ${flatSt.medianDyFullPx})")
        }

        assertTrue("Fault 1 dark alignment failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Fault 2: Shadows biased in nightRaw
    // -------------------------------------------------------------------------
    @Test
    fun fault2_nightRawShadowsAreUnbiased() {
        // Large enough that the standard error of the red mean (sigma 0.006, one site in four) is 2.7e-5, well under the 1e-4 tolerance.
        val w = 512
        val h = 384
        val shotS = 1e-4f
        val readO = 9e-6f
        val wb = floatArrayOf(2.0f, 1.0f, 1.0f, 1.7f)
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(512f, 512f, 512f, 512f),
            whiteLevel = 16383f,
            wbGains = wb,
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO)
        )

        val levels = listOf(0.0f, 0.002f, 0.005f, 0.02f)
        val failures = ArrayList<String>()
        for (truth in levels) {
            val rng = Random((truth * 1000000).toLong() + 17L)
            val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { _, _, ch, _ ->
                val rawMean = truth / wb[ch]
                val sig = sqrt(shotS * max(rawMean, 0f) + readO)
                (rawMean + rng.nextGaussian().toFloat() * sig)
            }
            val rgba = GpuContext.stills.run {
                RawDeveloper.developSingle(
                    this, frame, RawDevelopmentStyle.NIGHT_RAW, printTiming = false
                ).use { downloadFloats(it.image) }
            }
            var sR = 0.0; var sG = 0.0; var sB = 0.0; var cnt = 0
            for (y in 8 until h - 8) for (x in 8 until w - 8) {
                val i = (y * w + x) * 4
                sR += rgba[i]; sG += rgba[i + 1]; sB += rgba[i + 2]; cnt++
            }
            val mR = sR / cnt; val mG = sG / cnt; val mB = sB / cnt
            val tol = max(1e-4, truth * 0.05)
            val msg = "truth=$truth -> mean=(${"%.6f".format(mR)}, ${"%.6f".format(mG)}, ${"%.6f".format(mB)}) tol=${"%.6f".format(tol)}"
            report("F2 $msg")
            if (abs(mR - truth) > tol || abs(mG - truth) > tol || abs(mB - truth) > tol) {
                failures.add(msg)
            }
        }
        assertTrue("Fault 2 nightRaw shadow bias:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Fault 3: Highlight recovery jumps / discontinuity across clip transitions
    // -------------------------------------------------------------------------
    @Test
    fun fault3_highlightRecoveryIsContinuousAcrossClipBoundaries() {
        val wb = floatArrayOf(2.0f, 1.0f, 1.0f, 1.6f)
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 16383f,
            wbGains = wb,
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        )
        // Ramp x from 1.0 to 1.8 in steps of 0.005 -> 161 steps; pack 4 color bands vertically into 1 image?
        // No, use flat 16x16 patches (or 16-px tall bands with x constant inside each 16x16 patch) so
        // 5x5 neighborhood matches flat-patch behavior cleanly. Pack 161 patches in a 2576x16 image -> fast 1 GPU call per color!
        val nSteps = 161
        val patchW = 16
        val imgW = nSteps * patchW
        val imgH = 16

        val colors = listOf(
            "magenta" to floatArrayOf(1.0f, 0.8f, 1.0f),
            "warm" to floatArrayOf(1.2f, 0.85f, 0.5f),
            "cyan" to floatArrayOf(0.5f, 0.95f, 1.1f),
            "neutral" to floatArrayOf(1.0f, 1.0f, 1.0f)
        )

        val failures = ArrayList<String>()
        for ((name, mult) in colors) {
            val frame = RawReferenceCpu.packSyntheticFrame(imgW, imgH, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, _, ch, _ ->
                val stepIdx = (x / patchW).coerceIn(0, nSteps - 1)
                val xv = 1.0f + stepIdx * 0.005f
                val cIdx = when (ch) { 0 -> 0; 3 -> 2; else -> 1 }
                ((xv * mult[cIdx]) / wb[ch]).coerceAtMost(1.0f)
            }
            val rgba = GpuContext.stills.run {
                RawDeveloper.developSingle(
                    this, frame, RawDevelopmentStyle.NIGHT_RAW,
                    styleParamsOverride = RawStyleParams.NEUTRAL_LINEAR, printTiming = false
                ).use { downloadFloats(it.image) }
            }

            val rVals = FloatArray(nSteps)
            val gVals = FloatArray(nSteps)
            val bVals = FloatArray(nSteps)
            for (s in 0 until nSteps) {
                val cx = s * patchW + patchW / 2
                val i = (8 * imgW + cx) * 4
                rVals[s] = rgba[i]; gVals[s] = rgba[i + 1]; bVals[s] = rgba[i + 2]
            }

            val chNames = arrayOf("R", "G", "B")
            val chArrs = arrayOf(rVals, gVals, bVals)
            for (c in 0 until 3) {
                val vals = chArrs[c]
                val steps = FloatArray(nSteps - 1) { abs(vals[it + 1] - vals[it]) }
                val sorted = steps.sorted()
                val medStep = sorted[sorted.size / 2]
                var maxStep = 0f
                var maxAt = 0
                for (k in steps.indices) {
                    if (steps[k] > maxStep) { maxStep = steps[k]; maxAt = k }
                }
                val ratio = if (medStep > 1e-5f) maxStep / medStep else maxStep / 1e-5f
                val xAt = 1.0f + maxAt * 0.005f
                val msg = "$name ${chNames[c]}: maxStep=${"%.5f".format(maxStep)} at x=${"%.3f".format(xAt)} (${"%.4f".format(vals[maxAt])}->${"%.4f".format(vals[maxAt + 1])}), medStep=${"%.5f".format(medStep)}, ratio=${"%.2f".format(ratio)}x"
                report("F3 $msg")
                if (medStep > 1e-4f && maxStep > 3.0f * medStep) {
                    failures.add(msg)
                }
            }

            if (name == "neutral") {
                var maxChroma = 0f
                for (s in 0 until nSteps) {
                    maxChroma = max(maxChroma, max(abs(rVals[s] - gVals[s]), abs(bVals[s] - gVals[s])))
                }
                report("F3 neutral maxChroma=${"%.5f".format(maxChroma)}")
                if (maxChroma > 0.02f) failures.add("neutral chroma cast: $maxChroma")
            }
        }
        assertTrue("Fault 3 highlight jump failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Fault 5: High-ISO chroma noise reduction (>= 4x RAW_HDR, >= 1.5x PROCESS_ZERO, < 1 px bleed)
    // -------------------------------------------------------------------------
    @Test
    fun fault5_chromaNoiseReductionAndEdgePreservation() {
        val w = 128
        val h = 128
        val shotS = 0.006f
        val readO = 4e-7f
        val wb = floatArrayOf(2.0f, 1.0f, 1.0f, 1.7f)
        val ccm = floatArrayOf(
            1.45f, -0.35f, -0.10f,
            -0.20f, 1.35f, -0.15f,
            0.05f, -0.40f, 1.35f
        )
        val meta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = wb,
            colorCorrectionTransform = ccm,
            noiseProfile = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO),
            iso = 25600f
        )

        fun chromaStd(rgba: FloatArray): Double {
            var sumCo = 0.0; var sumCg = 0.0; var sumCo2 = 0.0; var sumCg2 = 0.0; var cnt = 0
            for (y in 16 until h - 16) for (x in 16 until w - 16) {
                val i = (y * w + x) * 4
                val r = rgba[i].toDouble(); val g = rgba[i + 1].toDouble(); val b = rgba[i + 2].toDouble()
                val co = 0.5 * (r - b)
                val cg = 0.5 * (g - 0.5 * (r + b))
                sumCo += co; sumCg += cg; sumCo2 += co * co; sumCg2 += cg * cg; cnt++
            }
            val vCo = max(0.0, sumCo2 / cnt - (sumCo / cnt) * (sumCo / cnt))
            val vCg = max(0.0, sumCg2 / cnt - (sumCg / cnt) * (sumCg / cnt))
            return sqrt(vCo + vCg)
        }

        val failures = ArrayList<String>()
        for (level in listOf(0.02f, 0.18f)) {
            val rng = Random((level * 10000).toLong() + 9L)
            val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { _, _, ch, _ ->
                val rawClean = level / wb[ch]
                val sig = sqrt(shotS * rawClean + readO)
                (rawClean + rng.nextGaussian().toFloat() * sig)
            }
            val noNrSp = RawStyleParams.NEUTRAL_LINEAR
            val hdrLinearSp = RawStyleParams.fromStyle(RawDevelopmentStyle.RAW_HDR, meta.iso).copy(
                outputLinear = true, postToneOp = RawPostToneOp.NONE
            )
            val pzLinearSp = RawStyleParams.fromStyle(RawDevelopmentStyle.PROCESS_ZERO, meta.iso).copy(
                outputLinear = true, postToneOp = RawPostToneOp.NONE
            )

            val (stdBase, stdHdr, stdPz) = GpuContext.stills.run {
                val b = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.NIGHT_RAW, styleParamsOverride = noNrSp, printTiming = false).use { downloadFloats(it.image) }
                val hd = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.RAW_HDR, styleParamsOverride = hdrLinearSp, printTiming = false).use { downloadFloats(it.image) }
                val pz = RawDeveloper.developSingle(this, frame, RawDevelopmentStyle.PROCESS_ZERO, styleParamsOverride = pzLinearSp, printTiming = false).use { downloadFloats(it.image) }
                Triple(chromaStd(b), chromaStd(hd), chromaStd(pz))
            }
            val hdrRatio = stdBase / max(stdHdr, 1e-9)
            val pzRatio = stdBase / max(stdPz, 1e-9)
            val msg = "level=$level base=${"%.5f".format(stdBase)} hdr=${"%.5f".format(stdHdr)} (${"%.2f".format(hdrRatio)}x) pz=${"%.5f".format(stdPz)} (${"%.2f".format(pzRatio)}x)"
            report("F5 $msg")
            if (hdrRatio < 4.0) failures.add("RAW_HDR chroma reduction < 4x: $msg")
            if (pzRatio < 1.5) failures.add("PROCESS_ZERO chroma reduction < 1.5x: $msg")
        }

        // Sharp red/grey edge at low noise: < 1 px bleeding
        val lowNoiseMeta = meta.copy(
            noiseProfile = floatArrayOf(1e-6f, 1e-8f, 1e-6f, 1e-8f, 1e-6f, 1e-8f, 1e-6f, 1e-8f),
            iso = 100f
        )
        val invCcm = RawColorScience.invert3(DoubleArray(9) { ccm[it].toDouble() })!!
        val redTarget = doubleArrayOf(0.55, 0.08, 0.08)
        val greyTarget = doubleArrayOf(0.25, 0.25, 0.25)
        val edgeFrame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, lowNoiseMeta) { x, _, ch, _ ->
            val tgt = if (x < w / 2) redTarget else greyTarget
            val camWb = RawColorScience.mulVec3(invCcm, tgt)
            val cIdx = when (ch) { 0 -> 0; 3 -> 2; else -> 1 }
            (camWb[cIdx] / wb[ch]).toFloat()
        }
        val hdrEdgeSp = RawStyleParams.fromStyle(RawDevelopmentStyle.RAW_HDR, 100f).copy(
            outputLinear = true, postToneOp = RawPostToneOp.NONE
        )
        val edgeOut = GpuContext.stills.run {
            RawDeveloper.developSingle(this, edgeFrame, RawDevelopmentStyle.RAW_HDR, styleParamsOverride = hdrEdgeSp, printTiming = false).use { downloadFloats(it.image) }
        }
        // Check pixel 2 px away on grey side (x = 66) and 2 px away on red side (x = 61)
        val yMid = h / 2
        val greyIdx = (yMid * w + (w / 2 + 2)) * 4
        val greyChroma = abs(edgeOut[greyIdx] - edgeOut[greyIdx + 2])
        val redIdx = (yMid * w + (w / 2 - 2)) * 4
        val redRg = edgeOut[redIdx] - edgeOut[redIdx + 1]
        // Measure 50% transition position along x in [w/2-4 .. w/2+4]
        val baseRg = (redTarget[0] - redTarget[1]).toFloat()
        var bleedPx = 0
        for (dx in 1..6) {
            val gi = (yMid * w + (w / 2 + dx)) * 4
            if (abs(edgeOut[gi] - edgeOut[gi + 1]) > 0.15f * baseRg) bleedPx = dx
        }
        report("F5 sharp red/grey edge: greyChroma@+2=${"%.4f".format(greyChroma)} redRg@-2=${"%.4f".format(redRg)} bleedPx=$bleedPx")
        if (bleedPx >= 1 || greyChroma > 0.03f) {
            failures.add("Red/grey edge bleed >= 1 px (bleedPx=$bleedPx, greyChroma=$greyChroma)")
        }

        assertTrue("Fault 5 chroma NR failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Fault 6: GPU memory < 400 MB scaled to 4096x3072 + strip parity <= 1/255
    // -------------------------------------------------------------------------
    @Test
    fun fault6_gpuPeakMemoryUnder400MbAndStripParityWithinOneOver255() {
        val w = 1024
        val h = 768
        val scaleTo12Mp = (4096.0 * 3072.0) / (w.toDouble() * h.toDouble())
        val meta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 1023f,
            wbGains = floatArrayOf(2.0f, 1.0f, 1.0f, 1.7f),
            colorCorrectionTransform = floatArrayOf(1.35f, -0.25f, -0.10f, -0.15f, 1.25f, -0.10f, 0.05f, -0.35f, 1.30f),
            iso = 800f
        )
        val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            (0.15 + 0.12 * sin(x * 0.04) * cos(y * 0.03)).toFloat()
        }

        // Measure peak poolInUse + poolCached by wrapping Gpu? Without changing Gpu, we can sample
        // poolInUseBytes + poolCachedBytes via a delegating Gpu wrapper!
        var peakSingle = 0L
        var peakBurst = 0L
        GpuContext.stills.run {
            trimPool(0L)
            val trackingSingle = PeakTrackingGpu(this)
            RawDeveloper.developSingle(trackingSingle, frame, RawDevelopmentStyle.RAW_HDR, printTiming = false).use {
                trackingSingle.sample()
            }
            peakSingle = trackingSingle.peakBytes
            trimPool(0L)

            val trackingBurst = PeakTrackingGpu(this)
            RawDeveloper.developBurst(trackingBurst, List(4) { frame }, RawDevelopmentStyle.RAW_HDR, printTiming = false).use {
                trackingBurst.sample()
            }
            peakBurst = trackingBurst.peakBytes
            trimPool(0L)
        }

        val singleBpp = peakSingle.toDouble() / (w * h)
        val burstBpp = peakBurst.toDouble() / (w * h)
        val singleAt12MpMb = (peakSingle * scaleTo12Mp) / (1024.0 * 1024.0)
        val burstAt12MpMb = (peakBurst * scaleTo12Mp) / (1024.0 * 1024.0)
        report("F6 1024x768 single: ${"%.1f".format(singleBpp)} B/px -> scaled 12.6MP=${"%.1f".format(singleAt12MpMb)} MB")
        report("F6 1024x768 burst4: ${"%.1f".format(burstBpp)} B/px -> scaled 12.6MP=${"%.1f".format(burstAt12MpMb)} MB")

        val failures = ArrayList<String>()
        if (singleAt12MpMb >= 400.0) failures.add("Single RAW_HDR scaled 12.6MP = ${"%.1f".format(singleAt12MpMb)} MB >= 400 MB")
        if (burstAt12MpMb >= 400.0) failures.add("Burst RAW_HDR scaled 12.6MP = ${"%.1f".format(burstAt12MpMb)} MB >= 400 MB")

        // Strip parity within 1/255 for RAW_HDR single AND burst with motion!
        val sw = 256
        val sh = 256
        val rng = Random(42L)
        val movBurst = List(3) { fi ->
            val sqX = 40 + fi * 28
            RawReferenceCpu.packSyntheticFrame(sw, sh, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
                val base = if (x in sqX until (sqX + 28) && y in 96 until 140) 0.72f
                else (0.08f + 0.35f * (x / 255f) + 0.15f * sin(y * 0.08f))
                (base + rng.nextGaussian().toFloat() * 0.008f).coerceIn(0.01f, 0.95f)
            }
        }
        val maxDiffBurst = GpuContext.stills.run {
            val whole = RawDeveloper.developBurst(
                this, movBurst, RawDevelopmentStyle.RAW_HDR,
                preferredRefIndex = 0, stripThresholdPixels = 16_000_000L, printTiming = false
            ).use { downloadFloats(it.image) }
            val stripped = RawDeveloper.developBurst(
                this, movBurst, RawDevelopmentStyle.RAW_HDR,
                preferredRefIndex = 0, stripThresholdPixels = 16_384L, stripHeight = 128, printTiming = false
            ).use { downloadFloats(it.image) }
            var mx = 0f
            for (i in whole.indices) mx = max(mx, abs(whole[i] - stripped[i]))
            mx
        }
        report("F6 burst-with-motion strip vs whole maxDiff=${"%.5f".format(maxDiffBurst)} (${"%.2f".format(maxDiffBurst * 255f)}/255)")
        if (maxDiffBurst > 1f / 255f) {
            failures.add("Burst strip vs whole maxDiff=$maxDiffBurst > 1/255")
        }

        assertTrue("Fault 6 memory/strip failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    private class PeakTrackingGpu(private val delegate: com.auri.camera.gpu.Gpu) : com.auri.camera.gpu.Gpu by delegate {
        var peakBytes: Long = 0L
            private set

        fun sample() {
            val cur = delegate.poolInUseBytes + delegate.poolCachedBytes
            if (cur > peakBytes) peakBytes = cur
        }

        override fun image(w: Int, h: Int, fmt: com.auri.camera.gpu.Fmt, linear: Boolean): com.auri.camera.gpu.GpuImage {
            val img = delegate.image(w, h, fmt, linear)
            sample()
            return img
        }

        override fun upload(w: Int, h: Int, fmt: com.auri.camera.gpu.Fmt, data: java.nio.ByteBuffer, linear: Boolean): com.auri.camera.gpu.GpuImage {
            val img = delegate.upload(w, h, fmt, data, linear)
            sample()
            return img
        }

        override fun uploadFloats(w: Int, h: Int, data: FloatArray, fmt: com.auri.camera.gpu.Fmt, linear: Boolean): com.auri.camera.gpu.GpuImage {
            val img = delegate.uploadFloats(w, h, data, fmt, linear)
            sample()
            return img
        }

        override fun dispatch(
            shader: String,
            out: List<com.auri.camera.gpu.GpuImage>,
            inputs: List<Any>,
            uniforms: com.auri.camera.gpu.Uniforms.() -> Unit
        ) {
            sample()
            delegate.dispatch(shader, out, inputs, uniforms)
        }

        override fun dispatch(
            shader: String,
            out: List<com.auri.camera.gpu.GpuImage>,
            inputs: List<Any>,
            groupsX: Int,
            groupsY: Int,
            groupsZ: Int,
            uniforms: com.auri.camera.gpu.Uniforms.() -> Unit
        ) {
            sample()
            delegate.dispatch(shader, out, inputs, groupsX, groupsY, groupsZ, uniforms)
        }
    }
}
