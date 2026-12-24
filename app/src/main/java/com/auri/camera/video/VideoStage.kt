package com.auri.camera.video

import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.math.max
import kotlin.math.roundToInt

/** What stays the same while a camera delivers video. */
internal class StageCamera(
    val id: String, val front: Boolean, val sensorOrientation: Int,
    /** Its times and those of the gyroscope come from the same clock. */
    val realtime: Boolean,
    /** Height of the sensor by its width. */
    val sensorShape: Double, val sensorWidth: Int,
    val reportsLensShift: Boolean
)

/** What one frame reported about itself. */
internal class FrameReport(val timestamp: Long, val exposure: Long, val skew: Long, /** Time, x, y of the lens shift in sensor pixels. */ val shifts: List<Triple<Long, Float, Float>>)

internal class SavedVideo(val uri: Uri, val name: String, val seconds: Double, val frames: Int)

/**
 * The video mode while the camera runs: gyroscope, focus tracking, renderer, and a recording from time to time. [frame] is
 * called on the GL thread, everything else from the camera's thread.
 */
internal class VideoStage(
    private val app: Context, private val gpu: GpuContext, val plan: VideoPlan, private val camera: StageCamera,
    private val look: () -> FrameLook, private val onSubject: (Subject?) -> Unit, private val onNote: (String) -> Unit,
    /** The camera is not as fast as planned, though there is light enough. */
    private val onSlow: (fps: Int) -> Unit,
    /** [LightLevel.cells] of the usual picture right before this one. */
    private var usual: DoubleArray? = null
) : AutoCloseable {
    private val sensors = app.getSystemService(SensorManager::class.java)
    private val gyroscope: Sensor? = if (plan.ownSteady) sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) else null
    private val gyro = GyroLog(camera.front)
    private val gyroThread = gyroscope?.let { HandlerThread("auri-gyro").apply { start() } }
    private val seen = SeenPath(plan.margin)
    private val prefs = app.getSharedPreferences("video_sync", Context.MODE_PRIVATE)
    private val check = GyroCheck(gyro)

    /** Whether it is known how gyroscope and camera fit together. */
    @Volatile
    private var settled = false
    @Volatile
    private var delay = 0L
    @Volatile
    private var trustGyro = gyroscope != null && camera.realtime

    /** Focal length by the long side of the picture, zoom included. */
    @Volatile
    var focal = 0.75
    /** Digital zoom over the lens's own view. */
    @Volatile
    var zoom = 1.0
    @Volatile
    private var newest = FrameReport(0, 10_000_000, 20_000_000, emptyList())
    @Volatile
    private var every = 1_000_000_000L / plan.fps
    private val shifts = ConcurrentSkipListMap<Long, Pair<Float, Float>>()
    /** Cameras without a clock shared with the sensors count from another start. */
    private val clockOffset = if (camera.realtime) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()

    private val levels = LightLevel.Known(app)
    /** What the light of this camera and source has to be multiplied with. */
    private var lightLevel = plan.source?.let { levels.get(camera.id, it) } ?: 1f
    private var measured: Double? = null

    // Only on the GL thread
    private var lastSeen: FrameClock? = null
    private var frames = 0
    /** Frames of the camera that never got here. */
    private var lost = 0
    private var lastTime = 0L
    private var work = 0.0
    private var isSlow = false
    private var shape: FrameShape? = null
    private val guard = LoadGuard(plan.fps)

    private val gyroPath = GyroPath(gyro, plan.margin.coerceAtLeast(0.01), delay = { delay }, lensShift = if (camera.reportsLensShift) ::shiftAt else null)
    private val path: SteadyPath? = if (!plan.ownSteady) null else object : SteadyPath {
        override fun bands(clock: FrameClock, shape: FrameShape, ahead: Long) = (if (usesGyro) gyroPath else seen).bands(clock, shape, ahead)
    }
    private val usesGyro get() = trustGyro && gyro.frequency > 80
    private val renderer = VideoRenderer(app, gpu, ImagePipeline.getInstance(app), plan, camera.front, camera.sensorOrientation, path, budget())
    private val follower = SubjectFollower(onSubject = onSubject)
    private var recording: Recording? = null

    private class Recording(val file: MovieFile, val encoder: VideoEncoder, val sound: SoundRecorder?, val timeline: Timeline)

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) = gyro.add(e.timestamp, e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
    }

    init {
        if (gyroscope != null) sensors!!.registerListener(listener, gyroscope, 5_000, Handler(gyroThread!!.looper))
        val known = prefs.getLong(key(), UNKNOWN)
        if (known != UNKNOWN) {
            settled = true
            if (known == UNFIT) trustGyro = false else delay = known
        }
        if (!trustGyro) settled = true
    }

    private fun key() = "delay_${camera.id}"

    private fun budget(): Long {
        val memory = android.app.ActivityManager.MemoryInfo().also { app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        return if (memory.totalMem > 11_000_000_000L) 600_000_000L else if (memory.totalMem > 7_000_000_000L) 320_000_000L else 160_000_000L
    }

    /** How a recording went, for the hardware report. */
    private class Tally {
        /** Frames the camera took, frames that came to the GPU. */
        @Volatile
        var taken = 0
        @Volatile
        var came = 0
        /** Longest time between two of them, and from the light to the end of our work. */
        @Volatile
        var gap = 0L
        @Volatile
        var late = 0L
    }

    @Volatile
    private var tally: Tally? = null

    /** From the camera's results. */
    fun report(r: FrameReport) {
        tally?.let { it.taken++ }
        val gap = r.timestamp - newest.timestamp
        if (gap in 1..200_000_000) every += (gap - every) / 8
        newest = r
        for ((t, x, y) in r.shifts) shifts[t] = x to y
        while (shifts.size > 2_000) shifts.pollFirstEntry()
    }

    /** Shift of the picture by the moving lens at a time of the camera, in pixels of the upright frame. */
    private fun shiftAt(t: Long): Pair<Double, Double> {
        val s = shape ?: return 0.0 to 0.0
        val a = shifts.floorEntry(t)
        val b = shifts.ceilingEntry(t)
        val (x, y) = when {
            a == null && b == null -> return 0.0 to 0.0
            a == null -> b!!.value
            b == null || a.key == b.key -> a.value
            else -> {
                val k = (t - a.key).toFloat() / (b.key - a.key)
                a.value.first + (b.value.first - a.value.first) * k to a.value.second + (b.value.second - a.value.second) * k
            }
        }
        val scale = max(s.width, s.height) * zoom / camera.sensorWidth
        val (u, v) = when (camera.sensorOrientation) {
            90 -> -y to x
            180 -> -x to -y
            270 -> y to -x
            else -> x to y
        }
        return (if (camera.front) -u else u) * scale to v * scale
    }

    /** One camera frame in full size; the answer is what the screen shows. */
    fun frame(context: Gpu, whole: GpuImage, timestamp: Long): GpuImage {
        // Nobody sees more than the screen shows while nothing is recorded
        val full = renderer.needsFull
        val k = max(whole.width, whole.height) / VideoRenderer.SCREEN_EDGE
        if (full || k < 2) return frame(context, whole, timestamp, full)
        return VideoRenderer.small(context, whole, whole.width / k, whole.height / k, (k + 1) / 2).use { frame(context, it, timestamp, false) }
    }

    private fun frame(context: Gpu, raw: GpuImage, timestamp: Long, full: Boolean): GpuImage {
        val sideways = camera.sensorOrientation % 180 != 0
        val long = max(raw.width, raw.height)
        val s = FrameShape(
            raw.width, raw.height, focal * long, rowsAlongX = sideways,
            // Rows run right to left in an upright picture; the selfie's are turned round and mirrored, which gives the same
            rowsReversed = camera.sensorOrientation == 90 && !camera.front || camera.sensorOrientation == 270 && camera.front || camera.sensorOrientation == 180,
            visibleRows = (minOf(raw.width, raw.height).toDouble() / long / camera.sensorShape / zoom).coerceIn(0.05, 1.0)
        )
        shape = s
        val clock = FrameClock(timestamp + clockOffset, newest.exposure, newest.skew)
        val l = look()
        if (plan.source != null) {
            compareLight(context, raw, l.gain)
            l.gain *= lightLevel
        }
        watch(context, raw, clock, s, l)
        if (lastTime != 0L && frames > SETTLING && timestamp - lastTime < 1_000_000_000) lost += (((timestamp - lastTime).toDouble() / every).roundToInt() - 1).coerceAtLeast(0)
        tally?.let {
            if (it.came++ > 0) it.gap = max(it.gap, timestamp - lastTime)
        }
        lastTime = timestamp
        checkSpeed()
        if (++frames > SETTLING && guard.frame(timestamp, every)) shed(l)
        val from = System.nanoTime()
        return renderer.frame(context, raw, clock, s, l, full).also {
            work += ((System.nanoTime() - from) / 1e6 - work) / 30
            tally?.let { t -> t.late = max(t.late, SystemClock.elapsedRealtimeNanos() - clock.start) }
        }
    }

    /** In the dark a camera may take longer for each frame, which says nothing about what it can do. */
    private fun checkSpeed() {
        if (isSlow || plan.fps <= 30 && !plan.whole || frames < SETTLING * 2 || recording != null) return
        if (every < 1.25e9 / plan.fps || newest.exposure > every * 0.7) return
        isSlow = true
        onSlow((1e9 / every).roundToInt())
    }

    /** Until two measurements agree: the exposure has settled then, and most likely still shows what the usual picture did. */
    private fun compareLight(context: Gpu, raw: GpuImage, gain: Float) {
        val before = usual ?: return
        val source = plan.source ?: return
        if (recording != null || frames > SETTLING * 5) {
            Log.w("AuriVideo", "light of camera ${camera.id} from $source not measured, stays $lightLevel")
            usual = null
            return
        }
        if (frames < SETTLING || frames % 10 != 0) return
        val now = LightLevel.cells(LightLevel.small(context, raw).use { context.downloadFloats(it) }, raw.width.toDouble() / raw.height) { LightLevel.decode(plan.source, it) * gain }
        val f = LightLevel.factor(before, now)
        val last = measured
        measured = f
        Log.i("AuriVideo", "light of camera ${camera.id} from $source: $f, so far $lightLevel")
        if (f == null || last == null || !LightLevel.agree(f, last)) return
        usual = null
        lightLevel = f.toFloat()
        levels.put(camera.id, source, lightLevel)
    }

    /** Everything that needs a small grey copy of the frame. */
    private fun watch(context: Gpu, raw: GpuImage, clock: FrameClock, s: FrameShape, l: FrameLook) {
        val measures = plan.ownSteady && (!settled || !usesGyro)
        if (!measures && !l.video.tracking) return
        val grey = VideoRenderer.grey(context, raw)
        if (l.video.tracking) follower.see(grey, l.turnsCW)
        if (!measures) return
        val moved = seen.add(grey, clock)
        val before = lastSeen
        lastSeen = clock
        if (settled || moved == null || before == null) return
        val f = s.focal * grey.width / s.width
        check.add(before.middle, clock.middle, moved.first / f, moved.second / f)
        if (frames % 15 != 0 || recording != null) return
        val v = check.verdict() ?: return
        Log.i("AuriVideo", "gyroscope of camera ${camera.id}: ${v.delay / 1_000_000} ms, agreement ${v.agreement}")
        settled = true
        if (v.fits) delay = v.delay else trustGyro = false
        prefs.edit().putLong(key(), if (v.fits) v.delay else UNFIT).apply()
    }

    private fun shed(l: FrameLook) {
        if (plan.source == null && (l.video.grades || l.video.aperture.enabled) && !renderer.skipPortrait) {
            renderer.skipPortrait = true
            onNote("Blur and portrait paused so that no frame is lost")
        }
    }

    /** The settings changed: what was switched off gets another chance. */
    fun tryAgain() {
        renderer.skipPortrait = false
    }

    /** The phone is hot. */
    fun relax() {
        renderer.skipPortrait = true
    }

    fun follow(x: Float, y: Float) = follower.tap(x, y)
    fun unfollow() = follower.release()

    // --- recording

    val isRecording get() = recording != null
    val hasSound get() = recording?.sound != null
    val soundLevel get() = recording?.sound?.level ?: 0f
    val isPaused get() = recording?.timeline?.isPaused == true
    val bytes get() = recording?.file?.bytes ?: 0L
    val failure: Exception? get() = recording?.encoder?.failure ?: renderer.failure
    fun lengthNs() = recording?.timeline?.length(SystemClock.elapsedRealtimeNanos()) ?: 0L

    /** [film]: its size, as the sensor lies. [rotation]: clockwise turn that puts it upright. */
    suspend fun start(film: Pixels, rotation: Int, lowCut: Boolean, quality: Double = 1.0) = withContext(Dispatchers.IO) {
        check(recording == null)
        val microphone = SoundRecorder.open(app)
        var file: MovieFile? = null
        var encoder: VideoEncoder? = null
        var sound: SoundRecorder? = null
        try {
            file = MovieFile(app, if (microphone != null) 2 else 1, rotation)
            encoder = VideoEncoder(plan, film.long and 1.inv(), film.short and 1.inv(), file, quality)
            encoder.start()
            val timeline = Timeline(SystemClock.elapsedRealtimeNanos())
            val surface = encoder.surface
            gpu.submit { renderer.start(surface, timeline::map) }
            if (microphone != null) sound = SoundRecorder.start(microphone, file, timeline, lowCut)
            tally = Tally()
            recording = Recording(file, encoder, sound, timeline)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                gpu.submit { renderer.finish(this) }
                if (sound != null) sound.stop() else microphone?.release()
                encoder?.release()
                file?.close(keep = false)
            }
            throw if (t is RuntimeException && t !is kotlinx.coroutines.CancellationException) IOException("The recording could not start", t) else t
        }
    }

    fun pause() = recording?.timeline?.pause(SystemClock.elapsedRealtimeNanos())
    fun resume() = recording?.timeline?.resume(SystemClock.elapsedRealtimeNanos())

    /** `null` when nothing usable was recorded. */
    suspend fun stop(): SavedVideo? = withContext(NonCancellable + Dispatchers.IO) {
        val r = recording ?: return@withContext null
        val seconds = lengthNs() / 1e9
        r.timeline.pause(SystemClock.elapsedRealtimeNanos())
        val t = tally
        tally = null
        // Frames that wait were taken before the end and still count
        gpu.submit { renderer.finish(this) }
        r.encoder.finish()
        r.sound?.stop()
        r.encoder.release()
        val count = renderer.recorded
        if (t != null) VideoNotes.add(app, "%s · %.1f s, %d frames, %.1f a second · camera took %d, %d came · longest gap %d ms, at most %d ms late".format(
            java.util.Locale.US, planned(), seconds, count, count / seconds.coerceAtLeast(0.01), t.taken, t.came, t.gap / 1_000_000, t.late / 1_000_000
        ))
        val kept = r.file.close(keep = count > 0)
        recording = null
        if (kept) SavedVideo(r.file.uri, r.file.name, seconds, count) else null
    }

    /** The current moment as a picture, upright for the phone held upright. */
    suspend fun photo(): Bitmap? = withTimeoutOrNull(3_000) { renderer.takePhoto().await() }

    private fun planned() = buildString {
        append("${plan.size?.label ?: "small"} ${plan.shape.label}${plan.cut?.let { " ${it.film.long}×${it.film.short} from ${it.stream.long}×${it.stream.short}" }.orEmpty()} ${plan.fps} fps · ${plan.curve.short}")
        plan.source?.let { append(" from ${it.name.lowercase()}, light ×${"%.2f".format(java.util.Locale.US, lightLevel)}") }
        append(if (plan.maker) " · maker's stabilisation" else if (!plan.ownSteady) "" else if (usesGyro) " · gyro ${gyro.frequency.toInt()}/s, ${if (settled) "${delay / 1_000_000} ms" else "not compared yet"}" else " · picture movement")
    }

    /** For the hardware report. */
    fun describe(): String = buildString {
        append(planned())
        append(" · frame every ${every / 1_000_000} ms, $lost of ${frames + lost} lost, ${work.roundToInt()} ms work")
    }

    /** The recording has to be stopped before. */
    override fun close() {
        if (gyroscope != null) sensors?.unregisterListener(listener)
        gyroThread?.quitSafely()
        follower.close()
        gpu.run { renderer.close() }
    }

    private companion object {
        const val UNKNOWN = Long.MIN_VALUE
        const val UNFIT = Long.MAX_VALUE
        /** Shaders are translated during the first frames. */
        const val SETTLING = 40
    }
}

/** The last recordings in one line each, also after a restart: what goes wrong is rarely still there when somebody looks. */
internal object VideoNotes {
    private const val KEPT = 6
    private fun prefs(context: Context) = context.getSharedPreferences("video_notes", Context.MODE_PRIVATE)

    @Synchronized
    fun add(context: Context, note: String) {
        val time = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date())
        prefs(context).edit().putString("notes", (listOf("$time · $note") + all(context)).take(KEPT).joinToString("\n")).apply()
    }

    fun all(context: Context): List<String> = prefs(context).getString("notes", null)?.lines().orEmpty()
}
