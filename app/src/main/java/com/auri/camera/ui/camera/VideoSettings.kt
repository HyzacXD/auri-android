package com.auri.camera.ui.camera

import android.content.SharedPreferences
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.aperture.ApertureEngine
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.video.VideoDenoise
import com.auri.camera.video.VideoParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What the video mode is set to. [apply] tells the camera. */
class VideoSettings(private val prefs: SharedPreferences, private val apply: (VideoParams) -> Unit) {
    private val _params = MutableStateFlow(load())
    val params: StateFlow<VideoParams> = _params.asStateFlow()

    fun set(p: VideoParams) {
        val old = _params.value
        if (p == old) return
        _params.value = p
        if (old.aperture.enabled && !p.aperture.enabled) ApertureEngine.shared.resetLiveCaches()
        prefs.edit().putString(KEY, json.encodeToString(p)).apply()
        use()
    }

    /** Also when the mode begins: another screen may have used the camera. */
    fun use() {
        val p = _params.value
        apply(p)
        if (p.aperture.enabled) ApertureDepthEstimator.shared.preload()
    }

    private fun load(): VideoParams = try {
        prefs.getString(KEY, null)?.let { json.decodeFromString<VideoParams>(it) }
            ?: prefs.getString(FIRST_KEY, null)?.let(::fromFirst) ?: VideoParams()
    } catch (_: IllegalArgumentException) {
        VideoParams() // written by another version
    }

    companion object {
        private const val KEY = "video_v3"
        private const val FIRST_KEY = "video_v1"
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        @Serializable
        private class First(val portrait: Boolean = false, val bokeh: Boolean = true, val fStop: Double = 2.8)

        /** 1.2.0-beta3 had one switch for the whole portrait, with values that did something while it was off, and noise reduction on by itself. */
        internal fun fromFirst(text: String): VideoParams {
            val first = json.decodeFromString<First>(text)
            val p = json.decodeFromString<VideoParams>(text).copy(denoise = VideoDenoise.OFF, aperture = ApertureParams(enabled = first.portrait && first.bokeh, fStop = first.fStop))
            return if (first.portrait) p else p.withoutGrades()
        }
    }
}
