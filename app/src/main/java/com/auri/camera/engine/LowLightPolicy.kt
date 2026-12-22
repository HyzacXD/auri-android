package com.auri.camera.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Verbatim port of `LeicaLowLightPolicy` (`LunaAiEngine.swift` lines 310-377):
 * `LowLightPolicy.dark`, `LowLightPolicy.exposureLimit`, `RawBurstPolicy.frames`,
 * EV-product burst consistency gate, and 4x4 block-mean motion guide.
 */
object LeicaLowLightPolicy {

    data class MotionGuideResult(
        val guide: FloatArray,
        val gw: Int,
        val gh: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MotionGuideResult) return false
            return gw == other.gw && gh == other.gh && guide.contentEquals(other.guide)
        }

        override fun hashCode(): Int {
            var res = guide.contentHashCode()
            res = 31 * res + gw
            res = 31 * res + gh
            return res
        }
    }

    /**
     * Exact `LowLightPolicy.dark(iso, postRawBoost, expNs)` from the base camera app:
     * `iso * max(100, boost) >= 80_000 || expNs >= 20_000_000`.
     */
    fun isDarkScene(iso: Float, expSec: Double, postRawBoost: Float = 100.0f): Boolean {
        val expNs = (expSec * 1_000_000_000.0).roundToLong()
        if (iso <= 0.0f || expNs <= 0L) return false
        val effBoost = max(postRawBoost, 100.0f)
        return (iso.toDouble() * effBoost.toDouble() >= 80_000.0) || expNs >= 20_000_000L
    }

    /**
     * Exact `LowLightPolicy.exposureLimit(zoom)` from the base camera app:
     * telephoto `>= 5x` -> 1/60s, wide `< 5x` -> 1/30s.
     */
    fun shortBracketExposureLimitSec(zoom: Float): Double {
        val z = if (zoom.isFinite() && zoom > 0.0f) zoom else 1.0f
        return if (z >= 5.0f) (1.0 / 60.0) else (1.0 / 30.0)
    }

    /**
     * Exact `RawBurstPolicy.frames(iso, expNs, flashFired)` from the base camera app:
     * longer exposure or higher ISO selects more burst frames, up to 5.
     */
    fun rawBurstFrameCount(iso: Float, expSec: Double, flashFired: Boolean): Int {
        if (flashFired || iso <= 0.0f || expSec <= 0.0) return 1
        val expNs = (expSec * 1_000_000_000.0).roundToLong()
        if (iso >= 1200.0f || expNs >= 30_000_000L) return 5
        if (iso >= 600.0f || expNs >= 15_000_000L) return 4
        if (iso >= 200.0f || expNs >= 8_000_000L) return 3
        if (iso >= 100.0f || expNs >= 4_000_000L) return 2
        return 1
    }

    /**
     * EV-product consistency gate for Night bursts (5% strict for AE, 12% when custom shutter is
     * locked). Missing candidate exposure/ISO is rejected whenever the anchor has valid metadata.
     */
    fun withinExposureProductGate(
        anchorExpSec: Double,
        anchorISO: Float,
        candExpSec: Double,
        candISO: Float,
        tolerance: Double = 0.05
    ): Boolean {
        val prodA = anchorExpSec * max(0.0f, anchorISO).toDouble()
        val prodB = candExpSec * max(0.0f, candISO).toDouble()
        if (prodA > 1e-9) {
            if (prodB <= 1e-9) return false
            return abs(prodB / prodA - 1.0) <= tolerance
        }
        return true
    }

    /**
     * 4x4 block-mean luminance motion guide (`ceil(W/4) x ceil(H/4)`), handling partial edge
     * blocks cleanly.
     */
    fun compute4x4MotionGuide(
        luma: FloatArray,
        width: Int,
        height: Int,
        scale: Float = 1.0f
    ): MotionGuideResult {
        val gw = (width + 3) / 4
        val gh = (height + 3) / 4
        val out = FloatArray(gw * gh)
        for (by in 0 until gh) {
            val y0 = by * 4
            val yEnd = min(height, y0 + 4)
            for (bx in 0 until gw) {
                val x0 = bx * 4
                val xEnd = min(width, x0 + 4)
                var sum = 0.0f
                var cnt = 0
                for (y in y0 until yEnd) {
                    val row = y * width
                    for (x in x0 until xEnd) {
                        sum += luma[row + x]
                        cnt++
                    }
                }
                out[by * gw + bx] = if (cnt > 0) (scale * sum / cnt.toFloat()) else 0.0f
            }
        }
        return MotionGuideResult(out, gw, gh)
    }
}
