package com.auri.camera.detail

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.night.parallelRows
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign

/**
 * Changes the tones of a picture without flattening what lies between them: a fast local Laplacian filter (Paris et al. 2011,
 * Aubry et al. 2014). Large steps in brightness follow [Look.curve], the texture on both sides of them is kept or made clearer,
 * and edges get no halos.
 *
 * Works on a small copy in stops of light. Each place of it yields "times a plus b", which the shader applies to all pixels,
 * so fine detail follows without being touched itself.
 */
internal object LocalTone {
    /** Long edge of the small copy. */
    private const val EDGE = 1024
    private const val STRIP_ROWS = 512
    /** Light that is as good as black; keeps the logarithm calm. */
    const val FLOOR = 0.002f

    private const val STEPS = 10
    /** Differences below this many stops are texture, above it an edge. */
    private const val SIGMA = 1.2f
    private const val TABLE = 1024

    /**
     * [detail]: 1 keeps texture as it is, less makes it clearer; [shadowDetail] is the same in the deepest shadows.
     * [noise]: differences in stops that stay as they are. [curve]: sRGB brightness in and out.
     */
    class Look(val detail: Float, val shadowDetail: Float, val noise: Float, val curve: (Float) -> Float)

    /** Owns [image]: a and b for blocks of [factor] pixels. */
    class Grid(val image: GpuImage, val factor: Int) : AutoCloseable {
        override fun close() = image.close()
    }

