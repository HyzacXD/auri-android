package com.auri.camera.camera

/**
 * Counts photos on their way and decides whether another one may start: singles may overlap, special captures are
 * exclusive, and the queue is limited both in length and in bytes. Safe from any thread.
 */
class CaptureGate(private val maxBytes: Long, private val onChange: (Int) -> Unit = {}) {
    private var singles = 0
    private var exclusive = false
    private var jobs = 0
    private var bytes = 0L

    val inFlightSingles: Int @Synchronized get() = singles
    val isExclusive: Boolean @Synchronized get() = exclusive

    /** Photos being taken, waiting or being processed. */
    val pending: Int @Synchronized get() = singles + jobs + if (exclusive) 1 else 0
    val pendingBytes: Long @Synchronized get() = bytes

    @Synchronized
    fun tryExclusive(): Boolean {
        if (exclusive) return false
        exclusive = true
        return true
    }

    @Synchronized
    fun endExclusive() {
        exclusive = false
    }

    /** [size]: the bytes the capture will keep until it is processed. */
    @Synchronized
    fun hasRoom(wantsRaw: Boolean, size: Long): Boolean = pending < depth(wantsRaw) && (bytes == 0L || bytes + size <= maxBytes)

    /** The largest of [frames] raw frames that still fit, at least one. */
    @Synchronized
    fun framesThatFit(frames: Int, frameSize: Long): Int = ((maxBytes - bytes) / maxOf(1, frameSize)).coerceIn(1, maxOf(1, frames).toLong()).toInt()

    fun beginSingle(size: Long) = change { singles++; bytes += size }
    fun endSingle(size: Long) = change { singles = maxOf(0, singles - 1); bytes = maxOf(0, bytes - size) }
    fun jobQueued(size: Long) = change { jobs++; bytes += size }
    fun jobDone(size: Long) = change { jobs = maxOf(0, jobs - 1); bytes = maxOf(0, bytes - size) }

    private inline fun change(block: () -> Unit) = onChange(synchronized(this) {
        block()
        singles + jobs
    })

    companion object {
        fun depth(wantsRaw: Boolean) = if (wantsRaw) 8 else 14
    }
}
