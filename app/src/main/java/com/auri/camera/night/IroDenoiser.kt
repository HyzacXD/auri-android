package com.auri.camera.night

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.MappedImage
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Classic denoiser for finished Night and Long Exposure photos (`IroSotaDenoiser.swift`): green-cast correction in
 * dark corners, patch non-local means on luma, three à-trous scales, then a little detail back.
 *
 * Runs in strips; at most three images of one strip (24 B/px of [STRIP] rows and their halo) are on the GPU.
 */
object IroDenoiser {
    class Profile(
        iso: Float,
        frameCount: Int,
        val isLongExposure: Boolean = false,
        val preserveStars: Boolean = false,
        strength: Float = 1f,
        /** Only the corner cast and shadow roll-off: smoothing a photo the network already cleaned costs detail. */
        val castCorrectionOnly: Boolean = false,
        /** Even out colour over a wide area and leave brightness alone: grain may stay, coloured blotches may not. */
        val colourCleanup: Boolean = false
    ) {
        val iso = max(50f, iso)
        val frameCount = max(1, frameCount)
        val strength = strength.coerceIn(0f, 1.5f)
    }

    internal class Probe(val sigma: Float, val biasCg: Float, val biasCo: Float)

    private const val STRIP = 1024
    /** Reach of all passes together is 21 rows: stars 2, patches 4, wavelets 2 + 4 + 8, detail 1. */
    private const val HALO = 24
    /** With [Profile.colourCleanup]: 2 + 4 + 8 + 16 + 32. */
    private const val WIDE_HALO = 66

    /** A cleaned copy of [image], which stays the caller's. */
    fun denoise(gpu: Gpu, image: MappedImage, directory: File, profile: Profile): MappedImage {
        val w = image.width
        val h = image.height
        val out = MappedImage.create(directory, w, h)
        var done = false
        try {
            val passes = if (profile.strength > 0.01f && w >= 32 && h >= 32) Passes(profile, probe(image.slice(0, h), w, h), w, h) else null
            val halo = if (profile.colourCleanup) WIDE_HALO else HALO
            for (y0 in 0 until h step STRIP) {
                val y1 = min(h, y0 + STRIP)
                if (passes == null) {
                    out.slice(y0, y1 - y0).put(image.slice(y0, y1 - y0))
                    continue
                }
                val top = max(0, y0 - halo)
                val bottom = min(h, y1 + halo)
                passes.run(gpu, image.rows(gpu, top, bottom - top), top).use { clean ->
                    val part = CiOps.crop(gpu, clean, 0, y0 - top, w, y1 - y0).use { gpu.download(it) }
                    out.write(part, y0)
                    part.recycle()
                }
            }
            done = true
            return out
        } finally {
            if (!done) out.close()
        }
    }

    private class Passes(private val p: Profile, probe: Probe, private val width: Int, private val height: Int) {
        private val isoNorm = ((p.iso - 100) / 2400).coerceIn(0f, 1f)
        private val greenExcess = max(0f, probe.biasCg)
        private val biasCg = (probe.biasCg * 0.92f).coerceIn(-0.045f, 0.095f)
        private val biasCo = (probe.biasCo * 0.72f).coerceIn(-0.045f, 0.045f)
        private val greenDamp = min(0.88f, (0.45f + 0.35f * isoNorm + greenExcess * 4) * min(1.2f, p.strength))
        private val sigma: Float

        init {
            // Measured noise, steadied by what ISO and frame count suggest
            val stacked = 1 / sqrt(p.frameCount.toFloat())
            val prior = if (p.isLongExposure) (0.014f + 0.030f * isoNorm) * (stacked * 2.2f).coerceIn(0.42f, 1f)
            else (0.012f + 0.036f * isoNorm) * (stacked * 1.9f).coerceIn(0.38f, 1f)
            val measured = probe.sigma.coerceIn(0.004f, 0.085f)
            sigma = max(measured * 0.85f, measured * 0.60f + prior * 0.40f) * p.strength
        }

        /** Takes over [input], whose first row is row [top] of the photo. */
        fun run(gpu: Gpu, input: GpuImage, top: Int): GpuImage {
            fun pass(shader: String, source: GpuImage, uniforms: com.auri.camera.gpu.Uniforms.() -> Unit): GpuImage = source.use {
                val out = gpu.image(it.width, it.height)
                gpu.dispatch(shader, listOf(out), listOf(it)) {
                    ivec2("uFullSize", width, height)
                    int("uY0", top)
                    uniforms()
                }
                gpu.barrier()
                out
            }
            var x = pass("iro_split.comp", input) {
                float("uBiasCg", biasCg)
                float("uBiasCo", biasCo)
                float("uGreenDamp", greenDamp)
                bool("uStars", p.preserveStars)
                float("uShadowCeiling", if (p.isLongExposure) 0.30f else 0.34f)
            }
            if (!p.castCorrectionOnly) {
                val strength = (sigma * 1.45f).coerceIn(0.016f, 0.095f)
                x = pass("iro_nlm.comp", x) {
                    float("uH2", strength * strength)
                    float("uImpulse", (sigma * 2.4f).coerceIn(0.035f, 0.14f))
                }
                for (s in SCALES) x = pass("iro_atrous.comp", x) {
                    int("uStep", s.step)
                    float("uLumaSigma", (sigma * s.luma).coerceIn(0.006f, 0.065f))
                    float("uChromaSigma", (sigma * s.chroma).coerceIn(0.025f, 0.24f))
                    float("uGuideSigma", (sigma * s.guide).coerceIn(0.018f, 0.11f))
                    float("uGreenCorner", s.green * greenDamp)
                }
            }
            if (p.colourCleanup) for (s in COLOUR_SCALES) x = pass("iro_atrous.comp", x) {
                int("uStep", s.step)
                float("uLumaSigma", 1e-4f)
                float("uChromaSigma", s.chroma)
                float("uGuideSigma", s.guide)
                float("uGreenCorner", 0f)
            }
            return pass("iro_finish.comp", x) {
                float("uDetail", if (p.castCorrectionOnly) 0f else if (p.preserveStars) 0.14f else 0.24f)
                float("uDetailGate", (sigma * 1.35f).coerceIn(0.012f, 0.06f))
                float("uDesatCeiling", if (p.isLongExposure) 0.085f else 0.105f)
                float("uCornerDesat", min(0.14f, 0.055f + greenExcess * 1.4f))
            }
        }
    }

