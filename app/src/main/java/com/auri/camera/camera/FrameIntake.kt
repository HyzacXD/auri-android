package com.auri.camera.camera

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.auri.camera.gpu.CameraTexture
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage

/**
 * Takes frames from the camera at once, whatever the drawing is busy with, and lines them up. Android keeps only the newest frame
 * for a viewfinder: each one that is not taken before the next arrives is gone, a gap in a long exposure and a jolt in a video.
 *
 * [own] is a GPU context for nothing else, [thread] the one frames are announced on. [onFrame] is called there.
 */
internal class FrameIntake(private val own: GpuContext, thread: HandlerThread, size: Size, private val onFrame: () -> Unit) : AutoCloseable {
    class Arrived(val image: GpuImage, val timestamp: Long) : AutoCloseable by image

    private val texture = CameraTexture(own)
    private val waiting = ArrayDeque<Arrived>()
    @Volatile
    private var closed = false
    val surface: Surface

    /** Size to copy frames in. */
    @Volatile
    private var wanted = size
    /** Frames that may wait. With 1 a newer frame takes the place of the last. */
    @Volatile
    private var room = 1

    init {
        texture.setOnFrameAvailableListener({ take() }, Handler(thread.looper))
        surface = Surface(texture.surfaceTexture)
    }

    fun setBufferSize(size: Size) = texture.setDefaultBufferSize(size.width, size.height)

    fun want(size: Size, room: Int) {
        wanted = size
        this.room = room
        own.pool.budgetBytes = if (room > 1) (room + 2L) * size.width * size.height * 8 else SMALL
    }

    private fun take() {
        try {
            val a = own.run {
                if (closed || !texture.latch()) return@run null
                val size = wanted
                // Those in front come first, so the new one has to go
                if (room > 1 && synchronized(waiting) { waiting.size } >= room) return@run null
                Arrived(texture.acquireImage(size.width, size.height, latch = false), texture.timestampNs)
            } ?: return
            // Only now others can wait for the copy to be finished
            synchronized(waiting) {
                if (closed) return a.close()
                if (room == 1) while (waiting.isNotEmpty()) waiting.removeFirst().close()
                waiting.addLast(a)
            }
        } catch (e: IllegalStateException) {
            Log.w("AuriCamera", "camera frame lost", e)
            return
        }
        onFrame()
    }

    /** The oldest waiting frame, for the caller to close. */
    fun next(): Arrived? = synchronized(waiting) { waiting.removeFirstOrNull() }

    val isEmpty: Boolean get() = synchronized(waiting) { waiting.isEmpty() }

    /** The newest; those before it are dropped. */
    fun newest(): Arrived? = synchronized(waiting) {
        while (waiting.size > 1) waiting.removeFirst().close()
        waiting.removeFirstOrNull()
    }

    override fun close() {
        own.run {
            closed = true
            texture.close()
        }
        synchronized(waiting) { while (waiting.isNotEmpty()) waiting.removeFirst().close() }
    }

    private companion object {
        const val SMALL = 64L * 1024 * 1024
    }
}
