package com.auri.camera.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsTest {

    @Test
    fun defaultsMatchIosAppModels() {
        val prefs = FakeSharedPreferences()
        val s = AppSettings(prefs)

        assertFalse(s.hasCompletedIntro.value)
        assertEquals(CaptureBody.PHOTO_43, s.body.value)
        assertEquals(CaptureBody.PHOTO_43, s.lastPhotoBody.value)
        assertEquals("original", s.filterKey.value)
        assertEquals(1.0, s.filterStrength.value, 1e-9)
        assertEquals(LeicaGlobalStyle.OFF, s.leicaStyle.value)
        assertFalse(s.authenticLighting.value)
        assertEquals(AppSettings.defaultTop5Favorites, s.pinnedFavorites.value)
        assertEquals(FrameStyle.NONE, s.frameStyle.value)
        assertFalse(s.autoFrame.value)
        assertFalse(s.showLunaLogo.value)
        assertEquals(CaptureFXStyle.CURTAIN, s.captureFX.value)
        assertEquals(ShutterSoundOption.CAMERA_SIM, s.shutterSound.value)
        assertEquals(LensSwitchFX.ZOOM_BLUR, s.lensSwitchFX.value)
        assertEquals(NormalAlgo.HARDWARE_ISP, s.normalAlgo.value)
        assertEquals(5, s.nightSeconds.value)
        assertTrue(s.nightAiDenoise.value)
        assertEquals(0.85, s.nightAiDenoiseAmount.value, 1e-9)
        assertEquals(LongExposureMode.NEON_TRAILS, s.longExpMode.value)
        assertEquals(0, s.longExpSeconds.value)
        assertTrue(s.showGrid.value)
        assertTrue(s.showLevel.value)
        assertFalse(s.saveRawDng.value)
        assertFalse(s.keepOriginal.value)
        assertTrue(s.soundEnabled.value)
        assertTrue(s.focusSoundEnabled.value)
        assertTrue(s.respectSilentSwitch.value)
        assertTrue(s.volumeShutter.value)
        assertEquals("", s.customDeviceName.value)
        assertEquals("", s.customSubtitle.value)
        assertEquals("SUMMILUX-M 1:1.4/35 ASPH.", s.masterLensLabel.value)
        assertTrue(s.saveToAuriLibrary.value)
        assertFalse(s.keepRawDngInAuriLibrary.value)
        assertEquals(3.0, s.auriLibraryCapGB.value, 1e-9)
    }

    @Test
    fun fullPersistenceRoundTripAcrossInstances() {
        val prefs = FakeSharedPreferences()
        val w = AppSettings(prefs)

        w.setHasCompletedIntro(true)
        w.setBody(CaptureBody.RATIO_32)
        w.setBody(CaptureBody.XPAN) // must NOT overwrite lastPhotoBody (RATIO_32)
        w.setFilterKey("leica_m9_neural")
        w.setFilterStrength(0.72)
        w.setLeicaStyle(LeicaGlobalStyle.AUTHENTIC)
        w.setLight(LightMode.ULTRA_HDR)
        w.setPinnedFavorites(listOf("cl_fuji_nc", "xpan_chrome"))
        w.setFrameStyle(FrameStyle.LEICA_GOLD_EDITION)
        w.setAutoFrame(true)
        w.setShowLunaLogo(true)
        w.setCaptureFX(CaptureFXStyle.FILM_DEVELOP)
        w.setShutterSound(ShutterSoundOption.LEICA_MODERN)
        w.setLensSwitchFX(LensSwitchFX.SHUTTER_CLOSE)
        w.setNormalAlgo(NormalAlgo.RAW_HDR)
        w.setNightSeconds(8)
        w.setNightAiDenoise(false)
        w.setNightAiDenoiseAmount(0.45)
        w.setLongExpMode(LongExposureMode.STAR_TRAILS)
        w.setLongExpSeconds(30)
        w.setShowGrid(false)
        w.setShowLevel(false)
        w.setSaveRawDng(true)
        w.setKeepOriginal(true)
        w.setSoundEnabled(false)
        w.setFocusSoundEnabled(false)
        w.setRespectSilentSwitch(false)
        w.setVolumeShutter(false)
        w.setCustomDeviceName("Leica M11")
        w.setCustomSubtitle("Wetzlar")
        w.setMasterLensLabel("NOCTILUX-M 1:0.95/50 ASPH.")
        w.setSaveToAuriLibrary(false)
        w.setKeepRawDngInAuriLibrary(true)
        w.setAuriLibraryCapGB(10.0)

        // Reload fresh instance from same SharedPreferences
        val r = AppSettings(prefs)
        assertTrue(r.hasCompletedIntro.value)
        assertEquals(CaptureBody.XPAN, r.body.value)
        assertEquals(CaptureBody.RATIO_32, r.lastPhotoBody.value)
        assertEquals("leica_m9_neural", r.filterKey.value)
        assertEquals(0.72, r.filterStrength.value, 1e-12)
        assertEquals(LeicaGlobalStyle.AUTHENTIC, r.leicaStyle.value)
        assertEquals(LightMode.ULTRA_HDR, r.light)
        assertFalse("one or the other", r.authenticLighting.value)
        assertEquals(listOf("cl_fuji_nc", "xpan_chrome"), r.pinnedFavorites.value)
        assertEquals(FrameStyle.LEICA_GOLD_EDITION, r.frameStyle.value)
        assertTrue(r.autoFrame.value)
        assertTrue(r.showLunaLogo.value)
        assertEquals(CaptureFXStyle.FILM_DEVELOP, r.captureFX.value)
        assertEquals(ShutterSoundOption.LEICA_MODERN, r.shutterSound.value)
        assertEquals(LensSwitchFX.SHUTTER_CLOSE, r.lensSwitchFX.value)
        assertEquals(NormalAlgo.RAW_HDR, r.normalAlgo.value)
        assertEquals(8, r.nightSeconds.value)
        assertFalse(r.nightAiDenoise.value)
        assertEquals(0.45, r.nightAiDenoiseAmount.value, 1e-12)
        assertEquals(LongExposureMode.STAR_TRAILS, r.longExpMode.value)
        assertEquals(30, r.longExpSeconds.value)
        assertFalse(r.showGrid.value)
        assertFalse(r.showLevel.value)
        assertTrue(r.saveRawDng.value)
        assertTrue(r.keepOriginal.value)
        assertFalse(r.soundEnabled.value)
        assertFalse(r.focusSoundEnabled.value)
        assertFalse(r.respectSilentSwitch.value)
        assertFalse(r.volumeShutter.value)
        assertEquals("Leica M11", r.customDeviceName.value)
        assertEquals("Wetzlar", r.customSubtitle.value)
        assertEquals("NOCTILUX-M 1:0.95/50 ASPH.", r.masterLensLabel.value)
        assertFalse(r.saveToAuriLibrary.value)
        assertTrue(r.keepRawDngInAuriLibrary.value)
        assertEquals(10.0, r.auriLibraryCapGB.value, 1e-12)
    }

    @Test
    fun migrationsAndFallbacksMatchIos() {
        val prefs = FakeSharedPreferences()
        prefs.edit()
            .putString(AppSettings.KEY_CAM_BODY, "169")
            .putString(AppSettings.KEY_LAST_PHOTO_BODY, "xpan") // invalid for lastPhotoBody -> falls back to body (16:9)
            .putBoolean(AppSettings.KEY_SHOW_LUNA_LOGO_LEGACY, true) // v1 key ignored by v2 migration
            .putInt(AppSettings.KEY_FRAME_STYLE, 999) // out of range -> LEICA_CLASSIC_WHITE
            .putInt(AppSettings.KEY_SHUTTER_SND, 999) // out of range -> LEICA_MECH
            .putInt(AppSettings.KEY_CAPTURE_FX_V3, 999) // out of range -> CURTAIN
            .putFloat(AppSettings.KEY_FILTER_STR, 0.5f) // Float representation accepted by readDouble
            .apply()

        val s = AppSettings(prefs)
        assertEquals(CaptureBody.RATIO_169, s.body.value)
        assertEquals(CaptureBody.RATIO_169, s.lastPhotoBody.value)
        assertFalse(s.showLunaLogo.value)
        assertEquals(FrameStyle.LEICA_CLASSIC_WHITE, s.frameStyle.value)
        assertEquals(ShutterSoundOption.LEICA_MECH, s.shutterSound.value)
        assertEquals(CaptureFXStyle.CURTAIN, s.captureFX.value)
        assertEquals(0.5, s.filterStrength.value, 1e-6)
    }

    @Test
    fun cyclingAndTop5PinLruEviction() {
        val s = AppSettings(FakeSharedPreferences())

        // Night duration steps: [3, 5, 8, 10] starting at 5
        assertEquals(5, s.nightSeconds.value)
        s.cycleNightDuration(); assertEquals(8, s.nightSeconds.value)
        s.cycleNightDuration(); assertEquals(10, s.nightSeconds.value)
        s.cycleNightDuration(); assertEquals(3, s.nightSeconds.value)
        s.cycleNightDuration(); assertEquals(5, s.nightSeconds.value)
        s.setNightSeconds(99); s.cycleNightDuration(); assertEquals(5, s.nightSeconds.value)

        // Long exp steps: [0, 2, 4, 8, 15, 30] starting at 0
        assertEquals(0, s.longExpSeconds.value)
        s.cycleLongExpDuration(); assertEquals(2, s.longExpSeconds.value)
        s.setLongExpSeconds(30); s.cycleLongExpDuration(); assertEquals(0, s.longExpSeconds.value)

        // Long exp mode wraps through all 6 modes
        repeat(6) { s.cycleLongExpMode() }
        assertEquals(LongExposureMode.NEON_TRAILS, s.longExpMode.value)

        // Top 5 pin LRU eviction & original guard
        val initial = s.pinnedFavorites.value
        assertEquals(5, initial.size)
        s.togglePinFavorite("original")
        assertEquals(initial, s.pinnedFavorites.value)

        s.togglePinFavorite("xpan_chrome")
        assertEquals(5, s.pinnedFavorites.value.size)
        assertEquals("xpan_chrome", s.pinnedFavorites.value.first())
        assertFalse(s.isPinnedFavorite(initial.last()))
        assertTrue(s.isPinnedFavorite("xpan_chrome"))

        // Toggling an existing favorite removes it
        s.togglePinFavorite("xpan_chrome")
        assertEquals(4, s.pinnedFavorites.value.size)
        assertFalse(s.isPinnedFavorite("xpan_chrome"))
    }
}
