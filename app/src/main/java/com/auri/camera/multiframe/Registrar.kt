package com.auri.camera.multiframe

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Grey picture, encoded brightness 0..1, row 0 at the top. */
class GrayImage(val width: Int, val height: Int, val data: FloatArray) {
    init {
        require(width > 0 && height > 0 && data.size == width * height)
    }
}

/**
 * Finds the movement between two pictures of the same scene. Replaces `VNHomographicImageRegistrationRequest` and
 * `VNTranslationalImageRegistrationRequest`, which Android does not have.
 *
 * Both pictures are first normalised to their local contrast, so exposure differences do not matter. A search over
 * shifts and small rotations at about 64 px gives the start; Lucas-Kanade steps (inverse compositional, with weights
 * that ignore moving subjects) refine it on every pyramid level.
 */
object Registrar {
    enum class Model { TRANSLATION, HOMOGRAPHY }

    /**
     * @property refToMoving position in the moving picture of each reference pixel
     * @property correlation agreement of the aligned pictures: 1 = equal, 0 = unrelated
     */
    class Result(val refToMoving: SRMatrix, val correlation: Float)

    /** `null` when no movement explains the pictures: too little detail, too far apart, or different scenes. */
    fun register(
        reference: GrayImage,
        moving: GrayImage,
        model: Model = Model.HOMOGRAPHY,
        maxShiftFraction: Double = 0.10
    ): Result? = register(prepare(reference), prepare(moving), model, maxShiftFraction)

    /** Reusable pyramid of one picture; one reference usually serves a whole burst. */
    class Prepared internal constructor(internal val levels: List<Level>) {
        val width get() = levels[0].w
        val height get() = levels[0].h
    }

    internal class Level(val w: Int, val h: Int, val v: FloatArray)

    fun prepare(image: GrayImage): Prepared {
        val levels = ArrayList<Level>()
        var w = image.width
        var h = image.height
        var data = image.data
        while (true) {
            levels += Level(w, h, normalizeContrast(data, w, h))
            if (max(w, h) <= COARSE_EDGE || min(w, h) < 48) break
            val nw = w / 2
            val nh = h / 2
            val half = FloatArray(nw * nh)
            for (y in 0 until nh) for (x in 0 until nw) {
                val i = 2 * y * w + 2 * x
                half[y * nw + x] = 0.25f * (data[i] + data[i + 1] + data[i + w] + data[i + w + 1])
            }
            w = nw
            h = nh
            data = half
        }
        return Prepared(levels)
    }

    fun register(ref: Prepared, mov: Prepared, model: Model = Model.HOMOGRAPHY, maxShiftFraction: Double = 0.10): Result? {
        if (min(ref.width, ref.height) < 32 || min(mov.width, mov.height) < 32) return null
        if (ref.levels.size != mov.levels.size) return null
        val top = ref.levels.lastIndex
        var candidates = coarseSearch(ref.levels[top], mov.levels[top], model, maxShiftFraction)
        // Level l+1 pixel -> level l pixel is a factor of two between pixel edges
        val up = SRMatrix.pixelScale(2.0)
        val down = SRMatrix.pixelScale(0.5)
        for (l in top downTo 0) {
            val points = selectPoints(ref.levels[l]) ?: return null
            val active = when {
                model == Model.TRANSLATION || l == top && top > 0 -> TRANSLATION_ONLY
                max(ref.levels[l].w, ref.levels[l].h) < 200 && l > 0 -> AFFINE
                else -> ALL
            }
            val refined = candidates.mapNotNull { start ->
                val from = if (l == top) start else up * start * down
                refine(points, ref.levels[l], mov.levels[l], from, active)
            }
            if (refined.isEmpty()) return null
            // Repeating patterns can fool the smallest level; decide once there is more detail
            candidates = if (l >= top - 1 && l > 0) refined else listOf(refined.maxBy { correlation(points, mov.levels[l], it) })
            if (l == 0) {
                val best = candidates[0].normalized() ?: return null
                val agreement = correlation(points, mov.levels[0], best)
                val limit = (maxShiftFraction * 1.5 + 0.03) * max(ref.width, ref.height)
                if (agreement < MIN_CORRELATION || best.maxCornerShift(ref.width, ref.height) > limit) return null
                return Result(best, agreement)
            }
        }
        return null
    }

    // MARK: - Preparation

