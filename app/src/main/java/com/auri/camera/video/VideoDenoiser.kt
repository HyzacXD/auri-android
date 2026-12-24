package com.auri.camera.video

import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Merges each frame with the clean picture so far, moved to where things are now (after Google's phone denoiser and EMVD,
 * see docs). What does not fit within the measured noise is taken from the new frame alone, so nothing leaves a trail.
 * Only on the GL thread.
 */
internal class VideoDenoiser : AutoCloseable {
    private var past: GpuImage? = null
    private var small: GpuImage? = null
    private var tiny: GpuImage? = null
    private var noise = FloatArray(BINS) { FIRST_GUESS }
    private var count = 0L
    private var measures = true
    /** Has seen the noise of this film. */
    var knows = false
        private set

    /** Expected difference of two frames in the middle tones, for the hardware report and the tests. */
    val level get() = noise[BINS / 2]

    /** The clean picture; it belongs to the denoiser and stays valid until the next call. [frames]: how many to merge at most. */
    fun next(gpu: Gpu, frame: GpuImage, frames: Int): GpuImage {
        val half = shrink(gpu, frame, 2)
        val eighth = shrink(gpu, half, 4)
        val before = past?.takeIf { it.width == frame.width && it.height == frame.height }
        val oldHalf = small
        val oldEighth = tiny
        val out = gpu.image(frame.width, frame.height)
        if (before == null || oldHalf == null || oldEighth == null) {
            // The first frame becomes the past with a weight of one
            gpu.uploadFloats(1, 1, FloatArray(4), Fmt.RGBA16F).use { still -> fuse(gpu, out, frame, frame, still, 1) }
        } else {
            motion(gpu, half, eighth, oldHalf, oldEighth).use { motion ->
                if (measures && count % MEASURE_EVERY == 1L) measure(gpu, frame, before, motion)
                fuse(gpu, out, frame, before, motion, frames)
            }
        }
        past?.close()
        oldHalf?.close()
        oldEighth?.close()
        half.close()
        eighth.close()
        past = out
        // The next frame is looked for in the clean picture itself: small errors of the way are then seen and corrected
        // instead of adding up
        small = shrink(gpu, out, 2)
        tiny = shrink(gpu, small!!, 4)
        count++
        return out
    }

    /** Another past for the same film, which begins with the next frame. Its noise is what [other] measured. */
    fun restart(other: VideoDenoiser) {
        forget()
        measures = false
        noise = other.noise
    }

    /** Learns the noise from two neighbouring frames before the first one is worked on. */
    fun learn(gpu: Gpu, a: GpuImage, b: GpuImage) {
        next(gpu, a, 2)
        next(gpu, b, 2)
        forget()
    }

    /** The last clean picture together with that of [later], which came from the frames after it, in the opposite order. For the caller to close. */
    fun join(gpu: Gpu, later: VideoDenoiser): GpuImage {
        val own = past!!
        val out = gpu.image(own.width, own.height)
        motion(gpu, small!!, tiny!!, later.small!!, later.tiny!!).use { fuse(gpu, out, own, later.past!!, it, 16, isBoth = true) }
        return out
    }

    private fun motion(gpu: Gpu, half: GpuImage, eighth: GpuImage, oldHalf: GpuImage, oldEighth: GpuImage): GpuImage =
        match(gpu, eighth, oldEighth, null, 4).use { coarse -> match(gpu, half, oldHalf, coarse, 1).use { calm(gpu, it) } }

    private fun shrink(gpu: Gpu, image: GpuImage, factor: Int): GpuImage {
        val out = gpu.image(max(8, image.width / factor), max(8, image.height / factor))
        gpu.dispatch("vd_shrink.comp", listOf(out), listOf(image)) { int("uFactor", factor) }
        gpu.barrier()
        return out
    }

    private fun match(gpu: Gpu, now: GpuImage, before: GpuImage, coarse: GpuImage?, reach: Int): GpuImage {
        val out = gpu.image((now.width + 7) / 8, (now.height + 7) / 8)
        gpu.dispatch("vd_match.comp", listOf(out), listOf(now, before, coarse ?: now)) {
            bool("uHasCoarse", coarse != null)
            float("uScale", 4f)
            int("uReach", reach)
        }
        gpu.barrier()
        return out
    }

    private fun calm(gpu: Gpu, motion: GpuImage): GpuImage {
        val out = gpu.image(motion.width, motion.height)
        gpu.dispatch("vd_calm.comp", listOf(out), listOf(motion))
        gpu.barrier()
        return out
    }

    private fun fuse(gpu: Gpu, out: GpuImage, now: GpuImage, before: GpuImage, motion: GpuImage, frames: Int, isBoth: Boolean = false) {
        gpu.dispatch("vd_fuse.comp", listOf(out), listOf(now, before, motion)) {
            floatArray("uNoise", noise)
            float("uMost", frames.toFloat())
            bool("uBoth", isBoth)
        }
        gpu.barrier()
    }

    private fun measure(gpu: Gpu, now: GpuImage, before: GpuImage, motion: GpuImage) {
        val cells = gpu.image(CELLS, CELLS, Fmt.RGBA16F).use {
            gpu.dispatch("vd_noise.comp", listOf(it), listOf(now, before, motion))
            gpu.barrier()
            gpu.downloadFloats(it)
        }
        val seen = estimate(cells, noise)
        // The first look counts fully, later ones follow the light slowly
        val k = if (count < MEASURE_EVERY && !knows) 1f else 0.3f
        knows = true
        noise = FloatArray(BINS) { noise[it] + (seen[it] - noise[it]) * k }
    }

    override fun close() = forget()

    private fun forget() {
        past?.close()
        small?.close()
        tiny?.close()
        past = null
        small = null
        tiny = null
        count = 0
    }

    companion object {
        const val BINS = 8
        private const val CELLS = 48
        private const val MEASURE_EVERY = 8
        private const val FIRST_GUESS = 0.006f
        private const val LEAST = 0.0015f
        /** More than this is movement, not noise. */
        private const val MOST = 0.03f

        /**
         * Noise by brightness from cells of (brightness, difference, -, -). Moving things differ more than noise, so the
         * calmer cells count. Brightness that is not in the picture takes the value of its neighbour, or of [old].
         */
        fun estimate(cells: FloatArray, old: FloatArray): FloatArray {
            val bins = Array(BINS) { ArrayList<Float>() }
            for (i in cells.indices step 4) bins[(cells[i] * (BINS - 1) + 0.5f).toInt().coerceIn(0, BINS - 1)] += cells[i + 1]
            val found = Array(BINS) { b -> bins[b].takeIf { it.size >= 24 }?.let { v -> v.sort(); (v[(v.size * 0.4).toInt()] * 1.1f).coerceIn(LEAST, MOST) } }
            return FloatArray(BINS) { b ->
                found[b] ?: found.indices.filter { found[it] != null }.minByOrNull { abs(it - b) }?.let { found[it] } ?: min(old[b], MOST)
            }
        }
    }
}
