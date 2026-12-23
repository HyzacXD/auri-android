package com.auri.camera.night

import kotlin.math.ln
import kotlin.math.max

/**
 * Puts the light of a shorter frame where the night stack is burnt out. Both are linear; the stack got [gain] times more.
 * The brighter range is then pressed into what [NightToneMapper] still tells apart, the same factor for all three colours.
 */
internal class NightLights(private val gain: Float) {
    private val range = ln(max(1.5f, gain * 1.2f) / KNEE)

    /** The new colour of a pixel, or `null` where the stack is not bright enough to need one. */
    fun mix(r: Float, g: Float, b: Float, shortR: Float, shortG: Float, shortB: Float): FloatArray? {
        val peak = max(r, max(g, b))
        if (peak <= KNEE) return null
        val shortPeak = max(shortR, max(shortG, shortB)) * gain
        // Dark in the short frame: the lamp moved on or flickered, so the stack is right
        val t = ramp(KNEE, CLIPPED, peak) * ramp(0.45f, 0.70f, shortPeak)
        fun hdr(long: Float, short: Float) = long + (max(0f, short) * gain - long) * t
        val out = floatArrayOf(hdr(r, shortR), hdr(g, shortG), hdr(b, shortB))
        val bright = max(out[0], max(out[1], out[2]))
        val k = press(bright) / bright
        for (i in 0..2) out[i] *= k
        return out
    }

    private fun press(v: Float) = if (v <= KNEE) v else KNEE + SPAN * (ln(v / KNEE) / range).coerceAtMost(1f)

    private fun ramp(from: Float, to: Float, v: Float) = ((v - from) / (to - from)).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

    private companion object {
        const val KNEE = 0.72f
        const val CLIPPED = 0.95f
        /** Ends at 1.15, just before the tone mapping shows nothing but white. */
        const val SPAN = 0.43f
    }
}
