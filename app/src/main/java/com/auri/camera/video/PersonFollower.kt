package com.auri.camera.video

import android.graphics.Bitmap
import android.graphics.Matrix
import com.auri.camera.engine.MlKitSelfieMaskBackend
import com.auri.camera.engine.PersonMaskBackend
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Where the people are, as often as the phone manages, a few frames behind. The small picture a mask was made from is kept
 * with it: the shader finds the exact outline by comparing colours.
 */
internal class PersonFollower(private val backend: PersonMaskBackend = MlKitSelfieMaskBackend()) : AutoCloseable {
    class Layers(val mask: GpuImage, val guide: GpuImage)

    private class Fresh(val width: Int, val height: Int, val values: FloatArray?, val guide: GpuImage)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Auri-VideoPerson").apply { isDaemon = true } }
    private val busy = AtomicBoolean(false)
    private val fresh = java.util.concurrent.atomic.AtomicReference<Fresh?>()
    private var layers: Layers? = null
    private var smooth: FloatArray? = null
    private var empty = 0

    /** [turnsCW]: quarter turns that put the people upright; the network does not know lying ones. On the GL thread. */
    fun next(gpu: Gpu, frame: GpuImage, turnsCW: Int): Layers? {
        fresh.getAndSet(null)?.let { take(gpu, it) }
        if (busy.compareAndSet(false, true)) {
            val k = EDGE.toFloat() / max(frame.width, frame.height)
            val guide = CiOps.lanczosScale(gpu, frame, outputWidth = (frame.width * k).roundToInt(), outputHeight = (frame.height * k).roundToInt())
            val bitmap = gpu.download(guide)
            worker.execute {
                val seen = turned(bitmap, turnsCW)
                val data = backend.segment(seen, accurate = false)
                val back = data?.let { turn(it.confidences, it.width, it.height, 4 - turnsCW) }
                val upright = turnsCW % 2 == 0
                fresh.getAndSet(Fresh(if (upright) data?.width ?: 0 else data?.height ?: 0, if (upright) data?.height ?: 0 else data?.width ?: 0, back, guide))?.guide?.close()
                seen.recycle()
                bitmap.recycle()
                busy.set(false)
            }
        }
        return layers
    }

    private fun take(gpu: Gpu, f: Fresh) {
        val v = f.values
        if (v == null) {
            f.guide.close()
            // One missed look does not make a person disappear
            if (++empty >= 3) drop()
            return
        }
        empty = 0
        val old = smooth?.takeIf { it.size == v.size }
        val now = if (old == null) v else FloatArray(v.size) { old[it] + (v[it] - old[it]) * 0.65f }
        smooth = now
        layers?.let { it.mask.close(); it.guide.close() }
        val mask = gpu.uploadFloats(f.width, f.height, FloatArray(now.size * 4) { if (it % 4 == 3) 1f else now[it / 4] }, Fmt.RGBA16F)
        // Mask and guide have to share their pixels
        val guide = if (f.guide.width == f.width && f.guide.height == f.height) f.guide
        else CiOps.lanczosScale(gpu, f.guide, outputWidth = f.width, outputHeight = f.height).also { f.guide.close() }
        layers = Layers(mask, guide)
    }

    fun drop() {
        layers?.let { it.mask.close(); it.guide.close() }
        layers = null
        smooth = null
    }

    override fun close() {
        drop()
        worker.execute {
            fresh.getAndSet(null)?.guide?.close()
            (backend as? AutoCloseable)?.close()
        }
        worker.shutdown()
    }

    companion object {
        private const val EDGE = 256

        fun turned(b: Bitmap, turnsCW: Int): Bitmap = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(turnsCW % 4 * 90f) }, false)
            .let { if (it === b) b.copy(Bitmap.Config.ARGB_8888, false) else it }

        /** Turns a table of [w] x [h] values clockwise. */
        fun turn(v: FloatArray, w: Int, h: Int, quartersCW: Int): FloatArray = when (Math.floorMod(quartersCW, 4)) {
            1 -> FloatArray(v.size) { i -> val x = i % h; val y = i / h; v[(h - 1 - x) * w + y] }
            2 -> FloatArray(v.size) { v[v.size - 1 - it] }
            3 -> FloatArray(v.size) { i -> val x = i % h; val y = i / h; v[x * w + w - 1 - y] }
            else -> v
        }
    }
}
