package com.auri.camera.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** The computed sound of the intro (`AudioHapticsEngine`): 44.1 kHz mono. */
enum class Synth(private val seconds: Double, private val gain: Double, private val wave: (t: Double, length: Double) -> Double) {
    LOGO_BLOOM(0.94, 0.48, { t, d ->
        chord(t, 130.81, 196.0, 293.66, 329.63) * sin(t / d * PI).pow(1.45) * (1 + 0.08 * tone(2.5, t))
    });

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
