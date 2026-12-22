package com.auri.camera.camera

import com.auri.camera.model.DeviceCaptureOrientation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class SpiritLevel(
    /** Degrees; 0 = level in any of the four orientations. */
    val rollDeg: Double = 0.0,
    val pitchDeg: Double = 0.0,
    val isTripodSteady: Boolean = false,
    val orientation: DeviceCaptureOrientation = DeviceCaptureOrientation.PORTRAIT
)

/** Gravity rules of `startMotionUpdates`. Axes as on iOS: gravity points down, so portrait is (0, -1, 0). */
object MotionMath {
    /** Turning more slowly than this (rad/s) counts as standing on a tripod. */
    const val STEADY_RATE = 0.035

    fun orientation(gx: Double, gy: Double, gz: Double, current: DeviceCaptureOrientation): DeviceCaptureOrientation {
        // Lying flat says nothing about the orientation
        if (abs(gz) >= 0.82) return current
        val x = abs(gx)
        val y = abs(gy)
        return when {
            x > 0.62 && x > y * 1.25 -> if (gx < 0) DeviceCaptureOrientation.LANDSCAPE_LEFT else DeviceCaptureOrientation.LANDSCAPE_RIGHT
            y > 0.62 && y > x * 1.25 -> if (gy < 0) DeviceCaptureOrientation.PORTRAIT else DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN
            else -> current
        }
    }

    fun level(gx: Double, gy: Double, gz: Double, rate: Double, current: DeviceCaptureOrientation): SpiritLevel {
        val o = orientation(gx, gy, gz, current)
        val roll = when (o) {
            DeviceCaptureOrientation.PORTRAIT -> atan2(gx, -gy)
            DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN -> atan2(-gx, gy)
            DeviceCaptureOrientation.LANDSCAPE_LEFT -> atan2(-gy, -gx)
            DeviceCaptureOrientation.LANDSCAPE_RIGHT -> atan2(gy, gx)
        }
        return SpiritLevel(Math.toDegrees(roll), Math.toDegrees(atan2(gz, sqrt(gx * gx + gy * gy))), rate < STEADY_RATE, o)
    }
}
