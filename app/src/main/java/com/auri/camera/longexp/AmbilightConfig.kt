package com.auri.camera.longexp

import com.auri.camera.model.LongExposureMode
import kotlin.math.max

/** One scene of the base camera app's `ambilight_parameter.xml`. */
data class AmbilightConfig(
    /** Share of full brightness by which a pixel must differ to count as moving. */
    val motionThreshold: Float,
    val maxWidth: Int,
    val maxHeight: Int,
    val blockSize: Int,
    val temporalBlur: Boolean,
    val livePreview: Boolean,
    val gainR: Float,
    val gainG: Float,
    val gainB: Float
) {
    companion object {
        /** Scene of a mode. Starry Sky has none of its own and uses that of Star Trails. */
        fun of(mode: LongExposureMode, scenes: Map<Int, AmbilightConfig>): AmbilightConfig {
            val scene = if (mode == LongExposureMode.STARRY_SKY) LongExposureMode.STAR_TRAILS else mode
            return scenes[scene.rawValue] ?: default(scene)
        }

        private fun default(mode: LongExposureMode) = when (mode) {
            LongExposureMode.NEON_TRAILS -> AmbilightConfig(0.1f, 2006, 1504, 32, false, true, 1.2f, 1.1f, 0.9f)
            LongExposureMode.SILKY_WATER -> AmbilightConfig(0.1f, 3008, 2256, 32, true, true, 1.1f, 1.1f, 0.9f)
            LongExposureMode.MOVING_CROWD -> AmbilightConfig(0.1f, 2006, 1504, 64, false, false, 1.2f, 1.1f, 0.9f)
            else -> AmbilightConfig(0.1f, 4012, 3008, 32, false, false, 1.2f, 1.1f, 0.9f)
        }

        private val SCENE = Regex("""<sceneMode\s+sceneMode\s*=\s*"?\s*(\d+)\s*"?\s*>(.*?)</sceneMode>""", RegexOption.DOT_MATCHES_ALL)
        private val VALUE = Regex("""<pp_param_(\d+)>\s*([^<]*?)[fF]?\s*</""")

        /** The original file is not valid XML (`sceneMode = 0` without quotes), so it is read with patterns. */
        fun parse(text: String): Map<Int, AmbilightConfig> = SCENE.findAll(text).associate { scene ->
            val v = VALUE.findAll(scene.groupValues[2]).mapNotNull { m ->
                m.groupValues[2].toFloatOrNull()?.let { m.groupValues[1].toInt() to it }
            }.toMap()
            scene.groupValues[1].toInt() to AmbilightConfig(
                v[0] ?: 0.1f, (v[1] ?: 2006f).toInt(), (v[2] ?: 1504f).toInt(), max(16, (v[3] ?: 32f).toInt()),
                (v[4] ?: 0f) >= 1f, (v[5] ?: 0f) >= 1f, v[6] ?: 1.2f, v[7] ?: 1.1f, v[8] ?: 0.9f
            )
        }
    }
}

/** Decides which viewfinder frames an exposure uses: ten a second, and a new preview about three times a second. */
class LongExposurePacer {
    private var lastFrame = Double.NEGATIVE_INFINITY
    private var lastPreview = Double.NEGATIVE_INFINITY

    enum class Step { SKIP, ADD, ADD_AND_PREVIEW }

    fun next(seconds: Double): Step {
        if (seconds - lastFrame < FRAME_INTERVAL) return Step.SKIP
        lastFrame = seconds
        if (seconds - lastPreview < PREVIEW_INTERVAL) return Step.ADD
        lastPreview = seconds
        return Step.ADD_AND_PREVIEW
    }

    companion object {
        const val FRAME_INTERVAL = 0.10
        const val PREVIEW_INTERVAL = 0.30
    }
}
