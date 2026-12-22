package com.auri.camera.aperture

import android.util.Log
import com.auri.camera.engine.ApertureHook
import com.auri.camera.engine.GradeSource
import com.auri.camera.engine.LensSource
import com.auri.camera.engine.PersonMaskData
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.RenderParams
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Simulated aperture (`ApertureEngine.swift`). Runs on the ungraded image, so bokeh and sunstars inherit the film
 * look, tone curve, halation and grain exactly as light through a real lens would.
 */
class ApertureEngine(
    private val estimator: ApertureDepthEstimator = ApertureDepthEstimator.shared,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val grainSeed: () -> Float = { Random.nextFloat() * 512 },
    private val lightWorker: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "Auri-Lights").apply { isDaemon = true } }
) : ApertureHook {

    private data class MaskKey(val style: ApertureStyle, val roundness: Double, val rotation: Double)

    /** What stays on the GPU between pictures. Stills and the viewfinder each have their own, on their own GPU thread. */
    private class Lane(val live: Boolean) {
        var maskKey: MaskKey? = null
        var mask: GpuImage? = null
        var maskMean = 1f
        var black: GpuImage? = null
    }

    /** Blur layer and sunstars of one photo, plus everything needed to put them onto any of its rows. */
    private class Layers(
        val fullWidth: Int, val fullHeight: Int, val black: GpuImage, val blurred: GpuImage?, val stars: GpuImage?,
        val rayStrength: Float, val grain: Float, val seed: Float
    ) : AutoCloseable {
        override fun close() {
            blurred?.close()
            stars?.close()
        }
    }

    private val stills = Lane(false)
    private val viewfinder = Lane(true)

    // --- diagnostics

    private var slowestLiveMs = 0L
    private var lastStillMs = 0L

    @Volatile
    internal var lastError: String? = null

    /** One line for Settings > hardware report. */
    val diagnostics: String
        get() = String.format(
            Locale.US, "slowest viewfinder frame %d ms · last photo %.1f s · %s", slowestLiveMs, lastStillMs / 1000.0, lastError ?: "no GPU errors"
        )

    // --- entry points

    override fun apply(gpu: Gpu, input: GpuImage, params: RenderParams, iso: Float, isPreview: Boolean): GpuImage? = guarded(isPreview) {
        layers(gpu, input, input.width, input.height, params, iso, if (isPreview) viewfinder else stills)?.use { composite(gpu, it, input, 0) }
    }

    override fun lens(gpu: Gpu, source: GradeSource, params: RenderParams, iso: Float): LensSource? = guarded(false) {
        val small = halfSize(gpu, source)
        val layers = small.use { layers(gpu, it, source.width, source.height, params, iso, stills) } ?: return@guarded null
        object : LensSource {
            override val width = source.width
            override val height = source.height
            override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage = source.rows(gpu, y0, y1).use { composite(gpu, layers, it, y0) }
            override fun close() = layers.close()
        }
    }

    /** A photo without the effect is better than no photo. */
    private inline fun <T> guarded(live: Boolean, block: () -> T?): T? {
        val started = nowMs()
        return try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "aperture effect skipped", e)
            lastError = e.message ?: e.javaClass.simpleName
            null
        } finally {
            val t = nowMs() - started
            if (live) slowestLiveMs = max(slowestLiveMs, t) else lastStillMs = t
        }
    }

    // --- layers

    /** [image] shows the whole photo, possibly smaller than [fullW] x [fullH]. Null = nothing to do. */
    private fun layers(gpu: Gpu, image: GpuImage, fullW: Int, fullH: Int, params: RenderParams, iso: Float, lane: Lane): Layers? {
        val p = params.aperture
        if (!p.enabled || image.width <= 64 || image.height <= 64) return null
        val optics = ApertureOptics.resolve(p)
        val wantsBokeh = optics.blurFraction * max(fullW, fullH) > 1.5
        val wantsStars = optics.rayStrength > 0.01
        if (lane.live && !wantsBokeh) estimator.clearDepthSensor()
        if (!wantsBokeh && !wantsStars) return null
        val scene = when {
            !wantsBokeh -> null
            lane.live -> estimator.previewScene(gpu, image, p)
            else -> estimator.analyzeStill(gpu, image, p)
        }
        if (scene == null && !wantsStars) return null

        val black = lane.black ?: gpu.upload(1, 1, Fmt.RGBA8, ByteBuffer.allocateDirect(4)).also { lane.black = it }
        val ev100 = ApertureLightMap.ev100(iso, params.exposureSec, params.lensAperture)
        val lights = if (lane.live) liveLights(gpu, image, ev100) else stillLights(gpu, image, ev100)
        var blurred: GpuImage? = null
        var stars: GpuImage? = null
        try {
            val rotation = (p.rotationDeg + (if (lane.live) p.viewfinderRotationDeg else 0.0)) * PI / 180
            if (scene != null) {
                val (w, h) = ApertureOptics.bokehBuffer(fullW, fullH)
                blurred = bokeh(gpu, image, lights ?: black, black, scene, p.style, optics, rotation, w, h, lane)
            }
            if (wantsStars && lights != null) {
                stars = sunstars(gpu, image, lights, ApertureMask.rayDirections(p.style.spec, rotation), lane.live)
            }
            if (blurred == null && stars == null) return null
            // Re-add roughly the sensor noise the blur averaged away
            val grain = if (lane.live) 0f else min(0.020f, 0.0035f * sqrt(max(iso, 50f) / 100))
            return Layers(fullW, fullH, black, blurred, stars, optics.rayStrength.toFloat(), grain, if (lane.live) 0f else grainSeed())
        } catch (t: Throwable) {
            blurred?.close()
            stars?.close()
            throw t
        } finally {
            if (!lane.live) lights?.close()
        }
    }

    private fun composite(gpu: Gpu, l: Layers, rows: GpuImage, y0: Int): GpuImage {
        val out = gpu.image(rows.width, rows.height)
        gpu.dispatch("ap_composite.comp", listOf(out), listOf(rows, l.blurred ?: l.black, l.stars ?: l.black)) {
            vec2("uFullSize", l.fullWidth.toFloat(), l.fullHeight.toFloat())
            int("uRowOffset", y0)
            float("uHighlight", HIGHLIGHT)
            float("uRayStrength", if (l.stars != null) l.rayStrength else 0f)
            float("uGrain", l.grain)
            float("uSeed", l.seed)
            bool("uHasBokeh", l.blurred != null)
        }
        gpu.barrier()
        return out
    }

    /** Large photos are analyzed at half size, which the blur layer (at most 2048 px) cannot tell apart. */
    private fun halfSize(gpu: Gpu, source: GradeSource): GpuImage {
        val out = gpu.image((source.width + 1) / 2, (source.height + 1) / 2)
        try {
            for (y in 0 until source.height step SHRINK_ROWS) {
                val rows = min(SHRINK_ROWS, source.height - y)
                source.rows(gpu, y, y + rows).use {
                    gpu.dispatch("ap_shrink.comp", listOf(out), listOf(it), groups(out.width), groups((rows + 1) / 2)) {
                        int("uOutY0", y / 2)
                        int("uRows", (rows + 1) / 2)
                    }
                    gpu.barrier()
                }
            }
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    private fun bokeh(
        gpu: Gpu, src: GpuImage, lights: GpuImage, black: GpuImage, scene: ApertureDepthEstimator.Scene,
        style: ApertureStyle, optics: ApertureOptics, rotation: Double, w: Int, h: Int, lane: Lane
    ): GpuImage {
        val mask = maskImage(gpu, style, optics.roundness, rotation, lane)
        val held = ArrayList<GpuImage>()
        fun image(w: Int, h: Int) = gpu.image(w, h).also { held.add(it) }
        fun run(shader: String, out: GpuImage, vararg inputs: GpuImage) {
            gpu.dispatch(shader, listOf(out), inputs.asList())
            gpu.barrier()
        }
        try {
            val d = scene.depth
            val depth = gpu.uploadFloats(d.width, d.height, d.values, Fmt.R32F).also { held.add(it) }
            val matte = scene.people?.let { upload(gpu, it) }?.also { held.add(it) }
            val guide = image(d.width, d.height)
            val steady = image(d.width, d.height)
            val prepared = image(w, h)
            val l0 = image(w, h)
            val l1 = image((l0.width + 1) / 2, (l0.height + 1) / 2)
            val l2 = image((l1.width + 1) / 2, (l1.height + 1) / 2)
            val t0 = image((w + 15) / 16, (h + 15) / 16)
            val t1 = image(t0.width, t0.height)
            run("ap_guide.comp", guide, src, depth)
            run("ap_steady.comp", steady, guide)
            gpu.dispatch("ap_prepare.comp", listOf(prepared), listOf(src, guide, matte ?: black, lights, steady)) {
                float("uMaxRadius", optics.blurFraction.toFloat() * max(w, h))
                float("uFocus", scene.focus)
                float("uDeadZone", 0.08f)
                float("uFullAt", 0.5f)
                float("uPersonLock", if (matte != null) 1f else 0f)
                float("uHighlight", HIGHLIGHT)
            }
            gpu.barrier()
            run("ap_clean.comp", l0, prepared)
            run("ap_reduce.comp", l1, l0)
            run("ap_reduce.comp", l2, l1)
            run("ap_tiles.comp", t0, l2)
            run("ap_dilate.comp", t1, t0)

            // Split so that no single piece of work holds the GPU long enough to disturb the viewfinder
            val strips = if (lane.live) 1 else 16
            val rows = (h + strips - 1) / strips + 7 and 7.inv()
            val out = gpu.image(w, h)
            try {
                for (y in 0 until h step rows) {
                    gpu.dispatch("ap_gather.comp", listOf(out), listOf(l0, l1, l2, t1, mask), groups(w), groups(min(rows, h - y))) {
                        int("uRowOffset", y)
                        float("uTaps", if (lane.live) 96f else 600f)
                        float("uMaskMean", lane.maskMean)
                        float("uCatEye", optics.catEye.toFloat())
                        float("uAspect", src.width.toFloat() / src.height)
                    }
                    gpu.barrier()
                }
            } catch (t: Throwable) {
                out.close()
                throw t
            }
            return out
        } finally {
            held.forEach { it.close() }
        }
    }

    private fun sunstars(gpu: Gpu, src: GpuImage, lights: GpuImage, directions: List<Pair<Double, Double>>, live: Boolean): GpuImage? {
        if (directions.isEmpty()) return null
        val scale = min(1.0, (if (live) 720.0 else 1440.0) / max(src.width, src.height))
        val w = max(32, (src.width * scale).toInt())
        val h = max(32, (src.height * scale).toInt())
        val images = ArrayList<GpuImage>()
        fun image() = gpu.image(w, h).also { images.add(it) }
        var result: GpuImage? = null
        try {
            val bright = image()
            val a = image()
            val b = image()
            var acc = image()
            var next = image()
            gpu.dispatch("ap_bright.comp", listOf(bright), listOf(src, lights))
            gpu.barrier()
            val falloff = streakFalloff(max(w, h))
            directions.forEachIndexed { index, d ->
                var input = bright
                for (pass in 0 until PASSES) {
                    val last = pass == PASSES - 1
                    val output = if (last) next else if (pass % 2 == 0) a else b
                    gpu.dispatch("ap_streak.comp", listOf(output), listOf(input, acc)) {
                        vec2("uDir", d.first.toFloat(), d.second.toFloat())
                        float("uStride", (1 shl 2 * pass).toFloat())
                        float("uFalloff", falloff)
                        bool("uAddAccum", last && index > 0)
                        float("uGain", if (last) streakGain(falloff) else 1f)
                    }
                    gpu.barrier()
                    input = output
                }
                acc = next.also { next = acc }
            }
            result = acc
            return acc
        } finally {
            images.forEach { if (it !== result) it.close() }
        }
    }

    // --- lights

    private val liveLock = Any()
    private var pendingProbe: GpuImage? = null
    private var pendingEv = 0f
    private var lightsBusy = false
    private var lightMap: ApertureLightMap? = null
    private var lightTime = 0L
    /** Bumped by [resetLiveCaches], so a probe still being judged cannot bring old lights back. */
    private var lightGeneration = 0
    private var lightImage: GpuImage? = null
    private var lightImageMap: ApertureLightMap? = null

    private fun probeSize(src: GpuImage): Pair<Int, Int> {
        val k = ApertureLightMap.LONG_EDGE.toFloat() / max(src.width, src.height)
        return max(1, (src.width * k).toInt()) to max(1, (src.height * k).toInt())
    }

    private fun probe(gpu: Gpu, src: GpuImage): GpuImage {
        val (w, h) = probeSize(src)
        val out = gpu.image(w, h)
        gpu.dispatch("ap_probe.comp", listOf(out), listOf(src))
        gpu.barrier()
        return out
    }

    private fun stillLights(gpu: Gpu, src: GpuImage, ev100: Float): GpuImage? {
        val map = probe(gpu, src).use { ApertureLightMap.detect(gpu.downloadFloats(it), it.width, it.height, ev100) }
        return if (map.lights.isEmpty()) null else upload(gpu, map)
    }

    /** Lights found in a recent viewfinder frame: a few frames of lag instead of waiting for the GPU. Owned by the engine. */
    private fun liveLights(gpu: Gpu, src: GpuImage, ev100: Float): GpuImage? {
        val now = nowMs()
        val ready: GpuImage?
        val ev: Float
        val start: Boolean
        var map: ApertureLightMap?
        val generation: Int
        synchronized(liveLock) {
            map = lightMap
            // Too old, or the picture's shape changed
            if (now - lightTime > 1000 || map?.let { it.width to it.height } != probeSize(src)) {
                map = null
                lightMap = null
            }
            ready = pendingProbe
            ev = pendingEv
            pendingProbe = null
            start = ready == null && !lightsBusy
            if (start) lightsBusy = true
            generation = lightGeneration
        }
        try {
            if (ready != null) {
                val w = ready.width
                val h = ready.height
                val cells = ready.use { gpu.downloadFloats(it) }
                lightWorker.execute { judge(cells, w, h, ev, generation) }
            } else if (start) {
                val next = probe(gpu, src)
                synchronized(liveLock) {
                    pendingProbe = next
                    pendingEv = ev100
                }
            }
        } catch (t: Throwable) {
            synchronized(liveLock) { lightsBusy = false }
            throw t
        }
        if (lightImageMap !== map) {
            lightImage?.close()
            lightImage = map?.takeIf { it.isVisible }?.let { upload(gpu, it) }
            lightImageMap = map
        }
        return lightImage
    }

    private fun judge(cells: FloatArray, w: Int, h: Int, ev100: Float, generation: Int) {
        try {
            val old = synchronized(liveLock) { lightMap }
            // Old cells are harmless because the pixel must also be bright
            val map = ApertureLightMap.detect(cells, w, h, ev100, old?.lights.orEmpty()).fadedFrom(old)
            synchronized(liveLock) {
                if (generation == lightGeneration) {
                    lightMap = map
                    lightTime = nowMs()
                }
            }
        } finally {
            synchronized(liveLock) { lightsBusy = false }
        }
    }

    /** Forgets everything carried over between viewfinder frames. Call when the effect is switched off or the lens changes. */
    fun resetLiveCaches() {
        synchronized(liveLock) {
            lightMap = null
            lightGeneration++
            if (pendingProbe != null) lightsBusy = false
            pendingProbe?.close()
            pendingProbe = null
        }
        estimator.resetPreview()
    }

    /** Frees what is kept on the GPU. Call on a GPU thread while nothing is rendering. */
    fun releaseGpuCaches() {
        resetLiveCaches()
        lightImage?.close()
        lightImage = null
        lightImageMap = null
        for (lane in listOf(stills, viewfinder)) {
            lane.mask?.close()
            lane.black?.close()
            lane.mask = null
            lane.black = null
            lane.maskKey = null
        }
    }

    // --- helpers

    private fun maskImage(gpu: Gpu, style: ApertureStyle, roundness: Double, rotation: Double, lane: Lane): GpuImage {
        val key = MaskKey(style, roundAway(roundness * 100) / 100, roundAway(rotation * 1000) / 1000)
        lane.mask?.let { if (lane.maskKey == key) return it }
        val bytes = ApertureMask.bake(style.spec, key.roundness, key.rotation)
        lane.mask?.close()
        lane.maskMean = ApertureMask.meanOverDisc(bytes).toFloat()
        lane.maskKey = key
        return upload(gpu, ApertureMask.SIZE, ApertureMask.SIZE, bytes).also { lane.mask = it }
    }

    private fun upload(gpu: Gpu, map: ApertureLightMap) = upload(gpu, map.width, map.height, map.mask)

    private fun upload(gpu: Gpu, m: PersonMaskData) =
        upload(gpu, m.width, m.height, ByteArray(m.confidences.size) { (m.confidences[it] * 255 + 0.5f).toInt().toByte() })

    /** One 8-bit channel; ES 3.1 cannot rely on filtering for a float one. */
    private fun upload(gpu: Gpu, w: Int, h: Int, values: ByteArray): GpuImage {
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (i in values.indices) buf.put(i * 4, values[i])
        return gpu.upload(w, h, Fmt.RGBA8, buf)
    }

    companion object {
        private const val TAG = "AuriAperture"
        private const val HIGHLIGHT = 9f
        private const val PASSES = 4
        private const val SHRINK_ROWS = 512

        val shared: ApertureEngine by lazy { ApertureEngine() }

        private fun groups(px: Int) = (px + 7) / 8

        /** e-folding ray length of 3 % of the long edge at any buffer size. */
        internal fun streakFalloff(longEdge: Int): Float = exp(-1 / (0.030f * longEdge))

        /** Normalizes the streak sum so ray brightness does not depend on buffer resolution. */
        internal fun streakGain(falloff: Float): Float = (1 - falloff) * 14
    }
}
