package com.auri.camera.night

import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Night AI denoise without its network (`IroNightDenoiseCore.swift`). Works on the merged linear stack, before black
 * point, white balance and tone mapping: there the noise still follows the sensor's shot/read model, and the weight
 * plane says how many frames really contributed to a pixel.
 *
 * 1. variance-stabilise: u = sqrt(gain * y + [VST_OFFSET])
 * 2. fit variance = a*y + b per merged frame to flat blocks of the photo itself
 * 3. noise map sigma(y) / sqrt(weight), so areas with fewer frames are cleaned harder
 * 4. network on tiles whose border equals its reach (no seams)
 * 5. blend by amount, keep highlights, return to linear light
 */
internal object NightDenoiseCore {
    /** Tile edge in photo pixels; even. */
    const val TILE = 512
    /** 12 layers of 3x3 on half-size pixels reach 24 photo pixels. */
    const val HALO = 24
    /** Must match the offset used in training. */
    const val VST_OFFSET = 2e-3f
    const val INPUT_CHANNELS = 13
    const val OUTPUT_CHANNELS = 12

    /** Weighted linear RGB sums and the weights. */
    class Source(val r: FloatBuffer, val g: FloatBuffer, val b: FloatBuffer, val w: FloatBuffer, val width: Int, val height: Int)

    /** Receives linear RGB divided by the weight. */
    class Destination(val r: FloatBuffer, val g: FloatBuffer, val b: FloatBuffer)

    /** Noise of one frame in linear light times [gain]: variance = a*y + b. */
    class NoiseModel(val gain: Float, val a: Float, val b: Float) {
        /** Deviation in the stabilised domain for luma [y] (after gain) and merge weight [weight]. */
        fun sigma(y: Float, weight: Float): Float =
            min(0.6f, sqrt((a * y + b) / ((y + VST_OFFSET) * max(weight, 0.05f))))
    }

    /** NCHW input [1, 13, n, n] to output [1, 12, n, n]; `null` when it failed. */
    fun interface Inference {
        fun run(input: FloatArray, halfEdge: Int): FloatArray?
    }

    private fun mirror(i: Int, n: Int): Int {
        val v = if (i < 0) -i - 1 else i
        return (if (v >= n) 2 * n - 1 - v else v).coerceIn(0, n - 1)
    }

    fun estimateNoise(s: Source): NoiseModel? {
        val w = s.width
        val h = s.height
        if (w < 64 || h < 64) return null

        // Exposure: the 99.5th percentile becomes 1.0
        val step = max(1, sqrt(w.toDouble() * h / 60_000).toInt())
        val lum = FloatArray((w / step + 1) * (h / step + 1))
        var count = 0
        for (y in step / 2 until h step step) for (x in step / 2 until w step step) {
            val i = y * w + x
            val l = (s.r[i] + s.g[i] + s.b[i]) / (3 * max(s.w[i], 1e-5f))
            if (l.isFinite()) lum[count++] = max(0f, l)
        }
        if (count < 256) return null
        lum.sort(0, count)
        val gain = 1 / max(1e-3f, lum[((count - 1) * 0.995f).toInt()])

        // Energy of a Laplacian with 2 px spacing on 16x16 blocks. Demosaicing and warping correlate neighbours, so a
        // 1 px kernel would read far too little noise.
        val block = 16
        val pad = 2
        val cols = (w - 2 * pad) / block
        val rows = (h - 2 * pad) / block
        val skip = max(1, sqrt(cols.toDouble() * rows / 16_000).toInt())
        val side = block + 2 * pad
        val u = FloatArray(side * side)
        val ys = ArrayList<Float>()
        val vs = ArrayList<Float>()
        val planes = arrayOf(s.r, s.g, s.b)
        for (by in 0 until rows step skip) for (bx in 0 until cols step skip) {
            val x0 = bx * block
            val y0 = by * block
            var energy = 0f
            var luma = 0f
            var weight = 0f
            for (plane in planes) {
                for (y in 0 until side) for (x in 0 until side) {
                    val i = (y0 + y) * w + x0 + x
                    u[y * side + x] = sqrt(max(0f, plane[i] / max(s.w[i], 1e-5f)) * gain + VST_OFFSET)
                }
                for (y in pad until pad + block) for (x in pad until pad + block) {
                    val c = y * side + x
                    val up = c - 2 * side
                    val dn = c + 2 * side
                    val corners = u[up - 2] + u[up + 2] + u[dn - 2] + u[dn + 2]
                    val edges = u[up] + u[dn] + u[c - 2] + u[c + 2]
                    val l = (corners - 2 * edges + 4 * u[c]) / 6
                    energy += l * l
                    luma += u[c] * u[c] - VST_OFFSET
                }
            }
            for (y in pad until pad + block) for (x in pad until pad + block) weight += s.w[(y0 + y) * w + x0 + x]
            val n = (block * block).toFloat()
            val mean = luma / (3 * n)
            val variance = energy / (3 * n) * (weight / n)
            // Crushed blacks and clipped highlights say nothing about noise
            if (mean > 2e-4f && mean < 0.95f && variance.isFinite() && variance > 1e-9f) {
                ys.add(mean)
                vs.add(variance * (mean + VST_OFFSET))
            }
        }
        if (ys.size < 48) return null

        // Quantile fit of variance = k*(y + rho): flat blocks are the lower edge, texture only adds energy
        val tau = 0.15f
        var bestLoss = Float.POSITIVE_INFINITY
        var bestK = 0f
        var bestRho = 0f
        var rho = 1e-4f
        while (rho < 4) {
            val z = FloatArray(ys.size) { ln(vs[it] / (ys[it] + rho)) }
            val q = z.sortedArray()[((z.size - 1) * tau).toInt()]
            var loss = 0f
            for (v in z) loss += if (v > q) tau * (v - q) else (1 - tau) * (q - v)
            if (loss < bestLoss) {
                bestLoss = loss
                bestK = exp(q)
                bestRho = rho
            }
            rho *= 2
        }
        return if (bestLoss.isFinite() && bestK.isFinite()) NoiseModel(gain, bestK, bestK * bestRho) else null
    }

