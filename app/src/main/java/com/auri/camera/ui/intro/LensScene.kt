package com.auri.camera.ui.intro

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun smoothstep(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/** One picture of the opening. [open]: seconds since the lens was fully open, negative before. */
internal class LensFrame(val time: Float, val turn: Float, val open: Float, val lightX: Float, val lightY: Float)

/**
 * What happens in the opening, without drawing it: the user turns the aperture ring of a lens, and once it is fully open
 * the lights behind it come into focus as the app's name. Angles in radians, clockwise from the top.
 */
internal class LensScene(private val still: Boolean, private val onStop: () -> Unit, private val onOpen: () -> Unit) {
    var turn = 0f
        private set
    private var goal = 0f
    private var time = 0f
    private var openedAt = -1f
    private var stop = 0
    private var touched = false
    private var finger: Float? = null
    private var travelled = 0f
    /** The first movement always opens, whichever way it goes. */
    private var way = 0f
    private var lightX = -1.5f
    private var lightY = -0.4f

    /** -1..1 each: how the phone is tilted. */
    var tiltX = 0f
    var tiltY = 0f

    val isOpen get() = openedAt >= 0
    val secondsOpen get() = if (isOpen) time - openedAt else -1f
    val isOver get() = secondsOpen > END

    fun press(angle: Float) {
        if (isOpen) return
        touched = true
        finger = angle
        travelled = 0f
        way = 0f
        goal = turn
    }

    fun drag(angle: Float) {
        val from = finger ?: return
        val by = atan2(sin(angle - from), cos(angle - from))
        finger = angle
        travelled += abs(by)
        if (way == 0f) {
            if (by == 0f) return
            way = if (by > 0) 1f else -1f
        }
        goal = (goal + by * way * GAIN).coerceIn(0f, LAST)
    }

    /** Lets the ring rest on a stop. A tap turns it on by two. */
    fun release() {
        if (finger == null) return
        finger = null
        goal = if (travelled < 0.04f) goal + 2 * STEP else goal
        goal = ((goal / STEP).roundToInt() * STEP).coerceIn(0f, LAST)
    }

    fun openFully() {
        touched = true
        goal = LAST
    }

    fun advance(seconds: Float) {
        val dt = min(seconds, 0.05f)
        time += dt
        if (!touched) goal = if (still) 0f else hint(time)
        turn += (goal - turn) * min(1f, dt * 16)
        // The light comes round from below, then follows the phone
        lightX += (-0.5f + tiltX - lightX) * min(1f, dt * 2.6f)
        lightY += (0.75f + tiltY - lightY) * min(1f, dt * 2.6f)
        val now = (turn / STEP).roundToInt()
        if (now != stop) {
            stop = now
            if (touched && !isOpen) onStop()
        }
        if (!isOpen && touched && turn > LAST - 0.03f) {
            // Without animations: straight to the name
            openedAt = if (still) time - NAME else time
            onOpen()
        }
    }

    fun frame() = LensFrame(time, turn, secondsOpen, lightX, lightY)

    companion object {
        val STOPS = floatArrayOf(16f, 11f, 8f, 5.6f, 4f, 2.8f, 2f, 1.4f, 1.2f)
        const val STEP = (PI / 10).toFloat()
        val LAST = STEP * (STOPS.size - 1)
        private const val GAIN = 1.25f
        /** The name is sharp. */
        const val NAME = 3.4f
        const val END = 5.3f

        fun fStop(turn: Float): Float {
            val p = (turn / STEP).coerceIn(0f, STOPS.size - 1.001f)
            val i = p.toInt()
            return STOPS[i] * (STOPS[i + 1] / STOPS[i]).pow(p - i)
        }

        /** The ring stirs now and then until it is touched. */
        private fun hint(t: Float): Float {
            val s = (t - 2.4f) % 4.6f
            return if (t < 2.4f || s > 1.5f) 0f else 0.17f * (1 - cos(s / 1.5f * 2 * PI.toFloat()))
        }
    }
}
