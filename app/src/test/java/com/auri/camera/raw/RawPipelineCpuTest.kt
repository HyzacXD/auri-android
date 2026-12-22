package com.auri.camera.raw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class RawPipelineCpuTest {

    @Test
    fun hotAndDeadPixelsRepairedWithoutDamagingSharpEdges() {
        val w = 32
        val h = 32
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = floatArrayOf(1e-5f, 1e-6f, 1e-5f, 1e-6f, 1e-5f, 1e-6f, 1e-5f, 1e-6f)
        )
        val color = RawColorScience.resolveColor(meta)

        val frame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
            val base = if (x < 16) 0.25f else 0.70f // sharp vertical step at x = 16
            when {
                x == 6 && y == 6 -> 1.0f    // hot R pixel
                x == 7 && y == 6 -> 1.0f    // hot Gr pixel
                x == 22 && y == 10 -> 0.0f  // dead R pixel on bright side
                x == 23 && y == 11 -> 0.0f  // dead B pixel on bright side
                else -> base
            }
        }
        val bayer = RawReferenceCpu.unpackNormalizedBayer(frame)
        val corr = RawReferenceCpu.correctBayer(bayer, w, h, CfaPattern.RGGB, meta, color, enableHotPixel = true)

        assertEquals("Hot R repaired", 0.25f, corr[6 * w + 6], 0.01f)
        assertEquals("Hot Gr repaired", 0.25f, corr[6 * w + 7], 0.01f)
        assertEquals("Dead R repaired", 0.70f, corr[10 * w + 22], 0.01f)
        assertEquals("Dead B repaired", 0.70f, corr[11 * w + 23], 0.01f)
        // Sharp step edge at x=15 / x=16 must remain razor sharp!
        assertEquals("Left of edge", 0.25f, corr[16 * w + 15], 0.005f)
        assertEquals("Right of edge", 0.70f, corr[16 * w + 16], 0.005f)
    }

    @Test
    fun highlightRecoveryEliminatesCastWhenOneOrTwoChannelsClip() {
        val w = 24
        val h = 24
        // Green clips at 1.0, Blue clips at 1.5, Red clips at 2.0 (WB gains = 2.0, 1.0, 1.0, 1.5)
        val wb = floatArrayOf(2.0f, 1.0f, 1.0f, 1.5f)
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = wb,
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        )
        val color = RawColorScience.resolveColor(meta)

        // Case 1: True neutral white = 1.35 -> G clips at 1.0, R and B unclipped at 1.35 (1 channel clips!)
        val f1 = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { _, _, ch, _ ->
            (1.35f / wb[ch]).coerceAtMost(1.0f)
        }
        val rgb1 = RawReferenceCpu.colorAndHighlight(
            RawReferenceCpu.demosaic(
                RawReferenceCpu.correctBayer(RawReferenceCpu.unpackNormalizedBayer(f1), w, h, CfaPattern.RGGB, meta, color, enableHotPixel = false),
                w, h, CfaPattern.RGGB
            ),
            w, h, meta, color, gamutMap = false, highlightRecover = true
        )
        val c1 = (12 * w + 12) * 4
        assertEquals("1-clip R", 1.35f, rgb1[c1 + 0], 0.02f)
        assertEquals("1-clip G recovered to neutral (no magenta cast!)", 1.35f, rgb1[c1 + 1], 0.02f)
        assertEquals("1-clip B", 1.35f, rgb1[c1 + 2], 0.02f)

        // Case 2: True neutral white = 1.75 -> G clips at 1.0 AND B clips at 1.5, only R unclipped at 1.75 (2 channels clip!)
        val f2 = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { _, _, ch, _ ->
            (1.75f / wb[ch]).coerceAtMost(1.0f)
        }
        val rgb2 = RawReferenceCpu.colorAndHighlight(
            RawReferenceCpu.demosaic(
                RawReferenceCpu.correctBayer(RawReferenceCpu.unpackNormalizedBayer(f2), w, h, CfaPattern.RGGB, meta, color, enableHotPixel = false),
                w, h, CfaPattern.RGGB
            ),
            w, h, meta, color, gamutMap = false, highlightRecover = true
        )
        val c2 = (12 * w + 12) * 4
        assertEquals("2-clip R", 1.75f, rgb2[c2 + 0], 0.02f)
        assertEquals("2-clip G recovered", 1.75f, rgb2[c2 + 1], 0.02f)
        assertEquals("2-clip B recovered", 1.75f, rgb2[c2 + 2], 0.02f)
    }

    @Test
    fun edgeDirectedDemosaicHasNoZipperingOnResolutionTestChart() {
        val w = 64
        val h = 64
        for (cfa in CfaPattern.entries) {
            val bayer = FloatArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val v = when {
                        // Top-left quadrant: sharp vertical black/white step bars (4 px wide)
                        y < 32 && x < 32 -> if ((x / 4) % 2 == 0) 0.1f else 0.9f
                        // Top-right quadrant: sharp horizontal black/white step bars (4 px wide)
                        y < 32 && x >= 32 -> if ((y / 4) % 2 == 0) 0.1f else 0.9f
                        // Bottom-left quadrant: sharp 45-degree diagonal bars
                        y >= 32 && x < 32 -> if (((x + y) / 4) % 2 == 0) 0.1f else 0.9f
                        // Bottom-right: neutral mid-gray
                        else -> 0.5f
                    }
                    bayer[y * w + x] = v
                }
            }

            val rgb = RawReferenceCpu.demosaic(bayer, w, h, cfa)
            var sumChromaV = 0.0; var cntV = 0
            var sumChromaH = 0.0; var cntH = 0
            var sumChromaD = 0.0; var cntD = 0
            for (y in 4 until h - 4) {
                for (x in 4 until w - 4) {
                    val i = (y * w + x) * 4
                    val r = rgb[i]; val g = rgb[i + 1]; val b = rgb[i + 2]
                    val chroma = max(abs(r - g), abs(b - g))
                    when {
                        y in 4..27 && x in 4..27 -> { sumChromaV += chroma; cntV++ }
                        y in 4..27 && x in 36..59 -> { sumChromaH += chroma; cntH++ }
                        y in 36..59 && x in 4..27 -> { sumChromaD += chroma; cntD++ }
                    }
                }
            }
            val meanV = sumChromaV / cntV
            val meanH = sumChromaH / cntH
            val meanD = sumChromaD / cntD
            assertTrue("$cfa vertical bars zippering meanChroma=$meanV", meanV < 0.015)
            assertTrue("$cfa horizontal bars zippering meanChroma=$meanH", meanH < 0.015)
            assertTrue("$cfa diagonal bars zippering meanChroma=$meanD", meanD < 0.03)
        }
    }

    @Test
    fun syntheticColorChartNeutralAndPrimariesWithinTwoOver255AllCfas() {
        val w = 64
        val h = 32
        val wb = floatArrayOf(1.9f, 1.0f, 1.0f, 1.6f)
        val ccm = floatArrayOf(
            1.40f, -0.30f, -0.10f,
            -0.15f, 1.25f, -0.10f,
            0.05f, -0.35f, 1.30f
        )
        val invCcm = RawColorScience.invert3(DoubleArray(9) { ccm[it].toDouble() })!!

        // 4 patches across x: [0..15] Neutral gray, [16..31] Red, [32..47] Green, [48..63] Blue
        val patchTargets = arrayOf(
            doubleArrayOf(0.45, 0.45, 0.45),
            doubleArrayOf(0.75, 0.08, 0.08),
            doubleArrayOf(0.08, 0.75, 0.08),
            doubleArrayOf(0.08, 0.08, 0.75)
        )

        for (cfa in CfaPattern.entries) {
            val meta = RawMeta(
                cfa = cfa,
                blackLevel = floatArrayOf(60f, 64f, 68f, 72f),
                whiteLevel = 4095f,
                wbGains = wb,
                colorCorrectionTransform = ccm
            )
            val color = RawColorScience.resolveColor(meta)
            val frame = RawReferenceCpu.packSyntheticFrame(w, h, cfa, RawFormat.RAW16, meta) { x, _, chRggb, _ ->
                val p = (x / 16).coerceIn(0, 3)
                val camWb = RawColorScience.mulVec3(invCcm, patchTargets[p])
                val rgbIdx = when (chRggb) { 0 -> 0; 3 -> 2; else -> 1 }
                (camWb[rgbIdx] / wb[chRggb]).toFloat()
            }
            val bayer = RawReferenceCpu.unpackNormalizedBayer(frame)
            val corr = RawReferenceCpu.correctBayer(bayer, w, h, cfa, meta, color, enableHotPixel = false)
            val camRgb = RawReferenceCpu.demosaic(corr, w, h, cfa)
            val linSrgb = RawReferenceCpu.colorAndHighlight(camRgb, w, h, meta, color, gamutMap = true)

            for (p in 0 until 4) {
                val cx = p * 16 + 8
                val cy = 16
                val i = (cy * w + cx) * 4
                for (c in 0 until 3) {
                    val gotSrgb = RawColorScience.linearToSrgb(linSrgb[i + c])
                    val expSrgb = RawColorScience.linearToSrgb(patchTargets[p][c].toFloat())
                    assertEquals("$cfa patch=$p ch=$c", expSrgb, gotSrgb, 2f / 255f)
                }
                if (p == 0) {
                    assertEquals("$cfa neutral R==G", linSrgb[i], linSrgb[i + 1], 0.002f)
                    assertEquals("$cfa neutral B==G", linSrgb[i + 2], linSrgb[i + 1], 0.002f)
                }
            }
        }
    }

    @Test
    fun hdrBurstNoiseReductionSharpestRefNoGhostAndSubpixelRecoveryCpu() {
        val w = 128
        val h = 128
        val shotS = 0.0008f
        val readO = 0.0002f
        val np = floatArrayOf(shotS, readO, shotS, readO, shotS, readO, shotS, readO)
        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 4095f,
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseProfile = np
        )

        // Helper smooth textured scene evaluating continuous coordinates (fx, fy)
        fun scene(fx: Double, fy: Double): Double {
            val wave = 0.25 + 0.12 * sin(fx * 0.14) * cos(fy * 0.11) +
                0.08 * cos((fx + fy) * 0.21) + 0.06 * sin((fx - 0.7 * fy) * 0.17)
            return wave.coerceIn(0.05, 0.85)
        }

        // 1. Static N = 8 frames: noise lowers by at least 0.8 * sqrt(N)
        val nStatic = 8
        val rng = Random(42L)
        val staticFrames = List(nStatic) {
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
                val clean = 0.35
                val sigma = sqrt(shotS * clean + readO)
                (clean + rng.nextGaussian() * sigma).toFloat()
            }
        }
        val singleBayer = RawReferenceCpu.unpackNormalizedBayer(staticFrames[0])
        val mergedStatic = RawReferenceCpu.mergeBurstCpu(staticFrames, preferredRefIndex = 0).mergedBayer

        fun stdDevInterior(arr: FloatArray, meanExpected: Double): Double {
            var sumSq = 0.0; var cnt = 0
            for (y in 8 until h - 8) for (x in 8 until w - 8) {
                val d = arr[y * w + x] - meanExpected
                sumSq += d * d; cnt++
            }
            return sqrt(sumSq / cnt)
        }
        val singleStd = stdDevInterior(singleBayer, 0.35)
        val mergedStd = stdDevInterior(mergedStatic, 0.35)
        val reductionRatio = singleStd / mergedStd
        val required = 0.8 * sqrt(nStatic.toDouble())
        assertTrue(
            "Noise reduction ratio $reductionRatio < 0.8*sqrt($nStatic)=$required (singleStd=$singleStd, mergedStd=$mergedStd)",
            reductionRatio >= required
        )

        // 2. Reference selection picks the sharpest frame (frame 2) over blurred frames 0 and 1
        val sharpFrame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
            scene(x.toDouble(), y.toDouble()).toFloat()
        }
        val blurredFrame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
            // Heavy box blur reduces sharpness dramatically
            var s = 0.0
            for (dy in -3..3) for (dx in -3..3) s += scene((x + dx).toDouble(), (y + dy).toDouble())
            (s / 49.0).toFloat()
        }
        val refSelection = RawReferenceCpu.mergeBurstCpu(listOf(blurredFrame, blurredFrame, sharpFrame))
        assertEquals("Must pick sharpest frame index 2", 2, refSelection.referenceIndex)

        // 3. Sub-pixel shift recovery within 0.15 px
        val trueShiftX = 0.65 // full-res Bayer pixels
        val trueShiftY = -0.40
        val rngSub = Random(77L)
        val refSub = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
            val v = scene(x.toDouble(), y.toDouble())
            (v + rngSub.nextGaussian() * 0.005).toFloat()
        }
        // Alt shifted so Alt(x + dx, y + dy) == Ref(x, y), i.e., Alt(x, y) = scene(x - dx, y - dy)
        val altSub = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
            val v = scene(x - trueShiftX, y - trueShiftY)
            (v + rngSub.nextGaussian() * 0.005).toFloat()
        }
        val subRes = RawReferenceCpu.mergeBurstCpu(listOf(refSub, altSub), preferredRefIndex = 0)
        val st = subRes.alignmentStats[0]
        assertEquals("Sub-pixel X shift", trueShiftX.toFloat(), st.medianDxFullPx, 0.15f)
        assertEquals("Sub-pixel Y shift", trueShiftY.toFloat(), st.medianDyFullPx, 0.15f)

        // 4. Moving square shows NO ghost
        val rngMov = Random(123L)
        val movFrames = List(4) { fi ->
            val sqX0 = 24 + fi * 22 // square moves 22 px per frame across the background
            val sqY0 = 44
            RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.RGGB, RawFormat.RAW16, meta) { x, y, _, _ ->
                val inSq = x in sqX0 until (sqX0 + 24) && y in sqY0 until (sqY0 + 24)
                val clean = if (inSq) 0.80 else 0.20
                val sigma = sqrt(shotS * clean + readO) * 0.5
                (clean + rngMov.nextGaussian() * sigma).toFloat()
            }
        }
        val movMerged = RawReferenceCpu.mergeBurstCpu(movFrames, preferredRefIndex = 0).mergedBayer
        // Where frame 1's square moved (x in 52..66, y in 48..64): Ref has background 0.20, must NOT show ghost!
        var maxGhost = 0f
        for (y in 48 until 64) {
            for (x in 52 until 66) {
                maxGhost = max(maxGhost, abs(movMerged[y * w + x] - 0.20f))
            }
        }
        assertTrue("Ghost detected at vacated moving-square position: maxGhost=$maxGhost", maxGhost < 0.08f)
        // Inside Ref's square (x in 28..44, y in 48..64): must stay bright 0.80 (not dimmed by merging background!)
        var meanRefSq = 0.0; var cntSq = 0
        for (y in 48 until 64) for (x in 28 until 44) { meanRefSq += movMerged[y * w + x]; cntSq++ }
        assertEquals("Ref square preserved cleanly", 0.80, meanRefSq / cntSq, 0.03)
    }
}
