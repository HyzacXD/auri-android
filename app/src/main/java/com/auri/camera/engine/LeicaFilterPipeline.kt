package com.auri.camera.engine

import com.auri.camera.model.FilterEntry

/**
 * Complete `leica.apk` processing pipeline routing for all built-in filters in `catalog.json`
 * (plus user `.cube` imports), ported verbatim from `LeicaFilterPipeline` in `ImagePipeline.swift`.
 */
sealed class LeicaFilterPipeline {
    data object Original : LeicaFilterPipeline()
    data object M9Legendary : LeicaFilterPipeline()
    data object M9Vibrant : LeicaFilterPipeline()
    data object M3Monopan : LeicaFilterPipeline()
    data object LeicaAuthentic : LeicaFilterPipeline()
    data object LeicaVibrant : LeicaFilterPipeline()
    data object LeicaM9CCD : LeicaFilterPipeline()
    data class LeicaColorV3(val mode: Int) : LeicaFilterPipeline()
    /** `l_cls`, `l_cnt`, `l_chr`, `l_etn`, `l_brs`, `l_tel` -> Cube + LeicaParams(M9, 0.18/0.35). */
    data object LeicaColorM9Bin : LeicaFilterPipeline()
    /** `cv_bixi_common`/`night` -> Cube + LeicaDaylight(0.45) + LeicaParams(M9, 0.25/0.55) + IpeAe(0.22). */
    data object LeicaCvBixi : LeicaFilterPipeline()
    /** `leica_sepia`, `leica_blue`, `leica_90_soft` -> Cube or preset fallback (no bin). */
    data object LeicaPreset : LeicaFilterPipeline()
    /** `l_ia`, `bw_nat`, `bw_hc`, `eff_tbw`, `norm_classic_mono`, `norm_h400`, `pstyle_bw` -> Cube + Madrid. */
    data object MonochromeCube : LeicaFilterPipeline()
    /** `xpan_mono`, `xpan_trix400` -> XPanCube + M3Mono.convert. */
    data object XPanMono : LeicaFilterPipeline()
    /** 23 `cl_*` -> CLU1 tetrahedral + ToneMath.film (no M10-R bin, no doubled Madrid vignette). */
    data object CameraLookCLU1 : LeicaFilterPipeline()
    /** Portrait -> Cube + person mask + Madrid (no M9 bin). */
    data object PortraitLeica : LeicaFilterPipeline()
    /** AI Scenes -> Cube + LeicaParams(M9, mappedScene, 0.18/0.35) + Madrid. */
    data class AiSceneLeica(val scene: String) : LeicaFilterPipeline()
    /** Film, Cinematic, Lighting, Standard, XPan color -> Cube + Madrid (no LeicaParams bin). */
    data object CubeMadrid : LeicaFilterPipeline()
    /** Imported `.cube` -> pure user 3D LUT without unrequested shading. */
    data object CustomUserCube : LeicaFilterPipeline()
    data object LogProfile : LeicaFilterPipeline()
    data object HdrToneIpe : LeicaFilterPipeline()
    data object ProPaletteDetent : LeicaFilterPipeline()

    val badge: String?
        get() = when (this) {
            Original -> null
            M9Legendary, M9Vibrant, LeicaM9CCD -> "M9"
            M3Monopan, XPanMono -> "M3"
            LeicaAuthentic, LeicaVibrant, LeicaColorM9Bin, LeicaCvBixi, LeicaPreset -> "LEICA"
            MonochromeCube -> "MONO"
            is LeicaColorV3 -> "V3"
            CameraLookCLU1 -> "LOOK"
            PortraitLeica -> "PORTRAIT"
            is AiSceneLeica -> "SCENE"
            CubeMadrid -> null
            CustomUserCube -> "CUBE"
            LogProfile -> "LOG"
            HdrToneIpe -> "HDR"
            ProPaletteDetent -> "PRO"
        }

    val shortDescription: String
        get() = when (this) {
            Original -> "Natural camera output"
            M9Legendary -> "Legendary M9 colors"
            M9Vibrant -> "Vivid M9 punch"
            M3Monopan -> "Classic silver-halide B&W"
            LeicaAuthentic -> "Deep Leica contrast"
            LeicaVibrant -> "Bright, vivid Leica color"
            LeicaM9CCD -> "Classic M9 CCD tones"
            is LeicaColorV3 -> "Adaptive Leica color"
            LeicaColorM9Bin -> "Signature Leica look"
            LeicaCvBixi -> "Classic Leica daylight"
            LeicaPreset -> "Classic Leica preset"
            MonochromeCube -> "Pure monochrome tones"
            XPanMono -> "Dramatic panoramic B&W"
            CameraLookCLU1 -> "Classic camera color"
            PortraitLeica -> "Soft portrait tones"
            is AiSceneLeica -> "Scene-tuned color"
            CubeMadrid -> "Classic color grade"
            CustomUserCube -> "Custom .cube LUT"
            LogProfile -> "Clean log conversion"
            HdrToneIpe -> "Expanded dynamic range"
            ProPaletteDetent -> "Subtle tonal preset"
        }

