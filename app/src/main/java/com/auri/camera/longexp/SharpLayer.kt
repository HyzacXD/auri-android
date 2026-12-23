package com.auri.camera.longexp

import android.content.Context
import android.graphics.Bitmap
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The sharp photo taken just before a long exposure: viewfinder frames have a quarter of its pixels, and their mean is
 * softer still. Only its fine detail is used, and only where nothing moved (`le_detail.comp`).
 */
internal object SharpLayer {
    private const val STRIP = 512

    /** [exposure] in the size of [photo]. [toPhoto]: pixel of the exposure -> pixel of the photo. */
    fun apply(gpu: Gpu, context: Context, exposure: MappedImage, photo: GpuImage, toPhoto: SRMatrix, steady: GpuImage): MappedImage {
        val w = exposure.width
        val h = exposure.height
        val k = max(1.0, min(photo.width.toDouble() / w, photo.height.toDouble() / h))
        val outW = (w * k / 2).roundToInt() * 2
        val outH = (h * k / 2).roundToInt() * 2
        val open = ArrayList<GpuImage>()
        fun GpuImage.kept() = also { open += it }
        try {
            val base = exposure.rows(gpu, 0, h).kept()
            val factor = max(1, k.roundToInt())
            val low = CiOps.srgbToLinear(gpu, base).use { CiOps.gaussianBlur(gpu, it, BLUR) }.kept()
            val small = CiOps.reduceBlocks(gpu, photo, factor, pad = 0)
            val placed = small.use {
                val map = SRMatrix.pixelScale(1.0 / factor) * toPhoto
                FrameAligner.sample(gpu, it, w, h, map, encode = false)
            }
            val photoLow = placed.use { CiOps.srgbToLinear(gpu, it) }.use { CiOps.gaussianBlur(gpu, it, BLUR) }.kept()
            val wide = max(w, h) / 20f
            val lowWide = CiOps.gaussianBlur(gpu, low, wide).kept()
            val photoWide = CiOps.gaussianBlur(gpu, photoLow, wide).kept()
            val result = MappedImage.create(context.cacheDir, outW, outH)
            for (y0 in 0 until outH step STRIP) gpu.image(outW, min(STRIP, outH - y0)).use { out ->
                gpu.dispatch("le_detail.comp", listOf(out), listOf(base, low, photo, photoLow, steady, lowWide, photoWide)) {
                    mat3("uMap", toPhoto.toFloats(), transpose = true)
                    vec2("uFull", outW.toFloat(), outH.toFloat())
                    int("uOutY0", y0)
                }
                gpu.barrier()
                val part: Bitmap = gpu.download(out)
                result.write(part, y0)
                part.recycle()
            }
            return result
        } finally {
            open.forEach { it.close() }
        }
    }

    /** Wide enough to hide how much softer the exposure is. */
    private const val BLUR = 2f
}
