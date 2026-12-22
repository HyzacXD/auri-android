package com.auri.camera.aperture

import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import android.graphics.Bitmap
import android.util.Log
import com.auri.camera.engine.MlKitSelfieMaskBackend
import com.auri.camera.engine.PersonMaskBackend
import com.auri.camera.engine.PersonMaskData
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds the depth, the focal plane and people in a picture (`ApertureDepth.swift`). */
class ApertureDepthEstimator(
    private val model: DepthModel = OnnxDepthModel(),
    private val faces: FaceFinder = MlKitFaceFinder(),
    private val people: PersonMaskBackend = MlKitSelfieMaskBackend(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val worker: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "Auri-Depth").apply { isDaemon = true } }
) {
    enum class State { IDLE, LOADING, READY, FAILED }

    class Scene(
        /** Normalized disparity (0 far, 1 near), row 0 = top of the supplied image. */
        val depth: ApertureDepthMap,
        val focus: Float,
        /** Person matte covering the same frame (stills only). */
        val people: PersonMaskData? = null,
        /** True when a depth camera set the scale (values are dioptres / 1.2 rather than 0..1). */
        val metric: Boolean = false
    )

    // --- model

    private val modelLock = Any()

    private val _states = MutableStateFlow(State.IDLE)
    val states: StateFlow<State> = _states.asStateFlow()
    val state: State get() = _states.value

    private fun moveTo(s: State) {
        _states.value = s
    }

    /** Warms the model up so the first shot does not pay for loading. */
    fun preload() = worker.execute { ensureModel() }

    private fun ensureModel(): Boolean = synchronized(modelLock) {
        if (state == State.READY) return true
        if (state == State.FAILED) return false
        moveTo(State.LOADING)
        try {
            model.warmUp()
            moveTo(State.READY)
            true
        } catch (e: Exception) {
            Log.e(TAG, "depth model unavailable", e)
            moveTo(State.FAILED)
            false
        }
    }

    private fun predict(argb: IntArray, w: Int, h: Int): ApertureDepthMap? {
        if (!ensureModel()) return null
        return try {
            model.predict(argb, w, h)
        } catch (e: Exception) {
            Log.e(TAG, "depth estimate failed", e)
            null
        }
    }

    // --- depth camera

    private val sensorLock = Any()
    private var sensorMap: ApertureDepthMap? = null
    private var sensorTime = 0L
    private var sensorInUse = false

    /** Tells the camera screen whether a depth camera currently sets the scale. */
    @Volatile
    var onDepthSensorChange: ((Boolean) -> Unit)? = null

    /** [nativeToPortrait]: clockwise quarter turns from the sensor's own orientation to the portrait viewfinder. */
    fun submitDepthFrame(map: ApertureDepthMap, nativeToPortrait: Int) {
        val portrait = map.rotated(nativeToPortrait)
        synchronized(sensorLock) {
            sensorMap = portrait
            sensorTime = nowMs()
        }
    }

    /** Latest depth camera frame, gravity-upright; null once it is stale or the sensor is off. */
    fun recentDepthFrame(orientation: Int): ApertureDepthMap? {
        val map = synchronized(sensorLock) { sensorMap?.takeIf { nowMs() - sensorTime < 350 } } ?: return null
        return map.rotated(-ApertureDepthMap.viewfinderTurns(orientation))
    }

    /** Drops the last depth frame and turns the badge off. */
    fun clearDepthSensor() {
        synchronized(sensorLock) { sensorMap = null }
        reportSensor(false)
    }

    private fun reportSensor(on: Boolean) {
        val changed = synchronized(sensorLock) { (sensorInUse != on).also { sensorInUse = on } }
        if (changed) onDepthSensorChange?.invoke(on)
    }

    // --- stills

    /** What the networks found in the last still. In the Lab the same picture comes back with every move of a slider. */
    private class Still(val pixels: IntArray, val width: Int, val height: Int, val raw: ApertureDepthMap, val people: PersonMaskData?) {
        var face: Result<UnitRect?>? = null
    }

    private var lastStill: Still? = null

    /** Blocking, on a GPU thread, with a gravity-upright picture. */
    @Synchronized
    fun analyzeStill(gpu: Gpu, image: GpuImage, params: ApertureParams): Scene? {
        val pixels = modelPixels(gpu.bitmap(image, INPUT_WIDTH, INPUT_HEIGHT))
        val tap = params.uprightFocus
        var small: Bitmap? = null
        fun small() = small ?: gpu.smallBitmap(image, STILL_EDGE).also { small = it }
        try {
            val known = lastStill?.takeIf { it.width == image.width && it.height == image.height && it.pixels.contentEquals(pixels) }
            val still = known ?: run {
                lastStill = null
                val raw = predict(pixels, INPUT_WIDTH, INPUT_HEIGHT) ?: return null
                Still(pixels, image.width, image.height, raw, people.segment(small(), accurate = true)).also { lastStill = it }
            }
            val fused = params.metricDepth?.let {
                ApertureDepthFusion.fuse(still.raw, it.centerCropped(image.width.toDouble() / image.height, params.depthZoom))
            }
            val depth = fused ?: still.raw.normalized()
            val face = if (tap != null) null else
                (still.face ?: Result.success(faces.largest(small(), 0, accurate = true)).also { still.face = it }).getOrNull()
            return Scene(depth, depth.focusDisparity(tap, face), still.people, fused != null)
        } finally {
            small?.recycle()
        }
    }

    // --- viewfinder

    /** A frame handed to the GPU, read back on the next call so that the viewfinder never waits for it. */
    private class Pending(val input: GpuImage, val face: GpuImage?, val params: ApertureParams, val sensor: ApertureDepthMap?) {
        fun close() {
            input.close()
            face?.close()
        }
    }

    private val previewLock = Any()
    private var pending: Pending? = null
    private var previewBusy = false
    private var previewScene: Scene? = null
    private var previewOrientation = 0
    private var lastPreview = Long.MIN_VALUE / 2
    private var lastCall = Long.MIN_VALUE / 2
    private var lastFace = Long.MIN_VALUE / 2
    private var cachedFace: UnitRect? = null
    private var smoothedFocus: Float? = null
    private var generation = 0

    /** Never waits: returns the latest scene, already turned into the viewfinder, and keeps refreshing it. */
    fun previewScene(gpu: Gpu, image: GpuImage, params: ApertureParams): Scene? {
        val now = nowMs()
        var run = false
        var wantsFace = false
        var ready: Pending? = null
        val scene: Scene?
        val gen: Int
        synchronized(previewLock) {
            // Counted from the last frame, not the last result: a slow model must still be able to deliver
            val paused = now - lastCall > 2000
            lastCall = now
            if (previewOrientation != params.orientation || paused) {
                if (previewOrientation != params.orientation) cachedFace = null
                previewOrientation = params.orientation
                forgetScene() // turned, or stale after the effect was off or the lens changed
            }
            ready = pending
            pending = null
            if (ready == null && !previewBusy && state != State.FAILED && now - lastPreview >= REFRESH_MS) {
                run = true
                previewBusy = true
                lastPreview = now
                wantsFace = params.uprightFocus == null && now - lastFace > 500
                if (wantsFace) lastFace = now
            }
            scene = previewScene
            gen = generation
        }
        try {
            ready?.let { submit(gpu, it, gen) }
            if (run) {
                val sideways = ApertureDepthMap.viewfinderTurns(params.orientation) % 2 == 1
                val input = CiOps.lanczosScale(
                    gpu, image,
                    outputWidth = if (sideways) INPUT_HEIGHT else INPUT_WIDTH, outputHeight = if (sideways) INPUT_WIDTH else INPUT_HEIGHT
                )
                val face = if (wantsFace) gpu.small(image, FACE_EDGE) else null
                val aspect = image.width.toDouble() / image.height
                val sensor = recentDepthFrame(params.orientation)?.centerCropped(if (sideways) 1 / aspect else aspect, params.depthZoom)
                synchronized(previewLock) { pending = Pending(input, face, params, sensor) }
            }
        } catch (t: Throwable) {
            synchronized(previewLock) { previewBusy = false }
            throw t
        }
        return scene
    }

    /** Forgets the viewfinder's scene. Call when the effect is switched off or the lens changes. */
    fun resetPreview() {
        synchronized(previewLock) {
            cachedFace = null
            forgetScene()
        }
    }

    private fun forgetScene() {
        previewScene = null
        smoothedFocus = null
        generation++
        pending?.close()
        if (pending != null) previewBusy = false
        pending = null
        lastFace = Long.MIN_VALUE / 2
    }

    private fun submit(gpu: Gpu, p: Pending, gen: Int) {
        val turns = -ApertureDepthMap.viewfinderTurns(p.params.orientation)
        val argb: IntArray
        val faceBitmap: Bitmap?
        try {
            argb = rotate(modelPixels(gpu.download(p.input)), p.input.width, p.input.height, turns)
            faceBitmap = p.face?.let { gpu.download(it) }
        } finally {
            p.close()
        }
        worker.execute {
            try {
                refresh(argb, faceBitmap, turns, p, gen)
            } finally {
                faceBitmap?.recycle()
                synchronized(previewLock) { previewBusy = false }
            }
        }
    }

    private fun refresh(argb: IntArray, faceBitmap: Bitmap?, turns: Int, p: Pending, gen: Int) {
        val raw = predict(argb, INPUT_WIDTH, INPUT_HEIGHT) ?: return
        val fused = p.sensor?.let { ApertureDepthFusion.fuse(raw, it) }
        val metric = fused != null
        // The sensor may have been switched off while the model was running
        reportSensor(metric && synchronized(sensorLock) { sensorMap != null })
        val upright = fused ?: raw.normalized()
        val face = faceBitmap?.let { faces.largest(it, turns, accurate = false) }
        synchronized(previewLock) {
            if (generation != gen) return
            if (faceBitmap != null) cachedFace = face
            val tap = p.params.uprightFocus
            var focus = upright.focusDisparity(tap, if (tap == null) cachedFace else null)
            val depth = upright.rotatedToViewfinder(p.params.orientation)
            val previous = previewScene?.takeIf { it.metric == metric }
            // Calm frame-to-frame flicker
            val old = previous?.depth
            val calm = if (old != null && old.width == depth.width && old.height == depth.height) {
                ApertureDepthMap(depth.width, depth.height, FloatArray(depth.values.size) { old.values[it] * 0.4f + depth.values[it] * 0.6f })
            } else {
                depth
            }
            smoothedFocus?.let { if (previous != null && abs(it - focus) < 0.25f) focus = it * 0.6f + focus * 0.4f }
            smoothedFocus = focus
            previewScene = Scene(calm, focus, metric = metric)
        }
    }

    // --- helpers

    // Stretching (not letterboxing or rotating) keeps every model pixel useful; measured as accurate as letterbox on iOS
    private fun Gpu.bitmap(image: GpuImage, w: Int, h: Int): Bitmap =
        CiOps.lanczosScale(this, image, outputWidth = w, outputHeight = h).use { download(it) }

    private fun Gpu.small(image: GpuImage, maxEdge: Int): GpuImage {
        val s = min(1.0, maxEdge.toDouble() / max(image.width, image.height))
        return CiOps.lanczosScale(
            this, image, outputWidth = max(32, (image.width * s).toInt()), outputHeight = max(32, (image.height * s).toInt())
        )
    }

    private fun Gpu.smallBitmap(image: GpuImage, maxEdge: Int): Bitmap = small(image, maxEdge).use { download(it) }

    private fun modelPixels(bitmap: Bitmap): IntArray {
        val out = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(out, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        bitmap.recycle()
        return out
    }

    companion object {
        private const val TAG = "AuriAperture"
        const val INPUT_WIDTH = 518
        const val INPUT_HEIGHT = 392
        private const val REFRESH_MS = 120
        private const val STILL_EDGE = 1536
        private const val FACE_EDGE = 480

        /** Set by the app before the first use of [shared]. */
        @Volatile
        internal var sharedModel: () -> DepthModel = { OnnxDepthModel() }

        val shared: ApertureDepthEstimator by lazy { ApertureDepthEstimator(sharedModel()) }

        /** Pixels of a [w] x [h] picture after [quarterTurnsCW] clockwise quarter turns. */
        internal fun rotate(px: IntArray, w: Int, h: Int, quarterTurnsCW: Int): IntArray {
            val turns = Math.floorMod(quarterTurnsCW, 4)
            if (turns == 0) return px
            val ow = if (turns == 2) w else h
            return IntArray(px.size) {
                val x = it % ow
                val y = it / ow
                when (turns) {
                    1 -> px[(h - 1 - x) * w + y]
                    3 -> px[x * w + w - 1 - y]
                    else -> px[px.size - 1 - it]
                }
            }
        }
    }
}
