package com.auri.camera.longexp

import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Noise of the viewfinder frames by brightness, from two frames in a row: calm patches differ by their noise and nothing
 * else. [knots]: standard deviation of linear light at the brightness (i / 7)².
 */
internal class StreamNoise(val knots: FloatArray) {
    companion object {
        const val PATCHES = 32
        const val PATCH = 16

        /** Until it is measured, and for frames too bright, dark or busy to tell. */
        val USUAL = StreamNoise(FloatArray(8) { 0.002f + 0.012f * it / 7 })

        /** Small patches from all over a frame, side by side, in linear light. */
        fun patches(gpu: Gpu, frame: GpuImage): FloatArray? {
            if (frame.width < PATCHES * PATCH || frame.height < PATCHES * PATCH) return null
            return gpu.image(PATCHES * PATCH, PATCHES * PATCH, linear = true).use { out ->
                gpu.dispatch("le_patches.comp", listOf(out), listOf(frame)) { int("uPatches", PATCHES) }
                gpu.barrier()
                gpu.downloadFloats(out)
            }
        }

        fun measure(a: FloatArray, b: FloatArray): StreamNoise {
            val side = PATCHES * PATCH
            fun light(v: FloatArray, i: Int) = 0.2126f * v[i * 4] + 0.7152f * v[i * 4 + 1] + 0.0722f * v[i * 4 + 2]
            val groups = Array(8) { ArrayList<Float>() }
            for (py in 0 until PATCHES) for (px in 0 until PATCHES) {
                var sum = 0.0
                var d1 = 0.0
                var d2 = 0.0
                for (y in 0 until PATCH) for (x in 0 until PATCH) {
                    val i = (py * PATCH + y) * side + px * PATCH + x
                    val p = light(a, i)
                    val d = (light(b, i) - p).toDouble()
                    sum += p
                    d1 += d
                    d2 += d * d
                }
                val n = PATCH * PATCH
                val mean = sum / n
                if (mean > 0.92) continue // clipped
                groups[(sqrt(max(0.0, mean)) * 7).let(Math::round).toInt().coerceIn(0, 7)] += ((d2 - d1 * d1 / n) / (n - 1) / 2).toFloat()
            }
            val out = FloatArray(8) { g ->
                val v = groups[g]
                if (v.size < 6) Float.NaN else v.sorted()[((v.size - 1) * 0.3).toInt()].let { sqrt(max(0f, it) * 1.05f) }
            }
            val known = out.indices.filter { !out[it].isNaN() }
            if (known.isEmpty()) return USUAL
            // Where nothing was measured, the nearest brightness that was
            return StreamNoise(FloatArray(8) { i -> max(LEAST, out[known.minBy { kotlin.math.abs(it - i) }]) })
        }

        /** Rounding to 8 bits alone. */
        private const val LEAST = 0.0008f
    }
}
