package com.auri.camera.camera

import android.hardware.camera2.CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE
import android.hardware.camera2.CameraMetadata.TONEMAP_MODE_FAST
import android.hardware.camera2.CameraMetadata.TONEMAP_MODE_HIGH_QUALITY
import android.hardware.camera2.CameraMetadata.TONEMAP_MODE_PRESET_CURVE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToneModeTest {
    private val all = listOf(TONEMAP_MODE_CONTRAST_CURVE, TONEMAP_MODE_FAST, TONEMAP_MODE_HIGH_QUALITY, TONEMAP_MODE_PRESET_CURVE)

    @Test
    fun authenticLightingKeepsThePhonesOwnCurve() {
        assertEquals(TONEMAP_MODE_FAST, StillSpec.toneMode(all, best = false, hdrOff = true))
        assertEquals(TONEMAP_MODE_HIGH_QUALITY, StillSpec.toneMode(all, best = true, hdrOff = false))
        assertNull(StillSpec.toneMode(all, best = false, hdrOff = false))
        assertNull("never a curve instead", StillSpec.toneMode(listOf(TONEMAP_MODE_CONTRAST_CURVE, TONEMAP_MODE_PRESET_CURVE), best = false, hdrOff = true))
    }
}
