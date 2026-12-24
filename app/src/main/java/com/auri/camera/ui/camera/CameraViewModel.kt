package com.auri.camera.ui.camera

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.auri.camera.AuriApplication
import com.auri.camera.CrashReport
import com.auri.camera.aperture.ApertureEngine
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.camera.CaptureUi
import com.auri.camera.camera.LastPhoto
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.UltraHdr
import com.auri.camera.gpu.ModeIntro
import com.auri.camera.library.LibraryStore
import com.auri.camera.ml.npu.Npu
import com.auri.camera.ml.npu.NpuTrialService
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.LightMode
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.RenderParams
import com.auri.camera.ui.lab.LabEditor
import com.auri.camera.ui.lab.LabSource
import com.auri.camera.update.Release
import com.auri.camera.update.UpdateAnswer
import com.auri.camera.update.Updates
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** State and choreography of the camera screen (`GCamCameraView`). Main thread. */
class CameraViewModel(app: Application) : AndroidViewModel(app) {
    enum class Sheet { FILTER, PRO, MORE, APERTURE, VIDEO }
    enum class Page { SETTINGS, FRAMES, LOOKS, LAB, UPDATE }

    val settings = AppSettings.shared
    val catalog = LutCatalog.getInstance(app)
    val library = LibraryStore.getInstance(app, settings)
    val sounds = (app as AuriApplication).sounds
    val engine = (app as AuriApplication).camera
    val aperture = ApertureSettings(app.getSharedPreferences("aperture", Context.MODE_PRIVATE))
    val videoSettings = VideoSettings(app.getSharedPreferences("video", Context.MODE_PRIVATE)) { engine.videoParams = it }

    var mode by mutableStateOf(CaptureMode.NORMAL)
        private set
    var manual by mutableStateOf(ManualCamParams())
        private set
    var palette by mutableStateOf(PaletteSelection())
    var adjust by mutableStateOf(ColorAdjust())
    var sheet by mutableStateOf<Sheet?>(null)
        private set
    var page by mutableStateOf<Page?>(null)
        private set
    /** Name offered in the "save as filter" dialog, `null` while it is closed. */
    var presetName by mutableStateOf<String?>(null)
    /** Shown on the look library after a .cube file was read. */
    var importResult by mutableStateOf<String?>(null)
    var toast by mutableStateOf<String?>(null)
        private set
    /** Name of the mode that just began. */
    var intro by mutableStateOf<String?>(null)
        private set

    /** 0..1 in the viewfinder. */
    var focusPoint by mutableStateOf<Offset?>(null)
        private set
    var focusDimmed by mutableStateOf(false)
        private set
    var zoomHud by mutableStateOf(false)
        private set
    var dialOpen by mutableStateOf(false)
        private set

    var timerOn by mutableStateOf(false)
        private set
    var timerSeconds by mutableDoubleStateOf(3.0)
    /** Remaining seconds, `null` while the timer rests. */
    var timerLeft by mutableStateOf<Double?>(null)
        private set
    var shutterPressed by mutableStateOf(false)
        private set

    /** What a tap on the toast does. */
    var toastAction by mutableStateOf<(() -> Unit)?>(null)
        private set
    /** A newer version on GitHub. */
    var update by mutableStateOf<Release?>(null)
        private set
    var tour by mutableStateOf<TourStep?>(null)
        private set

    private var toastJob: Job? = null
    private var introJob: Job? = null
    private var dimJob: Job? = null
    private var hudJob: Job? = null
    private var dialJob: Job? = null
    private var timerJob: Job? = null
    private var burstJob: Job? = null
    private var bursting = false
    private var stoppedOnDown = false

    private val auri = app as AuriApplication
    private var onLocked: ((Page) -> Unit)? = null
    private var hiddenPhoto: LastPhoto? = null
    /** Over the lock screen: what was there before stays out of sight. */
    val isLocked: Boolean get() = onLocked != null

    private val s get() = settings
    val isVideo: Boolean get() = mode == CaptureMode.VIDEO
    private val isRecording get() = engine.video.value.isRecording
    var askedForSound = false
    val isPhoto: Boolean get() = ScreenRules.isStandard(mode) && !s.body.value.isXPan

