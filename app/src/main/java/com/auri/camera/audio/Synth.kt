package com.auri.camera.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** The computed sounds of the intro (`AudioHapticsEngine`): 44.1 kHz mono. */
enum class Synth(private val seconds: Double, private val gain: Double, private val wave: (t: Double, length: Double) -> Double) {
    HOLD_PRESS(0.036, 0.68, { t, _ ->
        (0.55 * tone(2650.0, t) + 0.35 * tone(4400.0, t)) * exp(-420 * t) + 0.55 * tone(310.0, t) * exp(-145 * t)
    }),
    HOLD_COMPLETE(0.38, 0.76, { t, d ->
        val first = (tone(2800.0, t) * 0.4 + tone(360.0, t) * 0.5) * exp(-140 * t)
        val second = after(t, 0.028) { (tone(3600.0, it) * 0.45 + tone(520.0, it) * 0.45) * exp(-110 * it) }
        first + second + 0.35 * tone(105 + 55 * t / d, t) * exp(-7.5 * t)
    }),
    LOGO_BLOOM(0.94, 0.48, { t, d ->
        chord(t, 130.81, 196.0, 293.66, 329.63) * sin(t / d * PI).pow(1.45) * (1 + 0.08 * tone(2.5, t))
    }),
    GREETING(0.76, 0.50, { t, _ ->
        val first = (tone(659.25, t) + 0.35 * tone(1318.5, t)) * exp(-6.2 * t)
        0.55 * (first + after(t, 0.11) { (tone(987.77, it) + 0.35 * tone(1975.5, it)) * exp(-5.4 * it) })
    }),
    WHOOSH_1(0.46, 0.48, { t, d -> whoosh(523.25, t, d) }),
    WHOOSH_2(0.46, 0.48, { t, d -> whoosh(587.33, t, d) }),
    CLOSING_CHORD(1.40, 0.50, { t, d -> chord(t, 220.0, 329.63, 415.30, 493.88, 659.25) * sin(t / d * PI).pow(1.3) });

    fun samples(): ShortArray {
        val n = (RATE * seconds).toInt()
        val attack = max(1, (0.004 * RATE).toInt())
        val release = max(1, (min(seconds * 0.35, 0.11) * RATE).toInt())
        return ShortArray(n) { i ->
            val t = i.toDouble() / RATE
            val envelope = when {
                i < attack -> i.toDouble() / attack
                i > n - release -> 0.5 * (1 - cos(PI * (n - i) / release))
                else -> 1.0
            }
            (tanh(wave(t, seconds) * gain) * envelope * 32767).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    companion object {
        const val RATE = 44100
    }
}

private fun tone(hz: Double, t: Double) = sin(2 * PI * hz * t)
private fun chord(t: Double, vararg hz: Double) = hz.sumOf { tone(it, t) } / hz.size
private inline fun after(t: Double, start: Double, wave: (Double) -> Double) = if (t > start) wave(t - start) else 0.0
private fun whoosh(hz: Double, t: Double, d: Double) =
    (tone(hz, t) * exp(-8 * t) * 0.5 + after(t, 0.052) { tone(hz * 1.2599, it) * exp(-7.2 * it) * 0.5 }) * sin(t / d * PI)
