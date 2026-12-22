package com.auri.camera.night

/**
 * Remembers whether this phone's GPU may run a network. GPUs and their drivers differ too much to assume it: each one
 * must first agree with the CPU and beat it. A changed driver, system or app asks again.
 *
 * Some drivers crash the whole app, which no `catch` sees. So every use is noted before it starts, and after
 * [MAX_UNFINISHED] uses in a row that never ended the GPU is left alone. One alone may just be the user closing the app.
 */
internal class GpuTrial(private val store: Store, private val fingerprint: String) {
    interface Store {
        fun get(): String?
        /** Must have reached the disk when it returns. */
        fun put(value: String)
    }

    enum class Verdict { UNKNOWN, FAST, EXACT, REJECTED }

    private var unfinished = 0
    var verdict = Verdict.UNKNOWN
        private set
    /** Milliseconds of the test run that led to the verdict. */
    var millis = 0f
        private set

    init {
        val parts = store.get()?.split('|', limit = 4)
        if (parts?.size == 4 && parts[3] == fingerprint) {
            verdict = Verdict.entries.find { it.name == parts[0] } ?: Verdict.UNKNOWN
            unfinished = parts[1].toIntOrNull() ?: 0
            millis = parts[2].toFloatOrNull() ?: 0f
        }
        if (unfinished >= MAX_UNFINISHED) verdict = Verdict.REJECTED
    }

    fun begin() {
        unfinished++
        save()
    }

    fun end() {
        unfinished = 0
        save()
    }

    fun decide(verdict: Verdict, millis: Float = 0f) {
        this.verdict = verdict
        this.millis = millis
        save()
    }

    private fun save() = store.put("${verdict.name}|$unfinished|$millis|$fingerprint")

    companion object {
        const val MAX_UNFINISHED = 2
    }
}
