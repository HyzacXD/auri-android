package com.auri.camera.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.ModeIntro
import com.auri.camera.gpu.PreviewSurface
import com.auri.camera.longexp.LongExposureAccumulator
import com.auri.camera.model.RenderParams
import com.auri.camera.multiframe.GrayImage
import com.auri.camera.video.LightLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the viewfinder draws a frame with. */
class LiveLook(val params: RenderParams, val iso: Float)

/**
 * Camera frames → graded viewfinder, on [GpuContext.preview]. Frames that arrive while one is being drawn are skipped, so
 * a slow phone shows fewer frames instead of late ones; only [onFrame] and [onVideo] get those too. The ungraded frame is kept for snapshots.
 *
 * Frames arrive upright for the portrait phone, and those of a front camera mirrored: Camera2 puts both into the transform
 * of a viewfinder surface.
 */
class LiveView(context: Context, private val style: () -> LiveLook) {
    private val gpu = GpuContext.preview
    val context: GpuContext get() = gpu
    private val pipeline by lazy { ImagePipeline.getInstance(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screen = PreviewSurface(gpu)
    private val busy = AtomicBoolean(false)
    private val again = AtomicBoolean(false)

    private val intake = GpuContext("camera", share = GpuContext.stills)
    private val intakeThread = HandlerThread("auri-frames", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }

    // Only touched on the GL thread
    @Volatile
    private var camera: FrameIntake? = null
    private var retired: FrameIntake? = null
    /** A tiny copy of a recent frame, its shape and age. */
    private var glance: GpuImage? = null
    private var glanceAspect = 1.0
    private var glanceAt = 0L
    private var last: GpuImage? = null
    /** What the viewfinder showed when the intro began; stands in while the camera restarts. */
    private var held: GpuImage? = null

    /** [start] is 0 while [ModeIntro.FOCUS] waits for the camera's first frame. */
    private class Intro(val kind: ModeIntro, @Volatile var start: Long)
    @Volatile
    private var intro: Intro? = null

    /** Upright size of the frames, as the viewfinder shows them. */
    @Volatile
    private var frameSize = Size(3, 4)
    @Volatile
    private var fullSize = frameSize
    val frameAspect: Float get() = frameSize.width.toFloat() / frameSize.height

    /** While `true`, something opaque covers the viewfinder and grading would be wasted. */
    @Volatile
    var paused = false

    /**
     * Gets every new frame once, in order, in the camera's size with its time, on the GL thread, and has to close it. Meanwhile
     * the viewfinder is not drawn: something else covers it, and the time is needed.
     */
    @Volatile
    var onFrame: ((gpu: Gpu, frame: GpuImage, timestamp: Long) -> Unit)? = null
        set(value) {
            field = value
            aim()
        }

    /** Sees a grey copy of every new frame, at most 512 pixels long, with the camera's time, on the GL thread. */
    @Volatile
    var onSmallFrame: ((GrayImage, Long) -> Unit)? = null

    /**
     * Takes over in video mode: gets every new frame in the camera's size with its time and returns what the screen shows.
     * Changes of the look wait for the next frame.
     */
    @Volatile
    var onVideo: ((gpu: Gpu, frame: GpuImage, timestamp: Long) -> GpuImage)? = null
        set(value) {
            field = value
            aim()
        }

    /** Runs [block] on the GL thread, after everything the frame handlers did. */
    suspend fun <T> idle(block: () -> T): T = gpu.submit { block() }

    /** Counts drawn frames. */
    @Volatile
    var framesDrawn = 0L
        private set

    /** The screen area to draw into, or `null` when it goes away; returns after the last access to the old one. */
    fun setScreen(surface: Surface?) {
        if (surface != null) screen.attach(surface) else screen.detach()
        if (surface != null) request()
    }

    /** A new target for camera frames of [size] (as the sensor delivers them). */
    fun open(size: Size, sensorOrientation: Int): Surface {
        fullSize = if (sensorOrientation % 180 == 0) size else Size(size.height, size.width)
        val k = min(1.0, VIEW_EDGE.toDouble() / max(size.width, size.height))
        frameSize = Size((fullSize.width * k).roundToInt(), (fullSize.height * k).roundToInt())
        return gpu.run {
            // The camera still draws into the last one until its new session runs; without it some cameras hang
            retired?.close()
            retired = camera
            camera = null
            closeCamera()
            FrameIntake(intake, intakeThread, frameSize, ::request).also {
                it.setBufferSize(size)
                camera = it
            }
        }.also { aim() }.surface
    }

    /** Whoever needs every frame gets it in full size, in order. */
    private fun aim() {
        val every = onFrame != null || onVideo != null
        val bytes = fullSize.width * fullSize.height * 8L
        camera?.want(if (every) fullSize else frameSize, if (every) (WAITING_BYTES / bytes).toInt().coerceIn(2, WAITING) else 1)
    }

    /** Draws the current frame again, for example after the look changed. */
    fun request() {
        again.set(true)
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (again.getAndSet(false)) gpu.submit { draw(this) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                Log.w(TAG, "viewfinder frame lost", e)
            } finally {
                busy.set(false)
                if (again.get()) request()
            }
        }
    }

    /** Lets the picture act out a mode that begins. */
    fun play(kind: ModeIntro) {
        val own = Intro(kind, if (kind == ModeIntro.FOCUS) 0 else SystemClock.uptimeMillis())
        intro = own
        scope.launch {
            try {
                gpu.submit { last?.let { frame -> graded(this, frame) }?.let { held?.close(); held = it } }
                // The camera's own frames may pause meanwhile
                while (intro === own && seconds(own) < kind.seconds) {
                    request()
                    delay(33)
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "mode intro", e)
            } finally {
                if (intro === own) {
                    intro = null
                    request()
                }
            }
        }
    }

    private fun seconds(i: Intro) = if (i.start == 0L) 0f else (SystemClock.uptimeMillis() - i.start) / 1000f

    private fun graded(gpu: Gpu, frame: GpuImage): GpuImage {
        val l = style()
        return pipeline.applyGrading(gpu, frame, l.params, l.iso, isPreview = true)
    }

    private fun show(image: GpuImage) {
        val i = intro
        screen.present(image, PreviewSurface.FitMode.CENTER_CROP, intro = i?.kind, introSeconds = i?.let(::seconds) ?: 0f)
    }

    /** Between two camera sessions there is no frame. */
    private fun showHeld() {
        if (intro != null && !paused && screen.isAttached) held?.let(::show)
    }

    private fun draw(gpu: Gpu) {
        if (intro == null) {
            held?.close()
            held = null
        }
        val source = camera ?: return showHeld()
        onVideo?.let { develop -> return nextFrame(source) { film(gpu, it, develop) } }
        onFrame?.let { see ->
            return nextFrame(source) {
                see(gpu, it.image, it.timestamp)
                framesDrawn++
            }
        }
        val arrived = source.newest()
        if (arrived != null) {
            last?.close()
            last = arrived.image
            framesDrawn++
            look(gpu, arrived.image)
            onSmallFrame?.invoke(LongExposureAccumulator.gray(gpu, arrived.image), arrived.timestamp)
        }
        val frame = last ?: return showHeld()
        intro?.let { if (it.start == 0L) it.start = SystemClock.uptimeMillis() }
        if (paused || !screen.isAttached) return
        graded(gpu, frame).use(::show)
    }

    /** Runs [use] for the frame that waits longest; it has to close it. The others follow after what else the GL thread has to do. */
    private inline fun nextFrame(source: FrameIntake, use: (FrameIntake.Arrived) -> Unit) {
        val a = source.next() ?: return
        if (!source.isEmpty) again.set(true)
        // The others are from before the change to full size
        if (a.image.width == fullSize.width && a.image.height == fullSize.height) use(a) else a.close()
    }

    private fun look(gpu: Gpu, frame: GpuImage) {
        if (framesDrawn % 10 != 1L) return
        glance?.close()
        glance = LightLevel.small(gpu, frame)
        glanceAspect = frame.width.toDouble() / frame.height
        glanceAt = SystemClock.uptimeMillis()
    }

    /** What the camera saw a moment ago, for [LightLevel]; `null` when that is too long ago. [light]: from the signal. */
    fun lightNow(light: (Double) -> Double): DoubleArray? = gpu.run {
        glance?.takeIf { SystemClock.uptimeMillis() - glanceAt < 2_000 }?.let { LightLevel.cells(downloadFloats(it), glanceAspect, light) }
    }

    private fun film(gpu: Gpu, a: FrameIntake.Arrived, develop: (Gpu, GpuImage, Long) -> GpuImage) {
        last?.close()
        last = null
        look(gpu, a.image)
        a.use { develop(gpu, it.image, it.timestamp).use { seen -> if (!paused && screen.isAttached) show(seen) } }
        framesDrawn++
    }

    /** The current frame as it is on the screen but ungraded, at most [maxEdge] long. */
    suspend fun snapshot(maxEdge: Int = 1280): Bitmap? = gpu.submit {
        val frame = last ?: return@submit null
        val k = min(1.0, maxEdge.toDouble() / max(frame.width, frame.height))
        val small = if (k < 1) CiOps.lanczosScale(this, frame, k.toFloat()) else CiOps.copy(this, frame)
        small.use { download(it) }
    }

    /** Share of the current frame (0..1) that is burnt out. */
    suspend fun clippedShare(): Float = gpu.submit {
        val frame = last ?: return@submit 0f
        val px = CiOps.lanczosScale(this, frame, outputWidth = 192, outputHeight = 256).use { downloadFloats(it) }
        (0 until 192 * 256).count { maxOf(px[it * 4], px[it * 4 + 1], px[it * 4 + 2]) > 0.985f } / (192f * 256)
    }

    /** After [open], once the camera uses the new surface. */
    fun freeOld() = gpu.run {
        retired?.close()
        retired = null
    }

    private fun closeCamera() {
        camera?.close()
        camera = null
        last?.close()
        last = null
    }

    /** Stops drawing and frees the frames; [open] starts again. */
    fun close() {
        gpu.run {
            closeCamera()
            retired?.close()
            retired = null
            held?.close()
            held = null
            glance?.close()
            glance = null
        }
    }

    fun release() {
        scope.cancel()
        close()
        screen.close()
        intakeThread.quitSafely()
        intake.close()
    }

    private companion object {
        const val TAG = "AuriCamera"
        const val VIEW_EDGE = 1440
        /** Frames that may wait while an earlier one takes long. */
        const val WAITING = 6
        const val WAITING_BYTES = 220_000_000L
    }
}
