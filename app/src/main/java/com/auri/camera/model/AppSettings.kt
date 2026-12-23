package com.auri.camera.model

import com.auri.camera.update.UpdateChannel
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persisted application preferences backed by [SharedPreferences] and exposed as [StateFlow]s.
 *
 * Preserves every persisted key, raw value, default, and versioned key migration from iOS
 * `AppModels.swift` (`AppSettings`).
 */
class AppSettings(
    private val prefs: SharedPreferences
) {
    private val _hasCompletedIntro: MutableStateFlow<Boolean>
    val hasCompletedIntro: StateFlow<Boolean> get() = _hasCompletedIntro.asStateFlow()

    /** The hands-on tour that follows the intro. */
    private val _hasCompletedTour: MutableStateFlow<Boolean>
    val hasCompletedTour: StateFlow<Boolean> get() = _hasCompletedTour.asStateFlow()

    private val _checkForUpdates: MutableStateFlow<Boolean>
    val checkForUpdates: StateFlow<Boolean> get() = _checkForUpdates.asStateFlow()

    private val _updateChannel: MutableStateFlow<UpdateChannel>
    val updateChannel: StateFlow<UpdateChannel> get() = _updateChannel.asStateFlow()

    /** Whether the user was told that Auri goes online for updates; nothing is asked before. */
    private val _updateNoticeSeen: MutableStateFlow<Boolean>
    val updateNoticeSeen: StateFlow<Boolean> get() = _updateNoticeSeen.asStateFlow()

    /** Off: Night AI and depth run on the GPU or the processor. */
    private val _useNpu: MutableStateFlow<Boolean>
    val useNpu: StateFlow<Boolean> get() = _useNpu.asStateFlow()

    private val _body: MutableStateFlow<CaptureBody>
    val body: StateFlow<CaptureBody> get() = _body.asStateFlow()

    private val _lastPhotoBody: MutableStateFlow<CaptureBody>
    val lastPhotoBody: StateFlow<CaptureBody> get() = _lastPhotoBody.asStateFlow()

    private val _filterKey: MutableStateFlow<String>
    val filterKey: StateFlow<String> get() = _filterKey.asStateFlow()

    private val _filterStrength: MutableStateFlow<Double>
    val filterStrength: StateFlow<Double> get() = _filterStrength.asStateFlow()

    private val _leicaStyle: MutableStateFlow<LeicaGlobalStyle>
    val leicaStyle: StateFlow<LeicaGlobalStyle> get() = _leicaStyle.asStateFlow()

    private val _authenticLighting: MutableStateFlow<Boolean>
    val authenticLighting: StateFlow<Boolean> get() = _authenticLighting.asStateFlow()

    private val _ultraHdr: MutableStateFlow<Boolean>
    val ultraHdr: StateFlow<Boolean> get() = _ultraHdr.asStateFlow()

    private val _pinnedFavorites: MutableStateFlow<List<String>>
    val pinnedFavorites: StateFlow<List<String>> get() = _pinnedFavorites.asStateFlow()

    private val _frameStyle: MutableStateFlow<FrameStyle>
    val frameStyle: StateFlow<FrameStyle> get() = _frameStyle.asStateFlow()

    private val _autoFrame: MutableStateFlow<Boolean>
    val autoFrame: StateFlow<Boolean> get() = _autoFrame.asStateFlow()

    private val _showLunaLogo: MutableStateFlow<Boolean>
    val showLunaLogo: StateFlow<Boolean> get() = _showLunaLogo.asStateFlow()

    private val _captureFX: MutableStateFlow<CaptureFXStyle>
    val captureFX: StateFlow<CaptureFXStyle> get() = _captureFX.asStateFlow()

    private val _shutterSound: MutableStateFlow<ShutterSoundOption>
    val shutterSound: StateFlow<ShutterSoundOption> get() = _shutterSound.asStateFlow()

    private val _lensSwitchFX: MutableStateFlow<LensSwitchFX>
    val lensSwitchFX: StateFlow<LensSwitchFX> get() = _lensSwitchFX.asStateFlow()

    private val _normalAlgo: MutableStateFlow<NormalAlgo>
    val normalAlgo: StateFlow<NormalAlgo> get() = _normalAlgo.asStateFlow()

    private val _nightSeconds: MutableStateFlow<Int>
    val nightSeconds: StateFlow<Int> get() = _nightSeconds.asStateFlow()

    private val _zeroShutterLag: MutableStateFlow<Boolean>
    val zeroShutterLag: StateFlow<Boolean> get() = _zeroShutterLag.asStateFlow()

    private val _nightAiDenoise: MutableStateFlow<Boolean>
    val nightAiDenoise: StateFlow<Boolean> get() = _nightAiDenoise.asStateFlow()

    private val _nightAiDenoiseAmount: MutableStateFlow<Double>
    val nightAiDenoiseAmount: StateFlow<Double> get() = _nightAiDenoiseAmount.asStateFlow()

    private val _longExpMode: MutableStateFlow<LongExposureMode>
    val longExpMode: StateFlow<LongExposureMode> get() = _longExpMode.asStateFlow()

    private val _longExpSeconds: MutableStateFlow<Int>
    val longExpSeconds: StateFlow<Int> get() = _longExpSeconds.asStateFlow()

    private val _showGrid: MutableStateFlow<Boolean>
    val showGrid: StateFlow<Boolean> get() = _showGrid.asStateFlow()

    private val _showLevel: MutableStateFlow<Boolean>
    val showLevel: StateFlow<Boolean> get() = _showLevel.asStateFlow()

    private val _saveRawDng: MutableStateFlow<Boolean>
    val saveRawDng: StateFlow<Boolean> get() = _saveRawDng.asStateFlow()

    private val _keepOriginal: MutableStateFlow<Boolean>
    val keepOriginal: StateFlow<Boolean> get() = _keepOriginal.asStateFlow()

    private val _soundEnabled: MutableStateFlow<Boolean>
    val soundEnabled: StateFlow<Boolean> get() = _soundEnabled.asStateFlow()

    private val _focusSoundEnabled: MutableStateFlow<Boolean>
    val focusSoundEnabled: StateFlow<Boolean> get() = _focusSoundEnabled.asStateFlow()

    private val _respectSilentSwitch: MutableStateFlow<Boolean>
    val respectSilentSwitch: StateFlow<Boolean> get() = _respectSilentSwitch.asStateFlow()

    private val _volumeShutter: MutableStateFlow<Boolean>
    val volumeShutter: StateFlow<Boolean> get() = _volumeShutter.asStateFlow()

    private val _customDeviceName: MutableStateFlow<String>
    val customDeviceName: StateFlow<String> get() = _customDeviceName.asStateFlow()

    private val _customSubtitle: MutableStateFlow<String>
    val customSubtitle: StateFlow<String> get() = _customSubtitle.asStateFlow()

    private val _masterLensLabel: MutableStateFlow<String>
    val masterLensLabel: StateFlow<String> get() = _masterLensLabel.asStateFlow()

    private val _saveToAuriLibrary: MutableStateFlow<Boolean>
    val saveToAuriLibrary: StateFlow<Boolean> get() = _saveToAuriLibrary.asStateFlow()

    private val _keepRawDngInAuriLibrary: MutableStateFlow<Boolean>
    val keepRawDngInAuriLibrary: StateFlow<Boolean> get() = _keepRawDngInAuriLibrary.asStateFlow()

    private val _auriLibraryCapGB: MutableStateFlow<Double>
    val auriLibraryCapGB: StateFlow<Double> get() = _auriLibraryCapGB.asStateFlow()

    init {
        _hasCompletedIntro = MutableStateFlow(prefs.getBoolean(KEY_INTRO_DONE, false))

        val initialBody = CaptureBody.fromRawValue(prefs.getString(KEY_CAM_BODY, null) ?: "x2d")
            ?: CaptureBody.PHOTO_43
        _body = MutableStateFlow(initialBody)

        val savedLastPhoto = CaptureBody.fromRawValue(prefs.getString(KEY_LAST_PHOTO_BODY, null) ?: "x2d")
            ?: CaptureBody.PHOTO_43
        val resolvedLastPhoto = if (savedLastPhoto.isXPan) {
            if (initialBody.isXPan) CaptureBody.PHOTO_43 else initialBody
        } else {
            savedLastPhoto
        }
        _lastPhotoBody = MutableStateFlow(resolvedLastPhoto)

        _filterKey = MutableStateFlow(prefs.getString(KEY_FILTER_KEY, null) ?: "original")
        _filterStrength = MutableStateFlow(readDouble(prefs, KEY_FILTER_STR, 1.0))
        _leicaStyle = MutableStateFlow(
            LeicaGlobalStyle.fromRawValue(prefs.getInt(KEY_LEICA_STYLE, 0)) ?: LeicaGlobalStyle.OFF
        )
        _authenticLighting = MutableStateFlow(prefs.getBoolean(KEY_AUTHENTIC_LIGHTING, false))
        _ultraHdr = MutableStateFlow(prefs.getBoolean(KEY_ULTRA_HDR, false))

        val savedFavs = readStringList(prefs, KEY_PINNED_TOP5)
        _pinnedFavorites = MutableStateFlow(
            if (savedFavs.isNotEmpty()) savedFavs.take(5) else defaultTop5Favorites
        )

        // Matches iOS: UserDefaults.integer(forKey: "frame_style") returns 0 (FrameStyle.none) when
        // absent, and falls back to .leicaClassicWhite only when an unrecognized rawValue was stored.
        val initialFrame = if (prefs.contains(KEY_FRAME_STYLE)) {
            FrameStyle.fromRawValue(prefs.getInt(KEY_FRAME_STYLE, 0)) ?: FrameStyle.LEICA_CLASSIC_WHITE
        } else {
            FrameStyle.NONE
        }
        _frameStyle = MutableStateFlow(initialFrame)

        _autoFrame = MutableStateFlow(prefs.getBoolean(KEY_AUTO_FRAME, false))

        // v2 key migration (default false; ignores legacy pre-v2 "show_luna_logo").
        // Unlike iOS (which had a typo writing to the old key), Android persists to KEY_SHOW_LUNA_LOGO_V2 consistently.
        _showLunaLogo = MutableStateFlow(prefs.getBoolean(KEY_SHOW_LUNA_LOGO_V2, false))

        val initialCaptureFx = if (prefs.contains(KEY_CAPTURE_FX_V3)) {
            CaptureFXStyle.fromRawValue(prefs.getInt(KEY_CAPTURE_FX_V3, CaptureFXStyle.CURTAIN.rawValue))
                ?: CaptureFXStyle.CURTAIN
        } else {
            CaptureFXStyle.CURTAIN
        }
        _captureFX = MutableStateFlow(initialCaptureFx)

        // Matches iOS: UserDefaults.integer(forKey: "shutter_snd") returns 0 (.cameraSim) when
        // absent, and falls back to .leicaMech when an invalid rawValue was stored.
        val initialShutterSound = if (prefs.contains(KEY_SHUTTER_SND)) {
            ShutterSoundOption.fromRawValue(prefs.getInt(KEY_SHUTTER_SND, 0)) ?: ShutterSoundOption.LEICA_MECH
        } else {
            ShutterSoundOption.CAMERA_SIM
        }
        _shutterSound = MutableStateFlow(initialShutterSound)

        _lensSwitchFX = MutableStateFlow(
            LensSwitchFX.fromRawValue(prefs.getInt(KEY_LENS_FX, 0)) ?: LensSwitchFX.ZOOM_BLUR
        )
        _normalAlgo = MutableStateFlow(
            NormalAlgo.fromRawValue(prefs.getInt(KEY_NORMAL_ALGO_V2, 0)) ?: NormalAlgo.HARDWARE_ISP
        )
        _nightSeconds = MutableStateFlow(
            if (prefs.contains(KEY_NIGHT_SECS)) prefs.getInt(KEY_NIGHT_SECS, 5) else 5
        )
        // Whoever saw the old intro is not sent through the tour
        _hasCompletedTour = MutableStateFlow(prefs.getBoolean(KEY_TOUR_DONE, prefs.getBoolean(KEY_INTRO_DONE, false)))
        _checkForUpdates = MutableStateFlow(prefs.getBoolean(KEY_CHECK_UPDATES, true))
        _updateChannel = MutableStateFlow(UpdateChannel.entries.firstOrNull { it.name == prefs.getString(KEY_UPDATE_CHANNEL, null) } ?: UpdateChannel.MAIN)
        _updateNoticeSeen = MutableStateFlow(prefs.getBoolean(KEY_UPDATE_NOTICE, false))
        _useNpu = MutableStateFlow(prefs.getBoolean(KEY_USE_NPU, true))
        _zeroShutterLag = MutableStateFlow(prefs.getBoolean(KEY_ZERO_SHUTTER_LAG, false))
        _nightAiDenoise = MutableStateFlow(prefs.getBoolean(KEY_NIGHT_AI_DENOISE, true))
        _nightAiDenoiseAmount = MutableStateFlow(readDouble(prefs, KEY_NIGHT_AI_DENOISE_AMT, 0.85))
        _longExpMode = MutableStateFlow(
            LongExposureMode.fromRawValue(prefs.getInt(KEY_LONG_EXP_MODE_V2, 0))
                ?: LongExposureMode.NEON_TRAILS
        )
        _longExpSeconds = MutableStateFlow(
            if (prefs.contains(KEY_LONG_EXP_SECS)) prefs.getInt(KEY_LONG_EXP_SECS, 0) else 0
        )
        _showGrid = MutableStateFlow(prefs.getBoolean(KEY_SHOW_GRID, true))
        _showLevel = MutableStateFlow(prefs.getBoolean(KEY_SHOW_LEVEL, true))
        _saveRawDng = MutableStateFlow(prefs.getBoolean(KEY_SAVE_RAW, false))
        _keepOriginal = MutableStateFlow(prefs.getBoolean(KEY_KEEP_ORIG, false))
        _soundEnabled = MutableStateFlow(prefs.getBoolean(KEY_SND_ON, true))
        _focusSoundEnabled = MutableStateFlow(prefs.getBoolean(KEY_FOCUS_SND_ON, true))
        _respectSilentSwitch = MutableStateFlow(prefs.getBoolean(KEY_RESPECT_SILENT, true))
        _volumeShutter = MutableStateFlow(prefs.getBoolean(KEY_VOL_SHUTTER, true))
        _customDeviceName = MutableStateFlow(prefs.getString(KEY_CUSTOM_DEV, null) ?: "")
        _customSubtitle = MutableStateFlow(prefs.getString(KEY_CUSTOM_SUB, null) ?: "")
        _masterLensLabel = MutableStateFlow(
            prefs.getString(KEY_MASTER_LENS, null) ?: "SUMMILUX-M 1:1.4/35 ASPH."
        )
        _saveToAuriLibrary = MutableStateFlow(prefs.getBoolean(LIBRARY_ENABLED_KEY, true))
        _keepRawDngInAuriLibrary = MutableStateFlow(prefs.getBoolean(LIBRARY_KEEP_DNG_KEY, false))
        _auriLibraryCapGB = MutableStateFlow(readDouble(prefs, LIBRARY_CAP_KEY, LIBRARY_DEFAULT_CAP_GB))
    }

    fun setHasCompletedIntro(value: Boolean) {
        _hasCompletedIntro.value = value
        prefs.edit().putBoolean(KEY_INTRO_DONE, value).apply()
    }

    fun setBody(value: CaptureBody) {
        _body.value = value
        prefs.edit().putString(KEY_CAM_BODY, value.rawValue).apply()
        if (!value.isXPan && _lastPhotoBody.value != value) {
            setLastPhotoBody(value)
        }
    }

    fun setLastPhotoBody(value: CaptureBody) {
        _lastPhotoBody.value = value
        prefs.edit().putString(KEY_LAST_PHOTO_BODY, value.rawValue).apply()
    }

    fun setFilterKey(value: String) {
        _filterKey.value = value
        prefs.edit().putString(KEY_FILTER_KEY, value).apply()
    }

    fun setFilterStrength(value: Double) {
        _filterStrength.value = value
        writeDouble(prefs, KEY_FILTER_STR, value)
    }

    fun setLeicaStyle(value: LeicaGlobalStyle) {
        _leicaStyle.value = value
        prefs.edit().putInt(KEY_LEICA_STYLE, value.rawValue).apply()
    }

    val light: LightMode get() = LightMode.of(_authenticLighting.value, _ultraHdr.value)

    fun setLight(value: LightMode) {
        _authenticLighting.value = value == LightMode.AUTHENTIC
        _ultraHdr.value = value == LightMode.ULTRA_HDR
        prefs.edit().putBoolean(KEY_AUTHENTIC_LIGHTING, _authenticLighting.value).putBoolean(KEY_ULTRA_HDR, _ultraHdr.value).apply()
    }

    fun setPinnedFavorites(value: List<String>) {
        _pinnedFavorites.value = value
        writeStringList(prefs, KEY_PINNED_TOP5, value)
    }

    fun setFrameStyle(value: FrameStyle) {
        _frameStyle.value = value
        prefs.edit().putInt(KEY_FRAME_STYLE, value.rawValue).apply()
    }

    fun setAutoFrame(value: Boolean) {
        _autoFrame.value = value
        prefs.edit().putBoolean(KEY_AUTO_FRAME, value).apply()
    }

    fun setShowLunaLogo(value: Boolean) {
        _showLunaLogo.value = value
        prefs.edit().putBoolean(KEY_SHOW_LUNA_LOGO_V2, value).apply()
    }

    fun setCaptureFX(value: CaptureFXStyle) {
        _captureFX.value = value
        prefs.edit().putInt(KEY_CAPTURE_FX_V3, value.rawValue).apply()
    }

    fun setShutterSound(value: ShutterSoundOption) {
        _shutterSound.value = value
        prefs.edit().putInt(KEY_SHUTTER_SND, value.rawValue).apply()
    }

    fun setLensSwitchFX(value: LensSwitchFX) {
        _lensSwitchFX.value = value
        prefs.edit().putInt(KEY_LENS_FX, value.rawValue).apply()
    }

    fun setNormalAlgo(value: NormalAlgo) {
        _normalAlgo.value = value
        prefs.edit().putInt(KEY_NORMAL_ALGO_V2, value.rawValue).apply()
    }

    fun setNightSeconds(value: Int) {
        _nightSeconds.value = value
        prefs.edit().putInt(KEY_NIGHT_SECS, value).apply()
    }

fun setHasCompletedTour(value: Boolean) {
        _hasCompletedTour.value = value
        prefs.edit().putBoolean(KEY_TOUR_DONE, value).apply()
    }

    fun setCheckForUpdates(value: Boolean) {
        _checkForUpdates.value = value
        prefs.edit().putBoolean(KEY_CHECK_UPDATES, value).apply()
    }

    fun setUpdateChannel(value: UpdateChannel) {
        _updateChannel.value = value
        prefs.edit().putString(KEY_UPDATE_CHANNEL, value.name).apply()
    }

    fun setUpdateNoticeSeen(value: Boolean) {
        _updateNoticeSeen.value = value
        prefs.edit().putBoolean(KEY_UPDATE_NOTICE, value).apply()
    }

    fun setUseNpu(value: Boolean) {
        _useNpu.value = value
        prefs.edit().putBoolean(KEY_USE_NPU, value).apply()
    }

    /** Every new version is announced at most once a day. Returns whether [versionCode] may be announced now, and notes it. */
    fun announce(versionCode: Int, now: Long = System.currentTimeMillis()): Boolean {
        val since = now - prefs.getLong(KEY_UPDATE_TOLD_AT, 0)
        if (prefs.getInt(KEY_UPDATE_TOLD, 0) == versionCode && since in 0 until 86_400_000L) return false
        prefs.edit().putInt(KEY_UPDATE_TOLD, versionCode).putLong(KEY_UPDATE_TOLD_AT, now).apply()
        return true
    }

    fun setZeroShutterLag(value: Boolean) {
        _zeroShutterLag.value = value
        prefs.edit().putBoolean(KEY_ZERO_SHUTTER_LAG, value).apply()
    }

    fun setNightAiDenoise(value: Boolean) {
        _nightAiDenoise.value = value
        prefs.edit().putBoolean(KEY_NIGHT_AI_DENOISE, value).apply()
    }

    fun setNightAiDenoiseAmount(value: Double) {
        _nightAiDenoiseAmount.value = value
        writeDouble(prefs, KEY_NIGHT_AI_DENOISE_AMT, value)
    }

    fun setLongExpMode(value: LongExposureMode) {
        _longExpMode.value = value
        prefs.edit().putInt(KEY_LONG_EXP_MODE_V2, value.rawValue).apply()
    }

    fun setLongExpSeconds(value: Int) {
        _longExpSeconds.value = value
        prefs.edit().putInt(KEY_LONG_EXP_SECS, value).apply()
    }

    fun setShowGrid(value: Boolean) {
        _showGrid.value = value
        prefs.edit().putBoolean(KEY_SHOW_GRID, value).apply()
    }

    fun setShowLevel(value: Boolean) {
        _showLevel.value = value
        prefs.edit().putBoolean(KEY_SHOW_LEVEL, value).apply()
    }

    fun setSaveRawDng(value: Boolean) {
        _saveRawDng.value = value
        prefs.edit().putBoolean(KEY_SAVE_RAW, value).apply()
    }

    fun setKeepOriginal(value: Boolean) {
        _keepOriginal.value = value
        prefs.edit().putBoolean(KEY_KEEP_ORIG, value).apply()
    }

    fun setSoundEnabled(value: Boolean) {
        _soundEnabled.value = value
        prefs.edit().putBoolean(KEY_SND_ON, value).apply()
    }

    fun setFocusSoundEnabled(value: Boolean) {
        _focusSoundEnabled.value = value
        prefs.edit().putBoolean(KEY_FOCUS_SND_ON, value).apply()
    }

    fun setRespectSilentSwitch(value: Boolean) {
        _respectSilentSwitch.value = value
        prefs.edit().putBoolean(KEY_RESPECT_SILENT, value).apply()
    }

    fun setVolumeShutter(value: Boolean) {
        _volumeShutter.value = value
        prefs.edit().putBoolean(KEY_VOL_SHUTTER, value).apply()
    }

    fun setCustomDeviceName(value: String) {
        _customDeviceName.value = value
        prefs.edit().putString(KEY_CUSTOM_DEV, value).apply()
    }

    fun setCustomSubtitle(value: String) {
        _customSubtitle.value = value
        prefs.edit().putString(KEY_CUSTOM_SUB, value).apply()
    }

    fun setMasterLensLabel(value: String) {
        _masterLensLabel.value = value
        prefs.edit().putString(KEY_MASTER_LENS, value).apply()
    }

    fun setSaveToAuriLibrary(value: Boolean) {
        _saveToAuriLibrary.value = value
        prefs.edit().putBoolean(LIBRARY_ENABLED_KEY, value).apply()
    }

    fun setKeepRawDngInAuriLibrary(value: Boolean) {
        _keepRawDngInAuriLibrary.value = value
        prefs.edit().putBoolean(LIBRARY_KEEP_DNG_KEY, value).apply()
    }

    fun setAuriLibraryCapGB(value: Double) {
        _auriLibraryCapGB.value = value
        writeDouble(prefs, LIBRARY_CAP_KEY, value)
    }

    fun cycleNightDuration() {
        val idx = nightDurationSteps.indexOf(_nightSeconds.value)
        val next = if (idx >= 0) nightDurationSteps[(idx + 1) % nightDurationSteps.size] else 5
        setNightSeconds(next)
    }

    fun cycleLongExpDuration() {
        val idx = longExpDurationSteps.indexOf(_longExpSeconds.value)
        val next = if (idx >= 0) longExpDurationSteps[(idx + 1) % longExpDurationSteps.size] else 0
        setLongExpSeconds(next)
    }

    fun cycleLongExpMode() {
        val next = (_longExpMode.value.rawValue + 1) % LongExposureMode.entries.size
        setLongExpMode(LongExposureMode.fromRawValue(next) ?: LongExposureMode.NEON_TRAILS)
    }

    fun isPinnedFavorite(key: String): Boolean = _pinnedFavorites.value.contains(key)

    /**
     * Toggles a look in the always-accessible Top 5 strip (LRU eviction keeps at most 5 favorites).
     */
    fun togglePinFavorite(key: String) {
        if (key == "original") return
        val updated = _pinnedFavorites.value.toMutableList()
        val idx = updated.indexOf(key)
        if (idx >= 0) {
            updated.removeAt(idx)
        } else {
            if (updated.size >= 5) {
                updated.removeAt(updated.lastIndex)
            }
            updated.add(0, key)
        }
        setPinnedFavorites(updated)
    }

    companion object {
        const val PREFS_NAME = "auri_settings"

        // Exact persisted keys from iOS AppModels.swift
        const val KEY_INTRO_DONE = "intro_done"
        const val KEY_TOUR_DONE = "tour_done"
        const val KEY_CHECK_UPDATES = "check_updates"
        const val KEY_UPDATE_CHANNEL = "update_channel"
        const val KEY_UPDATE_NOTICE = "update_notice"
        const val KEY_UPDATE_TOLD = "update_told"
        const val KEY_UPDATE_TOLD_AT = "update_told_at"
        const val KEY_USE_NPU = "use_npu"
        const val KEY_CAM_BODY = "cam_body"
        const val KEY_LAST_PHOTO_BODY = "last_photo_body"
        const val KEY_FILTER_KEY = "filter_key"
        const val KEY_FILTER_STR = "filter_str"
        const val KEY_LEICA_STYLE = "leica_style"
        const val KEY_AUTHENTIC_LIGHTING = "authentic_lighting"
        const val KEY_ULTRA_HDR = "ultra_hdr"
        const val KEY_PINNED_TOP5 = "pinned_top5_v15"
        const val KEY_FRAME_STYLE = "frame_style"
        const val KEY_AUTO_FRAME = "auto_frame"
        const val KEY_SHOW_LUNA_LOGO_LEGACY = "show_luna_logo"
        const val KEY_SHOW_LUNA_LOGO_V2 = "show_luna_logo_v2"
        const val KEY_CAPTURE_FX_V3 = "capture_fx_v3"
        const val KEY_SHUTTER_SND = "shutter_snd"
        const val KEY_LENS_FX = "lens_fx"
        const val KEY_NORMAL_ALGO_V2 = "normal_algo_v2"
        const val KEY_NIGHT_SECS = "night_secs"
        const val KEY_ZERO_SHUTTER_LAG = "zero_shutter_lag"
        const val KEY_NIGHT_AI_DENOISE = "night_ai_denoise"
        const val KEY_NIGHT_AI_DENOISE_AMT = "night_ai_denoise_amt"
        const val KEY_LONG_EXP_MODE_V2 = "long_exp_mode_v2"
        const val KEY_LONG_EXP_SECS = "long_exp_secs"
        const val KEY_SHOW_GRID = "show_grid"
        const val KEY_SHOW_LEVEL = "show_level"
        const val KEY_SAVE_RAW = "save_raw"
        const val KEY_KEEP_ORIG = "keep_orig"
        const val KEY_SND_ON = "snd_on"
        const val KEY_FOCUS_SND_ON = "focus_snd_on"
        const val KEY_RESPECT_SILENT = "respect_silent"
        const val KEY_VOL_SHUTTER = "vol_shutter"
        const val KEY_CUSTOM_DEV = "custom_dev"
        const val KEY_CUSTOM_SUB = "custom_sub"
        const val KEY_MASTER_LENS = "master_lens"

        const val LIBRARY_ENABLED_KEY = "auri_library_on"
        const val LIBRARY_KEEP_DNG_KEY = "auri_library_dng"
        const val LIBRARY_CAP_KEY = "auri_library_cap_gb"
        const val LIBRARY_DEFAULT_CAP_GB = 3.0

        val libraryCapSteps: List<Double> = listOf(1.0, 3.0, 5.0, 10.0, 0.0) // 0 = unlimited
        val nightDurationSteps: List<Int> = listOf(3, 5, 8, 10)
        val longExpDurationSteps: List<Int> = listOf(0, 2, 4, 8, 15, 30) // 0 = BULB

        val defaultTop5Favorites: List<String> = listOf(
            "leica_m9_neural",
            "leica_authentic",
            "leica_m3_monopan",
            "cl_kodak_5207",
            "cl_fuji_nc"
        )

        @Volatile
        private var instance: AppSettings? = null

        /** Initializes [shared] with application [SharedPreferences]. Called by `AuriApplication`. */
        fun init(context: Context) {
            if (instance != null) return
            synchronized(this) {
                if (instance == null) {
                    val prefs = context.applicationContext.getSharedPreferences(
                        PREFS_NAME,
                        Context.MODE_PRIVATE
                    )
                    instance = AppSettings(prefs)
                }
            }
        }

        val shared: AppSettings
            get() = instance
                ?: error("AppSettings.init(context) must be called before accessing AppSettings.shared")

        /**
         * Reads a persisted `Double` supporting IEEE-754 raw `Long` bits, `Float`, or `String`
         * representations cleanly.
         */
        fun readDouble(prefs: SharedPreferences, key: String, default: Double): Double {
            if (!prefs.contains(key)) return default
            val raw = prefs.all[key]
            return when (raw) {
                is Long -> java.lang.Double.longBitsToDouble(raw)
                is Float -> raw.toDouble()
                is Double -> raw
                is Int -> raw.toDouble()
                is String -> raw.toDoubleOrNull() ?: default
                else -> default
            }
        }

        fun writeDouble(prefs: SharedPreferences, key: String, value: Double) {
            prefs.edit().putLong(key, java.lang.Double.doubleToRawLongBits(value)).apply()
        }

        internal fun readStringList(prefs: SharedPreferences, key: String): List<String> {
            val raw = prefs.getString(key, null) ?: return emptyList()
            return try {
                Json.decodeFromString<List<String>>(raw)
            } catch (_: Exception) {
                emptyList()
            }
        }

        internal fun writeStringList(prefs: SharedPreferences, key: String, list: List<String>) {
            prefs.edit().putString(key, Json.encodeToString(list)).apply()
        }
    }
}
