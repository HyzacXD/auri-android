package com.auri.camera.camera

import com.auri.camera.engine.LeicaLowLightPolicy
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.SceneTier
import com.auri.camera.raw.RawCapturePolicy
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Shutter time in seconds and ISO. */
data class Exposure(val sec: Double, val iso: Float) {
    val product get() = sec * iso

    val label get() = (if (sec >= 0.3) "%.1f s".format(java.util.Locale.US, sec) else "1/${(1 / max(sec, 1e-6)).roundToInt()}") + " ISO ${iso.roundToInt()}"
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

    /**
     * `null` in light that needs no slow shutter: then four frames with the current exposure are merged. With a known [motion] the
     * shutter is as slow as that allows, to 1/3 s in a calm hand and 1 s on a tripod, and faster for people who move.
     */
    fun night(live: Exposure, limits: SensorLimits, tripod: Boolean, zoom: Double, tier: SceneTier, ois: Boolean, motion: SceneMotion? = null): Exposure? {
        val iso = max(limits.minIso, live.iso)
        val sec = max(1e-5, live.sec)
        if (!LeicaLowLightPolicy.isDarkScene(iso, sec)) return null
        val handheld = when {
            zoom >= 4.5 -> 1.0 / 25
            zoom >= 2.0 -> 1.0 / 15
            else -> 0.10
        } * if (ois) 1.0 else 0.5 // iPhones always have stabilisation here
        val usual = if (tripod) 0.50 else handheld
        val able = if (motion == null) usual else {
            // Two pixels of blur are hardly seen in the finished size; of a moving person, four are forgiven
            val calm = (2.0 / max(motion.hand, 0.1)).coerceIn(usual / 2, if (tripod) 1.0 else max(usual, if (ois) 1.0 / 3 else 0.10))
            if (motion.subject > 0) min(calm, max(1.0 / 40, 4.0 / motion.subject)) else calm
        }
        val cap = min(limits.maxSec, max(limits.minSec, able))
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
    fun nightFrames(slow: Boolean, seconds: Int, tripod: Boolean, sec: Double = 0.1): Int =
        if (!slow) 4 else (seconds * if (tripod) 1.4 else 2.0).roundToInt().coerceIn(6, 14).coerceAtMost(max(4, (seconds / sec).roundToInt()))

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

    /** A long exposure's [exposure] of each frame, and the [gain] that gives the result its usual brightness again. */
    data class LongPlan(val exposure: Exposure, val gain: Float = 1f)

    /**
     * Exposure of each frame of a long exposure, as the shutter priority of a camera: the scene sets the longest shutter time
     * that still suits it, and the lowest ISO comes first. Only light too bright for both makes the shutter faster, because
     * then many short frames stand in for a grey filter. Fixed for the whole exposure, so passing cars do not change it.
     *
     * [burnt]: share of the viewfinder that is burnt out; [seconds]: the whole exposure, 0 = until it is stopped.
     */
    fun longExposure(mode: LongExposureMode, live: Exposure, limits: SensorLimits, steady: Boolean, burnt: Float = 0f, seconds: Double = 0.0): LongPlan {
        val light = max(1e-5, live.sec) * live.iso
        /** [share] of the usual light, at most [slowest] a frame. */
        fun priority(share: Double, slowest: Double, maxIso: Float): Exposure {
            val sec = min(slowest, light * share / limits.minIso).coerceIn(limits.minSec, max(limits.minSec, limits.maxSec))
            return Exposure(sec, (light * share / sec).toFloat().coerceIn(limits.minIso, max(limits.minIso, min(limits.maxIso, maxIso))))
        }
        // Half a stop darker keeps water and sky from burning out
        fun protected(slowest: Double, maxIso: Float) =
            if (RawCapturePolicy.isBurnt(burnt)) LongPlan(priority(0.7, slowest, maxIso), 1 / 0.7f) else LongPlan(priority(1.0, slowest, maxIso))
        return when (mode) {
            LongExposureMode.SILKY_WATER -> protected(if (steady) 0.25 else 1.0 / 15, 3200f)
            // 1.5 stops darker. No slower on a tripod: a longer frame at a lower ISO would dim the trails against the street
            LongExposureMode.NEON_TRAILS -> LongPlan(priority(0.3536, 0.050, 3200f))
            // The torch paints; the room around it only has to stay dark
            LongExposureMode.LIGHT_PAINTING -> {
                val iso = 50f.coerceIn(limits.minIso, limits.maxIso)
                LongPlan(Exposure(min(0.333, light * 0.5 / iso).coerceIn(limits.minSec, max(limits.minSec, limits.maxSec)), iso))
            }
            // The viewfinder cannot show how dark a night sky is, so a tripod may take all the light a second gives
            LongExposureMode.STAR_TRAILS, LongExposureMode.STARRY_SKY ->
                LongPlan(if (steady) Exposure(min(limits.maxSec, max(limits.minSec, light / 400)).coerceAtMost(if (seconds > 0) min(1.0, seconds / 6) else 1.0), 0f)
                    .let { Exposure(it.sec, (light / it.sec).toFloat().coerceIn(limits.minIso, max(limits.minIso, min(limits.maxIso, 1600f)))) }
                else priority(1.0, 1.0 / 8, 3200f))
            LongExposureMode.MOVING_CROWD -> protected(if (steady) 1.0 / 8 else 1.0 / 20, 3200f)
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
