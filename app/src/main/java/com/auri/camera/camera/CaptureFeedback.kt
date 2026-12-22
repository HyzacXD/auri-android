package com.auri.camera.camera

enum class Haptic { LIGHT, MEDIUM, HEAVY }

/** Sounds and vibrations of the camera (`AudioHapticsEngine`), implemented by the audio lane. Any thread. */
interface CaptureFeedback {
    fun shutter(isCurtain: Boolean, isX2D: Boolean) = Unit
    fun focusLocked() = Unit
    fun tick() = Unit
    fun lensShutter(closing: Boolean) = Unit
    fun haptic(strength: Haptic) = Unit

    object None : CaptureFeedback
}
