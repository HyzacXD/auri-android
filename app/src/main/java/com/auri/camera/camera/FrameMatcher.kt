package com.auri.camera.camera

/**
 * Brings the parts of each photo together. Camera2 delivers metadata, JPEG and RAW separately and in any order; only the
 * sensor timestamp connects them. Safe from any thread.
 */
class FrameMatcher<K : Any, M : Any, J : Any, R : Any>(private val onComplete: (K, M, J?, R?) -> Unit, private val drop: (R) -> Unit = {}) {
    private inner class Slot(val key: K, val wantsJpeg: Boolean, val wantsRaw: Boolean) {
        var meta: M? = null
        var jpeg: J? = null
        var raw: R? = null
        val complete get() = meta != null && (!wantsJpeg || jpeg != null) && (!wantsRaw || raw != null)
    }

    private val slots = HashMap<Long, Slot>()

    /** Pictures whose exposure was not announced yet. */
    private val early = LinkedHashMap<Long, Pair<J?, R?>>()

    fun started(timestamp: Long, key: K, wantsJpeg: Boolean, wantsRaw: Boolean) = update(timestamp) {
        val s = Slot(key, wantsJpeg, wantsRaw)
        early.remove(timestamp)?.let { (j, r) ->
            s.jpeg = j
            s.raw = r
        }
        slots[timestamp] = s
    }

    fun meta(timestamp: Long, value: M) = update(timestamp) { slots[timestamp]?.meta = value }

    fun jpeg(timestamp: Long, value: J) = update(timestamp) {
        val s = slots[timestamp]
        if (s != null) s.jpeg = value else stash(timestamp, value, early[timestamp]?.second)
    }

    fun raw(timestamp: Long, value: R) = update(timestamp) {
        val s = slots[timestamp]
        if (s != null) s.raw = value else stash(timestamp, early[timestamp]?.first, value)
    }

    private fun stash(timestamp: Long, j: J?, r: R?) {
        early[timestamp] = j to r
        if (early.size > 4) early.remove(early.keys.first())?.second?.let(drop)
    }

    /** Forgets a photo that failed or was given up; late parts are then dropped. */
    @Synchronized
    fun forget(key: K) {
        slots.entries.filter { it.value.key == key }.forEach { (t, s) ->
            slots.remove(t)
            s.raw?.let(drop)
        }
    }

    @Synchronized
    fun clear() {
        slots.values.forEach { it.raw?.let(drop) }
        early.values.forEach { it.second?.let(drop) }
        slots.clear()
        early.clear()
    }

    private inline fun update(timestamp: Long, block: () -> Unit) {
        val done = synchronized(this) {
            block()
            slots[timestamp]?.takeIf { it.complete }?.also { slots.remove(timestamp) }
        }
        if (done != null) onComplete(done.key, done.meta!!, done.jpeg, done.raw)
    }
}