    init {
        val look: List<Flow<Any?>> = listOf(
            s.filterKey, s.filterStrength, s.leicaStyle, s.authenticLighting, s.ultraHdr, s.body, s.frameStyle, s.autoFrame, s.showLunaLogo,
            s.customDeviceName, s.customSubtitle, s.masterLensLabel, aperture.params, catalog.version,
            snapshotFlow { Triple(mode, palette, adjust) }
        )
        // The process may outlive the app's screen, and with it the settings
        s.setZeroShutterLag(false)
        sync()
        viewModelScope.launch { merge(*look.toTypedArray()).collect { sync() } }
        viewModelScope.launch(Dispatchers.IO) { s.useNpu.collect { if (Npu.allow(auri, it)) tryNpuLater() } }
        viewModelScope.launch { engine.toasts.collect { show(it) } }
        viewModelScope.launch {
            engine.videos.collect { v ->
                val length = ScreenRules.clock(v.seconds)
                if (isLocked) show("Video saved · $length") else show("Saved to Movies/Auri · $length · Tap to play", 5_000) { play(v.uri) }
            }
        }
        viewModelScope.launch {
            engine.cleaner.results.collect { r -> if (r.uri == null || isLocked) show(r.note.substringBefore(" · Tap"), 5_000) else show(r.note, 5_000) { play(r.uri) } }
        }
        viewModelScope.launch { s.longExpMode.drop(1).collect { engine.longExposureSceneChanged() } }
        viewModelScope.launch {
            engine.status.map { it.lensTag to it.isFront }.distinctUntilChanged().drop(1).collect {
                // The tapped point belongs to the old lens's picture
                clearFocus()
                ApertureEngine.shared.resetLiveCaches()
            }
        }
        viewModelScope.launch {
            var old = engine.focusUi.value
            engine.focusUi.collect { f ->
                if (old.isTapActive && !f.isTapActive && !f.isLocked || old.isLocked && !f.isLocked && !f.isTapActive) clearFocus()
                else if (!old.isSettled && f.isSettled && !f.isLocked) dimLater()
                old = f
            }
        }
    }

    /** Over the lock screen; [unlock] gets the page that needs the unlocked phone. */
    fun lock(unlock: (Page) -> Unit) {
        if (!isLocked) hiddenPhoto = engine.lastPhoto.value
        onLocked = unlock
    }

    fun isVisible(p: LastPhoto?) = !isLocked || p !== hiddenPhoto

    private var npuTrial: Job? = null

    fun startCamera() {
        tryNpuLater()
        val findFullRes = engine.wantsFullResTrial
        val now = SystemClock.elapsedRealtime()
        if (!isLocked && updateSearch?.isActive != true && lookedForUpdateAt.let { it == null || now - it > 3_600_000 }) {
            lookedForUpdateAt = now
            updateSearch = viewModelScope.launch {
                if (!lookedForCrash) {
                    lookedForCrash = true
                    lookForCrash()
                }
                lookForUpdate()
            }
        }
        if (auri.cameraScreen !== this) {
            auri.cameraScreen = this
            // The process's camera may still be set up for another screen
            engine.handleModeChanged(mode, manual)
            engine.applyManualParams(manual)
            videoSettings.use()
            sync()
        }
        engine.start()
        // Once for each phone; after that the camera is told right away
        if (findFullRes) engine.tryFullRes()
    }

    private fun tryNpuLater() {
        npuTrial?.cancel()
        npuTrial = viewModelScope.launch(Dispatchers.IO) {
            delay(8_000)
            // Not next to a photo that is being taken or developed, nor to somebody's first steps
            while (engine.capture.value.isCapturing || engine.processingCount.value > 0 || !s.hasCompletedTour.value) delay(2_000)
            NpuTrialService.startIfNeeded(auri)
        }
    }

    class Report(val text: String, val isCrash: Boolean)

    /** Shown for the user to share or not. */
    var report by mutableStateOf<Report?>(null)
        private set

    private suspend fun lookForCrash() {
        if (isLocked) return
        val crash = withContext(Dispatchers.IO) { CrashReport.pending(auri) } ?: return
        // The report also names the lenses, which are known once the camera runs
        delay(2_000)
        while (page != null || engine.capture.value.isCapturing || !s.hasCompletedTour.value) delay(500)
        report = Report("$crash\n\n${engine.hardwareReport()}", true)
    }