    private fun decode(v: Float) = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    private fun encode(v: Float) = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1 / 2.4f) - 0.055f
    fun stops(v: Float) = log2(decode(v.coerceIn(0f, 1f)) + FLOOR)
    fun shown(l: Float) = encode(max(0f, 2f.pow(l) - FLOOR))

    // --- on the GPU

    /** [image] is sRGB, upright or not, and stays the caller's. [look] gets the middle brightness of the picture. */
    fun apply(gpu: Gpu, image: GpuImage, look: (median: Float) -> Look): GpuImage {
        val factor = factor(image.width, image.height)
        return CiOps.reduceBlocks(gpu, image, factor, pad = 0).use { grid(gpu, it, factor, look) }.use { rows(gpu, image, it, 0) }
    }

    /** The same for a finished picture outside the GPU, in place. */
    fun apply(gpu: Gpu, image: MappedImage, look: (median: Float) -> Look) {
        val w = image.width
        val h = image.height
        val factor = factor(w, h)
        val step = STRIP_ROWS / factor * factor
        val grid = gpu.image((w + factor - 1) / factor, (h + factor - 1) / factor, Fmt.RGBA16F).use { small ->
            for (y in 0 until h step step) image.rows(gpu, y, min(step, h - y)).use {
                CiOps.reduceBlocks(gpu, it, small, factor, 0, w, h, y, y, min(h, y + step))
            }
            grid(gpu, small, factor, look)
        }
        grid.use {
            for (y in 0 until h step step) {
                val part = image.rows(gpu, y, min(step, h - y)).use { r -> rows(gpu, r, grid, y) }.use { r -> gpu.download(r) }
                image.write(part, y)
                part.recycle()
            }
        }
    }

    private fun factor(w: Int, h: Int) = max(1, (max(w, h) + EDGE - 1) / EDGE)

    private fun grid(gpu: Gpu, small: GpuImage, factor: Int, look: (Float) -> Look): Grid {
        val v = gpu.downloadFloats(small)
        val light = FloatArray(small.width * small.height) {
            (0.2126f * v[it * 4] + 0.7152f * v[it * 4 + 1] + 0.0722f * v[it * 4 + 2]).coerceIn(0f, 1f)
        }
        val median = light.copyOf().also { it.sort() }[light.size / 2]
        val fit = solve(light, small.width, small.height, look(median))
        val texels = FloatArray(light.size * 4)
        for (i in light.indices) {
            texels[i * 4] = fit[i * 2]
            texels[i * 4 + 1] = fit[i * 2 + 1]
            texels[i * 4 + 3] = 1f
        }
        return Grid(gpu.uploadFloats(small.width, small.height, texels, Fmt.RGBA16F, linear = true), factor)
    }

    private fun rows(gpu: Gpu, image: GpuImage, grid: Grid, y0: Int): GpuImage {
        val out = gpu.image(image.width, image.height, Fmt.RGBA16F)
        try {
            gpu.dispatch("local_tone.comp", listOf(out), listOf(image, grid.image)) {
                int("uY0", y0)
                float("uBlock", grid.factor.toFloat())
                float("uFloor", FLOOR)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    // --- the filter

    private class Plane(val w: Int, val h: Int, val v: FloatArray = FloatArray(w * h))

    /** a and b for each of the [w] x [h] brightnesses, sRGB: new stops = a * stops + b. */
    fun solve(light: FloatArray, w: Int, h: Int, look: Look): FloatArray {
        val source = Plane(w, h, FloatArray(light.size) { stops(light[it]) })
        fun tone(l: Float) = stops(look.curve(shown(l)))
        val lo = source.v.min()
        val hi = max(source.v.max(), lo + 0.1f)

        var levels = 1
        while (min(w, h) shr levels >= 8) levels++
        val gauss = ArrayList<Plane>().apply { add(source) }
        while (gauss.size < levels) gauss += down(gauss.last())
        val out = gauss.map { Plane(it.w, it.h) }
        gauss.last().let { g -> for (i in g.v.indices) out.last().v[i] = tone(g.v[i]) }

        val apart = (hi - lo) / (STEPS - 1)
        for (k in 0 until STEPS) {
            val c = lo + k * apart
            val table = remap(c, lo, hi, look, ::tone)
            val scale = (TABLE - 1) / (hi - lo)
            var p = Plane(w, h)
            parallelRows(h) { y ->
                for (i in y * w until (y + 1) * w) {
                    val t = (source.v[i] - lo) * scale
                    val j = min(t.toInt(), TABLE - 2)
                    p.v[i] = table[j] + (table[j + 1] - table[j]) * (t - j)
                }
            }
            for (l in 0 until levels - 1) {
                val next = down(p)
                val wide = up(next, p.w, p.h)
                val from = p
                val g = gauss[l].v
                val o = out[l].v
                parallelRows(p.h) { y ->
                    for (i in y * from.w until (y + 1) * from.w) {
                        val near = 1 - abs(g[i] - c) / apart
                        if (near > 0) o[i] += near * (from.v[i] - wide.v[i])
                    }
                }
                p = next
            }
        }
        var toned = out.last()
        for (l in levels - 2 downTo 0) {
            val wide = up(toned, out[l].w, out[l].h)
            for (i in wide.v.indices) wide.v[i] += out[l].v[i]
            toned = wide
        }
        return fit(source, toned) { l -> ((tone(l + 0.1f) - tone(l - 0.1f)) / 0.2f).coerceIn(0.4f, 1.6f) }
    }

    /** What becomes of every brightness around a place whose own is [c]. */
    private fun remap(c: Float, lo: Float, hi: Float, look: Look, tone: (Float) -> Float): FloatArray {
        val dark = ((-4 - c) / 4).coerceIn(0f, 1f)
        val power = look.detail + (look.shadowDetail - look.detail) * dark
        val middle = tone(c)
        return FloatArray(TABLE) {
            val d = lo + (hi - lo) * it / (TABLE - 1) - c
            val near = d.coerceIn(-SIGMA, SIGMA)
            val clear = sign(d) * SIGMA * (abs(near) / SIGMA).pow(power)
            val t = ((abs(d) - look.noise) / (3 * look.noise)).coerceIn(0f, 1f).let { x -> x * x * (3 - 2 * x) }
            // Where the curve would press texture flat it keeps its own height; where the curve spreads it, that is welcome
            val pressed = near - (tone(c + near) - middle)
            tone(c + d) + (if (pressed * near > 0) pressed else 0f) + (clear - near) * t
        }
    }

    /** A straight line through 5x5 places, smoothed. Where a picture is plain, its slope is that of the curve. */
    private fun fit(from: Plane, to: Plane, slope: (Float) -> Float): FloatArray {
        val w = from.w
        val h = from.h
        val n = w * h
        val x = box(from.v, w, h)
        val y = box(to.v, w, h)
        val xx = box(FloatArray(n) { from.v[it] * from.v[it] }, w, h)
        val xy = box(FloatArray(n) { from.v[it] * to.v[it] }, w, h)
        val a = FloatArray(n)
        parallelRows(h) { r ->
            for (i in r * w until (r + 1) * w) {
                val spread = max(0f, xx[i] - x[i] * x[i])
                a[i] = ((xy[i] - x[i] * y[i] + 0.01f * slope(x[i])) / (spread + 0.01f)).coerceIn(0.2f, 3f)
            }
        }
        val b = box(FloatArray(n) { y[it] - a[it] * x[it] }, w, h)
        val smooth = box(a, w, h)
        return FloatArray(n * 2) { if (it % 2 == 0) smooth[it / 2] else b[it / 2] }
    }

    private fun box(v: FloatArray, w: Int, h: Int): FloatArray {
        val across = FloatArray(v.size)
        parallelRows(h) { y ->
            for (x in 0 until w) {
                var s = 0f
                for (i in -2..2) s += v[y * w + (x + i).coerceIn(0, w - 1)]
                across[y * w + x] = s / 5
            }
        }
        val out = FloatArray(v.size)
        parallelRows(h) { y ->
            for (x in 0 until w) {
                var s = 0f
                for (i in -2..2) s += across[(y + i).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = s / 5
            }
        }
        return out
    }

    private val KERNEL = floatArrayOf(1 / 16f, 4 / 16f, 6 / 16f, 4 / 16f, 1 / 16f)

    private fun mirror(i: Int, n: Int): Int {
        val m = if (i < 0) -i else if (i >= n) 2 * n - 2 - i else i
        return m.coerceIn(0, n - 1)
    }

    /** Every second place, smoothed. */
    private fun down(p: Plane): Plane {
        val w = (p.w + 1) / 2
        val h = (p.h + 1) / 2
        val across = FloatArray(w * p.h)
        parallelRows(p.h) { y ->
            for (x in 0 until w) {
                var s = 0f
                for (i in 0..4) s += KERNEL[i] * p.v[y * p.w + mirror(2 * x + i - 2, p.w)]
                across[y * w + x] = s
            }
        }
        val out = Plane(w, h)
        parallelRows(h) { y ->
            for (x in 0 until w) {
                var s = 0f
                for (i in 0..4) s += KERNEL[i] * across[mirror(2 * y + i - 2, p.h) * w + x]
                out.v[y * w + x] = s
            }
        }
        return out
    }

    /** Back to twice the size: even places from 1 6 1, odd ones from 4 4. */
    private fun up(p: Plane, w: Int, h: Int): Plane {
        val across = FloatArray(w * p.h)
        parallelRows(p.h) { y ->
            val r = y * p.w
            for (x in 0 until w) {
                val c = x / 2
                across[y * w + x] = if (x % 2 == 0) {
                    (p.v[r + max(0, c - 1)] + 6 * p.v[r + c] + p.v[r + min(p.w - 1, c + 1)]) / 8
                } else (p.v[r + c] + p.v[r + min(p.w - 1, c + 1)]) / 2
            }
        }
        val out = Plane(w, h)
        parallelRows(h) { y ->
            val c = y / 2 * w
            val above = max(0, y / 2 - 1) * w
            val below = min(p.h - 1, y / 2 + 1) * w
            for (x in 0 until w) {
                out.v[y * w + x] = if (y % 2 == 0) (across[above + x] + 6 * across[c + x] + across[below + x]) / 8
                else (across[c + x] + across[below + x]) / 2
            }
        }
        return out
    }
}
