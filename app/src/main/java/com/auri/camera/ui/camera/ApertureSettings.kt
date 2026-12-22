package com.auri.camera.ui.camera

import android.content.SharedPreferences
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.aperture.ApertureEngine
import com.auri.camera.aperture.ApertureParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The simulated aperture of the camera screen (`ApertureSettings`). The tapped point is never stored. */
class ApertureSettings(private val prefs: SharedPreferences) {
    private val _params = MutableStateFlow(load())
    val params: StateFlow<ApertureParams> = _params.asStateFlow()
    val depthState: StateFlow<ApertureDepthEstimator.State> get() = ApertureDepthEstimator.shared.states

    init {
        if (_params.value.enabled) ApertureDepthEstimator.shared.preload()
    }

    fun set(p: ApertureParams) {
        val old = _params.value
        if (p == old) return
        _params.value = p
        val stored = p.copy(focusX = null, focusY = null)
        if (stored != old.copy(focusX = null, focusY = null)) prefs.edit().putString(KEY, json.encodeToString(stored)).apply()
        if (p.enabled && !old.enabled) ApertureDepthEstimator.shared.preload()
        if (!p.enabled && old.enabled) ApertureEngine.shared.resetLiveCaches()
    }

    /** 0..1 in the viewfinder. */
    fun setFocus(x: Float, y: Float) = set(_params.value.copy(focusX = x.toDouble().coerceIn(0.0, 1.0), focusY = y.toDouble().coerceIn(0.0, 1.0)))

    fun clearFocus() = set(_params.value.copy(focusX = null, focusY = null))

    private fun load(): ApertureParams = try {
        prefs.getString(KEY, null)?.let { json.decodeFromString<ApertureParams>(it) } ?: ApertureParams()
    } catch (_: SerializationException) {
        ApertureParams() // written by another version
    } catch (_: IllegalArgumentException) {
        ApertureParams()
    }

    private companion object {
        const val KEY = "aperture_sim_v1"
        val json = Json { ignoreUnknownKeys = true }
    }
}
