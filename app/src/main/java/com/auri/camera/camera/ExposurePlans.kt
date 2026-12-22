package com.auri.camera.camera

import com.auri.camera.engine.LeicaLowLightPolicy
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.SceneTier
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Shutter time in seconds and ISO. */
data class Exposure(val sec: Double, val iso: Float) {
    val product get() = sec * iso
}

/** Exposure rules of the special capture modes (`CameraEngine.swift`). `live` is what the viewfinder uses now. */
object ExposurePlans {

    /** The user's fixed exposure, or `null` while both dials are on AUTO. */
    fun manual(m: ManualCamParams, live: Exposure, limits: SensorLimits): Exposure? {
        if (m.isAutoExposure) return null
        val iso = ManualCamParams.isoSteps.getOrNull(m.isoIndex)?.value?.takeIf { it > 0 }?.coerceIn(limits.minIso, limits.maxIso) ?: live.iso
        val sec = ManualCamParams.shutterSpeeds.getOrNull(m.shutterIndex)?.seconds?.takeIf { it > 0 }
            ?.coerceIn(limits.minSec, max(limits.minSec, min(0.5, limits.maxSec))) ?: live.sec
        return Exposure(sec, iso)
    }

    /** `null` in light that needs no slow shutter: then four frames with the current exposure are merged. */
    fun night(live: Exposure, limits: SensorLimits, tripod: Boolean, zoom: Double, tier: SceneTier, ois: Boolean): Exposure? {
        val iso = max(limits.minIso, live.iso)
        val sec = max(1e-5, live.sec)
        if (!LeicaLowLightPolicy.isDarkScene(iso, sec)) return null
        val handheld = when {
            zoom >= 4.5 -> 1.0 / 25
            zoom >= 2.0 -> 1.0 / 15
            else -> 0.10
        } * if (ois) 1.0 else 0.5 // iPhones always have stabilisation here
        val cap = min(limits.maxSec, max(limits.minSec, if (tripod) 0.50 else handheld))
        val boost = when {
            iso >= 1600 || tier == SceneTier.DARK -> if (tripod) 2.5 else 1.75
            iso >= 600 || tier == SceneTier.DIM -> if (tripod) 1.8 else 1.35
            else -> 1.15
        }
        val product = iso * sec * boost
        val shutter = min(cap, max(limits.minSec, product / max(1f, limits.minIso)))
        val maxIso = min(limits.maxIso, if (tripod) 1600f else 3200f)
        return Exposure(shutter, (product / max(1e-5, shutter)).toFloat().coerceIn(limits.minIso, max(limits.minIso, maxIso)))
    }

    /** Frames for [seconds] of night exposure: 3 s 6, 5 s 10, 8 s 14 when handheld. */
    fun nightFrames(slow: Boolean, seconds: Int, tripod: Boolean): Int =
        if (!slow) 4 else (seconds * if (tripod) 1.4 else 2.0).roundToInt().coerceIn(6, 14)

    /** The one short frame that keeps lamps from burning out. */
    fun nightHighlight(night: Exposure, limits: SensorLimits, zoom: Double): Exposure =
        Exposure(max(limits.minSec, min(LeicaLowLightPolicy.shortBracketExposureLimitSec(zoom.toFloat()), night.sec * 0.25)), night.iso)

    /** At most 6.5 megapixels, even sides. */
    fun nightSize(width: Int, height: Int): Pair<Int, Int> {
        val w = max(64.0, width.toDouble())
        val h = max(64.0, height.toDouble())
        val k = if (w * h > 6_500_000) sqrt(6_500_000 / (w * h)) else 1.0
        return even(w * k) to even(h * k)
    }

    /** `null` leaves the automatic exposure on (Silky Water). */
    fun longExposure(mode: LongExposureMode, live: Exposure, limits: SensorLimits): Exposure? {
        fun iso(v: Double) = v.toFloat().coerceIn(limits.minIso, limits.maxIso)
        fun sec(v: Double) = min(limits.maxSec, max(limits.minSec, v))
        val product = max(1e-5, live.sec) * live.iso
        return when (mode) {
            LongExposureMode.SILKY_WATER -> null
            // 1.5 stops darker
            LongExposureMode.NEON_TRAILS -> sec(0.050).let { Exposure(it, iso(product * 0.3536 / it)) }
            LongExposureMode.LIGHT_PAINTING -> Exposure(sec(0.333), iso(50.0))
            LongExposureMode.STAR_TRAILS, LongExposureMode.STARRY_SKY -> iso(800.0).let { Exposure(sec(product / it), it) }
            LongExposureMode.MOVING_CROWD -> iso(800.0).let {
                if (product / it < limits.minSec) Exposure(limits.minSec, iso(product / limits.minSec)) else Exposure(sec(product / it), it)
            }
        }
    }

    /** Size of a long exposure whose long side may be [cap]. */
    fun longExposureSize(body: CaptureBody, orientation: DeviceCaptureOrientation, cap: Int): Pair<Int, Int> {
        val long = max(640, cap).toDouble()
        if (body == CaptureBody.RATIO_11) return even(min(long, 2400.0)).let { it to it }
        val short = long / body.aspectRatio
        return if (orientation.isLandscape) even(long) to even(short) else even(short) to even(long)
    }

    private fun even(v: Double) = max(64, (v / 2).roundToInt() * 2)
}
