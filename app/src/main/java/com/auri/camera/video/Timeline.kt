package com.auri.camera.video

/**
 * Turns the clock of the phone into the time of a recording that may pause. Used by the picture and the sound, so both skip
 * the same moments. Nanoseconds since the phone started.
 */
class Timeline(private val start: Long) {
    private class Gap(val from: Long, var to: Long = Long.MAX_VALUE)

    private val gaps = ArrayList<Gap>()

    @get:Synchronized
    val isPaused get() = gaps.lastOrNull()?.to == Long.MAX_VALUE

    @Synchronized
    fun pause(at: Long) {
        if (!isPaused) gaps += Gap(maxOf(at, start))
    }

    @Synchronized
    fun resume(at: Long) {
        gaps.lastOrNull()?.takeIf { it.to == Long.MAX_VALUE }?.let { it.to = maxOf(at, it.from) }
    }

    /** Time in the recording, or `null` for a moment that does not belong to it. */
    @Synchronized
    fun map(t: Long): Long? {
        if (t < start) return null
        var skipped = 0L
        for (g in gaps) {
            if (t < g.from) break
            if (t < g.to) return null
            skipped += g.to - g.from
        }
        return t - start - skipped
    }

    /** How long the recording is at [now], pauses left out. */
    @Synchronized
    fun length(now: Long): Long = (now - start - gaps.sumOf { g -> (minOf(now, g.to) - g.from).coerceAtLeast(0) }).coerceAtLeast(0)
}

/** Notices when more than a fifth of the camera's frames get lost, and asks for less work. */
class LoadGuard(fps: Int) {
    private val usual = 1_000_000_000L / fps
    private val times = ArrayDeque<Long>()

    /** `true` when work has to be shed; counting starts again after that. [everyNs]: time between frames of the camera, which may slow down in the dark. */
    fun frame(timestampNs: Long, everyNs: Long = usual): Boolean {
        if (times.isNotEmpty() && timestampNs - times.last() > 1_000_000_000) times.clear()
        times.addLast(timestampNs)
        if (times.size <= WINDOW) return false
        val took = timestampNs - times.first()
        times.removeFirst()
        if (took < WINDOW * 1.25 * everyNs) return false
        times.clear()
        return true
    }

    fun reset() = times.clear()

    private companion object {
        const val WINDOW = 45
    }
}
