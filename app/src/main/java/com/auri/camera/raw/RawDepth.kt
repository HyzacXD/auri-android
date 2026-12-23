package com.auri.camera.raw

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.max

/**
 * Developing for RAW HDR opens every shadow, which alone looks flat. This closes them again in part, as a camera's own tone curve does:
 * what the RAW frames hold stays visible, but dark parts are dark again.
 */
internal object RawDepth {
    private const val EDGE = 256

    /** How much depth a picture bears whose middle brightness is [median]: a dark scene would drown in black. */
    fun amount(median: Float): Float = ((median - 0.06f) / 0.16f).coerceIn(0f, 1f).let { 0.25f + 0.75f * it * it * (3 - 2 * it) }

    /** [image] is sRGB and stays the caller's. */
    fun apply(gpu: Gpu, image: GpuImage): GpuImage {
        val amount = amount(median(gpu, image))
        val out = gpu.image(image.width, image.height, Fmt.RGBA16F)
        try {
            gpu.dispatch("raw_depth.comp", listOf(out), listOf(image)) { float("uAmount", amount) }
            gpu.barrier()
            return out
        } catch (e: Throwable) {
            out.close()
            throw e
        }
    }

    private fun median(gpu: Gpu, image: GpuImage): Float =
        CiOps.reduceBlocks(gpu, image, max(1, (max(image.width, image.height) + EDGE - 1) / EDGE), pad = 0).use { small ->
            val v = gpu.downloadFloats(small)
            val light = FloatArray(small.width * small.height) { 0.2126f * v[it * 4] + 0.7152f * v[it * 4 + 1] + 0.0722f * v[it * 4 + 2] }
            light.sort()
            light[light.size / 2]
        }
}
