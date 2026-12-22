package com.auri.camera.engine

import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.Lut3D
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CPU-side B-major RGBA Float32 3D color cube (`((b * dim + g) * dim + r) * 4`).
 *
 * Matches Core Image `CIColorCube` / `Gpu.lut3d` axis ordering (R-fastest, G-middle, B-slowest).
 */
class CubePayload(
    val dimension: Int,
    val rgbaFloats: FloatArray
) {
    init {
        require(dimension >= 2) { "Cube dimension must be >= 2, got $dimension" }
        require(rgbaFloats.size == dimension * dimension * dimension * 4) {
            "Cube float count ${rgbaFloats.size} != ${dimension}^3 * 4"
        }
    }

    fun toDirectByteBuffer(): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(rgbaFloats.size * 4).order(ByteOrder.nativeOrder())
        buf.asFloatBuffer().put(rgbaFloats)
        buf.rewind()
        return buf
    }

    fun uploadLut3D(gpu: Gpu): Lut3D = gpu.lut3d(dimension, toDirectByteBuffer())
}