    fun reportProblem() {
        report = Report(engine.hardwareReport(), false)
    }

    fun closeReport() {
        if (report?.isCrash == true) viewModelScope.launch(Dispatchers.IO) { CrashReport.clear(auri) }
        report = null
    }

    private var lookedForCrash = false
    private var lookedForUpdateAt: Long? = null
    private var updateSearch: Job? = null

    /**
     * When the camera opens, at most once an hour: Android often keeps the app in memory, so a new start is rare. The user
     * hears about it before the first time, in the tour or here.
     */
    private suspend fun lookForUpdate() {
        suspend fun free() {
            while (report != null || page != null || sheet != null || toast != null || engine.capture.value.isCapturing || !s.hasCompletedTour.value) delay(300)
        }
        delay(1_500)
        free()
        if (!s.checkForUpdates.value) return
        if (!s.updateNoticeSeen.value) {
            show("Auri now checks GitHub for new versions when it opens. You can turn that off in Settings.", 5_000)
            s.setUpdateNoticeSeen(true)
            delay(4_000)
            if (!s.checkForUpdates.value) return
        }
        val found = when (val answer = Updates.check(s.updateChannel.value)) {
            is UpdateAnswer.Newer -> answer.release
            UpdateAnswer.UpToDate -> null
            UpdateAnswer.NoConnection -> {
                lookedForUpdateAt = null
                return
            }
        }
        update = found
        if (found == null) return
        free()
        if (s.announce(found.versionCode)) show("Auri ${found.versionName} is out · Tap to get it", 8_000) { open(Page.UPDATE) }
    }

    /** What "Check Now" in the settings found. */
    var updateStatus by mutableStateOf<String?>(null)
        private set

    private var manualCheck: Job? = null

    fun checkNow() {
        // Asked again, perhaps for another channel: only the newest question counts
        manualCheck?.cancel()
        updateStatus = CHECKING
        manualCheck = viewModelScope.launch {
            updateStatus = when (val answer = Updates.check(s.updateChannel.value)) {
                is UpdateAnswer.Newer -> "${answer.release.versionName} is out".also { update = answer.release }
                UpdateAnswer.UpToDate -> "You're up to date".also { update = null }
                UpdateAnswer.NoConnection -> "Could not reach GitHub"
            }
        }
    }

    // --- tour

    /** What the tour changes and gives back. */
    private var beforeTour: Before? = null

    private class Before(val aperture: ApertureParams, val palette: PaletteSelection, val strength: Double)

    fun beginTour() {
        beforeTour = Before(aperture.params.value, palette, s.filterStrength.value)
        tour = TourStep.FOCUS
    }

    fun tourGoesOn(done: TourStep) {
        if (tour == done) tour = TourStep.entries[done.ordinal + 1]
    }

    /** Past a part of the look menu without trying it; the menu closes after the last one. */
    fun tourNext() {
        val step = tour ?: return
        if (step == TourStep.LOOK_LIBRARY) closeSheet()
        tourGoesOn(step)
    }

    /** Before a look was chosen the tour asks for it again. */
    fun tourLeftLookMenu() {
        val step = tour ?: return
        if (step.isInLookMenu) tour = if (step == TourStep.LOOK_PICK) TourStep.LOOK else TourStep.SHUTTER
    }

    fun skipTour() = leaveTour()

    /** After the last step, which mentions the updates. */
    fun endTour() {
        s.setUpdateNoticeSeen(true)
        leaveTour()
    }

    private fun leaveTour() {
        tour = null
        beforeTour?.let {
            aperture.set(it.aperture)
            palette = it.palette
            s.setFilterStrength(it.strength)
        }
        beforeTour = null
        if (engine.focusUi.value.isLocked) unlock()
        s.setHasCompletedTour(true)
    }

    /** The camera permission was asked for before the intro; the camera screen need not ask at once again. */
    var askedForCamera = false

