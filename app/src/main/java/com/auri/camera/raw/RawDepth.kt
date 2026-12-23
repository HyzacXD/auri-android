package com.auri.camera.raw

import android.util.Log
import com.auri.camera.detail.Deblur
import com.auri.camera.detail.LocalTone
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage

/**
 * Developing for RAW HDR opens every shadow, which alone looks flat. This closes them again in part, as a camera's own tone curve does,
 * but place by place: dark parts are dark again, and what the RAW frames hold in them stays as clear as it was. Before that it
 * takes back the softness of the lens.
 */
internal object RawDepth {
    /** How much depth a picture bears whose middle brightness is [median]: a dark scene would drown in black. */
    fun amount(median: Float): Float = ((median - 0.06f) / 0.16f).coerceIn(0f, 1f).let { 0.25f + 0.75f * it * it * (3 - 2 * it) }

    /** Slope 0.34 at black, so that nothing vanishes there, 1.3 in the middle. Black and white stay. */
    fun curve(x: Float, amount: Float): Float {
        val s = x * x * (3 - 2 * x)
        return x + amount * (0.55f * (s - x) - 0.12f * x * (1 - x) * (1 - x))
    }

    /** [image] is sRGB and stays the caller's. */
    fun apply(gpu: Gpu, image: GpuImage): GpuImage {
        val blur = Deblur.measure(gpu, image.width, image.height, most = 1.2f) { y, n -> CiOps.crop(gpu, image, 0, y, image.width, n) }
        Log.i("RawDepth", "blur ${Deblur.describe(blur)}")
        if (blur == null) return tone(gpu, image)
        return Deblur.apply(gpu, image, blur).use { tone(gpu, it) }
    }

    private fun tone(gpu: Gpu, image: GpuImage) = LocalTone.apply(gpu, image) { median ->
        val k = amount(median)
        LocalTone.Look(detail = 0.78f, shadowDetail = 0.7f, noise = 0.03f) { curve(it, k) }
    }
}
