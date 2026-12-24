package com.auri.camera.detail

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Takes back the slight softness of lens, merging and a not quite steady hand, after "Polyblur" (Delbracio et al. 2021): measures
 * how wide and in which direction the picture is blurred, then undoes that by blurring it again a few times and combining the
 * results. Unlike sharpening it fits the picture, adds no halos and leaves the finest noise alone.
 */
internal object Deblur {
    /** Rows needed on each side: three blurs and a slope. */
    const val HALO = 13
    private const val STRIP_ROWS = 512

    private const val TILE = 160
    private const val ANGLES = 12
    /** From the paper, for brightness 0..1: how steep the steepest edges of a sharp photo are, and what measuring adds. */
    private const val STEEPEST = 0.352
    private const val OWN_BLUR = 0.764

    /** Standard deviations in pixels along [angle] and across it, and the noise of the brightness. */
    data class Blur(val along: Float, val across: Float, val angle: Float, val noise: Float)

    /**
     * [rows] returns rows of a sRGB picture. [most]: a wider blur is taken for this one, in pixels.
     * `null` when there is nothing to undo, or no edge that could tell.
     */
    fun measure(gpu: Gpu, width: Int, height: Int, most: Float, rows: (y0: Int, count: Int) -> GpuImage): Blur? {
        val tw = min(TILE, width)
        val th = min(TILE, height)
        val tiles = ArrayList<FloatArray>()
        for (r in 0..2) rows((height - th) * (2 * r + 1) / 6, th).use { band ->
            for (c in 0..3) CiOps.crop(gpu, band, (width - tw) * (2 * c + 1) / 8, 0, tw, th).use { t ->
                val v = gpu.downloadFloats(t)
                tiles += FloatArray(tw * th) { 0.2126f * v[it * 4] + 0.7152f * v[it * 4 + 1] + 0.0722f * v[it * 4 + 2] }
            }
        }
        return estimate(tiles, tw, th, most)
    }

    fun estimate(tiles: List<FloatArray>, w: Int, h: Int, most: Float): Blur? {
        val all = FloatArray(tiles.size * w * h) { tiles[it / (w * h)][it % (w * h)] }.also { it.sort() }
        val range = all[(all.size * 0.9999).toInt().coerceAtMost(all.size - 1)] - all[(all.size * 0.0001).toInt()]
        if (range < 0.1f) return null

        val inner = (w - 2) * (h - 2)
        val steep = FloatArray(ANGLES)
        val slopes = FloatArray(tiles.size * inner)
        for (a in 0 until ANGLES) {
            val cx = (cos(PI * a / ANGLES) / 2).toFloat()
            val cy = (sin(PI * a / ANGLES) / 2).toFloat()
            var n = 0
            for (t in tiles) for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                slopes[n++] = abs(cx * (t[i + 1] - t[i - 1]) + cy * (t[i + w] - t[i - w]))
            }
            slopes.sort()
            steep[a] = slopes[(n * 0.9999).toInt().coerceAtMost(n - 1)] / range
        }
        val noise = tiles.map { t ->
            val d = FloatArray(inner)
            var n = 0
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                d[n++] = abs(
                    t[i - w - 1] + t[i - w + 1] + t[i + w - 1] + t[i + w + 1] - 2 * (t[i - w] + t[i + w] + t[i - 1] + t[i + 1]) + 4 * t[i]
                )
            }
            d.sort()
            d[n / 2] / (0.6745f * 6)
        }.sorted()[tiles.size / 3].coerceAtLeast(0.0015f)
        fun width(f: Float) = sqrt(max(0.0, (STEEPEST / max(f, 1e-5f)).let { it * it } - OWN_BLUR * OWN_BLUR)).toFloat()
        val a = steep.indices.minBy { steep[it] }
        val along = width(steep[a])
        val across = width(steep[(a + ANGLES / 2) % ANGLES])
        // Nothing in focus: that blur is meant, or beyond repair
        if (across > most * 2.5f || along < 0.5f) return null
        return Blur(min(along, most), across.coerceIn(0.3f, most), (PI * a / ANGLES).toFloat(), noise)
    }

    /** [image] with [blur] undone; what is asked for as rows needs [HALO] more of them on each side. */
    fun apply(gpu: Gpu, image: GpuImage, blur: Blur, strength: Float = 1f): GpuImage {
        val out = gpu.image(image.width, image.height, Fmt.RGBA16F, linear = image.linear)
        try {
            for (y in 0 until image.height step STRIP_ROWS) {
                val count = min(STRIP_ROWS, image.height - y)
                val top = max(0, y - HALO)
                val rows = min(image.height, y + count + HALO) - top
                var bands = gpu.image(image.width, rows, Fmt.RGBA16F)
                try {
                    for (pass in 0..2) {
                        val next = gpu.image(image.width, rows, Fmt.RGBA16F)
                        try {
                            gpu.dispatch("deblur_blur.comp", listOf(next), listOf(if (pass == 0) image else bands)) {
                                int("uPass", pass)
                                int("uSrcY0", if (pass == 0) top else 0)
                                int("uSrcRows", if (pass == 0) image.height else rows)
                                val (xx, xy, yy) = shape(blur)
                                vec3("uShape", xx, xy, yy)
                            }
                            gpu.barrier()
                        } catch (t: Throwable) {
                            next.close()
                            throw t
                        }
                        bands.close()
                        bands = next
                    }
                    gpu.dispatch(
                        "deblur_finish.comp", listOf(out), listOf(image, bands), (image.width + 15) / 16, (count + 15) / 16
                    ) {
                        int("uY0", y)
                        int("uRows", count)
                        int("uBandsY0", top)
                        float("uNoise", blur.noise)
                        float("uStrength", strength)
                    }
                    gpu.barrier()
                } finally {
                    bands.close()
                }
            }
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /** Factors of x², xy and y² in the exponent of the blur. */
    private fun shape(b: Blur): Triple<Float, Float, Float> {
        val c = cos(b.angle)
        val s = sin(b.angle)
        val u = 0.5f / (b.along * b.along)
        val v = 0.5f / (b.across * b.across)
        return Triple(c * c * u + s * s * v, 2 * c * s * (u - v), s * s * u + c * c * v)
    }

    /** For the log. */
    fun describe(b: Blur?): String = b?.let { "%.2f x %.2f px at %.0f°, noise %.4f".format(it.along, it.across, it.angle * 180 / PI, it.noise) } ?: "none to undo"
}