    /** While the intro plays, the camera finds out how it takes its largest photos. */
    fun useIntroTime() {
        if (auri.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (!engine.wantsFullResTrial) return
        engine.start()
        engine.tryFullRes()
    }

    /** The intro has ended: the first picture comes into focus. */
    fun introSeen() {
        s.setHasCompletedIntro(true)
        engine.playIntro(ModeIntro.FOCUS)
    }

    fun replayIntro() {
        closePage()
        tour = null
        selectPhoto()
        s.setHasCompletedTour(false)
        s.setHasCompletedIntro(false)
    }

    /** Ignored when another screen has already taken over. */
    fun stopCamera(leaving: Boolean) {
        npuTrial?.cancel()
        if (auri.cameraScreen === this) engine.stop(leaving)
    }

    /** From a launcher shortcut. */
    fun launch(m: CaptureMode, xpan: Boolean = false) {
        closePage()
        if (xpan) s.setBody(CaptureBody.XPAN)
        change(m)
    }

    private fun sync() {
        if (auri.cameraScreen.let { it != null && it !== this }) return
        engine.renderParams = RenderParams(
            filterKey = s.filterKey.value, filterStrength = s.filterStrength.value, leicaStyle = s.leicaStyle.value,
            authenticLighting = s.authenticLighting.value, palette = palette, adjust = adjust,
            aperture = if (isPhoto) aperture.params.value else ApertureParams(), body = s.body.value, frameStyle = s.frameStyle.value,
            autoFrame = s.autoFrame.value, showLunaBadge = s.showLunaLogo.value, lunaBadgeText = "IRO.${mode.lunaBadgeSuffix}",
            customDeviceName = s.customDeviceName.value, customSubtitle = s.customSubtitle.value, masterLensName = s.masterLensLabel.value,
            ultraHdr = s.ultraHdr.value
        )
    }

    private fun play(uri: android.net.Uri) {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            auri.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            show("No app here plays videos")
        }
    }

    // --- modes and settings

