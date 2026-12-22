package com.auri.camera.engine

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * GPU runner for Authentic Lighting (`NativeLightEngine.swift`).
 *
 * Viewfinder and saved photo take the exact same filtered-downscale -> guided-field -> compute
 * path so they match in brightness and tone. Supports precomputed fields and full-image strip
 * coordinates for >16 MP horizontal strip processing.
 */
class NativeLightEngine {

    /**
     * Analyzes [input] using Lanczos filtered downscale to [NativeLightField.gridSize] so a
     * 12/48 MP photo and the viewfinder measure identical light.
     */
    fun analyze(gpu: Gpu, input: GpuImage): NativeLightField? {
        if (input.width <= 16 || input.height <= 16) return null
        // Photos start from 4x block averages: horizontal strips of a >16 MP photo can only gather those, and the
        // neural looks amplify even the small difference to a direct Lanczos reduction.
        if (max(input.width, input.height) >= 4 * SOURCE_FACTOR * NativeLightField.LONG_EDGE) {
            return CiOps.reduceBlocks(gpu, input, SOURCE_FACTOR, pad = 0).use { analyze(gpu, it) }
        }
        val (gw, gh) = NativeLightField.gridSize(input.width.toDouble(), input.height.toDouble())
        val bmp = CiOps.lanczosScale(gpu, input, outputWidth = gw, outputHeight = gh).use { small ->
            gpu.download(small)
        }
        try {
            val pixels = IntArray(gw * gh)
            bmp.getPixels(pixels, 0, gw, 0, 0, gw, gh)
            val rgba = ByteArray(gw * gh * 4)
            var dst = 0
            for (i in 0 until gw * gh) {
                val argb = pixels[i]
                rgba[dst] = ((argb ushr 16) and 0xFF).toByte()
                rgba[dst + 1] = ((argb ushr 8) and 0xFF).toByte()
                rgba[dst + 2] = (argb and 0xFF).toByte()
                rgba[dst + 3] = ((argb ushr 24) and 0xFF).toByte()
                dst += 4
            }
            return NativeLightField.fromRgba(rgba, gw, gh)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Applies Authentic Lighting to [input].
     *
     * Pass [precomputedField] along with [fullWidth], [fullHeight], [offsetX], [offsetY] when
     * rendering >16 MP horizontal strips so field statistics are measured once on the whole image.
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun apply(
        gpu: Gpu,
        input: GpuImage,
        precomputedField: NativeLightField? = null,
        fullWidth: Int = input.width,
        fullHeight: Int = input.height,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): GpuImage {
        if (input.width <= 16 || input.height <= 16) {
            return CiOps.copy(gpu, input)
        }
        val field = precomputedField ?: analyze(gpu, input) ?: return CiOps.copy(gpu, input)
        val u = field.uniforms

        val byteSize = field.coefficients.size * 4
        val bufData = ByteBuffer.allocateDirect(byteSize).order(ByteOrder.nativeOrder())
        bufData.asFloatBuffer().put(field.coefficients)
        bufData.rewind()

        return gpu.buffer(byteSize, bufData).use { fieldBuf ->
            val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
            try {
                gpu.dispatch(SHADER_NATIVE_LIGHT, listOf(out), listOf(input, fieldBuf)) {
                    float("uAmount", u.amount)
                    float("uPivot", u.pivot)
                    float("uShadowLimit", u.shadowLimit)
                    float("uLightLimit", u.lightLimit)
                    int("uFieldWidth", u.fieldWidth)
                    int("uFieldHeight", u.fieldHeight)
                    int("uFullWidth", fullWidth)
                    int("uFullHeight", fullHeight)
                    int("uOffsetX", offsetX)
                    int("uOffsetY", offsetY)
                }
                gpu.barrier()
                out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        }
    }

    companion object {
        internal const val SOURCE_FACTOR = 4

        const val SHADER_NATIVE_LIGHT = "native_light_apply.comp"

        val shared: NativeLightEngine by lazy { NativeLightEngine() }
    }
}
