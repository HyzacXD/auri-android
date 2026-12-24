package com.auri.camera.longexp

import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.ceil
import kotlin.math.max

/**
 * Follows everything that moves from one frame of a long exposure to the next, so that `le_add.comp` can fill in the way between them.
 * In daylight each frame sees only a hundredth of its time: water drawn from the frames alone is a pile of separate copies.
 *
 * Keeps the last frame in its final place (4 bytes a pixel, twice) and its small copies. For one [Gpu]'s thread.
 */
internal class MotionFlow(private val width: Int, private val height: Int) : AutoCloseable {
    private var before: GpuImage? = null
    private var after: GpuImage? = null
    private var small: List<GpuImage> = emptyList()

    /** What le_add.comp needs: the last frame, this one, and the way from one to the other in pixels of [flow]. */
    class Step(val before: GpuImage, val after: GpuImage, val flow: GpuImage) : AutoCloseable {
        override fun close() = flow.close()
    }

    /** `null` for the first frame. [map]: pixel of the exposure -> pixel of [frame]. The result is good until the next call. */
    fun next(gpu: Gpu, frame: GpuImage, map: SRMatrix): Step? {
        val now = before ?: gpu.image(width, height, Fmt.RGBA8)
        before = after
        after = now
        gpu.dispatch("le_place.comp", listOf(now), listOf(frame)) { mat3("uMap", map.toFloats(), transpose = true) }
        gpu.barrier()
        val last = small
        small = shrink(gpu, now)
        val old = before
        if (old == null || last.isEmpty()) return null
        var flow: GpuImage? = null
        try {
            // The largest copy only gives detail to the next one: half its size is enough for a movement
            for (level in small.size - 1 downTo 1) {
                val out = gpu.image(small[level].width, small[level].height, Fmt.RGBA16F)
                val coarse = flow
                flow = out
                coarse.use {
                    gpu.dispatch("le_flow.comp", listOf(out), listOf(last[level], small[level], coarse ?: small[level])) {
                        bool("uHasCoarse", coarse != null)
                        int("uSteps", if (coarse == null) 6 else 3)
                    }
                    gpu.barrier()
                }
            }
            return Step(old, now, flow!!).also { flow = null }
        } finally {
            flow?.close()
            last.forEach { it.close() }
        }
    }

    private fun shrink(gpu: Gpu, image: GpuImage): List<GpuImage> {
        val made = ArrayList<GpuImage>()
        try {
            var from = image
            for (level in 0 until LEVELS) {
                val k = if (level == 0) max(1, ceil(max(width, height) / EDGE).toInt()) else 2
                val out = gpu.image(max(1, from.width / k), max(1, from.height / k), Fmt.R32F)
                made += out
                gpu.dispatch("le_shrink.comp", listOf(out), listOf(from)) {
                    int("uFactor", k)
                    bool("uColour", level == 0)
                }
                gpu.barrier()
                from = out
            }
            return made
        } catch (e: Throwable) {
            made.forEach { it.close() }
            throw e
        }
    }

    override fun close() {
        before?.close()
        after?.close()
        small.forEach { it.close() }
        before = null
        after = null
        small = emptyList()
    }

    private companion object {
        const val EDGE = 640.0
        const val LEVELS = 5
    }
}
