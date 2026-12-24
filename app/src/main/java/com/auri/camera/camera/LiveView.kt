package com.auri.camera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.CameraTexture
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.ModeIntro
import com.auri.camera.gpu.PreviewSurface
import com.auri.camera.longexp.LongExposureAccumulator
import com.auri.camera.model.RenderParams
import com.auri.camera.multiframe.GrayImage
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
 * a slow phone shows fewer frames instead of late ones. The ungraded frame is kept for snapshots.
 *
 * Frames arrive upright for the portrait phone, and those of a front camera mirrored: Camera2 puts both into the transform
 * of a viewfinder surface.
 */
class LiveView(context: Context, private val handler: Handler, private val look: () -> LiveLook) {
    private val gpu = GpuContext.preview
    val context: GpuContext get() = gpu
    private val pipeline by lazy { ImagePipeline.getInstance(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screen = PreviewSurface(gpu)
    private val busy = AtomicBoolean(false)
    private val again = AtomicBoolean(false)

    // Only touched on the GL thread
    private var camera: CameraTexture? = null
    private var retired: CameraTexture? = null
    private var last: GpuImage? = null
    private var seenNs = 0L
    /** What the viewfinder showed when the intro began; stands in while the camera restarts. */
    private var held: GpuImage? = null

    /** [start] is 0 while [ModeIntro.FOCUS] waits for the camera's first frame. */
    private class Intro(val kind: ModeIntro, @Volatile var start: Long)
    @Volatile
    private var intro: Intro? = null

    /** Upright size of the frames, as the viewfinder shows them. */
    @Volatile
    private var frameSize = Size(3, 4)
    private var fullSize = frameSize
    val frameAspect: Float get() = frameSize.width.toFloat() / frameSize.height

    /** While `true`, something opaque covers the viewfinder and grading would be wasted. */
    @Volatile
    var paused = false

    /**
     * Sees every new frame once, on the GL thread. `full` loads it in the camera's size; the caller closes that. Meanwhile the
     * viewfinder is not drawn: something else covers it, and the time is needed.
     */
    @Volatile
    var onFrame: ((gpu: Gpu, full: () -> GpuImage) -> Unit)? = null

    /** Sees a grey copy of every new frame, at most 512 pixels long, with the camera's time, on the GL thread. */
    @Volatile
    var onSmallFrame: ((GrayImage, Long) -> Unit)? = null

    /**
     * Takes over in video mode: gets every new frame in the camera's size with its time and returns what the screen shows.
     * Changes of the look wait for the next frame.
     */
    @Volatile
    var onVideo: ((gpu: Gpu, frame: GpuImage, timestamp: Long) -> GpuImage)? = null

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
        val texture = gpu.run {
            // The camera still draws into the last one until its new session runs; without it some cameras hang
            retired?.close()
            retired = camera
            camera = null
            closeCamera()
            CameraTexture(gpu).also { camera = it }
        }
        fullSize = if (sensorOrientation % 180 == 0) size else Size(size.height, size.width)
        val k = min(1.0, VIEW_EDGE.toDouble() / max(size.width, size.height))
        frameSize = Size((fullSize.width * k).roundToInt(), (fullSize.height * k).roundToInt())
        texture.setDefaultBufferSize(size.width, size.height)
        texture.setOnFrameAvailableListener({ _: SurfaceTexture -> request() }, handler)
        return Surface(texture.surfaceTexture)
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
        val l = look()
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
        val texture = camera ?: return showHeld()
        onVideo?.let { return film(gpu, texture, it) }
        val size = frameSize
        val old = last?.takeIf { it.width == size.width && it.height == size.height }
        if (old == null) last?.close()
        last = null
        val frame = texture.acquireImage(size.width, size.height, old)
        last = frame
        if (texture.timestampNs == 0L) return showHeld()
        framesDrawn++
        intro?.let { if (it.start == 0L) it.start = SystemClock.uptimeMillis() }
        onSmallFrame?.let { see ->
            if (texture.timestampNs != seenNs) see(LongExposureAccumulator.gray(gpu, frame), texture.timestampNs)
            seenNs = texture.timestampNs
        }
        onFrame?.let { see ->
            // Drawing again for a changed look must not show it the same moment twice
            if (texture.timestampNs != seenNs) see(gpu) { texture.acquireImage(fullSize.width, fullSize.height) }
            seenNs = texture.timestampNs
            return
        }
        if (paused || !screen.isAttached) return
        graded(gpu, frame).use(::show)
    }

    private fun film(gpu: Gpu, texture: CameraTexture, develop: (Gpu, GpuImage, Long) -> GpuImage) {
        last?.close()
        last = null
        texture.acquireImage(fullSize.width, fullSize.height).use { frame ->
            val time = texture.timestampNs
            if (time == 0L || time == seenNs) return
            seenNs = time
            develop(gpu, frame, time).use { if (!paused && screen.isAttached) show(it) }
            framesDrawn++
        }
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
        }
    }

    fun release() {
        scope.cancel()
        close()
        screen.close()
    }

    private companion object {
        const val TAG = "AuriCamera"
        const val VIEW_EDGE = 1440
    }
}