    /** (value - local mean) / (local deviation + noise): independent of exposure, flat areas stay near zero. */
    private fun normalizeContrast(src: FloatArray, w: Int, h: Int): FloatArray {
        val smooth = binomial(src, w, h)
        val noise = noiseLevel(src, w, h)
        val floor = max(0.006f, noise * 1.2f)
        val mean = boxMean(smooth, w, h, BOX_RADIUS)
        val sq = FloatArray(src.size) { val d = smooth[it] - mean[it]; d * d }
        val variance = boxMean(sq, w, h, BOX_RADIUS)
        return FloatArray(src.size) {
            ((smooth[it] - mean[it]) / sqrt(variance[it] + floor * floor)).coerceIn(-4f, 4f)
        }
    }

    /** 1-2-1 smoothing in both directions. */
    internal fun binomial(src: FloatArray, w: Int, h: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            tmp[i] = 0.25f * (src[i - (if (x > 0) 1 else 0)] + 2f * src[i] + src[i + (if (x < w - 1) 1 else 0)])
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            val a = if (y > 0) -w else 0
            val b = if (y < h - 1) w else 0
            for (x in 0 until w) {
                val i = y * w + x
                out[i] = 0.25f * (tmp[i + a] + 2f * tmp[i] + tmp[i + b])
            }
        }
        return out
    }

    /** Standard deviation of fine noise, from the median absolute second difference. */
    private fun noiseLevel(src: FloatArray, w: Int, h: Int): Float {
        val step = max(1, w * h / 20000)
        val values = ArrayList<Float>(20000)
        var i = 1
        while (i < src.size - 1) {
            val x = i % w
            if (x in 1 until w - 1) values += abs(src[i - 1] - 2f * src[i] + src[i + 1])
            i += step
        }
        if (values.isEmpty()) return 0f
        values.sort()
        return values[values.size / 2] * 1.4826f / sqrt(6f)
    }

    private fun boxMean(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val o = y * w
            var sum = 0.0
            for (x in 0..min(r, w - 1)) sum += src[o + x]
            for (x in 0 until w) {
                tmp[o + x] = (sum / (min(w - 1, x + r) - max(0, x - r) + 1)).toFloat()
                if (x + r + 1 < w) sum += src[o + x + r + 1]
                if (x - r >= 0) sum -= src[o + x - r]
            }
        }
        val out = FloatArray(src.size)
        val sums = DoubleArray(w)
        for (y in 0..min(r, h - 1)) for (x in 0 until w) sums[x] += tmp[y * w + x].toDouble()
        for (y in 0 until h) {
            val n = min(h - 1, y + r) - max(0, y - r) + 1
            for (x in 0 until w) out[y * w + x] = (sums[x] / n).toFloat()
            if (y + r + 1 < h) for (x in 0 until w) sums[x] += tmp[(y + r + 1) * w + x].toDouble()
            if (y - r >= 0) for (x in 0 until w) sums[x] -= tmp[(y - r) * w + x].toDouble()
        }
        return out
    }

    // MARK: - Coarse search

    private fun coarseSearch(ref: Level, mov: Level, model: Model, maxShiftFraction: Double): List<SRMatrix> {
        val reach = ceil(maxShiftFraction * max(ref.w, ref.h)).toInt() + 2
        val angles = if (model == Model.TRANSLATION) doubleArrayOf(0.0) else doubleArrayOf(0.0, -1.5, 1.5, -3.0, 3.0)
        class Hit(val score: Float, val angle: Double, val dx: Int, val dy: Int)

        val hits = ArrayList<Hit>()
        val cx = (ref.w - 1) / 2.0
        val cy = (ref.h - 1) / 2.0
        val turned = FloatArray(ref.w * ref.h)
        for (deg in angles) {
            // turned(p) = moving(R p): afterwards only whole-pixel shifts remain
            val c = cos(deg * PI / 180)
            val s = sin(deg * PI / 180)
            for (y in 0 until ref.h) for (x in 0 until ref.w) {
                val v = sample(mov, c * (x - cx) - s * (y - cy) + cx, s * (x - cx) + c * (y - cy) + cy)
                turned[y * ref.w + x] = if (v.isNaN()) 0f else v
            }
            for (dy in -reach..reach) for (dx in -reach..reach) {
                val x0 = max(0, -dx)
                val x1 = min(ref.w, ref.w - dx)
                val y0 = max(0, -dy)
                val y1 = min(ref.h, ref.h - dy)
                if ((x1 - x0) * (y1 - y0) < ref.w * ref.h / 2) continue
                var ab = 0f
                var aa = 1e-6f
                var bb = 1e-6f
                for (y in y0 until y1) {
                    val i = y * ref.w
                    val j = (y + dy) * ref.w + dx
                    for (x in x0 until x1) {
                        val a = ref.v[i + x]
                        val b = turned[j + x]
                        ab += a * b
                        aa += a * a
                        bb += b * b
                    }
                }
                hits += Hit(ab / sqrt(aa * bb), deg, dx, dy)
            }
        }
        hits.sortByDescending { it.score }
        val picked = ArrayList<Hit>()
        for (h in hits) {
            if (picked.none { abs(it.dx - h.dx) <= 2 && abs(it.dy - h.dy) <= 2 && abs(it.angle - h.angle) <= 1.6 }) picked += h
            if (picked.size == 3) break
        }
        return picked.map { h ->
            val c = cos(h.angle * PI / 180)
            val s = sin(h.angle * PI / 180)
            val rotate = SRMatrix(doubleArrayOf(c, -s, cx - c * cx + s * cy, s, c, cy - s * cx - c * cy, 0.0, 0.0, 1.0))
            rotate * SRMatrix.translation(h.dx.toDouble(), h.dy.toDouble())
        }
    }

    // MARK: - Refinement

    /** The most detailed pixels, spread evenly, with their steepest-descent terms in centred coordinates. */
    private class Points(val x: IntArray, val y: IntArray, val value: FloatArray, val terms: FloatArray, val cx: Double, val cy: Double, val scale: Double)

    private fun selectPoints(l: Level): Points? {
        val cell = max(1, ceil(sqrt(l.w * l.h / MAX_POINTS.toDouble())).toInt())
        val xs = ArrayList<Int>()
        val ys = ArrayList<Int>()
        fun gx(i: Int) = 0.5f * (l.v[i + 1] - l.v[i - 1])
        fun gy(i: Int) = 0.5f * (l.v[i + l.w] - l.v[i - l.w])
        var y0 = 2
        while (y0 < l.h - 2) {
            var x0 = 2
            while (x0 < l.w - 2) {
                var best = -1
                var bestG = 1e-4f
                for (y in y0 until min(l.h - 2, y0 + cell)) for (x in x0 until min(l.w - 2, x0 + cell)) {
                    val i = y * l.w + x
                    val g = gx(i) * gx(i) + gy(i) * gy(i)
                    if (g > bestG) {
                        bestG = g
                        best = i
                    }
                }
                if (best >= 0) {
                    xs += best % l.w
                    ys += best / l.w
                }
                x0 += cell
            }
            y0 += cell
        }
        if (xs.size < 100) return null
        val cx = (l.w - 1) / 2.0
        val cy = (l.h - 1) / 2.0
        val scale = max(l.w, l.h) / 2.0
        val terms = FloatArray(xs.size * 8)
        val value = FloatArray(xs.size)
        for (k in xs.indices) {
            val i = ys[k] * l.w + xs[k]
            val x = ((xs[k] - cx) / scale).toFloat()
            val y = ((ys[k] - cy) / scale).toFloat()
            val dx = gx(i) * scale.toFloat()
            val dy = gy(i) * scale.toFloat()
            val o = k * 8
            terms[o] = dx * x
            terms[o + 1] = dx * y
            terms[o + 2] = dx
            terms[o + 3] = dy * x
            terms[o + 4] = dy * y
            terms[o + 5] = dy
            terms[o + 6] = -(dx * x * x + dy * x * y)
            terms[o + 7] = -(dx * x * y + dy * y * y)
            value[k] = l.v[i]
        }
        return Points(xs.toIntArray(), ys.toIntArray(), value, terms, cx, cy, scale)
    }

    private fun refine(p: Points, ref: Level, mov: Level, start: SRMatrix, active: IntArray): SRMatrix? {
        val toPixel = SRMatrix(doubleArrayOf(p.scale, 0.0, p.cx, 0.0, p.scale, p.cy, 0.0, 0.0, 1.0))
        val fromPixel = toPixel.inverse!!
        var h = start
        val n = active.size
        val errors = FloatArray(p.x.size)
        val sorted = FloatArray(p.x.size)
        repeat(MAX_STEPS) {
            var valid = 0
            for (k in p.x.indices) {
                val x = p.x[k].toDouble()
                val y = p.y[k].toDouble()
                val v = sample(mov, h.x(x, y), h.y(x, y))
                errors[k] = v - p.value[k]
                if (!v.isNaN()) sorted[valid++] = abs(errors[k])
            }
            if (valid < p.x.size * 0.4) return null
            java.util.Arrays.sort(sorted, 0, valid)
            val c = max(0.05f, 2.0f * 1.4826f * sorted[valid / 2])
            val a = Array(n) { DoubleArray(n + 1) }
            for (k in p.x.indices) {
                val e = errors[k]
                if (e.isNaN()) continue
                val r = e / c
                val w = 1f / ((1f + r * r) * (1f + r * r))
                val o = k * 8
                for (i in 0 until n) {
                    val ti = p.terms[o + active[i]] * w
                    val row = a[i]
                    for (j in i until n) row[j] += (ti * p.terms[o + active[j]]).toDouble()
                    row[n] += (ti * e).toDouble()
                }
            }
            for (i in 0 until n) for (j in 0 until i) a[i][j] = a[j][i]
            // Detail in one direction only leaves the movement along it unknown
            val ix = active.indexOf(2)
            val iy = active.indexOf(5)
            val xx = a[ix][ix]
            val yy = a[iy][iy]
            val xy = a[ix][iy]
            val spread = sqrt((xx - yy) * (xx - yy) + 4 * xy * xy)
            if (xx + yy <= 0 || xx + yy - spread < 0.02 * (xx + yy)) return null
            for (i in 0 until n) a[i][i] += 1e-5 * (xx + yy)
            val step = solve(a, n) ?: return null
            val d = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
            for (i in 0 until n) d[active[i]] += step[i]
            val back = (toPixel * SRMatrix(d) * fromPixel).inverse ?: return null
            h = (h * back).normalized() ?: return null
            if (back.normalized()!!.maxCornerShift(ref.w, ref.h) < 0.004) return h
        }
        return h
    }

    private fun solve(a: Array<DoubleArray>, n: Int): DoubleArray? {
        for (c in 0 until n) {
            var pivot = c
            for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[pivot][c])) pivot = r
            if (abs(a[pivot][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[pivot]; a[pivot] = t
            for (r in c + 1 until n) {
                val f = a[r][c] / a[c][c]
                for (k in c..n) a[r][k] -= f * a[c][k]
            }
        }
        val out = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = a[r][n]
            for (k in r + 1 until n) s -= a[r][k] * out[k]
            out[r] = s / a[r][r]
        }
        return out.takeIf { v -> v.all(Double::isFinite) }
    }

    private fun correlation(p: Points, mov: Level, h: SRMatrix): Float {
        var ab = 0.0
        var aa = 1e-9
        var bb = 1e-9
        var valid = 0
        for (k in p.x.indices) {
            val v = sample(mov, h.x(p.x[k].toDouble(), p.y[k].toDouble()), h.y(p.x[k].toDouble(), p.y[k].toDouble()))
            if (v.isNaN()) continue
            val r = p.value[k]
            ab += (r * v).toDouble()
            aa += (r * r).toDouble()
            bb += (v * v).toDouble()
            valid++
        }
        return if (valid < p.x.size / 2) 0f else (ab / sqrt(aa * bb)).toFloat()
    }

    /** Bilinear value, or NaN outside the picture. */
    private fun sample(l: Level, x: Double, y: Double): Float {
        if (!(x >= 0 && y >= 0 && x <= l.w - 1.0 && y <= l.h - 1.0)) return Float.NaN
        val ix = min(l.w - 2, floor(x).toInt())
        val iy = min(l.h - 2, floor(y).toInt())
        val fx = (x - ix).toFloat()
        val fy = (y - iy).toFloat()
        val i = iy * l.w + ix
        val a = l.v[i] + (l.v[i + 1] - l.v[i]) * fx
        val b = l.v[i + l.w] + (l.v[i + l.w + 1] - l.v[i + l.w]) * fx
        return a + (b - a) * fy
    }

    private const val COARSE_EDGE = 80
    private const val BOX_RADIUS = 7
    private const val MAX_POINTS = 30_000
    private const val MAX_STEPS = 20
    private const val MIN_CORRELATION = 0.35f
    private val TRANSLATION_ONLY = intArrayOf(2, 5)
    private val AFFINE = intArrayOf(0, 1, 2, 3, 4, 5)
    private val ALL = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
}
