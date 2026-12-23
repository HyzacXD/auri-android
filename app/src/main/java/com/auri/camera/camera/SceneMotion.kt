package com.auri.camera.camera

import com.auri.camera.longexp.FrameTracker
import com.auri.camera.multiframe.GrayImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.hypot
import kotlin.math.max

/** Speeds in the viewfinder, in photo pixels a second of a photo 4096 pixels wide. */
data class SceneMotion(
    /** What is left of the hand's movement behind the stabiliser. */
    val hand: Double,
    /** The people, animals and cars in the picture, 0 when nothing of note moves by itself. */
    val subject: Double
)

/**
 * Watches the viewfinder for a moment before a Night photo. This sees what will blur the photo: the hand as the stabiliser leaves
 * it, whatever the lens and zoom, and things that move by themselves. A gyroscope knows neither.
 */
internal class MotionMeter {
    private var tracker: FrameTracker? = null
    private var map = SRMatrix.IDENTITY
    private var firstNs = 0L
    private val path = ArrayList<Triple<Double, Double, Double>>()
    private var moving = ArrayList<Double>()

    fun add(frame: GrayImage, timeNs: Long) {
        val t = tracker ?: run {
            tracker = FrameTracker(frame)
            firstNs = timeNs
            path += Triple(0.0, 0.0, 0.0)
            return
        }
        val sec = (timeNs - firstNs) / 1e9
        if (sec <= path.last().first) return
        val k = 4096.0 / max(frame.width, frame.height)
        val seen = t.look(frame, map) ?: return
        map = seen.map
        val x = frame.width / 2.0
        val y = frame.height / 2.0
        path += Triple(sec, (map.x(x, y) - x) * k, (map.y(x, y) - y) * k)
        // A few patches that disagree are leaves or mistakes; a person covers more
        moving += if (seen.apart.size < max(3.0, seen.patches * SUBJECT_SHARE)) 0.0 else seen.apart.sorted()[seen.apart.size / 2] * k / sec
    }

    /** `null` when the picture gave no answer: too dark, too plain or too few frames. */
    fun result(): SceneMotion? {
        if (path.size < 3 || path.last().first < 0.08) return null
        // The largest speed over steps long enough that the error of a single position does not count
        var hand = 0.0
        for (i in path.indices) for (j in i + 1 until path.size) {
            val dt = path[j].first - path[i].first
            if (dt < 0.08) continue
            hand = max(hand, hypot(path[j].second - path[i].second, path[j].third - path[i].third) / dt)
            break
        }
        return SceneMotion(hand, moving.sorted()[moving.size / 2])
    }

    private companion object {
        const val SUBJECT_SHARE = 0.06
    }
}