    /**
     * Uses the first of [inferences]; when it fails or its output looks wrong, the next one repeats that tile and does the
     * rest of the photo. `false` when none is left; [dst] is then unusable and the source untouched.
     */
    fun denoise(
        s: Source, dst: Destination, model: NoiseModel, amount: Float, inferences: List<Inference>, onFailure: (Inference) -> Unit = {}
    ): Boolean {
        var current = 0
        val w = s.width
        val h = s.height
        val half = TILE / 2
        val area = half * half
        val core = TILE - 2 * HALO
        val strength = amount.coerceIn(0f, 1f)
        val rgb = FloatArray(3 * TILE * TILE)
        val weight = FloatArray(TILE * TILE)
        val luma = FloatArray(area)
        val rowBlur = FloatArray(area)
        val input = FloatArray(INPUT_CHANNELS * area)
        val source = arrayOf(s.r, s.g, s.b)
        val target = arrayOf(dst.r, dst.g, dst.b)

        for (ty in 0 until h step core) for (tx in 0 until w step core) {
            // Stabilised tile, mirrored at the photo's border
            parallelRows(TILE) { y ->
                val row = mirror(ty - HALO + y, h) * w
                for (x in 0 until TILE) {
                    val i = row + mirror(tx - HALO + x, w)
                    val t = y * TILE + x
                    val wt = max(s.w[i], 1e-5f)
                    val k = model.gain / wt
                    for (c in 0..2) rgb[c * TILE * TILE + t] = sqrt(max(0f, source[c][i] * k) + VST_OFFSET)
                    weight[t] = wt
                }
            }
            // 2x2 pixels become channels in the order colour*4 + dy*2 + dx
            for (c in 0..2) for (dy in 0..1) for (dx in 0..1) {
                val out = (c * 4 + dy * 2 + dx) * area
                for (y in 0 until half) {
                    val src = c * TILE * TILE + (2 * y + dy) * TILE + dx
                    for (x in 0 until half) input[out + y * half + x] = rgb[src + 2 * x]
                }
            }
            // Averaged luma, so that the noise map itself is not noisy
            for (i in 0 until area) {
                var sum = 0f
                for (c in 0 until 12) sum += input[c * area + i].let { it * it }
                luma[i] = max(0f, sum / 12 - VST_OFFSET)
            }
            for (y in 0 until half) for (x in 0 until half) {
                var sum = 0f
                for (k in -2..2) sum += luma[y * half + (x + k).coerceIn(0, half - 1)]
                rowBlur[y * half + x] = sum / 5
            }
            var sigmaSum = 0f
            for (y in 0 until half) for (x in 0 until half) {
                var sum = 0f
                for (k in -2..2) sum += rowBlur[(y + k).coerceIn(0, half - 1) * half + x]
                val t = 2 * y * TILE + 2 * x
                val wt = min(min(weight[t], weight[t + 1]), min(weight[t + TILE], weight[t + TILE + 1]))
                val sigma = model.sigma(sum / 5, wt)
                input[12 * area + y * half + x] = sigma
                sigmaSum += sigma
            }

            var out: FloatArray? = null
            while (out == null && current < inferences.size) {
                out = inferences[current].run(input, half)?.takeIf { looksRight(it, input, sigmaSum / area) }
                if (out == null) onFailure(inferences[current++])
            }
            if (out == null) return false

            for (c in 0..2) parallelRows(min(core, h - ty)) { y ->
                val yy = y + HALO
                for (x in 0 until min(core, w - tx)) {
                    val xx = x + HALO
                    val noisy = rgb[c * TILE * TILE + yy * TILE + xx]
                    val clean = out[(c * 4 + (yy and 1) * 2 + (xx and 1)) * area + (yy shr 1) * half + (xx shr 1)]
                    // Lamps and neon lie far above the noise and outside the trained range
                    val keep = ((1.25f - noisy) / 0.20f).coerceIn(0f, 1f)
                    val v = max(0f, noisy + (clean - noisy) * strength * keep)
                    target[c].put((ty + y) * w + tx + x, max(0f, v * v - VST_OFFSET) / model.gain)
                }
            }
        }
        return true
    }

    /** Zeros, noise or NaN from a failed run change the picture far more than its noise allows. */
    private fun looksRight(out: FloatArray, input: FloatArray, sigma: Float): Boolean {
        if (out.size != OUTPUT_CHANNELS * input.size / INPUT_CHANNELS) return false
        var change = 0f
        for (i in out.indices) change += abs(out[i] - input[i])
        return change / out.size <= 3 * sigma + 0.02f
    }
}
