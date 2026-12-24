package com.auri.camera.longexp

import android.content.SharedPreferences
import com.auri.camera.model.LongExposureMode
import kotlin.math.max
import kotlin.math.min

/**
 * What this phone can add up in time. A missed frame is a gap in a trail, which shows more than fewer pixels do: still things get
 * their detail from the sharp photo. Every long exposure measures, the next one uses it.
 */
class FramePace(private val load: (String) -> Float, private val save: (String, Float) -> Unit) {
    constructor(prefs: SharedPreferences) : this({ prefs.getFloat(it, 0f) }, { k, v -> prefs.edit().putFloat(k, v).apply() })

    private fun key(mode: LongExposureMode) = "ms_per_mp_${mode.rawValue}"

    /** [ms]: mean work for a frame of [width] x [height]. */
    fun learn(mode: LongExposureMode, frames: Int, ms: Double, width: Int, height: Int) {
        if (frames < LEAST_FRAMES || ms <= 0) return
        save(key(mode), (ms / (width.toDouble() * height / 1e6)).toFloat())
    }

    /** Long side of the frames, at most [cap]. */
    fun edge(mode: LongExposureMode, cap: Int): Int {
        // Stars hardly move, and their frames are long
        if (mode.requiresHomography) return cap
        val cost = load(key(mode))
        if (cost <= 0) return min(cap, USUAL)
        return listOf(cap, min(cap, USUAL)).firstOrNull { cost * megapixels(it) <= FRAME_MS * ROOM } ?: min(cap, SMALL)
    }

    /** Seconds from frame to frame for exposures of [exposure] seconds: with short ones more frames leave smaller gaps, if there is time for them. */
    fun interval(mode: LongExposureMode, exposure: Double, width: Int, height: Int): Double {
        val cost = load(key(mode))
        if (cost <= 0) return max(exposure, FRAME_MS / 1000)
        val work = cost * width * height / 1e9 / ROOM
        return max(exposure, work.coerceIn(1.0 / 60, FRAME_MS / 1000))
    }

    private fun megapixels(edge: Int) = edge * edge * 0.75 / 1e6

    private companion object {
        const val FRAME_MS = 100.0 / 3
        const val ROOM = 0.7
        const val USUAL = 2048
        const val SMALL = 1600
        const val LEAST_FRAMES = 20
    }
}

/** Counts which of the camera's frames a long exposure really used. The camera reports its frames on another thread. */
class FrameTally {
    private val came = HashSet<Long>()
    private val used = ArrayList<Long>()

    @Synchronized
    fun came(timestamp: Long) {
        came += timestamp
    }

    @Synchronized
    fun used(timestamp: Long) {
        used += timestamp
    }

    /** Frames of the camera from the first used one to the last. */
    @get:Synchronized
    val offered: Int get() = if (used.isEmpty()) 0 else max(used.size, came.count { it in used.first()..used.last() })

    /** Mean time between two frames of the camera, in milliseconds. */
    @get:Synchronized
    val everyMs: Double get() = if (offered < 2) 0.0 else (used.last() - used.first()) / 1e6 / (offered - 1)

    @get:Synchronized
    val count: Int get() = used.size
}
