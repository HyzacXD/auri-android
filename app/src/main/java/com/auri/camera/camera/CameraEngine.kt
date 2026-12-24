package com.auri.camera.camera

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.engine.LeicaLowLightPolicy
import com.auri.camera.engine.LunaAiEngine
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.ModeIntro
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.library.MediaExport
import com.auri.camera.longexp.FrameTally
import com.auri.camera.longexp.LongExposureAccumulator
import com.auri.camera.longexp.LongExposurePacer
import com.auri.camera.model.AppSettings
import com.auri.camera.model.CaptureFXStyle
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.LensSwitchFX
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.RenderParams
import com.auri.camera.raw.RawCapturePolicy
import com.auri.camera.raw.RawDeveloper
import com.auri.camera.raw.RawSuperRes
import com.auri.camera.video.FrameLook
import com.auri.camera.video.FrameReport
import com.auri.camera.video.SavedVideo
import com.auri.camera.video.StageCamera
import com.auri.camera.video.Subject
import com.auri.camera.video.SubjectBox
import com.auri.camera.video.VideoCodec
import com.auri.camera.video.CleaningJob
import com.auri.camera.video.Pixels
import com.auri.camera.video.VideoCleaner
import com.auri.camera.video.LightLevel
import com.auri.camera.video.VideoCurve
import com.auri.camera.video.VideoCut
import com.auri.camera.video.VideoNotes
import com.auri.camera.video.VideoDenoise
import com.auri.camera.video.VideoEncoder
import com.auri.camera.video.VideoOffer
import com.auri.camera.video.VideoParams
import com.auri.camera.video.VideoPlan
import com.auri.camera.video.VideoShape
import com.auri.camera.video.VideoSize
import com.auri.camera.video.VideoStage
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The camera (`CameraEngine.swift`): lenses, viewfinder, 3A, all capture modes and the queue behind them.
 *
 * Everything runs on one camera thread ([scope]); public methods may be called from any thread and return at once. The
 * camera is opened, reconfigured and closed only by [bringUp], which compares what is wanted with what runs.
 */
