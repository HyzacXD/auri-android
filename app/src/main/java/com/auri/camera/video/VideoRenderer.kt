package com.auri.camera.video

import android.graphics.Bitmap
import android.util.Log
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.TexturePool
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The look of the moment. */
internal class FrameLook(val params: RenderParams, val iso: Float, val video: VideoParams, /** Quarter turns that put people upright. */ val turnsCW: Int, /** Makes the camera's log or HLG light as bright as it was. */ var gain: Float = 1f)

/**
 * All that happens to a video frame on the GPU: noise, look or log curve, portrait, stabilisation, screen, encoder. Only on
 * the GL thread of [context]. A recorded frame waits a few frames, so that the stabilisation knows what the hand does next.
 */
internal class VideoRenderer(
    private val context: GpuContext, private val pipeline: ImagePipeline, val plan: VideoPlan, private val mirrored: Boolean, private val sensorOrientation: Int,
    /** `null`: the frame is only cropped by the plan's margin, or not at all. */
    private val path: SteadyPath?,
    /** Memory for frames that wait. */
    private val budget: Long
) : AutoCloseable {
    private class Queued(val image: GpuImage, val clock: FrameClock, val shape: FrameShape)

    private var denoiser: VideoDenoiser? = null
    private var people: PersonFollower? = null
    private val queue = ArrayDeque<Queued>()
    private var sink: EncoderSurface? = null
    private var timeOf: ((Long) -> Long?)? = null
    private val photo = AtomicReference<CompletableDeferred<Bitmap?>?>()

    /** Set when the phone cannot keep up. */
    @Volatile
    var skipDenoise = false
    @Volatile
    var skipPortrait = false
    /** Frames that reached the encoder. */
    @Volatile
    var recorded = 0
        private set
    @Volatile
    var failure: Exception? = null
        private set
    val isTenBit get() = sink?.tenBit == true

    /** From now on frames go into the encoder. [timeOf]: a frame's time in the film, or `null` when it does not belong to it. */
    fun start(surface: android.view.Surface, timeOf: (Long) -> Long?) {
        failure = null
        recorded = 0
        sink = EncoderSurface(context, surface, plan.tenBit)
        this.timeOf = timeOf
    }

    /** Sends the waiting frames and lets go of the encoder. */
    fun finish(gpu: Gpu) {
        while (queue.isNotEmpty()) send(gpu)
        sink?.close()
        sink = null
        timeOf = null
    }

    /** The next frame as it is recorded, upright for the phone held upright. */
    fun takePhoto(): CompletableDeferred<Bitmap?> = CompletableDeferred<Bitmap?>().also { photo.getAndSet(it)?.complete(null) }

    /** Somebody wants the next frame in full size; otherwise the screen's is enough. */
    val needsFull get() = sink != null || photo.get() != null

    /** What the screen shows for [raw]; both belong to the caller. [full]: it has the size of the film. */
    fun frame(gpu: Gpu, raw: GpuImage, clock: FrameClock, shape: FrameShape, look: FrameLook, full: Boolean = true): GpuImage {
        // Memory for a frame that is not kept has to be found anew for every step of every frame, which takes longer than the steps
        context.pool.budgetBytes = max(TexturePool.PREVIEW_BUDGET_BYTES, raw.width * raw.height * 8L * KEPT)
        val merge = if (skipDenoise) 1 else look.video.denoise.frames
        val clean = if (merge > 1) (denoiser ?: VideoDenoiser().also { denoiser = it }).next(gpu, raw, merge) else raw
        if (merge <= 1) dropDenoiser()
        val picture = develop(gpu, clean, look)
        var kept = false
        try {
            val ask = if (full) photo.getAndSet(null) else null
            val direct = if (plan.source != null && (look.video.viewAssist || ask != null)) colour(gpu, clean, null, look.gain) else null
            val seen = try {
                val now = path?.bands(clock, shape, clock.middle) ?: Bands.plain(plan.margin, shape.width, shape.height)
                // A log picture is of use only in a film: the photo gets normal contrast
                ask?.complete(warp(gpu, direct ?: picture, now, shape, shape.width, shape.height).use { gpu.download(it) })
                val k = min(1.0, SCREEN_EDGE.toDouble() / max(shape.width, shape.height))
                warp(gpu, direct?.takeIf { look.video.viewAssist } ?: picture, now, shape, (shape.width * k).roundToInt(), (shape.height * k).roundToInt())
            } finally {
                direct?.close()
            }
            if (sink != null && failure == null) {
                queue.addLast(Queued(picture, clock, shape))
                kept = true
                while (queue.size > lookAhead(shape)) send(gpu)
            }
            return seen
        } finally {
            if (!kept) picture.close()
        }
    }

    private fun lookAhead(shape: FrameShape): Int =
        if (path == null) 0 else (budget / (shape.width * shape.height * 8L)).toInt().coerceIn(2, (plan.fps * 0.4).roundToInt())

    private fun develop(gpu: Gpu, clean: GpuImage, look: FrameLook): GpuImage {
        if (plan.source != null) return colour(gpu, clean, plan.curve, look.gain)
        // The bokeh is part of the portrait and goes with it
        val params = if (skipPortrait) look.params.copy(aperture = look.params.aperture.copy(enabled = false)) else look.params
        val graded = pipeline.applyGrading(gpu, clean, params, look.iso, isPreview = true)
        val v = look.video
        if (!v.grades || skipPortrait) {
            people?.close()
            people = null
            return graded
        }
        val layers = (people ?: PersonFollower().also { people = it }).next(gpu, clean, look.turnsCW) ?: return graded
        return graded.use {
            val out = gpu.image(clean.width, clean.height)
            gpu.dispatch("vd_portrait.comp", listOf(out), listOf(graded, clean, layers.mask, layers.guide)) {
                float("uSkinProtect", v.skinProtect.toFloat())
                float("uSkinWarmth", v.skinWarmth.toFloat())
                float("uSkinLight", v.skinLight.toFloat())
                float("uAroundLight", v.surroundingsLight.toFloat())
                float("uAroundColour", v.surroundingsColour.toFloat())
            }
            gpu.barrier()
            out
        }
    }

    /** [curve] `null`: normal contrast for the screen. */
    private fun colour(gpu: Gpu, clean: GpuImage, curve: VideoCurve?, gain: Float): GpuImage = colour(gpu, clean, plan.source!!, curve, gain)

    private fun warp(gpu: Gpu, image: GpuImage, bands: Array<DoubleArray>, shape: FrameShape, w: Int, h: Int): GpuImage {
        val out = gpu.image(w, h)
        texels(gpu, bands).use { b ->
            gpu.dispatch("vd_warp.comp", listOf(out), listOf(image, b)) {
                bool("uRowsAlongX", shape.rowsAlongX)
                bool("uRowsReversed", shape.rowsReversed)
            }
        }
        gpu.barrier()
        return out
    }

    private fun texels(gpu: Gpu, bands: Array<DoubleArray>) = gpu.uploadFloats(3, Bands.COUNT, Bands.texels(bands), Fmt.RGBA32F)

    private fun send(gpu: Gpu) {
        val q = queue.removeFirst()
        q.image.use {
            val time = timeOf?.invoke(q.clock.start) ?: return
            val target = sink ?: return
            val bands = path?.bands(q.clock, q.shape, Long.MAX_VALUE / 2) ?: Bands.plain(plan.margin, q.shape.width, q.shape.height)
            try {
                texels(gpu, bands).use { b -> target.draw(q.image, b, q.shape, EncoderSurface.toUpright(sensorOrientation, mirrored), time) }
                recorded++
            } catch (e: RuntimeException) {
                Log.e("AuriVideo", "frame not recorded", e)
                failure = e
            }
        }
    }

    private fun dropDenoiser() {
        denoiser?.close()
        denoiser = null
    }

    override fun close() {
        queue.forEach { it.image.close() }
        queue.clear()
        sink?.close()
        sink = null
        dropDenoiser()
        people?.close()
        people = null
        photo.getAndSet(null)?.complete(null)
        context.pool.budgetBytes = TexturePool.PREVIEW_BUDGET_BYTES
        context.run { context.pool.trimOnGlThread(TexturePool.PREVIEW_BUDGET_BYTES) }
    }

    companion object {
        const val SCREEN_EDGE = 1440
        /** Frames in full size that one frame goes through. */
        private const val KEPT = 6

        /** With a tone curve of ours the camera is told to expose this much darker, for more room in the highlights. */
        const val PROTECT_EV = 1f

        /** Scene light as the camera delivered it, in the colours and curve of [curve]; `null`: for the screen. */
        fun colour(gpu: Gpu, image: GpuImage, source: LightSource, curve: VideoCurve?, gain: Float = 1f): GpuImage {
            val from = if (source == LightSource.HLG) Gamut.REC2020 else Gamut.REC709
            val m = from.matrixTo(curve?.gamut ?: Gamut.REC709)
            val out = gpu.image(image.width, image.height)
            gpu.dispatch("vd_colour.comp", listOf(out), listOf(image)) {
                int("uSource", source.ordinal)
                int("uCurve", curve?.ordinal ?: -1)
                // The matrix is stored row by row, GL wants columns
                mat3("uGamut", FloatArray(9) { m[it % 3 * 3 + it / 3].toFloat() })
                float("uGain", gain)
                float("uSteepness", Carrier.STEEPNESS.toFloat())
            }
            gpu.barrier()
            return out
        }

        /** [image] in the size [w] x [h]; [taps]: half as many as pixels become one, in each direction. */
        fun small(gpu: Gpu, image: GpuImage, w: Int, h: Int, taps: Int): GpuImage {
            val out = gpu.image(w, h)
            gpu.dispatch("vd_small.comp", listOf(out), listOf(image)) { int("uTaps", taps) }
            gpu.barrier()
            return out
        }

        /** Small and grey, for everything that looks at movement. */
        fun grey(gpu: Gpu, frame: GpuImage) = com.auri.camera.longexp.LongExposureAccumulator.gray(gpu, frame)
    }
}
