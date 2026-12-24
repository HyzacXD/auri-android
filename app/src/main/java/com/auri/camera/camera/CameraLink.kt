package com.auri.camera.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.auri.camera.video.LightSource
import com.auri.camera.video.VideoPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executor

/** RAW bytes in a mapped file that is already deleted: the system may write them out, and nothing stays behind. */
class RawPixels(val buffer: ByteBuffer, val width: Int, val height: Int, val rowStride: Int)

/** [pixels] is `null` when the storage had no room for them. */
private class RawCopy(val pixels: RawPixels?)

/** The parts of one photo as the camera delivered them. */
class Frame(val result: TotalCaptureResult, val jpeg: ByteArray?, val raw: RawPixels?)

/** A photo on its way. */
class PendingFrame(val spec: StillSpec) {
    /** Completes when the shutter has closed. */
    val exposed = CompletableDeferred<Unit>()
    val frame = CompletableDeferred<Frame>()

    fun fail(e: Exception) {
        exposed.completeExceptionally(e)
        frame.completeExceptionally(e)
    }
}

/** The camera is still in someone's hands, perhaps our own a moment ago. */
class CameraBusyException(message: String) : IOException(message)

/** The camera did not accept a photo's settings, or lost it at once. */
class PhotoRefusedException(message: String) : IOException(message)

/** Which pictures a session can deliver. */
data class StreamPlan(val preview: Size, val jpeg: Size?, val raw: Size?, val fullRes: FullRes? = null, val video: VideoPlan? = null) {
    internal val template get() = if (video != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
}

/**
 * One open camera and its session. All calls come from the camera thread; failures of the device arrive at [onLost].
 */
class CameraLink(
    private val manager: CameraManager, private val handler: Handler, private val cacheDir: File,
    private val onResult: (TotalCaptureResult) -> Unit, private val onLost: (String) -> Unit
) {
    private val executor = Executor { handler.post(it) }
    /** Copying 25 MB RAW pictures must not hold up the camera's callbacks. */
    private val imageThread = HandlerThread("auri-images").apply { start() }
    private val imageHandler = Handler(imageThread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private val pending = HashSet<PendingFrame>()
    private val matcher = FrameMatcher<PendingFrame, TotalCaptureResult, ByteArray, RawCopy>(
        onComplete = { p, meta, jpeg, raw -> handler.post { finish(p) { p.frame.complete(Frame(meta, jpeg, raw?.pixels)) } } }
    )

    var traits: CameraTraits? = null
        private set
    var plan: StreamPlan? = null
        private set
    val isRunning get() = session != null

    @SuppressLint("MissingPermission")
    suspend fun open(t: CameraTraits) {
        if (device != null && traits?.id == t.id) return
        close()
        val opened = CompletableDeferred<CameraDevice>()
        manager.openCamera(t.id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                // Nobody waits any more after a timeout
                if (!opened.complete(d)) d.close()
            }

            override fun onDisconnected(d: CameraDevice) = lost(d, "taken by another app", ::IOException)
            override fun onError(d: CameraDevice, error: Int) = lost(d, "error $error", if (error in BUSY) ::CameraBusyException else ::IOException)

            private fun lost(d: CameraDevice, why: String, exception: (String) -> IOException) {
                d.close()
                if (opened.completeExceptionally(exception("Camera ${t.id}: $why"))) return
                if (device === d) {
                    close()
                    onLost(why)
                }
            }
        })
        device = limited(OPEN_TIMEOUT, "Camera ${t.id} did not open") { opened.await() }
        traits = t
    }