    private class Scale(val step: Int, val luma: Float, val chroma: Float, val guide: Float, val green: Float)

    private val SCALES = listOf(
        Scale(1, 0.78f, 2.35f, 1.55f, 0.15f), Scale(2, 0.62f, 3.10f, 1.85f, 0.35f), Scale(4, 0.44f, 3.90f, 2.15f, 0.65f)
    )

    /** Wide enough for the blotches the network leaves; colour still stops at outlines, seen through the grain. */
    private val COLOUR_SCALES = listOf(1 to 0.10f, 2 to 0.08f, 4 to 0.06f, 8 to 0.05f, 16 to 0.04f)
        .map { (step, chroma) -> Scale(step, 0f, chroma, 0.07f, 0f) }

    /** Noise and the colour cast of dark corners, measured on 256x256 samples of [rgba]. */
    internal fun probe(rgba: ByteBuffer, w: Int, h: Int): Probe {
        val n = 256
        val luma = FloatArray(n * n)
        var cornerCg = 0.0
        var cornerCo = 0.0
        var corners = 0
        var centreCg = 0.0
        var centreCo = 0.0
        var centres = 0
        val c = FloatArray(3)
        for (py in 0 until n) for (px in 0 until n) {
            sample(rgba, w, h, (px + 0.5f) * w / n - 0.5f, (py + 0.5f) * h / n - 0.5f, c)
            val co = 0.5f * (c[0] - c[2])
            val t = c[2] + co
            val cg = 0.5f * (c[1] - t)
            val y = t + cg
            luma[py * n + px] = y
            if (y <= 0.008f || y >= 0.28f || abs(co) >= 0.14f || abs(cg) >= 0.14f) continue
            val dx = (px + 0.5f) / n * 2 - 1
            val dy = (py + 0.5f) / n * 2 - 1
            val r2 = (dx * dx + dy * dy) * 0.5f
            if (r2 > 0.42f) {
                cornerCg += cg
                cornerCo += co
                corners++
            } else if (r2 < 0.22f) {
                centreCg += cg
                centreCo += co
                centres++
            }
        }
        var sum = 0.0
        var count = 0
        for (y in 1 until n - 1 step 2) for (x in 1 until n - 1 step 2) {
            val i = y * n + x
            val v = abs(
                luma[i - n - 1] - 2 * luma[i - n] + luma[i - n + 1] - 2 * luma[i - 1] + 4 * luma[i] - 2 * luma[i + 1] +
                    luma[i + n - 1] - 2 * luma[i + n] + luma[i + n + 1]
            )
            if (v < 0.35f) {
                sum += v
                count++
            }
        }
        val sigma = if (count > 0) (sqrt(PI / 2) * sum / (6.0 * count)).toFloat() else 0.020f
        if (corners < 80) return Probe(sigma, 0f, 0f)
        val cg = (cornerCg / corners).toFloat()
        val co = (cornerCo / corners).toFloat()
        val refCg = if (centres >= 40) (centreCg / centres).toFloat() else 0f
        val refCo = if (centres >= 40) (centreCo / centres).toFloat() else 0f
        val diffCg = cg - refCg * 0.45f
        return Probe(sigma, if (cg > 0.002f) max(cg, diffCg) else diffCg * 0.6f, (co - refCo * 0.55f) * 0.7f)
    }

    /** Plain bilinear sample, rounded to 8 bits. */
    private fun sample(rgba: ByteBuffer, w: Int, h: Int, x: Float, y: Float, out: FloatArray) {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        val fx = x - ix
        val fy = y - iy
        fun at(px: Int, py: Int, c: Int) = (rgba[(py.coerceIn(0, h - 1) * w + px.coerceIn(0, w - 1)) * 4 + c].toInt() and 255).toFloat()
        for (c in 0..2) {
            val a = at(ix, iy, c) * (1 - fx) + at(ix + 1, iy, c) * fx
            val b = at(ix, iy + 1, c) * (1 - fx) + at(ix + 1, iy + 1, c) * fx
            out[c] = floor(a * (1 - fy) + b * fy + 0.5f) / 255
        }
    }
}
