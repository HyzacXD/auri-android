package com.auri.camera.camera

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** What the reticle shows. */
data class FocusUi(
    val isLocked: Boolean = false, val isTapActive: Boolean = false, val isAdjusting: Boolean = false, val isSettled: Boolean = false
)

/**
 * Tap to focus and AE/AF lock with the timing of `CameraEngine.swift`. [scope] must be single-threaded; every method is
 * called on it. The clock is that of [scope], so tests need no camera.
 */
class FocusController(
    private val scope: CoroutineScope,
    /** Changes the focus part of the running controls. */
    private val update: ((Controls) -> Controls) -> Unit,
    /** Starts a new scan at the current point and returns the number of the frame that carried the trigger. */
    private val trigger: suspend () -> Long,
    /** Degrees the phone has turned since the last call with `true`. */
    private val turned: (Boolean) -> Double,
    private val feedback: CaptureFeedback
) {
    private val _ui = MutableStateFlow(FocusUi())
    val ui: StateFlow<FocusUi> = _ui.asStateFlow()

    var hasAutoFocus = true
    private var job: Job? = null
    private var triggerFrame = Long.MAX_VALUE
    private var focused: CompletableDeferred<Unit>? = null
    private var metered: CompletableDeferred<Unit>? = null

    /** `CONTROL_AF_STATE` and `CONTROL_AE_STATE` of each viewfinder frame. */
    fun onState(frame: Long, af: Int?, ae: Int?) {
        if (frame <= triggerFrame) return
        if (af == FOCUSED_LOCKED || af == NOT_FOCUSED_LOCKED) focused?.complete(Unit)
        if (ae == null || ae == AE_CONVERGED || ae == AE_LOCKED || ae == AE_FLASH_REQUIRED) metered?.complete(Unit)
    }

    fun tap(point: Pair<Float, Float>) = start(point, lock = false)
    fun lock(point: Pair<Float, Float>) = start(point, lock = true)

    private fun start(point: Pair<Float, Float>, lock: Boolean) {
        job?.cancel()
        _ui.value = FocusUi(isLocked = lock, isTapActive = true, isAdjusting = true)
        triggerFrame = Long.MAX_VALUE
        val focus = CompletableDeferred<Unit>().also { focused = it }
        val meter = CompletableDeferred<Unit>().also { metered = it }
        update { it.copy(focus = Focus.Single, point = point, pointFocusOnly = false, aeLock = false) }
        job = scope.launch {
            val began = try {
                trigger()
            } catch (_: IOException) {
                return@launch resume()
            }
            triggerFrame = began
            // A lens without autofocus never reports a scan
            if (hasAutoFocus) withTimeoutOrNull(if (lock) LOCK_LIMIT else TAP_LIMIT) { focus.await() } else delay(FIXED_FOCUS_WAIT)
            withTimeoutOrNull(METER_LIMIT) { meter.await() }
            // The exposure stays as metered at this point, like the one-shot metering on iOS
            update { it.copy(aeLock = true) }
            _ui.value = _ui.value.copy(isAdjusting = false, isSettled = true)
            if (lock) feedback.haptic(Haptic.HEAVY)
            feedback.focusLocked()
            if (lock) return@launch
            delay(GRACE)
            turned(true)
            // Android does not report a changed scene; turning away from the subject is the closest sign of it
            while (turned(false) < TURN_LIMIT) delay(TURN_CHECK)
            resume()
        }
    }

    /** Back to continuous focus and metering of the whole picture. */
    fun resume() {
        val old = job
        clear()
        update { it.copy(focus = Focus.Continuous, point = null, pointFocusOnly = false, aeLock = false) }
        old?.cancel()
    }

    /** Forgets everything because the camera changed. */
    fun clear() {
        job?.cancel()
        job = null
        triggerFrame = Long.MAX_VALUE
        focused = null
        metered = null
        _ui.value = FocusUi()
    }

    companion object {
        private const val FOCUSED_LOCKED = 4
        private const val NOT_FOCUSED_LOCKED = 5
        private const val AE_CONVERGED = 2
        private const val AE_LOCKED = 3
        private const val AE_FLASH_REQUIRED = 4
        private const val TAP_LIMIT = 2_500L
        private const val LOCK_LIMIT = 2_000L
        private const val FIXED_FOCUS_WAIT = 550L
        private const val METER_LIMIT = 800L
        const val GRACE = 1_000L
        const val TURN_LIMIT = 15.0
        private const val TURN_CHECK = 100L
    }
}