class CameraEngine(
    context: Context,
    private val settings: AppSettings = AppSettings.shared,
    private val feedback: CaptureFeedback = CaptureFeedback.None
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("auri-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val scope = CoroutineScope(SupervisorJob() + handler.asCoroutineDispatcher("auri-camera"))
    private val manager = app.getSystemService(CameraManager::class.java)
    private val memory = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem

    private val _status = MutableStateFlow(CameraStatus())
    val status: StateFlow<CameraStatus> = _status.asStateFlow()
    private val _zoom = MutableStateFlow(ZoomState())
    val zoom: StateFlow<ZoomState> = _zoom.asStateFlow()
    private val _telemetry = MutableStateFlow(Telemetry())
    val telemetry: StateFlow<Telemetry> = _telemetry.asStateFlow()
    private val _capture = MutableStateFlow(CaptureUi())
    val capture: StateFlow<CaptureUi> = _capture.asStateFlow()
    private val _fx = MutableStateFlow(ViewfinderFx())
    val fx: StateFlow<ViewfinderFx> = _fx.asStateFlow()
    private val _queue = MutableStateFlow(0)
    /** Photos being taken or processed. */
    val processingCount: StateFlow<Int> = _queue.asStateFlow()
    private val _last = MutableStateFlow<LastPhoto?>(null)
    val lastPhoto: StateFlow<LastPhoto?> = _last.asStateFlow()
    private val _first = MutableStateFlow<FirstExposure?>(null)
    val firstExposure: StateFlow<FirstExposure?> = _first.asStateFlow()
    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    private val motion = MotionTracker(app, handler)
    val level: StateFlow<SpiritLevel> = motion.level

    /** The look, set by the screen. */
    @Volatile
    var renderParams = RenderParams()
        set(value) {
            val relit = field.authenticLighting != value.authenticLighting
            field = value
            if (relit) onCamera { updateBase { it.copy(hdrOff = value.authenticLighting) } }
            live.request()
        }

    /** What the video mode is set to. */
    @Volatile
    var videoParams = VideoParams()
        set(value) {
            field = value
            onCamera { videoParamsChanged() }
        }
    private val _video = MutableStateFlow(VideoUi())
    val video: StateFlow<VideoUi> = _video.asStateFlow()

    private val live = LiveView(app) { LiveLook(liveParams(), exposure.iso) }
    private val link = CameraLink(manager, handler, app.cacheDir, ::onResult, ::onLost)
    private val processor = PhotoProcessor(app, settings)
    private val gate = CaptureGate((memory / 12).coerceIn(150_000_000L, 700_000_000L)) { _queue.value = it }
    private val focus = FocusController(scope, ::updateBase, ::startScan, motion::turned, feedback)
    val focusUi: StateFlow<FocusUi> = focus.ui

    // --- state of the camera thread

    private var traits: Map<String, CameraTraits> = emptyMap()
    private var lenses = LensSet(emptyList(), null)
    private var lens: Lens? = null
    private var route: LensRoute? = null
    private var wanted = false
    private var mode = CaptureMode.NORMAL
    /** The full-resolution session asked for. */
    private var fullRoute: FullRoute? = null
    private val fullMemory by lazy { FullResMemory.of(app) }
    private var trial: Job? = null

    private class FullRoute(val route: LensRoute, val full: FullRes) {
        val camera get() = route.camera.id
        override fun toString() = "${full.way} ${full.size} on camera ${route.camera.id}"
    }
    private var bringUpJob: Job? = null
    private var surface: Surface? = null
    /** Cameras that did not work here, passed over where a lens has another way. */
    private val refused = HashSet<String>()
    private var manual = ManualCamParams()
    private var base = Controls()
    /** Derives the settings of a special capture; `null` returns to the user's. */
    private var special: ((Controls) -> Controls)? = null
    private var controlsPosted = false
    private var burstJob: Job? = null
    private var specialJob: Job? = null
    private var night: NightRun? = null
    private var longRun: LongRun? = null
    private var developToken = 0
    private var visible = false
    private var stage: VideoStage? = null
    private var stageCamera: CameraTraits? = null
    /** One recording starts or ends at a time. */
    private val filming = Mutex()
    private var tapeJob: Job? = null
    private val offers = HashMap<String, VideoOffer>()
    private var subjectAt = 0L

    /** What the sensor does right now; ISO includes the digital part. */
    @Volatile
    private var exposure = Exposure(1.0 / 120, 100f)
    /** The camera reports its exposure; not every one does. */
    private var measured = false
    /** Exposure of the newest frame, whatever set it. */
    private val lastResult = MutableStateFlow(Exposure(0.0, 0f))
    private var focusDioptres = 0f
    private var lastTelemetry = 0L
    /** Frame number, AF state and AE state of the newest viewfinder frame. */
    private val states = MutableStateFlow(Triple(-1L, 0, 0))

    private class QueuedJob(val job: PhotoJob, val develop: Int?, val pressed: Long)

    private val jobs = Channel<QueuedJob>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.Default) { for (q in jobs) work(q) }
    }

    private fun onCamera(block: () -> Unit) {
        scope.launch { block() }
    }

    private fun toast(text: String) {
        _toasts.tryEmit(text)
    }

    // --- opening and closing

    /** Call when the app becomes visible or the camera permission was granted. */
    fun start() = onCamera {
        wanted = true
        visible = true
        PhotoQueueService.stop()
        cleaner.resume()
        motion.start()
        restart()
    }

    /** Closes the camera; photos on their way are still finished. [leaving]: the app is no longer visible. */
    fun stop(leaving: Boolean = true) {
        // Asked for right away: a moment later the system would refuse
        if (leaving && (gate.pending > 0 || _video.value.isRecording)) PhotoQueueService.start(app)
        onCamera {
            wanted = false
            trial?.cancel()
            visible = false
            stopBurst()
            night?.let { it.stop = true }
            if (longRun != null) finishLongExposure()
            motion.stop()
            focus.clear()
            base = base.copy(torch = false)
            restart()
        }
    }

    /** For tests and when the process ends. */
    suspend fun release() {
        stop()
        withContext(scope.coroutineContext) { bringUpJob }?.join()
        link.release()
        closeStage()
        live.release()
        scope.cancel()
        thread.quitSafely()
    }

    fun setScreen(screen: Surface?) = live.setScreen(screen)

    /** Draws the viewfinder again after something outside [renderParams] changed. */
    fun redraw() = live.request()

    /** Before [handleModeChanged], which may restart the camera. */
    fun playIntro(intro: ModeIntro) = live.play(intro)

    private fun restart() {
        bringUpJob?.cancel()
        bringUpJob = scope.launch { bringUp() }
    }

    private fun onLost(why: String) {
        Log.w(TAG, "camera lost: $why")
        longRun?.let { finishLongExposure() }
        focus.clear()
        // The service may have come back with other cameras
        traits = emptyMap()
        _status.update { it.copy(isRunning = false) }
        if (wanted) restart()
    }

    private suspend fun bringUp() {
        if (!wanted) {
            endVideo()
            // Photos already exposed still need the camera to deliver them
            withTimeoutOrNull(SHOTS_LIMIT) { while (gate.inFlightSingles > 0 || gate.isExclusive && longRun == null) delay(30) }
            shutDown()
            return
        }
        val permitted = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        _status.update { it.copy(hasPermission = permitted) }
        if (!permitted) return
        var attempt = 0
        while (scope.isActive) {
            try {
                connect()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Another app holds the camera, the service restarts, or the phone refuses in its own words
                Log.w(TAG, "camera start ${attempt + 1} failed", e)
                shutDown()
                traits = emptyMap()
                if (++attempt == 3) _status.update { it.copy(problem = "Camera unavailable — trying again") }
                delay(min(5_000L, 250L shl min(attempt, 5)))
            }
        }
    }

    private fun shutDown() {
        link.close()
        closeStage()
        live.close()
        surface?.release()
        surface = null
        _status.update { it.copy(isRunning = false) }
    }

    private suspend fun connect() {
        if (traits.isEmpty()) discover()
        val front = _status.value.isFront
        val target = (if (front) lenses.front else if (_status.value.macro) lenses.ultraWide else lens ?: lenses.wide)
            ?: lenses.wide ?: lenses.front ?: throw IOException("This phone has no usable camera")
        var failure: Exception? = null
        val full = fullRoute
        for (r in target.routes.sortedBy { full != null && it.camera.id != full.route.camera.id }) {
            val t = traits[r.camera.id] ?: continue
            if (t.id in refused && r !== target.routes.last()) continue
            for (plan in plans(t)) {
                if (link.isRunning && link.traits === t && link.plan == plan) {
                    running(target, r, t)
                    return
                }
                try {
                    // The picture with the camera's own colours, to compare the light with
                    if (plan.video?.source != null && link.plan != null && link.plan?.video?.source == null) usualLight = live.lightNow { VideoCurve.STANDARD.decode(it) }
                    endVideo()
                    closeStage()
                    _status.update { it.copy(isRunning = false) }
                    if (link.traits?.id != t.id) link.close()
                    openPatiently(t)
                    seeUsualLight(target, r, plan)
                    show(t, plan)
                    val drawn = live.framesDrawn
                    running(target, r, t)
                    if (PhoneQuirks.current.mayStayBlack) awaitPicture(t, drawn)
                    return
                } catch (e: IOException) {
                    failure = e
                } catch (e: android.hardware.camera2.CameraAccessException) {
                    failure = e
                } catch (e: IllegalArgumentException) {
                    // A hidden id or a stream combination this phone does not have
                    failure = e
                } catch (e: SecurityException) {
                    // Kept for the maker's own app
                    refused += t.id
                    failure = e
                }
                Log.w(TAG, "camera ${t.id} with $plan: ${failure.message}")
            }
        }
        throw failure ?: IOException("No camera")
    }

    private suspend fun show(t: CameraTraits, plan: StreamPlan) {
        val old = surface
        surface = live.open(plan.preview, t.info.sensorOrientation)
        link.configure(plan, surface!!)
        old?.release()
        live.freeOld()
    }

    /**
     * Log and HLG are only as bright as they should be once they were compared with the usual picture. When the app starts with them
     * and that never happened on this camera, the usual picture is shown for a second first.
     */
    private suspend fun seeUsualLight(l: Lens, r: LensRoute, plan: StreamPlan) {
        val t = traits[r.camera.id] ?: return
        val video = plan.video ?: return
        val source = video.source ?: return
        if (usualLight != null || LightLevel.Known(app).has(t.id, source) || !compared.add("${t.id} $source")) return
        try {
            show(t, plan.copy(video = video.copy(curve = VideoCurve.STANDARD, source = null, tenBit = false)))
            link.repeat(baseFor(l, r))
            val drawn = live.framesDrawn
            withTimeoutOrNull(USUAL_LIGHT) { while (live.framesDrawn < drawn + 40) delay(30) }
            usualLight = live.lightNow { VideoCurve.STANDARD.decode(it) }
        } catch (e: IOException) {
            Log.w(TAG, "usual light of camera ${t.id}", e)
            openPatiently(t)
        }
    }

    /** Cameras and sources that had their chance since the start; a dark room gives none. */
    private val compared = HashSet<String>()

    /** Going on to the next plan while a camera is merely still closing would cost the RAW stream. */
    private suspend fun openPatiently(t: CameraTraits) {
        var retries = 0
        while (true) {
            val busy = try {
                return link.open(t)
            } catch (e: CameraBusyException) {
                e
            } catch (e: android.hardware.camera2.CameraAccessException) {
                if (e.reason != android.hardware.camera2.CameraAccessException.CAMERA_IN_USE && e.reason != android.hardware.camera2.CameraAccessException.MAX_CAMERAS_IN_USE) throw e
                e
            }
            if (retries == PhoneQuirks.current.busyRetries) throw busy
            Log.i(TAG, "camera ${t.id} is busy, trying again")
            delay(160L + 150 * retries++)
        }
    }

    /** Throws when the running session shows nothing. */
    private suspend fun awaitPicture(t: CameraTraits, drawn: Long) {
        withTimeoutOrNull(FIRST_PICTURE) { while (live.framesDrawn == drawn) delay(30) } ?: run {
            refused += t.id
            throw IOException("Camera ${t.id} shows no picture")
        }
    }

    private fun discover() {
        traits = CameraTraits.probe(manager)
        lenses = LensSet.of(traits.values.map { it.info }, throughLogical = !PhoneQuirks.current.hiddenCameras)
        // Lens objects of an earlier search are gone
        lens = lens?.let { old -> lenses.back.find { it.kind == old.kind && it.focalMM == old.focalMM } }
        _status.update {
            val front = it.isFront && lenses.front != null || lenses.wide == null && lenses.front != null
            it.copy(
                isFront = front, lensStops = lenses.stops(front), minZoom = if (front) 1.0 else lenses.minZoom,
                maxZoom = maxZoom(front), hasMacro = lenses.ultraWide?.camera?.let { c -> c.nearestFocus > 5f } == true
            )
        }
        publishZoom(_zoom.value.zoom)
    }

    private fun maxZoom(front: Boolean) = if (front) min(FRONT_ZOOM, lenses.front?.digitalZoom ?: 1.0) else lenses.maxZoom

    private fun plans(t: CameraTraits): List<StreamPlan> {
        if (mode == CaptureMode.VIDEO) return videoPlans(t)
        if (mode == CaptureMode.LONG_EXP) {
            val scene = settings.longExpMode.value
            val cap = LongExposureAccumulator.frameEdge(app, scene)
            // The sums take up to 36 bytes a pixel
            val size = if (memory < 7_000_000_000L) min(cap, 2560) else cap
            val plain = listOf(StreamPlan(t.previewSize(size), null, null), StreamPlan(t.previewSize(VIEW), null, null))
            return if (LongExposureAccumulator.takesSharpPhoto(scene)) listOf(StreamPlan(t.previewSize(size), t.jpegSize, null)) + plain else plain
        }
        val view = t.previewSize(VIEW)
        val raw = t.rawSize.takeIf { t.info.hasRaw }
        return listOfNotNull(
            fullRoute?.takeIf { it.route.camera.id == t.id }?.let { StreamPlan(view, it.full.size, null, it.full) },
            StreamPlan(view, t.jpegSize, raw), StreamPlan(view, t.jpegSize, null), StreamPlan(t.previewSize(1280), t.jpegSize, null)
        ).distinct()
    }

    /** The emulator's camera has no zero shutter lag. */
    @Volatile
    internal var zeroLagForTest = false

    private fun running(l: Lens, r: LensRoute, t: CameraTraits) {
        if (route?.camera?.id != r.camera.id) focus.clear()
        lens = l
        route = r
        focus.hasAutoFocus = t.hasAutoFocus
        base = baseFor(l, r)
        applyNow()
        openStage(t)
        _status.update {
            it.copy(
                isRunning = true, problem = null, hasFlash = t.hasFlash, canFocusManually = t.info.hasManualSensor && t.info.nearestFocus > 0,
                canExposeManually = t.info.hasManualSensor, canZeroLag = zeroLagForTest || t.supports(CaptureRequest.CONTROL_ENABLE_ZSL) && !PhoneQuirks.current.ownProcessing,
                maxPhotoMP = ((fullRoutes().firstOrNull()?.full?.size ?: t.jpegSize)?.let { s -> s.width * s.height / 1e6 } ?: 12.0).roundToInt(),
                lensTag = if (it.macro) PhysicalLensKind.MACRO.rawValue else l.kind.rawValue
            )
        }
        publishRaw()
    }

    // --- controls

    private fun localZoom(l: Lens) = lenses.localZoom(_zoom.value.zoom, l, _status.value.macro)

    private fun baseFor(l: Lens, r: LensRoute): Controls = Controls(
        zoom = localZoom(l) * r.zoomAtNative, torch = _status.value.flash == FlashMode.TORCH, hdrOff = renderParams.authenticLighting, video = link.plan?.video
    ).withManual(r.camera)

    private fun Controls.withManual(c: CameraInfo): Controls {
        val m = manual
        val fixed = m.manualFocus >= 0
        return copy(
            ev = m.ev, wbPreset = m.wbPreset, exposure = ExposurePlans.manual(m, this@CameraEngine.exposure, c.limits),
            focus = when {
                focusUi.value.isLocked -> focus
                // 1 is infinity, as on iOS
                fixed -> Focus.Fixed((1 - min(1f, m.manualFocus)) * c.nearestFocus)
                focus is Focus.Fixed -> Focus.Continuous
                else -> focus
            }
        )
    }

    private fun updateBase(change: (Controls) -> Controls) {
        base = change(base)
        applySoon()
    }

    /** Several changes in a row, as from a pinch, become one request. */
    private fun applySoon() {
        if (controlsPosted) return
        controlsPosted = true
        handler.post {
            controlsPosted = false
            applyNow()
        }
    }

    private fun current() = special?.invoke(base) ?: base

    private fun applyNow() {
        if (!link.isRunning) return
        try {
            link.repeat(current())
        } catch (e: IOException) {
            Log.w(TAG, "viewfinder settings refused", e)
        }
    }

    private fun setSpecial(change: ((Controls) -> Controls)?) {
        special = change
        applyNow()
    }

    fun applyManualParams(m: ManualCamParams) = onCamera {
        manual = m
        val c = route?.camera ?: return@onCamera
        if (m.manualFocus >= 0 && !focusUi.value.isLocked && focusUi.value.isTapActive) focus.resume()
        updateBase { it.withManual(c) }
    }

    fun cycleFlash() = onCamera {
        feedback.tick()
        val next = if (mode != CaptureMode.VIDEO) FlashMode.entries[(_status.value.flash.ordinal + 1) % 3]
        else if (_status.value.flash == FlashMode.TORCH) FlashMode.OFF else FlashMode.TORCH
        _status.update { it.copy(flash = next) }
        updateBase { it.copy(torch = next == FlashMode.TORCH) }
        noteFlash(mode)
    }

    private fun onResult(r: TotalCaptureResult) {
        val sec = (r[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L) / 1e9
        val iso = (r[CaptureResult.SENSOR_SENSITIVITY] ?: 0) * (r[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100) / 100f
        measured = sec > 0 && iso > 0
        if (special == null && measured) exposure = Exposure(sec, iso)
        if (measured) lastResult.value = Exposure(sec, iso)
        r[CaptureResult.SENSOR_TIMESTAMP]?.let { longRun?.tally?.came(it) }
        r[CaptureResult.LENS_FOCUS_DISTANCE]?.let { focusDioptres = it }
        val af = r[CaptureResult.CONTROL_AF_STATE]
        val ae = r[CaptureResult.CONTROL_AE_STATE]
        states.value = Triple(r.frameNumber, af ?: 0, ae ?: 0)
        focus.onState(r.frameNumber, af, ae)
        stage?.report(frameReport(r))
        val now = SystemClock.elapsedRealtime()
        if (now - lastTelemetry < 350 || special != null) return
        lastTelemetry = now
        val x = exposure
        val aperture = (r[CaptureResult.LENS_APERTURE]?.toDouble() ?: route?.camera?.aperture ?: 1.8)
        val ev = LunaAiEngine.ev100(aperture, x.sec, x.iso.toDouble())
        val tier = LunaAiEngine.sceneTier(ev, x.iso.toDouble())
        val old = _telemetry.value
        if (abs(x.iso - old.iso) > 15 || abs(x.sec - old.shutterSec) > 0.002 || tier != old.sceneTier || aperture != old.aperture) {
            _telemetry.value = Telemetry(x.iso, x.sec, aperture, ev, tier)
        }
    }

    /** The screen's look with what the camera measured. */
    private fun liveParams(): RenderParams {
        val t = _telemetry.value
        val z = _zoom.value.zoom
        val p = renderParams
        val film = videoParams.takeIf { mode == CaptureMode.VIDEO }
        val subject = _video.value.subject?.box
        val aperture = if (film == null) p.aperture
        else film.aperture.copy(focusX = subject?.x?.toDouble(), focusY = subject?.y?.toDouble())
        return p.copy(
            sceneTier = t.sceneTier, exposureSec = t.shutterSec, lensAperture = t.aperture, zoomRatio = max(0.5, z).toFloat(),
            aperture = aperture.copy(orientation = level.value.orientation.rawValue, depthZoom = max(1.0, z))
        )
    }

    // --- focus

    private suspend fun startScan(): Long = link.once(current()) {
        it[CaptureRequest.CONTROL_AF_TRIGGER] = CameraMetadata.CONTROL_AF_TRIGGER_START
        it[CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER] = CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
    }

    private fun sensorPoint(x: Float, y: Float, width: Float, height: Float): Pair<Float, Float> {
        val s = _status.value
        return FrameGeometry.viewToSensor(x, y, width, height, live.frameAspect, s.isFront, link.traits?.info?.sensorOrientation ?: 90)
    }

    fun tapToFocus(x: Float, y: Float, viewWidth: Float, viewHeight: Float) = onCamera {
        if (canChange()) focus.tap(sensorPoint(x, y, viewWidth, viewHeight))
    }

    /** In video: the focus stays on what is here, wherever it goes. */
    fun follow(x: Float, y: Float, viewWidth: Float, viewHeight: Float) = onCamera {
        val s = stage ?: return@onCamera
        if (!canChange()) return@onCamera
        focus.resume()
        subjectAt = 0
        val (u, v) = s.plan.kept(sensorLies())
        s.follow(s.plan.inFrame((x / viewWidth).coerceIn(0f, 1f), u), s.plan.inFrame((y / viewHeight).coerceIn(0f, 1f), v))
    }

    fun stopFollowing() = onCamera { stage?.unfollow() }

    fun lockAeAf(x: Float, y: Float, viewWidth: Float, viewHeight: Float) = onCamera {
        if (canChange()) focus.lock(sensorPoint(x, y, viewWidth, viewHeight))
    }

    fun resumeContinuousAF() = onCamera { if (canChange()) focus.resume() }

    private fun canChange() = link.isRunning && !gate.isExclusive

    /** Keeps the lens where it is for a burst. Lenses that are held already, or have no autofocus, need nothing. */
    private suspend fun holdFocus(limitMs: Long): Boolean {
        if (base.focus != Focus.Continuous || link.traits?.hasAutoFocus != true) return false
        return try {
            val frame = startScan()
            withTimeoutOrNull(limitMs) { states.first { it.first >= frame && it.second in LOCKED_AF } }
            true
        } catch (e: IOException) {
            Log.w(TAG, "focus not held", e)
            false
        }
    }

    private suspend fun releaseFocus() {
        try {
            link.once(current()) { it[CaptureRequest.CONTROL_AF_TRIGGER] = CameraMetadata.CONTROL_AF_TRIGGER_CANCEL }
        } catch (e: IOException) {
            Log.d(TAG, "focus was released with the camera: ${e.message}")
        }
    }

    // --- lenses

    fun selectLens(index: Int) = onCamera {
        val stop = _status.value.lensStops.getOrNull(index) ?: return@onCamera
        if (gate.isExclusive || recordingKeepsLens(stop.displayZoom)) return@onCamera
        val curtain = settings.lensSwitchFX.value == LensSwitchFX.SHUTTER_CLOSE
        if (curtain) {
            feedback.lensShutter(closing = true)
            _fx.update { it.copy(lensCurtainClosed = true) }
        }
        _status.update { it.copy(macro = false) }
        changeZoom(stop.displayZoom)
        if (curtain) scope.launch {
            bringUpJob?.join()
            delay(140)
            feedback.lensShutter(closing = false)
            _fx.update { it.copy(lensCurtainClosed = false) }
        }
    }

    fun setContinuousZoom(zoom: Double) = onCamera {
        if (gate.isExclusive) return@onCamera
        val s = _status.value
        changeZoom(if (s.macro) zoom.coerceIn(MACRO_ZOOM) else zoom.coerceIn(s.minZoom, s.maxZoom))
    }

    private fun changeZoom(zoom: Double) {
        val s = _status.value
        if (_video.value.isRecording) return zoomFilm(zoom)
        publishZoom(zoom)
        val next = if (s.isFront) lenses.front else if (s.macro) lenses.ultraWide else lenses.lensFor(zoom, lens)
        if (next == null) return
        val r = route
        if (next === lens && r != null) {
            updateBase { it.copy(zoom = localZoom(next) * r.zoomAtNative) }
            aimStage()
            _status.update { it.copy(lensTag = if (it.macro) PhysicalLensKind.MACRO.rawValue else next.kind.rawValue) }
            publishRaw()
        } else {
            lens = next
            restart()
        }
    }

    private fun publishZoom(zoom: Double) {
        val s = _status.value
        val main = (if (s.isFront) lenses.front else lenses.wide)?.focalMM ?: 24
        _zoom.value = ZoomState(zoom, max(13, (main * zoom).roundToInt()))
        val nearest = s.lensStops.indices.minByOrNull { abs(s.lensStops[it].displayZoom - zoom) } ?: 0
        if (!s.macro && nearest != s.activeLensIndex) _status.update { it.copy(activeLensIndex = nearest) }
    }

    private fun rawUsable(): Boolean = lens?.let { route?.rawMatchesView(localZoom(it)) } == true && link.plan?.raw != null

    private fun publishRaw() {
        val raw = rawUsable()
        if (raw != _status.value.hasRaw) _status.update { it.copy(hasRaw = raw) }
    }

    fun toggleMacroMode() = onCamera {
        val s = _status.value
        if (s.isFront || !s.hasMacro || gate.isExclusive || keepsLens()) return@onCamera
        feedback.tick()
        _status.update { it.copy(macro = !s.macro) }
        changeZoom(1.0)
    }

    fun toggleFrontBack() = onCamera {
        if (gate.isExclusive || keepsLens()) return@onCamera
        val front = !_status.value.isFront
        if ((if (front) lenses.front else lenses.wide) == null) return@onCamera
        feedback.tick()
        _status.update {
            it.copy(
                isFront = front, macro = false, lensStops = lenses.stops(front), minZoom = if (front) 1.0 else lenses.minZoom,
                maxZoom = maxZoom(front)
            )
        }
        lens = if (front) lenses.front else lenses.wide
        publishZoom(1.0)
        restart()
    }

    /** Ends special captures of the old mode and prepares the camera for the new one. */
    fun handleModeChanged(to: CaptureMode, m: ManualCamParams = manual) = onCamera {
        if (to != CaptureMode.NIGHT) night?.let { finishNight() }
        if (to != CaptureMode.LONG_EXP) longRun?.let { finishLongExposure() }
        manual = m
        val streams = mode != to && (mode in OWN_STREAMS || to in OWN_STREAMS)
        mode = to
        // At once: a shutter press right behind this must find the camera restarting and wait for it.
        // A long exposure that is still being finished needs the viewfinder thread, not the camera
        if (streams) {
            // The new session starts with continuous focus; a point tapped before would also keep the tracking from starting
            focus.clear()
            restart()
        }
        if (to == CaptureMode.UP) tryFullRes()
    }

    /** The long exposure scene decides the size of the stream. */
    fun longExposureSceneChanged() = onCamera { if (mode == CaptureMode.LONG_EXP && longRun == null) restart() }

    // --- capture

    fun triggerCapture(m: CaptureMode) {
        scope.launch {
            // A photo is worth more than the trial
            trial?.cancelAndJoin()
            // Pressed while a lens or mode change is under way: the photo follows as soon as the camera is ready
            if (!ready()) withTimeoutOrNull(READY_LIMIT) { while (!ready()) delay(20) } ?: return@launch
            capture(m)
        }
    }

    /** Says so where the flash would be ignored: these modes merge many frames, and one lit frame fits none of the others. */
    private fun noteFlash(m: CaptureMode) {
        if (_status.value.flash == FlashMode.ON && !m.usesFlash) toast("Flash works in Photo mode")
    }

    private fun ready() = link.isRunning && bringUpJob?.isActive != true

    private fun capture(m: CaptureMode) {
        if (night != null) return finishNight()
        if (longRun != null) return finishLongExposure()
        if (m == CaptureMode.VIDEO) return toggleRecording()
        if (m == CaptureMode.FAST || m == CaptureMode.NORMAL) {
            single(m, isBurst = false)
            return
        }
        if (gate.inFlightSingles > 0) return
        if (m == CaptureMode.UP && gate.pending > 0) {
            toast("Finishing queued photos — tap Ultra Pixel again in a moment")
            return
        }
        if (!gate.tryExclusive()) return
        noteFlash(m)
        specialJob = scope.launch {
            try {
                when (m) {
                    CaptureMode.NIGHT -> runNight()
                    CaptureMode.LONG_EXP -> runLongExposure()
                    CaptureMode.DOUBLE_EXP -> runDoubleExposure()
                    else -> runBurst(m)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Camera, storage and GPU all end here: the photo is lost, the camera goes on
                Log.w(TAG, "$m failed", e)
                toast(e.message ?: "The photo could not be taken")
            } finally {
                withContext(NonCancellable) {
                    night = null
                    longRun = null
                    live.onFrame = null
                    live.paused = false
                    setSpecial(null)
                    _fx.update { it.copy(frozenFrame = null, longPreview = null) }
                    _capture.update { it.copy(isCapturing = false, nightRemainingSec = 0.0, longElapsedSec = 0.0, longFrames = 0) }
                    gate.endExclusive()
                }
            }
        }
    }

    private fun shot(m: CaptureMode, o: DeviceCaptureOrientation = level.value.orientation): Shot {
        val t = checkNotNull(link.traits)
        val p = liveParams()
        return Shot(
            t, p.copy(aperture = p.aperture.copy(orientation = o.rawValue)), m, _telemetry.value.sceneTier,
            o.photoRotationAngle(t.info.front, t.info.sensorOrientation), t.info.front, _zoom.value.focalMM
        )
    }

    private fun rawBytes() = link.plan?.raw?.let { it.width * 2L * it.height } ?: 0
    private fun jpegBytes() = link.plan?.jpeg?.let { it.width.toLong() * it.height / 2 } ?: 0

    private fun flashFires() = _status.value.flash == FlashMode.ON && link.traits?.hasFlash == true && base.exposure == null

    private fun single(m: CaptureMode, isBurst: Boolean): Boolean {
        if (gate.isExclusive) return false
        val fast = m == CaptureMode.FAST
        val algo = if (fast) NormalAlgo.HARDWARE_ISP else settings.normalAlgo.value
        val needsRaw = algo != NormalAlgo.HARDWARE_ISP
        val saveRaw = settings.saveRawDng.value
        val wantsRaw = needsRaw || saveRaw
        val rawOk = wantsRaw && rawUsable()
        val flash = flashFires()
        val metered = exposure
        val wantedFrames = when {
            !rawOk -> 0
            algo != NormalAlgo.RAW_HDR || isBurst -> 1
            else -> LeicaLowLightPolicy.rawBurstFrameCount(metered.iso, metered.sec, flash)
        }
        // Whether highlights burn out is only known later, so there has to be room for the darker frames
        val mayDarken = rawOk && algo == NormalAlgo.RAW_HDR && !isBurst && !flash && base.exposure == null && link.traits?.info?.hasManualSensor == true
        val most = if (mayDarken) max(wantedFrames, RawCapturePolicy.HIGHLIGHT_FRAMES) + 1 else wantedFrames
        val room = if (most > 1) gate.framesThatFit(most, rawBytes()) else most
        val size = jpegBytes() + room * rawBytes()
        if (!gate.hasRoom(wantsRaw, size)) {
            toast("Processing queue full (${CaptureGate.depth(wantsRaw)}) — draining…")
            return false
        }
        gate.beginSingle(size)
        val s = shot(m)
        val develops = !fast && !isBurst && !s.params.aperture.enabled && gate.pending == 1 && settings.captureFX.value == CaptureFXStyle.FILM_DEVELOP
        val token = ++developToken
        val pressed = SystemClock.elapsedRealtime()
        feedback.shutter(isCurtain = !develops, isX2D = !s.params.body.isXPan)
        _fx.update {
            if (develops) it.copy(developPhase = 1) else it.copy(developPhase = 0, frozenFrame = null, curtainToken = it.curtainToken + 1)
        }
        if (develops) scope.launch {
            val frame = live.snapshot()
            if (token == developToken) _fx.update { if (it.developPhase == 1) it.copy(frozenFrame = frame) else it }
        }
        val controls = current()
        val limits = s.traits.info.limits
        scope.launch {
            try {
                val quality = if (fast || isBurst || needsRaw && rawOk) StillQuality.FAST else StillQuality.BEST
                val burnt = if (mayDarken) live.clippedShare() else 0f
                var rawCount = min(room, RawCapturePolicy.hdrFrames(wantedFrames, burnt))
                val specs = ArrayList<StillSpec>()
                if (rawCount > 1) {
                    val dark = if (mayDarken) {
                        val plan = RawCapturePolicy.planHdrBurst(
                            (metered.sec * 1e9).toLong(), metered.iso.roundToInt(), burnt, (limits.minSec * 1e9).toLong(), desiredFrames = rawCount
                        )
                        Exposure(plan.exposureTimeNs / 1e9, min(plan.iso.toFloat(), limits.maxIso))
                    } else null
                    repeat(rawCount) {
                        specs += StillSpec(false, true, StillQuality.MERGE, controls.copy(exposure = dark ?: controls.exposure, aeLock = true, awbLock = true), s.rotation)
                    }
                    if (dark != null && RawCapturePolicy.wantsLongFrame(rawCount, metered.product / dark.product)) {
                        val long = StillSpec(false, true, StillQuality.MERGE, controls.copy(exposure = longFor(metered, dark), aeLock = true, awbLock = true), s.rotation)
                        if (rawCount < room) {
                            specs += long
                            rawCount++
                        } else if (rawCount > 3) specs[specs.lastIndex] = long
                    }
                }
                if (flash) meterFlash()
                specs += StillSpec(true, rawCount == 1, quality, controls.copy(flash = flash, zeroLag = settings.zeroShutterLag.value && !flash), s.rotation)
                val shots = link.shoot(specs)
                val timeout = SHOT_LIMIT + (specs.sumOf { it.controls.exposure?.sec ?: 0.5 } * 1000).toLong()
                val jpeg = try {
                    link.await(shots.last(), timeout)
                } catch (e: PhotoRefusedException) {
                    Log.w(TAG, "photo refused, once more with plain settings", e)
                    val last = specs.last()
                    link.await(link.shoot(listOf(StillSpec(true, false, last.quality, last.controls, last.rotation, plain = true))).single(), timeout)
                }
                val raws = shots.mapNotNull { p -> if (!p.spec.raw) null else tryAwait(p, timeout)?.takeIf { it.raw != null } }
                if (flash) setSpecial(null)
                // A single frame is what the sensor metered, so nothing is missing
                val product = if (rawCount > 1) metered.product else 0.0
                val zoomed = !rawOk && link.plan?.raw != null
                enqueue(SingleJob(s, jpegBytes() + rawCount * rawBytes(), raws, jpeg, algo, product, saveRaw, settings.keepOriginal.value, zoomed), token.takeIf { develops }, pressed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "photo failed", e)
                if (flash) setSpecial(null)
                if (token == developToken) _fx.update { it.copy(developPhase = 0, frozenFrame = null) }
                toast(e.message ?: "The photo could not be taken")
            } finally {
                gate.endSingle(size)
            }
        }
        return true
    }

    private suspend fun tryAwait(p: PendingFrame, timeoutMs: Long): Frame? = try {
        link.await(p, timeoutMs)
    } catch (e: IOException) {
        Log.w(TAG, "a frame is missing", e)
        null
    }

    /** Lets the camera measure with a short pre-flash. */
    private suspend fun meterFlash() {
        setSpecial { it.copy(flash = true, aeLock = false) }
        // The torch has to be bright before the camera measures
        if (Controls.usesTorch(PhoneQuirks.current, link.traits?.aeModes.orEmpty())) delay(TORCH_WARM_UP)
        val frame = link.once(current()) {
            it[CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER] = CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
        }
        withTimeoutOrNull(FLASH_LIMIT) { states.first { it.first > frame && it.third in METERED_AE } }
    }

    fun startBurstCapture(m: CaptureMode) {
        if (m != CaptureMode.NORMAL && m != CaptureMode.FAST) return triggerCapture(m)
        onCamera {
            if (gate.isExclusive || !link.isRunning || trial?.isActive == true) return@onCamera
            stopBurst()
            val raw = m == CaptureMode.NORMAL && (settings.normalAlgo.value != NormalAlgo.HARDWARE_ISP || settings.saveRawDng.value)
            developToken++
            _fx.update { it.copy(developPhase = 0, frozenFrame = null) }
            _capture.update { it.copy(isBurst = true, burstCount = 0) }
            burstJob = scope.launch {
                while (gate.pending < CaptureGate.depth(raw) && single(m, isBurst = true)) {
                    _capture.update { it.copy(burstCount = it.burstCount + 1) }
                    delay(if (raw) 420 else 280)
                }
                _capture.update { it.copy(isBurst = false) }
            }
        }
    }

    fun stopBurstCapture() = onCamera { stopBurst() }

    private fun stopBurst() {
        burstJob?.cancel()
        burstJob = null
        if (_capture.value.isBurst || _capture.value.burstCount != 0) _capture.update { it.copy(isBurst = false, burstCount = 0) }
    }

    // --- HQ, HQ RAW, Ultra Pixel

    /** A shorter exposure when highlights burn out at [metered], else `null`. */
    private suspend fun darker(metered: Exposure, limits: SensorLimits): Exposure? {
        val burnt = live.clippedShare()
        val plan = RawCapturePolicy.planHdrBurst((metered.sec * 1e9).toLong(), metered.iso.roundToInt(), burnt, (limits.minSec * 1e9).toLong())
        return if (RawCapturePolicy.isBurnt(burnt)) Exposure(plan.exposureTimeNs / 1e9, min(plan.iso.toFloat(), limits.maxIso)) else null
    }

    /** As bright as [metered], with the noise of [dark]. */
    private fun longFor(metered: Exposure, dark: Exposure) = Exposure(metered.product / dark.iso, dark.iso)

    private suspend fun runBurst(m: CaptureMode) {
        val isUp = m == CaptureMode.UP
        val s0 = shot(m)
        val native = isUp && fullRoutes().isNotEmpty()
        feedback.shutter(isCurtain = true, isX2D = !s0.params.body.isXPan)
        val label = when {
            m == CaptureMode.HQ_RAW -> "HQ RAW · Burst"
            native -> "ULTRA PIXEL · ${_status.value.maxPhotoMP}MP Burst"
            isUp -> "ULTRA PIXEL · Burst"
            else -> "HQ · Multi-Frame Burst"
        }
        _capture.update { it.copy(isCapturing = true, hqFrames = 0, hqTarget = 0, progress = 0.05, label = label) }
        val seen = live.snapshot()
        _fx.update { it.copy(frozenFrame = seen) }
        val metered = exposure
        val dark = if (m == CaptureMode.HQ_RAW && rawUsable() && base.exposure == null && s0.traits.info.hasManualSensor) darker(metered, s0.traits.info.limits) else null
        var full = if (native) startFullRes() else null
        var held = false
        try {
            var taken: Int
            var frames: List<Frame>
            while (true) {
                val way = full
                val raw = rawUsable() && (m == CaptureMode.HQ_RAW || isUp && way == null && link.traits?.rawActive?.let(RawSuperRes::fits) == true)
                val byLight = LeicaLowLightPolicy.rawBurstFrameCount(metered.iso, metered.sec, false)
                val count = when {
                    isUp -> if (way != null) 4 else if (raw) gate.framesThatFit(6, rawBytes()) else 6
                    m == CaptureMode.HQ_RAW && raw -> gate.framesThatFit(RawCapturePolicy.hqFrames(byLight) + if (dark != null) 1 else 0, rawBytes())
                    // Four are enough in good light, where only detail is to be won
                    else -> if (byLight >= 4) 6 else if (s0.params.body.isXPan) 5 else 4
                }
                _capture.update { it.copy(hqFrames = 0, hqTarget = count, label = if (native && way == null) "ULTRA PIXEL · Burst" else label) }
                held = holdFocus(250)
                setSpecial { it.copy(aeLock = true, awbLock = true) }
                val quality = if (way != null) StillQuality.BEST else StillQuality.MERGE
                // One JPEG goes along with Ultra Pixel's RAW frames, in case they cannot be developed
                val long = if (dark != null && raw && RawCapturePolicy.wantsLongFrame(count - 1, metered.product / dark.product)) longFor(metered, dark) else null
                val specs = List(count) {
                    val x = if (long != null && it == count - 1) long else dark
                    StillSpec(!raw || isUp && it == 0, raw, quality, current().let { c -> if (x != null && raw) c.copy(exposure = x) else c }, s0.rotation, way?.full)
                }
                frames = expose(specs) { exposed ->
                    _capture.update {
                        val done = max(it.hqFrames, exposed)
                        it.copy(
                            hqFrames = done, progress = 0.40 * done / count,
                            label = if (done < count) it.label else if (isUp) "ULTRA PIXEL · Receiving Burst..." else "HQ · Receiving Burst..."
                        )
                    }
                    feedback.haptic(Haptic.LIGHT)
                }
                taken = count
                if (way == null) break
                if (isFull(frames, way.full)) {
                    fullMemory.worked(way.camera, way.full.way)
                    break
                }
                Log.w(TAG, "full resolution through $way did not deliver")
                fullMemory.failed(way.camera, way.full.way)
                setSpecial(null)
                if (held) releaseFocus()
                held = false
                full = startFullRes()
            }
            if (frames.isEmpty()) throw IOException("No burst frames captured")
            val size = frames.sumOf { (it.jpeg?.size ?: 0) + if (it.raw != null) rawBytes() else 0L }
            val job = MergeJob(s0, size, frames, taken, if (isUp && full == null) 2.0 else 1.0, if (dark != null) metered.product else 0.0)
            if (isUp) {
                // The largest pictures of the app: nothing else may be processed or taken meanwhile
                _capture.update { it.copy(label = "ULTRA PIXEL · Aligning & Merging...", progress = 0.56) }
                processor.announce(job, scope, seen)
                publish(processor.process(job), job.shot)
                _capture.update { it.copy(progress = 1.0) }
            } else {
                enqueue(job, seen = seen)
            }
        } finally {
            withContext(NonCancellable) {
                setSpecial(null)
                if (held) releaseFocus()
                if (native) endFullRes()
            }
        }
    }

    /** Takes [specs] and returns the photos that arrived. [onExposed] gets how many were exposed. */
    private suspend fun expose(specs: List<StillSpec>, onExposed: (Int) -> Unit = {}): List<Frame> {
        val spec = specs[0]
        val count = specs.size
        val shots = link.shoot(specs)
        for ((i, p) in shots.withIndex()) scope.launch {
            try {
                p.exposed.await()
            } catch (_: IOException) {
                return@launch
            }
            onExposed(i + 1)
        }
        val timeout = SHOT_LIMIT + (specs.sumOf { it.controls.exposure?.sec ?: exposure.sec } * 1000).toLong() + if (spec.fullRes != null) 6_000 else 0
        var missing = false
        return shots.mapNotNull { p ->
            // A way that does not work must not cost the full wait four times
            tryAwait(p, if (spec.fullRes != null && missing) 500 else timeout).also { if (it == null) missing = true }
        }.filter { it.jpeg != null || it.raw != null }
    }

    // --- full resolution

    /** Nothing is known yet about this phone's ways to the full resolution. */
    val wantsFullResTrial get() = fullMemory.isEmpty
    internal fun forgetFullResForTest() = fullMemory.forget()

    private val _fullResTest = MutableStateFlow<String?>(null)
    /** What the test in Settings found, or that it is running. */
    val fullResTest: StateFlow<String?> = _fullResTest

    /** Finds out which way to the full resolution works, with a picture nobody sees, and remembers it. */
    fun tryFullRes() = trial {
        val routes = fullRoutes()
        if (routes.isEmpty() || routes.any { fullMemory.best(it.camera) == it.full.way }) return@trial
        var way = startFullRes()
        while (way != null) {
            val from = lens to mode
            val worked = isFull(pictureNobodySees(way.full), way.full)
            if (worked) fullMemory.worked(way.camera, way.full.way)
            // The app was left, or the lens changed: that says nothing about this way
            if (worked || !wanted || from != lens to mode) break
            fullMemory.failed(way.camera, way.full.way)
            way = startFullRes()
        }
    }

    /** The test in Settings: forgets what is known and tries every way of the current lens, also after one has worked. */
    fun testFullRes() {
        _fullResTest.value = "Testing..."
        trial(onEnd = { if (_fullResTest.value?.startsWith("Testing") == true) _fullResTest.value = "Stopped. Try again with the viewfinder running." }) {
            fullMemory.forget()
            val lines = ArrayList<String>()
            val routes = fullRoutes()
            var found = false
            for ((n, way) in routes.withIndex()) {
                _fullResTest.value = "Testing way ${n + 1} of ${routes.size}..."
                val from = lens to mode
                val start = SystemClock.elapsedRealtime()
                val frames = if (start(way)) pictureNobodySees(way.full) else null
                if (!wanted || from != lens to mode) return@trial
                val seconds = String.format(java.util.Locale.US, "%.1f s", (SystemClock.elapsedRealtime() - start) / 1000.0)
                val size = frames?.firstOrNull()?.let(::pictureSize)
                val works = frames != null && isFull(frames, way.full)
                if (works && !found) fullMemory.worked(way.camera, way.full.way)
                if (!works) fullMemory.failed(way.camera, way.full.way)
                lines += "${if (works) "OK" else "NO"}  $way: " + when {
                    frames == null -> "session refused"
                    size == null -> "no picture"
                    works -> "$seconds${if (found) "" else ", used from now on"}"
                    else -> "only $size, $seconds"
                }
                found = found || works
            }
            if (routes.isEmpty()) lines += "This lens offers no way to its full resolution."
            link.traits?.let { lines += HardwareReport.sizes(it) + HardwareReport.makersValues(it) + HardwareReport.makersKeys(it) }
            _fullResTest.value = lines.joinToString("\n")
        }
    }

    private fun trial(onEnd: () -> Unit = {}, block: suspend () -> Unit) = onCamera {
        if (trial?.isActive == true || gate.isExclusive) return@onCamera onEnd()
        trial = scope.launch {
            try {
                withTimeoutOrNull(READY_LIMIT) { while (!ready()) delay(20) } ?: return@launch
                if (gate.pending > 0 || mode == CaptureMode.LONG_EXP) return@launch
                block()
                Log.i(TAG, "full resolution: $fullMemory")
            } catch (e: IOException) {
                Log.w(TAG, "full-resolution trial ended", e)
            } finally {
                withContext(NonCancellable) { endFullRes() }
                onEnd()
            }
        }
    }

    private suspend fun pictureNobodySees(full: FullRes) = expose(listOf(StillSpec(true, false, StillQuality.BEST, current(), 0, full)))

    /**
     * The ways of the current lens that may work, the best first. Only cameras that show the lens's own view, not a crop
     * of another.
     */
    private fun fullRoutes(): List<FullRoute> = lens?.routes.orEmpty().filter { it.zoomAtNative == 1.0 }
        .flatMap { r -> traits[r.camera.id]?.fullRes.orEmpty().map { FullRoute(r, it) } }
        .filter { !fullMemory.isOut(it.camera, it.full.way) }.sortedBy { fullMemory.rank(it.camera, it.full.way) }

    /** Starts the first full-resolution session this phone accepts. `null`: none, and the normal session runs. */
    private suspend fun startFullRes(): FullRoute? {
        while (true) {
            val next = fullRoutes().firstOrNull() ?: break
            val from = lens to mode
            if (start(next)) return next
            if (!wanted || from != lens to mode) break
            Log.w(TAG, "full resolution through $next refused")
            fullMemory.failed(next.camera, next.full.way)
        }
        endFullRes()
        return null
    }

    private suspend fun start(way: FullRoute): Boolean {
        fullRoute = way
        restart()
        joinBringUp()
        return link.plan?.fullRes == way.full && link.traits?.id == way.camera
    }

    private suspend fun endFullRes() {
        if (fullRoute == null) return
        fullRoute = null
        restart()
        joinBringUp()
    }

    /** Also waits for a newer start that replaced the one under way. */
    private suspend fun joinBringUp() {
        do {
            val job = bringUpJob
            job?.join()
        } while (job !== bringUpJob)
    }

    /** Some phones accept the request and still send the normal photo. */
    private fun isFull(frames: List<Frame>, full: FullRes): Boolean {
        val size = frames.firstOrNull()?.let(::pictureSize) ?: return false
        return size.width.toLong() * size.height >= full.size.width.toLong() * full.size.height * 9 / 10
    }

    private fun pictureSize(frame: Frame): Size? {
        val jpeg = frame.jpeg ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        return if (o.outWidth > 0) Size(o.outWidth, o.outHeight) else null
    }

    // --- night

    private class NightRun(@Volatile var stop: Boolean = false, var frames: Int = 0)

    private fun finishNight() {
        val n = night ?: return
        n.stop = true
        feedback.haptic(Haptic.MEDIUM)
        _capture.update { it.copy(label = if (n.frames > 0) "FINISHING NIGHT STACK..." else "FINISHING 1ST FRAME...") }
    }

    private suspend fun runNight() {
        val run = NightRun().also { night = it }
        val seconds = settings.nightSeconds.value
        val tripod = level.value.isTripodSteady
        val s = shot(CaptureMode.NIGHT)
        val camera = s.traits.info
        val raw = rawUsable()
        feedback.shutter(isCurtain = true, isX2D = !s.params.body.isXPan)
        val kind = if (raw) "16-bit Bayer RAW" else "OIS"
        _capture.update {
            it.copy(
                isCapturing = true, nightRemainingSec = seconds.toDouble(), nightFrames = 0, progress = 0.04,
                label = if (tripod) "NIGHT · $kind Tripod" else "NIGHT · $kind Stack"
            )
        }
        val seen = live.snapshot()
        _fx.update { it.copy(frozenFrame = seen) }
        live.paused = true
        val began = SystemClock.elapsedRealtime()
        val clock = scope.launch {
            while (isActive && !run.stop) {
                val left = max(0.0, seconds - (SystemClock.elapsedRealtime() - began) / 1000.0)
                _capture.update { it.copy(nightRemainingSec = left) }
                delay(80)
            }
        }
        // While the lens settles anyway
        val watched = if (camera.hasManualSensor && base.exposure == null) scope.async { watchMotion() } else null
        val held = holdFocus(700)
        try {
            val motion = watched?.await()
            val slow = if (camera.hasManualSensor) {
                ExposurePlans.night(exposure, camera.limits, tripod, _zoom.value.zoom, _telemetry.value.sceneTier, camera.hasOis, motion)
            } else null
            Log.i(TAG, "night: $motion, tripod $tripod, ${exposure.label} -> ${slow?.label}")
            val frameSize = if (raw) rawBytes() else jpegBytes()
            // One more for the short frame
            val target = max(1, gate.framesThatFit(ExposurePlans.nightFrames(slow != null, seconds, tripod, slow?.sec ?: 0.1) + 1, frameSize) - 1)
            val controls = base.copy(exposure = slow ?: base.exposure, aeLock = true, awbLock = true)
            val spec = StillSpec(!raw, raw, StillQuality.MERGE, controls, s.rotation)
            val timeout = SHOT_LIMIT + ((slow?.sec ?: 0.2) * IN_FLIGHT * 1000).toLong()
            val deadline = began + (max(seconds, 2) + 3) * 1000L
            val taken = ArrayList<Frame>()
            val waiting = ArrayDeque<PendingFrame>()
            var attempts = 0
            while (taken.size < target && SystemClock.elapsedRealtime() < deadline && !(run.stop && taken.isNotEmpty())) {
                // Several requests ahead, so that the sensor never waits for the app
                // Even a photo that is stopped at once gets its first frame
                while ((!run.stop || attempts == 0) && waiting.size < IN_FLIGHT && taken.size + waiting.size < target && attempts < target + 4) {
                    waiting += link.shoot(listOf(spec))
                    attempts++
                }
                val f = tryAwait(waiting.removeFirstOrNull() ?: break, timeout) ?: continue
                if (raw && f.raw == null || !raw && f.jpeg == null) continue
                if (taken.isNotEmpty() && !sameExposure(taken[0], f)) continue
                taken += f
                run.frames = taken.size
                _capture.update { it.copy(nightFrames = taken.size, progress = min(0.72, 0.72 * taken.size / max(1, target))) }
                if (!run.stop) feedback.haptic(Haptic.LIGHT)
            }
            waiting.forEach { link.drop(it, "not needed") }
            if (taken.isEmpty()) throw IOException("No night frames captured")
            var highlight: Frame? = null
            if (!run.stop && slow != null) {
                val short = ExposurePlans.nightHighlight(slow, camera.limits, _zoom.value.zoom)
                // Like the others, because the maker's finished picture has other colours and an unknown brightness
                highlight = tryAwait(link.shoot(listOf(StillSpec(!raw, raw, StillQuality.MERGE, controls.copy(exposure = short), s.rotation)))[0], timeout)
            }
            enqueue(NightJob(s, (taken.size + if (highlight != null) 1 else 0) * frameSize, taken, highlight, tripod), seen = seen)
        } finally {
            clock.cancel()
            watched?.cancel()
            withContext(NonCancellable) { if (held) releaseFocus() }
        }
    }

    /** Movement in the viewfinder during the next moments, or `null` when it cannot be told. */
    private suspend fun watchMotion(): SceneMotion? {
        val meter = MotionMeter()
        try {
            live.onSmallFrame = { gray, timeNs -> meter.add(gray, timeNs) }
            delay(MOTION_MS)
        } finally {
            live.onSmallFrame = null
        }
        return live.idle { meter.result() }
    }

    private fun sameExposure(a: Frame, b: Frame): Boolean {
        fun sec(f: Frame) = (f.result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L) / 1e9
        fun iso(f: Frame) = (f.result[CaptureResult.SENSOR_SENSITIVITY] ?: 0).toFloat()
        return LeicaLowLightPolicy.withinExposureProductGate(sec(a), iso(a), sec(b), iso(b), 0.12)
    }

    // --- long exposure

    private class LongRun {
        val finish = CompletableDeferred<Unit>()
        val tally = FrameTally()
    }

    /** How the last long exposure went, for the hardware report. */
    @Volatile
    private var longReport: String? = null

    private fun finishLongExposure() {
        longRun?.finish?.complete(Unit)
    }

    private suspend fun runLongExposure() {
        val run = LongRun().also { longRun = it }
        if (mode != CaptureMode.LONG_EXP) {
            mode = CaptureMode.LONG_EXP
            restart()
        }
        bringUpJob?.join()
        if (!link.isRunning) throw IOException("The camera is not ready")
        val scene = settings.longExpMode.value
        val seconds = settings.longExpSeconds.value.toDouble()
        val o = level.value.orientation
        val s = shot(CaptureMode.LONG_EXP, o)
        val stream = link.plan!!.preview
        // No larger than the frames: more pixels would only cost memory
        val (w, h) = ExposurePlans.longExposureSize(s.params.body, o, min(LongExposureAccumulator.frameEdge(app, scene), max(stream.width, stream.height)))
        val steady = level.value.isTripodSteady
        val fixed = if (s.traits.info.hasManualSensor) base.exposure?.let { ExposurePlans.LongPlan(it) }
            ?: ExposurePlans.longExposure(scene, exposure, s.traits.info.limits, steady, live.clippedShare(), seconds) else null
        val x = fixed?.exposure
        val pace = LongExposureAccumulator.pace(app)
        val stack = LongExposureAccumulator(app, w, h, scene, x?.iso ?: exposure.iso, fixed?.gain ?: 1f)
        val title = scene.fullTitle.uppercase()
        feedback.shutter(isCurtain = true, isX2D = false)
        _capture.update {
            it.copy(
                isCapturing = true, longElapsedSec = 0.0, longTargetSec = seconds, longFrames = 0, progress = 0.0,
                label = (if (seconds > 0) "$title · ${seconds.toInt()}s" else "$title · BULB") + (x?.let { " · ${it.label}" } ?: "")
            )
        }
        _fx.update { it.copy(longPreview = live.snapshot()) }
        val exif = liveExif(s).let { e -> if (x != null) e.copy(exposureTime = x.sec, iso = x.iso.roundToInt()) else e }
        val held = holdFocus(700)
        // One frame waits while the GPU prepares it, so that the processor need not. Only for the viewfinder's thread
        var waiting: LongExposureAccumulator.Prepared? = null
        try {
            val sharp = sharpPhoto(s, scene, run)
            val every = (pace.interval(scene, x?.sec ?: 0.0, w, h) * 1e9).toLong()
            setSpecial { if (x != null) it.copy(exposure = x, frameNs = every, ev = 0f, awbLock = true, aeLock = false) else it.copy(awbLock = true, aeLock = true) }
            if (x != null) awaitExposure(x)
            val began = SystemClock.elapsedRealtime()
            val pacer = LongExposurePacer()
            var work = 0L
            var worked = 0
            var previewCost = 0.0
            live.onFrame = { gpu, frame, time ->
                try {
                    val start = System.nanoTime()
                    val next = stack.prepare(gpu, uprightCrop(gpu, frame, o, s.params), level.value.isTripodSteady)
                    val ready = waiting
                    waiting = next
                    ready?.let { stack.addFrame(gpu, it) }
                    run.tally.used(time)
                    val count = stack.frameCount
                    _capture.update { it.copy(longFrames = count) }
                    if (pacer.wantsPreview((SystemClock.elapsedRealtime() - began) / 1000.0, previewCost)) stack.preview(gpu)?.use { p ->
                        val from = System.nanoTime()
                        val turned = FrameGeometry.toPortraitScreen(o)
                        val bitmap = if (turned == 1) gpu.download(p) else RawDeveloper.applyOrientationShader(gpu, p, turned).use { gpu.download(it) }
                        _fx.update { it.copy(longPreview = bitmap) }
                        previewCost = (System.nanoTime() - from) / 1e9
                    }
                    // The first frames are lined up thoroughly, which says nothing about the rest
                    if (run.tally.count > 3) {
                        work += System.nanoTime() - start
                        worked++
                    }
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "long exposure frame lost", e)
                }
            }
            val limit = if (seconds > 0) seconds else 60.0
            // Stopped at once: one frame has to come in all the same
            while (!run.finish.isCompleted || stack.frameCount == 0) {
                val t = (SystemClock.elapsedRealtime() - began) / 1000.0
                _capture.update { it.copy(longElapsedSec = t, progress = if (seconds > 0) min(0.8, 0.8 * t / seconds) else 0.0) }
                if (t >= limit) break
                if (run.finish.isCompleted) {
                    if (t > 2) break
                    delay(30)
                } else {
                    withTimeoutOrNull(60) { run.finish.await() }
                }
            }
            live.onFrame = null
            GpuContext.preview.submit {
                waiting?.let { stack.addFrame(this, it) }
                waiting = null
            }
            val ms = work / 1e6 / max(1, worked)
            pace.learn(scene, worked, ms, w, h)
            longReport = "%d of %d frames, %d×%d, %.0f ms exposed every %.0f ms, %.0f ms work each".format(
                stack.frameCount, run.tally.offered, w, h, (x?.sec ?: exposure.sec) * 1000, run.tally.everyMs, ms
            )
            setSpecial(null)
            _capture.update { it.copy(label = "Rendering ${scene.fullTitle}...", progress = 0.80) }
            // Runs on the viewfinder's GL thread, so after its last frame
            Log.i(TAG, "long exposure ${x?.label ?: "auto"}: $longReport; ${stack.describe()}")
            publish(processor.longExposure(GpuContext.preview, stack, s, scene, exif, sharp), s)
        } finally {
            live.onFrame = null
            withContext(NonCancellable) {
                GpuContext.preview.submit {
                    waiting?.close()
                    stack.close()
                }
                if (held) releaseFocus()
            }
        }
    }

    /** The photo that gives still things their detail, taken before the exposure begins. The exposure works without it too. */
    private suspend fun sharpPhoto(s: Shot, scene: LongExposureMode, run: LongRun): Frame? {
        if (!LongExposureAccumulator.takesSharpPhoto(scene) || link.plan?.jpeg == null || run.finish.isCompleted) return null
        return try {
            link.await(link.shoot(listOf(StillSpec(true, false, StillQuality.BEST, current().copy(flash = false), s.rotation)))[0], SHARP_LIMIT)
        } catch (e: IOException) {
            Log.w(TAG, "no sharp photo for the long exposure", e)
            null
        }
    }

    /** Frames already on their way still have the old exposure, and one bright frame would spoil every trail. */
    private suspend fun awaitExposure(x: Exposure) {
        withTimeoutOrNull(1_500) { lastResult.first { abs(it.sec - x.sec) <= x.sec * 0.1 && abs(it.iso - x.iso) <= max(2f, x.iso * 0.1f) } }
            ?: Log.w(TAG, "the camera uses ${lastResult.value.label} instead of ${x.label}")
        delay((2 * max(34.0, x.sec * 1000)).toLong())
    }

    private fun uprightCrop(gpu: Gpu, frame: GpuImage, o: DeviceCaptureOrientation, p: RenderParams): GpuImage {
        val turn = FrameGeometry.toUpright(o)
        val upright = if (turn == 1) frame else frame.use { RawDeveloper.applyOrientationShader(gpu, it, turn) }
        val r = ImagePipeline.cropToBody(upright.width, upright.height, p.body)
        if (r.width() == upright.width && r.height() == upright.height) return upright
        return upright.use { CiOps.crop(gpu, it, r.left, r.top, r.width(), r.height()) }
    }

    private fun liveExif(s: Shot): ExifMetadata = ExifMetadata(
        make = Build.MANUFACTURER, model = Build.MODEL, focal35 = s.focalMM, fNumber = _telemetry.value.aperture,
        exposureTime = exposure.sec.takeIf { measured }, iso = exposure.iso.roundToInt().takeIf { measured },
        dateTime = ExifMetadata.formatExifDate(System.currentTimeMillis())
    ).withTags()

    // --- double exposure

    private suspend fun runDoubleExposure() {
        val before = _first.value
        val o = before?.orientation ?: level.value.orientation
        val s = shot(CaptureMode.DOUBLE_EXP, o)
        val flash = flashFires()
        feedback.shutter(isCurtain = true, isX2D = !s.params.body.isXPan)
        _capture.update { it.copy(isCapturing = true, label = "") }
        _fx.update { it.copy(curtainToken = it.curtainToken + 1) }
        if (flash) meterFlash()
        val frame = link.await(link.shoot(listOf(StillSpec(true, false, StillQuality.BEST, base.copy(flash = flash), s.rotation)))[0], SHOT_LIMIT + 1_000)
        setSpecial(null)
        val image = withContext(Dispatchers.Default) { processor.decode(s, frame) }
        // Cleared while the second picture was taken: this one becomes the first
        val first = _first.value
        if (first == null) {
            _first.value = FirstExposure(image, o)
            return
        }
        publish(processor.doubleExposure(first.image, image, s, processor.exif(s, frame)), s)
        _first.value = null
    }

    fun clearDoubleExposure() {
        _first.value = null
    }

    // --- video

    /** Reduces the noise of recordings afterwards. */
    val cleaner = VideoCleaner(app, scope, isBusy = { gate.pending > 0 || _capture.value.isCapturing }, isWatched = { link.isRunning })
    private var cleansWith = VideoDenoise.OFF

    private val videoPrefs = app.getSharedPreferences("video_speed", Context.MODE_PRIVATE)
    private fun refusal(t: CameraTraits, size: VideoSize?, fps: Int, whole: Boolean) = "no_${t.id}_${size}_$fps${if (whole) "_whole" else ""}"

    /** The lens did not reach the chosen rate: remember that, and go on with what it can do. */
    private fun tooSlow(t: CameraTraits, plan: VideoPlan, real: Int) {
        if (stage?.plan != plan) return
        Log.i(TAG, "camera ${t.id} gives $real instead of ${plan.fps} frames a second; ${t.speeds()}")
        videoPrefs.edit().putBoolean(refusal(t, plan.size, plan.fps, plan.whole), true).apply()
        offers.remove(t.id)
        if (plan.whole) toast("The full sensor is too slow on this lens at ${plan.size?.label ?: "this size"}: ${plan.shape.label} is cut from 16:9")
        else toast("This lens gives other apps only $real frames a second at ${plan.size?.label ?: "this size"}")
        videoParamsChanged()
    }

    private fun offer(t: CameraTraits) = offers.getOrPut(t.id) {
        t.videoOffer(
            { size, fps, whole -> videoPrefs.getBoolean(refusal(t, size, fps, whole), false) },
            // A frame of the whole sensor in 4K takes 100 MB on the GPU, and several are under way
            if (memory < 7_000_000_000L) VideoSize.HD else VideoSize.UHD
        ) { size, fps ->
            VideoCodec.entries.any { c ->
                val film = VideoCut.of(size, if (size.long * 9 == size.short * 16) VideoShape.WIDE else VideoShape.SENSOR) { VideoEncoder.encodes(c, it.long, it.short, fps) }.film
                VideoEncoder.encodes(c, film.long, film.short, fps)
            }
        }
    }

    /** What was chosen, then with less and less of what phones may refuse. */
    private fun videoPlans(t: CameraTraits): List<StreamPlan> {
        val o = offer(t)
        fun plan(p: VideoParams, o: VideoOffer, tenBit: Boolean): VideoPlan {
            val v = VideoPlan.of(p, o, tenBit)
            val size = t.videoStream(v.size, v.whole)
            fun cut(c: VideoCodec) = VideoCut.of(Pixels(size.width, size.height), v.shape) { VideoEncoder.encodes(c, it.long, it.short, v.fps) }
            fun works(c: VideoCodec) = cut(c).film.let { VideoEncoder.encodes(c, it.long, it.short, v.fps) }
            val other = VideoCodec.entries.first { it != v.codec }
            return if (works(v.codec) || !works(other)) v.copy(cut = cut(v.codec)) else v.copy(codec = other, tenBit = false, cut = cut(other))
        }
        val plainer = o.copy(whole = emptyMap(), hlg = false, makerSteady = false)
        return listOf(
            plan(videoParams, o, VideoEncoder.encodes10), plan(videoParams, o.copy(whole = emptyMap()), VideoEncoder.encodes10), plan(videoParams, o.copy(makerSteady = false), VideoEncoder.encodes10),
            plan(videoParams, plainer, VideoEncoder.encodes10), plan(videoParams.copy(fps = min(30, videoParams.fps)), plainer, VideoEncoder.encodes10),
            plan(videoParams.copy(size = VideoSize.HD, fps = 30, curve = VideoCurve.STANDARD), plainer, false)
        ).distinct().map { StreamPlan(t.videoStream(it.size, it.whole), null, null, video = it) }
    }

    private fun videoParamsChanged() {
        if (mode != CaptureMode.VIDEO) return
        stage?.tryAgain()
        if (!videoParams.tracking) stage?.unfollow()
        val t = link.traits
        // Everything the session depends on is part of the plan; the rest is read for every frame
        if (!_video.value.isRecording && t != null && link.isRunning && videoPlans(t).first() != link.plan) restart()
    }

    private var usualLight: DoubleArray? = null

    private fun openStage(t: CameraTraits) {
        val plan = link.plan?.video
        if (plan == null) {
            closeStage()
            return
        }
        if (stage?.plan != plan || stageCamera !== t) {
            closeStage()
            val i = t.info
            val camera = StageCamera(
                t.id, i.front, i.sensorOrientation, t.realtime, t.activeArray.height().toDouble() / t.activeArray.width(), t.activeArray.width(), t.reportsLensShift
            )
            stage = VideoStage(app, live.context, plan, camera, ::frameLook, { s -> onCamera { subjectMoved(s) } }, ::toast, { real -> onCamera { tooSlow(t, plan, real) } }, usualLight)
            usualLight = null
            stageCamera = t
            live.onVideo = stage!!::frame
        }
        aimStage()
        _video.update { it.copy(offer = offer(t), plan = plan) }
    }

    private fun closeStage() {
        val old = stage ?: return
        live.onVideo = null
        stage = null
        stageCamera = null
        old.close()
        _video.value = VideoUi()
    }

    /** Tells the stabilisation how much of the world is in the picture. */
    private fun aimStage() {
        val s = stage ?: return
        val l = lens ?: return
        s.zoom = localZoom(l)
        s.focal = l.focalMM / WIDTH_35 * s.zoom
    }

    private fun sensorLies() = (link.traits?.info?.sensorOrientation ?: 90) % 180 != 0

    private fun frameLook() = FrameLook(liveParams(), exposure.iso, videoParams, uprightTurns(), link.traits?.let { 2f.pow(current().protection(it)) } ?: 1f)

    private fun uprightTurns() = when (level.value.orientation) {
        DeviceCaptureOrientation.PORTRAIT -> 0
        DeviceCaptureOrientation.LANDSCAPE_RIGHT -> 1
        DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN -> 2
        DeviceCaptureOrientation.LANDSCAPE_LEFT -> 3
    }

    private fun frameReport(r: TotalCaptureResult) = FrameReport(
        r[CaptureResult.SENSOR_TIMESTAMP] ?: 0, r[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 10_000_000, r[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW] ?: 20_000_000,
        r[CaptureResult.STATISTICS_OIS_SAMPLES]?.map { Triple(it.timestamp, it.xshift, it.yshift) }.orEmpty()
    )

    /** The focus goes with the subject; the lens is not asked more than five times a second. */
    private fun subjectMoved(s: Subject?) {
        val plan = stage?.plan ?: return
        val (wide, high) = plan.kept(sensorLies())
        _video.update { v ->
            v.copy(subject = s?.let {
                it.copy(box = SubjectBox(plan.inView(it.box.x, wide), plan.inView(it.box.y, high), (it.box.width / (1 - 2 * plan.margin) / wide).toFloat(), (it.box.height / (1 - 2 * plan.margin) / high).toFloat()))
            })
        }
        val f = focusUi.value
        if (f.isTapActive || f.isLocked || base.focus != Focus.Continuous) return
        if (s == null) {
            subjectAt = 0
            if (base.point != null) updateBase { it.copy(point = null, pointFocusOnly = false) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        // While it is hidden the last good place is a better guess
        if (!s.isSure || now - subjectAt < 200) return
        val view = live.frameAspect
        val p = FrameGeometry.viewToSensor(s.box.x * view * 1000, s.box.y * 1000, view * 1000, 1000f, view, _status.value.isFront, link.traits?.info?.sensorOrientation ?: 90)
        val old = base.point
        if (old != null && abs(old.first - p.first) < 0.02f && abs(old.second - p.second) < 0.02f) return
        subjectAt = now
        // A tapped subject is also exposed for, like any tap. A face found by itself must not make the film brighter and darker
        updateBase { it.copy(point = p, pointFocusOnly = !s.chosen) }
    }

    /** Another lens or camera would tear the film. */
    private fun keepsLens(): Boolean {
        if (!_video.value.isRecording) return false
        toast("The lens can change after the recording")
        return true
    }

    private fun recordingKeepsLens(zoom: Double): Boolean {
        val l = lens ?: return false
        return _video.value.isRecording && zoom < l.displayZoom * 0.99 && keepsLens()
    }

    /** While recording: closer with the same lens. */
    private fun zoomFilm(zoom: Double) {
        val l = lens ?: return
        val r = route ?: return
        val least = if (_status.value.macro) MACRO_ZOOM.start else l.displayZoom
        publishZoom(zoom.coerceIn(least, max(least, min(_status.value.maxZoom, l.displayZoom * l.digitalZoom))))
        updateBase { it.copy(zoom = localZoom(l) * r.zoomAtNative) }
        aimStage()
    }

    private fun toggleRecording() {
        if (filming.isLocked) return
        scope.launch { if (_video.value.isRecording) endVideo() else beginVideo() }
    }

    private suspend fun beginVideo() = filming.withLock {
        val s = stage ?: return@withLock
        val t = link.traits ?: return@withLock
        val stream = link.plan?.preview ?: return@withLock
        if (freeSpace() < LEAST_SPACE) return@withLock toast("Not enough storage for a video")
        _video.update { it.copy(isBusy = true) }
        // Before the microphone listens
        feedback.haptic(Haptic.HEAVY)
        cleansWith = videoParams.denoise
        cleaner.makeRoom()
        try {
            s.start(s.plan.cut?.film ?: Pixels(stream.width, stream.height), level.value.orientation.photoRotationAngle(t.info.front, t.info.sensorOrientation), videoParams.lowCut, videoParams.bitrate * if (cleansWith == VideoDenoise.OFF) 1.0 else VideoCleaner.RECORD_QUALITY)
            _video.update { it.copy(isRecording = true, isPaused = false, seconds = 0.0, hasSound = s.hasSound) }
            if (!s.hasSound) toast("Recording without sound")
            tapeJob = scope.launch { watchTape(s) }
        } catch (e: IOException) {
            cleaner.recordingEnded()
            Log.w(TAG, "video did not start", e)
            toast(e.message ?: "The recording could not start")
        } finally {
            _video.update { it.copy(isBusy = false) }
        }
    }

    /** Time and level for the screen, and everything that has to end a recording by itself. */
    private suspend fun watchTape(s: VideoStage) {
        val power = app.getSystemService(PowerManager::class.java)
        var n = 0
        var relaxed = false
        while (true) {
            _video.update { it.copy(seconds = s.lengthNs() / 1e9, sound = s.soundLevel, isPaused = s.isPaused) }
            val why = when {
                s.failure != null -> "The recording had to stop"
                n % 20 == 0 && freeSpace() < LEAST_SPACE -> "Storage full: the video was saved"
                android.os.Build.VERSION.SDK_INT < 30 && s.bytes > OLD_FILE_LIMIT -> "Longest file reached: the video was saved"
                power.currentThermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> "The phone is too hot: the video was saved"
                else -> null
            }
            if (why != null) {
                s.failure?.let { Log.w(TAG, "recording ended by itself", it) }
                scope.launch { endVideo(why) }
                return
            }
            if (!relaxed && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                relaxed = true
                s.relax()
                toast("The phone gets hot: blur and portrait pause")
            }
            n++
            delay(100)
        }
    }

    private suspend fun endVideo(why: String? = null) = withContext(NonCancellable) {
        filming.withLock {
            val s = stage?.takeIf { it.isRecording } ?: return@withLock
            tapeJob?.cancel()
            _video.update { it.copy(isBusy = true) }
            val saved = try {
                s.stop()
            } finally {
                _video.update { it.copy(isBusy = false, isRecording = false, isPaused = false, seconds = 0.0, sound = 0f) }
            }
            feedback.haptic(Haptic.MEDIUM)
            why?.let(::toast)
            if (saved == null) toast("Nothing was recorded") else {
                _videos.tryEmit(saved)
                val p = s.plan
                if (cleansWith != VideoDenoise.OFF) cleaner.add(CleaningJob(saved.uri.toString(), cleansWith, p.codec, p.curve, p.fps, p.tenBit, videoParams.bitrate))
            }
            cleaner.recordingEnded()
            if (gate.pending == 0) PhotoQueueService.stop()
        }
    }

    private val _videos = MutableSharedFlow<SavedVideo>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Every finished recording. */
    internal val videos: SharedFlow<SavedVideo> = _videos.asSharedFlow()

    fun pauseRecording() = onCamera {
        val s = stage?.takeIf { it.isRecording } ?: return@onCamera
        if (s.isPaused) s.resume() else s.pause()
        feedback.haptic(Haptic.MEDIUM)
        _video.update { it.copy(isPaused = s.isPaused) }
    }

    /** The picture of the moment, beside a recording or without one. */
    fun photoFromVideo() {
        scope.launch {
            val s = stage ?: return@launch
            val o = level.value.orientation
            val seen = s.photo() ?: return@launch
            val shot = shot(CaptureMode.VIDEO, o)
            try {
                val photo = withContext(Dispatchers.Default) {
                    val m = Matrix().apply {
                        if (shot.traits.info.front) postScale(-1f, 1f)
                        postRotate(if (shot.traits.info.front) uprightTurns() * -90f else uprightTurns() * 90f)
                    }
                    Bitmap.createBitmap(seen, 0, 0, seen.width, seen.height, m, true)
                }
                MediaExport.savePhoto(app, photo, liveExif(shot), "Video")
                _last.value = LastPhoto(reduced(photo), null, shot.params, liveExif(shot))
                toast("Photo saved")
            } catch (e: IOException) {
                toast(e.message ?: "The photo could not be saved")
            }
        }
    }

    private fun freeSpace(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: IllegalArgumentException) {
        Long.MAX_VALUE
    }

    // --- processing

    private fun enqueue(job: PhotoJob, develop: Int? = null, pressed: Long = 0, seen: Bitmap? = null) {
        gate.jobQueued(job.size)
        processor.announce(job, scope, seen)
        jobs.trySend(QueuedJob(job, develop, pressed))
    }

    private suspend fun work(q: QueuedJob) {
        try {
            val d = processor.process(q.job)
            val picture = reduced(d.photo)
            if (q.develop != null) develop(q, picture)
            publish(d, q.job.shot, picture)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Storage, GPU or codec: one photo is lost, the queue goes on
            failed(q, e)
        } catch (e: OutOfMemoryError) {
            failed(q, IOException("Not enough memory for this photo", e))
        } finally {
            gate.jobDone(q.job.size)
            if (gate.pending == 0) PhotoQueueService.stop()
        }
    }

    private fun failed(q: QueuedJob, e: Exception) {
        Log.e(TAG, "a photo was lost", e)
        toast(e.message ?: "The photo could not be processed")
        if (q.develop == developToken) _fx.update { it.copy(developPhase = 0, frozenFrame = null) }
    }

    /** Film Develop: the frozen frame turns into the finished photo, unless another photo was started. */
    private suspend fun develop(q: QueuedJob, picture: Bitmap) {
        fun valid() = q.develop == developToken && gate.pending <= 1
        suspend fun phase(n: Int, ms: Long, frame: Bitmap? = null) {
            if (!valid()) return
            _fx.update { it.copy(developPhase = n, frozenFrame = frame ?: it.frozenFrame) }
            delay(ms)
        }
        if (valid()) delay(max(0, 650 - (SystemClock.elapsedRealtime() - q.pressed)))
        phase(2, 140)
        phase(3, 720, picture)
        phase(4, 220)
        if (q.develop == developToken) _fx.update { it.copy(developPhase = 0, frozenFrame = null) }
    }

    private suspend fun publish(d: Developed, s: Shot, picture: Bitmap? = null) {
        val small = picture ?: withContext(Dispatchers.Default) { reduced(d.photo) }
        // The library already has the ungraded picture; a second one in memory would cost 50 MB
        _last.value = LastPhoto(small, d.master.takeIf { !settings.saveToAuriLibrary.value }, s.params, d.exif)
        d.note?.let(::toast)
        if (s.mode != CaptureMode.NORMAL && s.mode != CaptureMode.FAST) feedback.haptic(if (s.mode == CaptureMode.NIGHT) Haptic.HEAVY else Haptic.MEDIUM)
    }

    private fun reduced(b: Bitmap): Bitmap {
        val k = 1600.0 / max(b.width, b.height)
        return if (k >= 1) b else Bitmap.createScaledBitmap(b, max(1, (b.width * k).roundToInt()), max(1, (b.height * k).roundToInt()), true)
    }

    /** The current viewfinder frame without the look. */
    internal suspend fun snapshotForTest(): Bitmap? = live.snapshot()
    internal val framesDrawnForTest: Long get() = live.framesDrawn

    // --- reports

    /** One screen of text for support questions. */
    fun hardwareReport(): String = HardwareReport.summary(app, _status.value, lenses, route, link.traits, focusUi.value, settings, fullMemory.toString()) + (stage?.let { "\nVideo: ${it.describe()}\nVideo speed: ${link.traits?.speeds()}" } ?: "") + VideoNotes.all(app).joinToString("") { "\nRecorded $it" } + (longReport?.let { "\nLast long exposure: $it" } ?: "")

    /** Everything the cameras say about themselves, to copy. Without personal data. */
    fun cameraReport(): String = HardwareReport.cameras(manager)

    private companion object {
        const val TAG = "AuriCamera"
        /** Modes whose pictures come in other sizes than those of the rest. */
        val OWN_STREAMS = setOf(CaptureMode.LONG_EXP, CaptureMode.VIDEO)
        const val LEAST_SPACE = 300_000_000L
        /** Android 10 writes no larger file. */
        const val OLD_FILE_LIMIT = 3_900_000_000L
        /** Width of a 4:3 sensor whose diagonal is that of a 35 mm frame. */
        const val WIDTH_35 = 34.6
        const val VIEW = 1440
        const val FRONT_ZOOM = 10.0
        val MACRO_ZOOM = 0.5..3.0
        const val IN_FLIGHT = 4
        const val READY_LIMIT = 3_000L
        const val SHOTS_LIMIT = 3_000L
        const val FIRST_PICTURE = 2_500L
        const val USUAL_LIGHT = 4_000L
        const val SHOT_LIMIT = 6_000L
        /** Long enough for four frames of a dark viewfinder. */
        const val MOTION_MS = 400L
        /** Wait for the sharp photo before a long exposure. */
        const val SHARP_LIMIT = 3_000L
        const val FLASH_LIMIT = 1_500L
        const val TORCH_WARM_UP = 400L
        val LOCKED_AF = setOf(CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED, CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
        val METERED_AE = setOf(CaptureResult.CONTROL_AE_STATE_CONVERGED, CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED, CaptureResult.CONTROL_AE_STATE_LOCKED)
    }
}