    /** Starts a session for [plan]. The camera must be open. */
    suspend fun configure(plan: StreamPlan, surface: Surface) {
        val d = device ?: throw IOException("Camera is closed")
        endSession()
        preview = surface
        val outputs = arrayListOf(OutputConfiguration(surface).also {
            if (Build.VERSION.SDK_INT >= 33 && plan.video != null) {
                if (plan.video.source == LightSource.HLG) it.dynamicRangeProfile = DynamicRangeProfiles.HLG10
                it.timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR
            }
        })
        try {
            plan.jpeg?.let { size ->
                val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, if (plan.fullRes != null) 2 else 4)
                jpegReader = reader
                reader.setOnImageAvailableListener({ r -> take(r) { image -> matcher.jpeg(image.timestamp, image.planes[0].buffer.bytes()) } }, imageHandler)
                outputs += OutputConfiguration(reader.surface).also {
                    if (plan.fullRes?.way == FullRes.Way.ANDROID && Build.VERSION.SDK_INT >= 31) it.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
            }
            plan.raw?.let { size ->
                val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 3)
                rawReader = reader
                reader.setOnImageAvailableListener({ r -> take(r) { image -> matcher.raw(image.timestamp, copy(image)) } }, imageHandler)
                outputs += OutputConfiguration(reader.surface)
            }
            val ready = CompletableDeferred<CameraCaptureSession>()
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!ready.complete(s)) s.close()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    ready.completeExceptionally(IOException("Camera ${d.id} refused $plan"))
                }
            })
            traits?.let { t ->
                plan.fullRes?.takeIf { it.isSessionSetting(t) }?.let { full ->
                    config.sessionParameters = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).also { full.apply(it, t) }.build()
                }
            }
            // Rate and stabilisation change the way the camera works, so it wants to know them before it starts
            plan.video?.let { v -> config.sessionParameters = d.createCaptureRequest(plan.template).also { Controls(video = v).apply(it, traits!!) }.build() }
            d.createCaptureSession(config)
            session = limited(CONFIGURE_TIMEOUT, "Camera ${d.id} did not start") { ready.await() }
            this.plan = plan
        } catch (e: Exception) {
            endSession()
            throw e
        }
    }

    /** Runs the viewfinder with [controls]. */
    fun repeat(controls: Controls) = guarded { d, s, t ->
        val b = d.createCaptureRequest(plan!!.template)
        b.addTarget(preview!!)
        controls.apply(b, t)
        s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                if (s === session) onResult(result)
            }
        }, handler)
    }

    /** Sends one viewfinder frame with extra settings, such as a focus trigger, and returns its number. */
    suspend fun once(controls: Controls, change: (CaptureRequest.Builder) -> Unit): Long {
        val done = CompletableDeferred<Long>()
        guarded { d, s, t ->
            val b = d.createCaptureRequest(plan!!.template)
            b.addTarget(preview!!)
            controls.apply(b, t)
            change(b)
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    done.complete(result.frameNumber)
                }

                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                    done.complete(f.frameNumber)
                }
            }, handler)
        }
        return limited(2_000, "No answer from the camera") { done.await() }
    }

    /** Takes the photos in one go. Each completes or fails on its own. */
    fun shoot(specs: List<StillSpec>): List<PendingFrame> {
        val frames = specs.map(::PendingFrame)
        try {
            guarded { d, s, t ->
                val requests = frames.map { p ->
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    if (p.spec.jpeg) b.addTarget((jpegReader ?: throw IOException("This lens takes no JPEG")).surface)
                    if (p.spec.raw) b.addTarget((rawReader ?: throw IOException("This lens has no RAW")).surface)
                    p.spec.apply(b, t)
                    b.setTag(p)
                    b.build()
                }
                pending += frames
                s.captureBurst(requests, stillCallback, handler)
            }
        } catch (e: IOException) {
            pending -= frames.toSet()
            frames.forEach { it.fail(e) }
        }
        return frames
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        private val CaptureRequest.frame get() = tag as PendingFrame

        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
            val p = r.frame
            if (p in pending) matcher.started(timestamp, p, p.spec.jpeg, p.spec.raw)
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            r.frame.exposed.complete(Unit)
            result[CaptureResult.SENSOR_TIMESTAMP]?.let { matcher.meta(it, result) } ?: drop(r.frame, "Photo without timestamp")
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) =
            finish(r.frame) { r.frame.fail(PhotoRefusedException("The camera could not take the photo")) }

        override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) =
            drop(r.frame, "The camera lost a picture")
    }

    /** Waits for [p]; a photo that takes too long is given up. */
    suspend fun await(p: PendingFrame, timeoutMs: Long): Frame = try {
        withTimeout(timeoutMs) { p.frame.await() }
    } catch (_: TimeoutCancellationException) {
        val e = IOException("Photo capture timed out")
        drop(p, e.message!!)
        throw e
    }

    fun drop(p: PendingFrame, why: String) = finish(p) { p.fail(IOException(why)) }

    private inline fun finish(p: PendingFrame, then: () -> Unit) {
        pending -= p
        matcher.forget(p)
        then()
    }

    private fun take(reader: ImageReader, use: (Image) -> Unit) {
        try {
            reader.acquireNextImage()?.use(use)
        } catch (e: IllegalStateException) {
            // The reader was closed meanwhile
            Log.d(TAG, "picture dropped: ${e.message}")
        }
    }

    private fun ByteBuffer.bytes() = ByteArray(remaining()).also { get(it) }

    private fun copy(image: Image): RawCopy = try {
        RawCopy(mapped(image))
    } catch (e: IOException) {
        Log.e(TAG, "no room for a RAW picture", e)
        RawCopy(null)
    }

    private fun mapped(image: Image): RawPixels {
        val plane = image.planes[0]
        val src = plane.buffer
        val size = src.remaining().toLong()
        val file = File.createTempFile("auri_raw", ".bin", cacheDir)
        try {
            val map = RandomAccessFile(file, "rw").use {
                it.setLength(size)
                try {
                    // Writing to a mapped page without room on the storage would kill the process
                    android.system.Os.posix_fallocate(it.fd, 0, size)
                } catch (e: android.system.ErrnoException) {
                    throw IOException(e)
                }
                it.channel.map(FileChannel.MapMode.READ_WRITE, 0, size)
            }.order(ByteOrder.nativeOrder())
            map.put(src)
            map.rewind()
            return RawPixels(map, image.width, image.height, plane.rowStride)
        } finally {
            file.delete()
        }
    }

    /** Camera2 reports a lost camera with three kinds of exceptions. */
    private inline fun guarded(block: (CameraDevice, CameraCaptureSession, CameraTraits) -> Unit) {
        try {
            block(device ?: throw IOException("Camera is closed"), session ?: throw IOException("Camera is not running"), traits!!)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Camera error: ${e.message}", e)
        }
    }

    private suspend fun <T> limited(ms: Long, message: String, block: suspend () -> T): T = try {
        withTimeout(ms) { block() }
    } catch (_: TimeoutCancellationException) {
        throw IOException(message)
    }

    private fun endSession() {
        failAll("Camera session stopped")
        try {
            session?.close()
        } catch (e: IllegalStateException) {
            Log.d(TAG, "session was gone", e)
        }
        session = null
        plan = null
        matcher.clear()
        val readers = listOfNotNull(jpegReader, rawReader)
        jpegReader = null
        rawReader = null
        // On their own thread, so that no picture is being copied while its reader closes
        if (readers.isNotEmpty()) imageHandler.post { readers.forEach { it.close() } }
    }

    private fun failAll(why: String) {
        val all = pending.toList()
        pending.clear()
        all.forEach { it.fail(IOException(why)) }
    }

    fun close() {
        endSession()
        device?.close()
        device = null
        traits = null
    }

    fun release() {
        close()
        imageThread.quitSafely()
    }

    private companion object {
        const val TAG = "AuriCamera"
        val BUSY = setOf(CameraDevice.StateCallback.ERROR_CAMERA_IN_USE, CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE, CameraDevice.StateCallback.ERROR_CAMERA_DEVICE)
        const val OPEN_TIMEOUT = 6_000L
        const val CONFIGURE_TIMEOUT = 8_000L
    }
}