    private fun change(m: CaptureMode) {
        if (m == mode) return
        if (engine.capture.value.let { it.isCapturing && !stopsOnShutter(it) }) return
        if (isRecording) return show("Stop the recording first")
        mode = m
        if (m == CaptureMode.VIDEO) videoSettings.use()
        stopTimer()
        if (Settings.Global.getFloat(auri.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f) m.intro?.let(engine::playIntro)
        engine.handleModeChanged(m, manual)
        showIntro(m.introLabel)
    }

    /** A tab at the bottom; the tab of the current special mode leads back. */
    fun selectTab(m: CaptureMode, body: CaptureBody = s.body.value) {
        if (isRecording) return show("Stop the recording first")
        sounds.tick()
        s.setBody(body)
        change(if (m == mode) CaptureMode.NORMAL else m)
    }

    fun selectPhoto() = selectTab(CaptureMode.NORMAL, if (s.body.value.isXPan) s.lastPhotoBody.value else s.body.value)
    fun selectHq() = selectTab(if (ScreenRules.isHq(mode)) mode else CaptureMode.HQ)

    fun chooseHq(m: CaptureMode) {
        sounds.tick()
        change(m)
    }

    fun toggle(m: CaptureMode) {
        sheet = null
        change(if (mode == m) CaptureMode.NORMAL else m)
    }

    fun chooseScene(m: LongExposureMode) {
        sounds.tick()
        // A duration the user chose, or bulb, stays
        val own = s.longExpSeconds.value == 0 || s.longExpSeconds.value != s.longExpMode.value.defaultDurationSec
        s.setLongExpMode(m)
        if (!own) s.setLongExpSeconds(m.defaultDurationSec)
        show("Long Exposure: ${m.fullTitle}")
    }

    fun nextEngine() {
        sounds.tick()
        // RAW 1× HDR+ is only in Settings → Advanced: HQ RAW does nearly the same
        val next = if (s.normalAlgo.value == NormalAlgo.HARDWARE_ISP) NormalAlgo.PROCESS_ZERO else NormalAlgo.HARDWARE_ISP
        s.setNormalAlgo(next)
        show("Capture Engine: ${next.label}")
    }

    fun toggleZeroLag() {
        sounds.tick()
        val on = !s.zeroShutterLag.value
        s.setZeroShutterLag(on)
        show(if (on) "Zero Shutter Lag: the moment you press" else "Zero Shutter Lag: Off")
    }

    fun nextLeicaStyle() {
        sounds.tick()
        val next = LeicaGlobalStyle.entries[(s.leicaStyle.value.ordinal + 1) % LeicaGlobalStyle.entries.size]
        s.setLeicaStyle(next)
        show("Leica Style: ${next.label}")
    }

    /** Off, Authentic Lighting, Ultra HDR, off. Ultra HDR needs Android 14. */
    fun nextLight() {
        sounds.tick()
        val next = when (s.light) {
            LightMode.OFF -> LightMode.AUTHENTIC
            LightMode.AUTHENTIC -> if (UltraHdr.isSupported) LightMode.ULTRA_HDR else LightMode.OFF
            LightMode.ULTRA_HDR -> LightMode.OFF
        }
        s.setLight(next)
        show(
            when (next) {
                LightMode.OFF -> "Light: Standard"
                LightMode.AUTHENTIC -> "Authentic Lighting: keeps natural light and shadow"
                LightMode.ULTRA_HDR -> "Ultra HDR: highlights glow in your gallery on HDR screens"
            }
        )
    }

    fun change(m: ManualCamParams) {
        if (m == manual) return
        manual = m
        engine.applyManualParams(m)
    }

    fun resetPro() {
        sounds.tick()
        change(ManualCamParams())
        adjust = ColorAdjust()
        palette = PaletteSelection()
    }

    fun savePreset(name: String) {
        presetName = null
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val base = catalog.byKey(s.filterKey.value).savedPreset
        val preset = LabEditor.recipePreset(engine.renderParams, base, UUID.randomUUID().toString().take(8), trimmed)
        catalog.saveUserPreset(preset)
        s.setFilterKey("preset_${preset.id}")
        // The recipe holds what the sliders held: applied twice it would not look the same
        s.setFilterStrength(1.0)
        s.setLeicaStyle(LeicaGlobalStyle.OFF)
        palette = PaletteSelection()
        adjust = ColorAdjust()
        show("Saved Filter: $trimmed")
    }

    // --- sheets and pages

    fun toggle(target: Sheet) {
        sounds.tick()
        sheet = if (sheet == target) null else target
    }

    fun closeSheet() {
        sheet = null
    }

    fun open(p: Page) {
        if (isRecording) return show("Stop the recording first")
        stopTimer()
        shutterUp(cancelled = true)
        sheet = null
        dialOpen = false
        onLocked?.let { return it(p) }
        page = p
    }

    fun closePage() {
        page = null
    }

    /** What the Lab opens when the library does not keep photos. */
    fun session(): LabSource.Session? {
        if (s.saveToAuriLibrary.value) return null
        val last = engine.lastPhoto.value ?: return null
        return LabSource.Session(last.master ?: return null, last.exif, last.params)
    }

    fun show(text: String, millis: Long = 2_100, action: (() -> Unit)? = null) {
        toast = text
        toastAction = action
        toastJob?.cancel()
        toastJob = viewModelScope.launch {
            delay(millis)
            toast = null
        }
    }

    private fun showIntro(text: String?) {
        introJob?.cancel()
        intro = text
        introJob = viewModelScope.launch {
            delay(1_250)
            intro = null
        }
    }

    // --- focus

    fun tapFocus(p: Offset, width: Float, height: Float) {
        if (engine.capture.value.isCapturing) return
        if (engine.focusUi.value.isLocked) {
            unlock()
            show("AF-C Continuous Resumed")
            return
        }
        if (isVideo && videoSettings.params.value.tracking) {
            clearFocus()
            val subject = engine.video.value.subject
            // A tap on the chosen subject lets go of it
            if (subject != null && subject.chosen && subject.box.contains(p.x / width, p.y / height)) engine.stopFollowing() else engine.follow(p.x, p.y, width, height)
            return
        }
        aim(p, width, height)
        engine.tapToFocus(p.x, p.y, width, height)
        dimLater()
    }

    fun lockFocus(p: Offset, width: Float, height: Float) {
        if (engine.capture.value.isCapturing) return
        aim(p, width, height)
        engine.lockAeAf(p.x, p.y, width, height)
        show("AE/AF LOCK — Tap screen to unlock")
    }

    fun unlock() {
        engine.resumeContinuousAF()
        clearFocus()
        sounds.light()
    }

    private fun aim(p: Offset, width: Float, height: Float) {
        dimJob?.cancel()
        if (manual.manualFocus >= 0) change(manual.copy(manualFocus = -1f))
        focusDimmed = false
        focusPoint = Offset(p.x / width, p.y / height)
        aperture.setFocus(p.x / width, p.y / height)
    }

    private fun clearFocus() {
        dimJob?.cancel()
        focusPoint = null
        focusDimmed = false
        aperture.clearFocus()
    }

    private fun dimLater() {
        dimJob?.cancel()
        dimJob = viewModelScope.launch {
            delay(2_200)
            val f = engine.focusUi.value
            // Not taken: the camera was just changing
            if (!f.isTapActive && !f.isLocked) clearFocus() else if (!f.isLocked) focusDimmed = true
        }
    }

    // --- zoom

    fun zoomTo(z: Double) {
        engine.setContinuousZoom(z)
        showZoomHud()
    }

    fun selectLens(index: Int) {
        sounds.tick()
        engine.selectLens(index)
        showZoomHud()
    }

    fun toggleMacro() {
        engine.toggleMacroMode()
        showZoomHud()
    }

    fun flip() {
        dialOpen = false
        engine.toggleFrontBack()
    }

    private fun showZoomHud() {
        zoomHud = true
        hudJob?.cancel()
        hudJob = viewModelScope.launch {
            delay(1_000)
            zoomHud = false
        }
    }

    fun openDial() {
        dialJob?.cancel()
        dialOpen = true
    }

    fun closeDial() {
        dialJob?.cancel()
        dialOpen = false
    }

    fun holdDial() {
        dialJob?.cancel()
    }

    fun closeDialLater() {
        dialJob?.cancel()
        dialJob = viewModelScope.launch {
            delay(3_500)
            dialOpen = false
        }
    }

    // --- shutter

    fun stopsOnShutter(c: CaptureUi) = c.isCapturing && (mode == CaptureMode.NIGHT || mode == CaptureMode.LONG_EXP)

    /** Volume keys release the shutter only while the camera itself is on the screen. */
    val takesKeys: Boolean get() = s.volumeShutter.value && page == null && presetName == null && (isLocked || s.hasCompletedIntro.value)

    fun shutterDown() {
        if (shutterPressed) return
        shutterPressed = true
        bursting = false
        val c = engine.capture.value
        stoppedOnDown = stopsOnShutter(c)
        if (stoppedOnDown) engine.triggerCapture(mode)
        else if (ScreenRules.isStandard(mode) && !c.isCapturing) burstJob = viewModelScope.launch {
            delay(360)
            bursting = true
            engine.startBurstCapture(mode)
        }
    }

    fun shutterUp(cancelled: Boolean = false) {
        if (!shutterPressed) return
        burstJob?.cancel()
        shutterPressed = false
        if (bursting) engine.stopBurstCapture()
        else if (!stoppedOnDown && !cancelled) engine.triggerCapture(mode)
    }

    /** One press without holding, for the screen reader. */
    fun shutterClick() {
        shutterDown()
        shutterUp()
    }

    fun toggleTimer() {
        stopTimer()
        timerOn = !timerOn
        sheet = null
    }

    fun startOrStopTimer() {
        if (timerLeft != null) return stopTimer()
        // The lever replaces the shutter, so it must also end a recording
        if (isRecording) return engine.triggerCapture(mode)
        if (engine.capture.value.isCapturing) {
            // The lever replaces the shutter, so it must also end what runs
            if (stopsOnShutter(engine.capture.value)) engine.triggerCapture(mode)
            return
        }
        sounds.startTimer()
        val end = System.nanoTime() + (timerSeconds * 1e9).toLong()
        timerLeft = timerSeconds
        timerJob = viewModelScope.launch {
            while (true) {
                delay(50)
                val left = (end - System.nanoTime()) / 1e9
                if (left <= 0) break
                timerLeft = left
            }
            timerLeft = null
            sounds.stopTimer()
            engine.triggerCapture(mode)
        }
    }

    fun stopTimer() {
        if (timerLeft == null) return
        timerJob?.cancel()
        timerLeft = null
        sounds.stopTimer()
    }

    override fun onCleared() {
        stopTimer()
        if (auri.cameraScreen === this) auri.cameraScreen = null
    }

    private companion object {
        const val CHECKING = "Checking…"
    }
}
