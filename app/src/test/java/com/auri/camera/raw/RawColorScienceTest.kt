package com.auri.camera.raw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class RawColorScienceTest {

    // Realistic camera matrices (borrowed directly from standard D65/StdA sensor calibration math)
    // ForwardMatrix1 (D65) maps white-balanced camera (1,1,1) -> D50 XYZ (0.96422, 1.0, 0.82521)
    private val cmD65 = floatArrayOf(
        0.66679f, -0.15889f, -0.08574f,
        -0.57394f, 1.38979f, 0.14302f,
        -0.13788f, 0.26515f, 0.60362f
    )
    private val cmStdA = floatArrayOf(
        1.53146f, -0.46960f, -0.21506f,
        -0.47623f, 1.44533f, 0.00670f,
        -0.07175f, 0.23872f, 0.23296f
    )
    private val fmD65 = floatArrayOf(
        0.67314f, 0.19504f, 0.09602f,
        0.27618f, 0.81821f, -0.09441f,
        0.02165f, -0.23245f, 1.03601f
    )
    private val fmStdA = floatArrayOf(
        0.57449f, 0.18401f, 0.20570f,
        0.19382f, 0.74538f, 0.06079f,
        -0.01450f, -0.52869f, 1.36841f
    )

    @Test
    fun robertsonXyToCctMatchesStandardIlluminants() {
        val cctD65 = RawColorScience.xyToCct(0.31271, 0.32902)
        val cctD50 = RawColorScience.xyToCct(0.34567, 0.35850)
        val cctStdA = RawColorScience.xyToCct(0.44757, 0.40745)

        assertEquals("D65 CCT", 6504.0, cctD65, 25.0)
        assertEquals("D50 CCT", 5003.0, cctD50, 25.0)
        assertEquals("StdA CCT", 2856.0, cctStdA, 25.0)
    }

    @Test
    fun camera2TransformPreservesNeutralAndPrimariesWithinTwoOver255() {
        val wbGains = floatArrayOf(1.9f, 1.0f, 1.0f, 1.6f)
        val ccm = floatArrayOf(
            1.45f, -0.35f, -0.10f,
            -0.20f, 1.35f, -0.15f,
            0.05f, -0.40f, 1.35f
        )
        val invCcm = RawColorScience.invert3(DoubleArray(9) { ccm[it].toDouble() })!!

        val meta = RawMeta(
            cfa = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 1023f,
            wbGains = wbGains,
            colorCorrectionTransform = ccm
        )
        val resolved = RawColorScience.resolveColor(meta)
        assertEquals(RawColorScience.ColorSource.CAMERA2_TRANSFORM, resolved.source)

        val testColors = listOf(
            "neutral_dark" to doubleArrayOf(0.18, 0.18, 0.18),
            "neutral_mid" to doubleArrayOf(0.50, 0.50, 0.50),
            "neutral_white" to doubleArrayOf(0.90, 0.90, 0.90),
            "red_primary" to doubleArrayOf(0.80, 0.08, 0.08),
            "green_primary" to doubleArrayOf(0.08, 0.80, 0.08),
            "blue_primary" to doubleArrayOf(0.08, 0.08, 0.80),
            "yellow" to doubleArrayOf(0.75, 0.70, 0.10),
            "cyan" to doubleArrayOf(0.10, 0.70, 0.75)
        )

        for ((name, targetLin) in testColors) {
            // Simulate camera raw -> WB -> CCM
            val camWb = RawColorScience.mulVec3(invCcm, targetLin)
            val camRaw = doubleArrayOf(camWb[0] / wbGains[0], camWb[1] / wbGains[1], camWb[2] / wbGains[3])
            val recWb = doubleArrayOf(
                camRaw[0] * resolved.wbGainsRggb[0],
                camRaw[1] * resolved.wbGainsRggb[1],
                camRaw[2] * resolved.wbGainsRggb[3]
            )
            val recLin = RawColorScience.mulVec3(
                DoubleArray(9) { resolved.cameraWbToLinearSrgbRowMajor[it].toDouble() },
                recWb
            )
            for (c in 0 until 3) {
                val errSrgb = abs(RawColorScience.linearToSrgb(recLin[c].toFloat()) - RawColorScience.linearToSrgb(targetLin[c].toFloat()))
                assertTrue("$name ch=$c sRGB error $errSrgb > 1/255", errSrgb <= 1f / 255f)
            }
            if (name.startsWith("neutral")) {
                assertEquals("$name R==G", recLin[0], recLin[1], 1e-4)
                assertEquals("$name B==G", recLin[2], recLin[1], 1e-4)
            }
        }
    }

    @Test
    fun dngDualIlluminantForwardMatrixInterpolationAccuracy() {
        // Test at D65 (6504K), StdA (2856K), and intermediate D50 (5003K)
        val illuminants = listOf(
            "D65" to doubleArrayOf(0.95047, 1.0, 1.08883),
            "D50" to doubleArrayOf(0.96422, 1.0, 0.82521),
            "StdA" to doubleArrayOf(1.09850, 1.0, 0.35585)
        )
        val cm1D = DoubleArray(9) { cmD65[it].toDouble() }
        val cm2D = DoubleArray(9) { cmStdA[it].toDouble() }
        val fm1D = DoubleArray(9) { fmD65[it].toDouble() }
        val fm2D = DoubleArray(9) { fmStdA[it].toDouble() }

        for ((illumName, whiteXyz) in illuminants) {
            val xy = RawColorScience.xyzToXy(whiteXyz)
            val trueCct = RawColorScience.xyToCct(xy[0], xy[1])
            val g = RawColorScience.miredWeight(trueCct, 6504.0, 2856.0)
            val cmT = RawColorScience.lerpMat3(cm2D, cm1D, g)
            val fmT = RawColorScience.lerpMat3(fm2D, fm1D, g)
            val camNeutral = RawColorScience.mulVec3(cmT, whiteXyz)
            val normNeutral = floatArrayOf(
                (camNeutral[0] / camNeutral[1]).toFloat(),
                1.0f,
                (camNeutral[2] / camNeutral[1]).toFloat()
            )

            val meta = RawMeta(
                cfa = CfaPattern.BGGR,
                blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
                whiteLevel = 1023f,
                colorMatrix1 = cmD65,
                colorMatrix2 = cmStdA,
                forwardMatrix1 = fmD65,
                forwardMatrix2 = fmStdA,
                calibrationIlluminant1 = 21,
                calibrationIlluminant2 = 17,
                asShotNeutral = normNeutral,
                preferDngMatrices = true
            )

            val resolved = RawColorScience.resolveColor(meta)
            assertEquals(RawColorScience.ColorSource.DNG_FORWARD_MATRIX, resolved.source)
            assertEquals("$illumName CCT", trueCct, resolved.estimatedCct.toDouble(), 50.0)

            // Forward-simulate neutral & primary sRGB patches through the exact DNG model (inv(FM_T))
            val invFmT = RawColorScience.invert3(fmT)!!
            val patches = listOf(
                "neutral" to doubleArrayOf(0.35, 0.35, 0.35),
                "red" to doubleArrayOf(0.75, 0.05, 0.05),
                "green" to doubleArrayOf(0.05, 0.75, 0.05),
                "blue" to doubleArrayOf(0.05, 0.05, 0.75)
            )
            val ccmD = DoubleArray(9) { resolved.cameraWbToLinearSrgbRowMajor[it].toDouble() }
            for ((pName, targetSrgbLin) in patches) {
                val xyzD50 = RawColorScience.mulVec3(RawColorScience.LINEAR_SRGB_TO_XYZ_D50, targetSrgbLin)
                val camWbTrue = RawColorScience.mulVec3(invFmT, xyzD50)
                // Scale by camNeutral to simulate raw sensor readings
                val maxN = maxOf(normNeutral[0], normNeutral[1], normNeutral[2]).toDouble()
                val camRaw = doubleArrayOf(
                    camWbTrue[0] * (normNeutral[0] / maxN),
                    camWbTrue[1] * (normNeutral[1] / maxN),
                    camWbTrue[2] * (normNeutral[2] / maxN)
                )
                val camWb = doubleArrayOf(
                    camRaw[0] * resolved.wbGainsRggb[0],
                    camRaw[1] * resolved.wbGainsRggb[1],
                    camRaw[2] * resolved.wbGainsRggb[3]
                )
                val outLin = RawColorScience.mulVec3(ccmD, camWb)
                for (c in 0 until 3) {
                    val err = abs(
                        RawColorScience.linearToSrgb(outLin[c].toFloat()) -
                            RawColorScience.linearToSrgb(targetSrgbLin[c].toFloat())
                    )
                    assertTrue("$illumName/$pName ch=$c err=$err > 2/255", err <= 2f / 255f)
                }
                if (pName == "neutral") {
                    assertEquals("$illumName neutral R==G", outLin[0], outLin[1], 1e-3)
                    assertEquals("$illumName neutral B==G", outLin[2], outLin[1], 1e-3)
                }
            }
        }
    }

    @Test
    fun dngColorMatrixOnlyFallbackWithBradfordAdaptation() {
        val cm1D = DoubleArray(9) { cmD65[it].toDouble() }
        val cm2D = DoubleArray(9) { cmStdA[it].toDouble() }
        val whiteXyz = RawColorScience.XYZ_D50
        val g = RawColorScience.miredWeight(5003.0, 6504.0, 2856.0)
        val cmT = RawColorScience.lerpMat3(cm2D, cm1D, g)
        val camNeutral = RawColorScience.mulVec3(cmT, whiteXyz)
        val normNeutral = floatArrayOf(
            (camNeutral[0] / camNeutral[1]).toFloat(),
            1.0f,
            (camNeutral[2] / camNeutral[1]).toFloat()
        )

        val meta = RawMeta(
            cfa = CfaPattern.GRBG,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 1023f,
            colorMatrix1 = cmD65,
            colorMatrix2 = cmStdA,
            forwardMatrix1 = null,
            forwardMatrix2 = null,
            calibrationIlluminant1 = 21,
            calibrationIlluminant2 = 17,
            asShotNeutral = normNeutral,
            preferDngMatrices = true
        )
        val resolved = RawColorScience.resolveColor(meta)
        assertEquals(RawColorScience.ColorSource.DNG_COLOR_MATRIX, resolved.source)

        val ccmD = DoubleArray(9) { resolved.cameraWbToLinearSrgbRowMajor[it].toDouble() }
        val maxN = maxOf(normNeutral[0], normNeutral[1], normNeutral[2]).toDouble()

        val patches = listOf(
            "neutral" to doubleArrayOf(0.40, 0.40, 0.40),
            "red" to doubleArrayOf(0.70, 0.08, 0.08),
            "green" to doubleArrayOf(0.08, 0.70, 0.08),
            "blue" to doubleArrayOf(0.08, 0.08, 0.70)
        )
        for ((name, targetLin) in patches) {
            // Under D50 scene illuminant, scene XYZ == XYZ_D50
            val xyzScene = RawColorScience.mulVec3(RawColorScience.LINEAR_SRGB_TO_XYZ_D50, targetLin)
            val camRaw = RawColorScience.mulVec3(cmT, xyzScene)
            // Normalize raw scale matching neutral scale
            val scaleRaw = 1.0 / (camNeutral[1] * maxN)
            val camWb = doubleArrayOf(
                camRaw[0] * scaleRaw * resolved.wbGainsRggb[0],
                camRaw[1] * scaleRaw * resolved.wbGainsRggb[1],
                camRaw[2] * scaleRaw * resolved.wbGainsRggb[3]
            )
            val outLin = RawColorScience.mulVec3(ccmD, camWb)
            for (c in 0 until 3) {
                val err = abs(
                    RawColorScience.linearToSrgb(outLin[c].toFloat()) -
                        RawColorScience.linearToSrgb(targetLin[c].toFloat())
                )
                assertTrue("CM-only $name ch=$c err=$err > 2/255", err <= 2f / 255f)
            }
        }
    }

    @Test
    fun iosRawDevelopmentStyleParametersMatchExactConstants() {
        assertEquals(RawDevelopmentStyle.PROCESS_ZERO, RawDevelopmentStyle.forPhoto(processZero = true, authenticLighting = false))
        assertEquals(RawDevelopmentStyle.PROCESS_ZERO, RawDevelopmentStyle.forPhoto(processZero = true, authenticLighting = true))
        assertEquals(RawDevelopmentStyle.NATIVE_LIGHT, RawDevelopmentStyle.forPhoto(processZero = false, authenticLighting = true))
        assertEquals(RawDevelopmentStyle.RAW_HDR, RawDevelopmentStyle.forPhoto(processZero = false, authenticLighting = false))

        // Process Zero
        val pz = RawStyleParams.fromStyle(RawDevelopmentStyle.PROCESS_ZERO, iso = 800f)
        assertEquals(true, pz.gamutMappingEnabled)
        assertEquals(0f, pz.boostAmount, 1e-6f)
        assertEquals(0f, pz.boostShadowAmount, 1e-6f)
        assertEquals(0f, pz.shadowBias, 1e-6f)
        assertEquals(0f, pz.extendedDynamicRangeAmount, 1e-6f)
        assertEquals(0f, pz.localToneMapAmount, 1e-6f)
        assertEquals(0f, pz.luminanceNoiseReductionAmount, 1e-6f)
        assertEquals(0.10f, pz.colorNoiseReductionAmount, 1e-6f)
        assertEquals(0f, pz.sharpnessAmount, 1e-6f)
        assertEquals(0f, pz.detailAmount, 1e-6f)
        assertEquals(0f, pz.contrastAmount, 1e-6f)
        assertEquals(0f, pz.moireReductionAmount, 1e-6f)
        assertEquals(false, pz.outputLinear)
        assertEquals(RawPostToneOp.PROCESS_ZERO_CURVE, pz.postToneOp)

        // Night RAW
        val nr = RawStyleParams.fromStyle(RawDevelopmentStyle.NIGHT_RAW, iso = 59816f)
        assertEquals(false, nr.gamutMappingEnabled)
        assertEquals(0f, nr.boostAmount, 1e-6f)
        assertEquals(0f, nr.luminanceNoiseReductionAmount, 1e-6f)
        assertEquals(0.15f, nr.colorNoiseReductionAmount, 1e-6f)
        assertEquals(0f, nr.sharpnessAmount, 1e-6f)
        assertEquals(true, nr.outputLinear)
        assertEquals(RawPostToneOp.NONE, nr.postToneOp)

        // RAW HDR at ISO 64, 864, and 59816 (above declared range!)
        val hdr64 = RawStyleParams.fromStyle(RawDevelopmentStyle.RAW_HDR, iso = 64f)
        assertEquals(0.78f, hdr64.boostAmount, 1e-6f)
        assertEquals(0.58f, hdr64.boostShadowAmount, 1e-6f)
        assertEquals(0.14f, hdr64.shadowBias, 1e-6f)
        assertEquals(0.85f, hdr64.extendedDynamicRangeAmount, 1e-6f)
        assertEquals(0.42f, hdr64.localToneMapAmount, 1e-6f)
        assertEquals(0.06f, hdr64.luminanceNoiseReductionAmount, 1e-5f)
        assertEquals(0.45f, hdr64.colorNoiseReductionAmount, 1e-6f)
        assertEquals(0.24f, hdr64.sharpnessAmount, 1e-6f)
        assertEquals(0.30f, hdr64.detailAmount, 1e-6f)
        assertEquals(0.12f, hdr64.contrastAmount, 1e-6f)
        assertEquals(0.25f, hdr64.moireReductionAmount, 1e-6f)
        assertEquals(RawPostToneOp.RAW_HDR_HIGHLIGHT_SHADOW, hdr64.postToneOp)

        val hdr864 = RawStyleParams.fromStyle(RawDevelopmentStyle.RAW_HDR, iso = 864f)
        assertEquals(0.18f, hdr864.luminanceNoiseReductionAmount, 1e-5f)

        val hdr59816 = RawStyleParams.fromStyle(RawDevelopmentStyle.RAW_HDR, iso = 59816f)
        assertEquals(0.30f, hdr59816.luminanceNoiseReductionAmount, 1e-5f)

        // Native Light (same as RAW HDR without HDR fields)
        val nl = RawStyleParams.fromStyle(RawDevelopmentStyle.NATIVE_LIGHT, iso = 864f)
        assertEquals(0.78f, nl.boostAmount, 1e-6f)
        assertEquals(0f, nl.boostShadowAmount, 1e-6f)
        assertEquals(0f, nl.shadowBias, 1e-6f)
        assertEquals(0f, nl.extendedDynamicRangeAmount, 1e-6f)
        assertEquals(0f, nl.localToneMapAmount, 1e-6f)
        assertEquals(0.18f, nl.luminanceNoiseReductionAmount, 1e-5f)
        assertEquals(RawPostToneOp.NONE, nl.postToneOp)
    }

    @Test
    fun burningHighlightsGetDarkerFramesInFullSun() {
        val bySun = com.auri.camera.engine.LeicaLowLightPolicy.rawBurstFrameCount(50f, 0.001, flashFired = false)
        assertEquals(1, bySun)
        assertEquals("nothing burns", 1, RawCapturePolicy.hdrFrames(bySun, 0.001f))
        assertEquals(3, RawCapturePolicy.hdrFrames(bySun, 0.03f))
        assertEquals("never fewer than the dark asks for", 5, RawCapturePolicy.hdrFrames(5, 0.03f))
        assertTrue(RawCapturePolicy.planHdrBurst(1_000_000L, 50, 0.03f, desiredFrames = 3).hdrRatio > 2f)
        assertTrue("dark frames get a long one", RawCapturePolicy.wantsLongFrame(3, 2.5))
        assertFalse("nothing to gain", RawCapturePolicy.wantsLongFrame(3, 1.0))
        assertFalse("too few dark ones to judge it by", RawCapturePolicy.wantsLongFrame(1, 4.0))
    }

    @Test
    fun hdrBurstPlanAndZslRingHandleHighIsoAndEviction() {
        // High ISO exceeding declared camera range (59816) must be accepted cleanly
        val plan = RawCapturePolicy.planHdrBurst(
            aeExposureNs = 80_000_000L,
            aeIso = 59816,
            highlightClippedFraction = 0.08f,
            maxHandHeldExposureNs = 66_000_000L,
            desiredFrames = 6,
            maxHdrRatio = 4.0f
        )
        assertEquals(59816, plan.iso)
        assertEquals(20_000_000L, plan.exposureTimeNs)
        assertEquals(4.0f, plan.hdrRatio, 0.01f)
        assertEquals(6, plan.frameCount)
        assertTrue(RawCapturePolicy.REQUIRE_DIRECT_PHYSICAL_CAMERA_FOR_RAW)

        // ZSL ring evicts and closes oldest frames cleanly
        var closedCount = 0
        val meta = RawMeta(CfaPattern.BGGR, floatArrayOf(64f, 64f, 64f, 64f), 1023f)
        val ring = RawBurstRing(capacity = 3)
        repeat(5) {
            val f = RawFrame(
                width = 4, height = 4, rowStride = 8, format = RawFormat.RAW16,
                buffer = java.nio.ByteBuffer.allocateDirect(32), cfa = CfaPattern.BGGR, meta = meta,
                closeAction = { closedCount++ }
            )
            ring.push(f)
        }
        assertEquals(2, closedCount)
        assertEquals(3, ring.size)
        val recent = ring.drainRecent(2)
        assertEquals(3, closedCount) // 1 dropped by drainRecent(2)
        assertEquals(2, recent.size)
        recent.forEach { it.close() }
        assertEquals(5, closedCount)
        ring.close()
    }
}
