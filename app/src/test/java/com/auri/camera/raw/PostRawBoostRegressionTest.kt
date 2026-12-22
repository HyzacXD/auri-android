package com.auri.camera.raw

import org.junit.Assert.assertEquals
import org.junit.Test

/** The digital boost Camera2 applies after RAW must not enter burst equalisation, only the final gain and the ISO for denoising. */
class PostRawBoostRegressionTest {
    private val meta = RawMeta(
        cfa = CfaPattern.RGGB,
        blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
        whiteLevel = 4095f,
        iso = 400f,
        exposureTimeNs = 10_000_000L
    )

    @Test
    fun boostDoesNotChangeTheRawExposureProduct() {
        val boosted = meta.copy(postRawSensitivityBoost = 200)
        assertEquals(meta.exposureProduct(), boosted.exposureProduct(), 0.0)
        assertEquals(800f, boosted.effectiveIso(), 1e-3f)
    }

    @Test
    fun boostBaselineAndBurstGainMultiply() {
        // 2^0.5 EV * 2x boost * 1.5x burst
        assertEquals(4.2426f, RawExposureMath.totalPostMergeLinearGain(0.5f, 200, 1.5f), 1e-3f)
        assertEquals(1f, RawExposureMath.totalPostMergeLinearGain(0f, 100, 1f), 0f)
    }

    @Test
    fun cpuReferenceAppliesBoostAndBurstGainOnce() {
        val boosted = meta.copy(
            wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            postRawSensitivityBoost = 200
        )
        val cam = FloatArray(16 * 16 * 4) { 0.1f }
        val out = RawReferenceCpu.colorAndHighlight(
            cam, 16, 16, boosted, RawColorScience.resolveColor(boosted), gamutMap = false, exposureGain = 1.5f
        )
        assertEquals(0.3f, out[(8 * 16 + 8) * 4], 1e-4f)
    }
}
