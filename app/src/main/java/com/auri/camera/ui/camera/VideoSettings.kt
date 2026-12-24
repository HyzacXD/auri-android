package com.auri.camera.ui.camera

import android.content.SharedPreferences
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.video.VideoParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What the video mode is set to. [apply] tells the camera. */
class VideoSettings(private val prefs: SharedPreferences, private val apply: (VideoParams) -> Unit) {
    private val _params = MutableStateFlow(load())
    val params: StateFlow<VideoParams> = _params.asStateFlow()

    fun set(p: VideoParams) {
        if (p == _params.value) return
        _params.value = p
        prefs.edit().putString(KEY, json.encodeToString(p)).apply()
        use()
    }

    /** Also when the mode begins: another screen may have used the camera. */
    fun use() {
        val p = _params.value
        apply(p)
        if (p.portrait && p.bokeh) ApertureDepthEstimator.shared.preload()
    }

    private fun load(): VideoParams = try {
        prefs.getString(KEY, null)?.let { json.decodeFromString<VideoParams>(it) } ?: VideoParams()
    } catch (_: IllegalArgumentException) {
        VideoParams() // written by another version
    }

    private companion object {
        const val KEY = "video_v1"
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}