    companion object {
        private val MONO_CUBE_KEYS: Set<String> = setOf(
            "l_ia",
            "bw_nat",
            "bw_hc",
            "eff_tbw",
            "norm_classic_mono",
            "norm_h400",
            "pstyle_bw"
        )

        private val LEICA_COLOR_M9_BIN_KEYS: Set<String> = setOf(
            "l_cls",
            "l_cnt",
            "l_chr",
            "l_etn",
            "l_brs",
            "l_tel"
        )

        private val LEICA_CV_BIXI_KEYS: Set<String> = setOf(
            "cv_bixi_common",
            "cv_bixi_night"
        )

        private val LEICA_PRESET_KEYS: Set<String> = setOf(
            "leica_sepia",
            "leica_blue",
            "leica_90_soft"
        )

        /**
         * Maps every filter in `catalog.json` (plus custom `.cube`) strictly per `ImagePipeline.swift`.
         */
        fun resolve(entry: FilterEntry, @Suppress("UNUSED_PARAMETER") isLowLight: Boolean = false): LeicaFilterPipeline {
            val key = entry.key
            if (key == "original" || entry.preset == "original") return Original
            if (entry.customPath != null) return CustomUserCube
            if (entry.aiMode == LeicaApkEngine.MODE_M9_LEGENDARY) return M9Legendary
            if (entry.aiMode == LeicaApkEngine.MODE_M9_VIBRANT) return M9Vibrant
            if (entry.aiMode == LeicaApkEngine.MODE_M3_MONOPAN) return M3Monopan
            if (key == "leica_authentic" || entry.preset == "leica_authentic") return LeicaAuthentic
            if (key == "leica_vibrant" || entry.preset == "leica_vibrant") return LeicaVibrant
            if (key == "leica_m9" || entry.preset == "leica_m9" || key.startsWith("m9_ccd_")) return LeicaM9CCD
            if (key.startsWith("lv3_")) {
                val num = key.removePrefix("lv3_").toIntOrNull()
                if (num != null && num in 1..5) {
                    return LeicaColorV3(num - 1)
                }
            }
            if (key.startsWith("cl_")) return CameraLookCLU1

            // XPan monochrome -> XPanCube + M3Mono.convert
            if (key == "xpan_mono" || key == "xpan_trix400" || entry.xpan?.m == true) {
                return XPanMono
            }

            // Pure B&W LUTs -> Cube + Madrid only (never apply color m3.bin LUT after a mono cube)
            if (MONO_CUBE_KEYS.contains(key)) {
                return MonochromeCube
            }

            // Leica l_* color display LUTs -> Cube + LeicaParams(M9, 0.18/0.35)
            if (LEICA_COLOR_M9_BIN_KEYS.contains(key)) {
                return LeicaColorM9Bin
            }

            // Leica CV-Bixi -> Cube + LeicaDaylight(0.45) + LeicaParams(M9, 0.25/0.55) + IpeAe(0.22)
            if (LEICA_CV_BIXI_KEYS.contains(key)) {
                return LeicaCvBixi
            }

            // Leica standalone optical presets (no .bin shading)
            if (LEICA_PRESET_KEYS.contains(key)) {
                return LeicaPreset
            }

            // Log & Pro technical profiles
            if (key.startsWith("log_")) return LogProfile
            if (key == "hdr_tone") return HdrToneIpe
            if (key.startsWith("n_tone_") ||
                key.startsWith("n_vib_") ||
                key.startsWith("n_temp_") ||
                key.startsWith("n_tune_")
            ) {
                return ProPaletteDetent
            }

            // Portrait (Cube + person mask + Madrid — no M9 bin)
            if (entry.cat == "Portrait" ||
                key.startsWith("pstyle_") ||
                key.startsWith("pstar_") ||
                key.startsWith("mk_") ||
                key.startsWith("lt2_")
            ) {
                return PortraitLeica
            }

            // AI Scenes -> exact 5-class mapping inside leica_filter_param_m9_snapshot.bin
            if (entry.cat == "AI Scenes" || key.startsWith("scene_")) {
                val mappedScene = when (key) {
                    "scene_green_plants" -> "plants"
                    "scene_food" -> "food"
                    "scene_sunrise_sunset" -> "sunrise_sunset"
                    "scene_night" -> "night"
                    // Exact verbatim spelling in leica_filter_param_m9_snapshot.bin
                    "scene_human" -> "protrait"
                    else -> "common"
                }
                return AiSceneLeica(mappedScene)
            }

            // Film, Cinematic, Lighting, Standard, XPan color -> Cube + Madrid only
            return CubeMadrid
        }
    }
}
