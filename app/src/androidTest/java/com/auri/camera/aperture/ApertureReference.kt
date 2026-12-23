package com.auri.camera.aperture

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** RGBA picture with the sampling rules of the kernels (`scripts/aperture/metal_stdlib` on iOS). */
class Img(val w: Int, val h: Int, val px: FloatArray = FloatArray(w * h * 4)) {
    fun read(x: Int, y: Int, c: Int) = px[(y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)) * 4 + c]

    /** Bilinear at normalized coordinates, edges repeated. */
    fun at(u: Double, v: Double, c: Int): Double {
        val x = u * w - 0.5
        val y = v * h - 0.5
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        return (read(x0, y0, c) * (1 - fx) + read(x0 + 1, y0, c) * fx) * (1 - fy) + (read(x0, y0 + 1, c) * (1 - fx) + read(x0 + 1, y0 + 1, c) * fx) * fy
    }

    /** All four channels of [at]. */
    fun at(u: Double, v: Double, out: DoubleArray) {
        val x = u * w - 0.5
        val y = v * h - 0.5
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val l = x0.coerceIn(0, w - 1) * 4
        val r = (x0 + 1).coerceIn(0, w - 1) * 4
        val t = y0.coerceIn(0, h - 1) * w * 4
        val b = (y0 + 1).coerceIn(0, h - 1) * w * 4
        for (c in 0..3) out[c] = (px[t + l + c] * (1 - fx) + px[t + r + c] * fx) * (1 - fy) + (px[b + l + c] * (1 - fx) + px[b + r + c] * fx) * fy
    }

    fun each(f: (x: Int, y: Int, out: DoubleArray) -> Unit): Img {
        java.util.stream.IntStream.range(0, h).parallel().forEach { y ->
            val o = DoubleArray(4)
            for (x in 0 until w) {
                o.fill(0.0)
                f(x, y, o)
                for (c in 0..3) px[(y * w + x) * 4 + c] = o[c].toFloat()
            }
        }
        return this
    }
}

/**
 * The Metal kernels of `ApertureShaders.swift` in double precision, written from the Swift file and not from the GLSL.
 * Exception: the outline of the subject (`settled`, `steady`, the settled distance, `l0` from `raw`, the join in [composite]),
 * which Android handles differently.
 */
object ApertureReference {
    private const val K = 9.0

    private fun step(a: Double, b: Double, x: Double): Double {
        val t = ((x - a) / (b - a)).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    private fun lin(v0: Double): Double {
        val v = v0.coerceIn(0.0, 1.6)
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun gam(v0: Double): Double {
        val v = max(v0, 0.0)
        return if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
    }

    private fun hash(x: Float, y: Float): Float {
        fun fr(v: Float) = v - floor(v)
        var a = fr(x * 0.1031f)
        var b = fr(y * 0.1031f)
        var c = a
        val d = a * (b + 33.33f) + b * (c + 33.33f) + c * (a + 33.33f)
        a += d; b += d; c += d
        return fr((a + b) * c)
    }

    class Bokeh(
        val depth: ApertureDepthMap, val focus: Double, val maxRadius: Double, val mask: ByteArray, val catEye: Double, val taps: Double,
        val matte: Img? = null
    )

    /** Every texel of a long slope in the depth map goes to the surface at one of its ends (`ap_guide.comp`). */
    private fun settled(m: ApertureDepthMap, x: Int, y: Int): Double {
        fun at(i: Int, j: Int) = m.values[j.coerceIn(0, m.height - 1) * m.width + i.coerceIn(0, m.width - 1)].toDouble()
        fun slope(i: Int, j: Int): Pair<Double, Double> {
            var gx = 0.0
            var gy = 0.0
            for (k in -1..1) {
                val q = if (k == 0) .25 else .125
                gx += q * (at(i + 1, j + k) - at(i - 1, j + k))
                gy += q * (at(i + k, j + 1) - at(i + k, j - 1))
            }
            return gx to gy
        }
        fun steep(i: Int, j: Int) = slope(i, j).let { (a, b) -> sqrt(a * a + b * b) }
        val own = at(x, y)
        val here = steep(x, y)
        if (here < .02) return own
        val (sx, sy) = slope(x, y).let { (a, b) -> a / here to b / here }
        fun end(way: Int): Pair<Double, Int> {
            var dropped = here > .05
            for (k in 1..14) {
                val i = floor(x + way * k * sx + .5).toInt()
                val j = floor(y + way * k * sy + .5).toInt()
                val now = steep(i, j)
                if (now < (if (way < 0 && dropped) .035 else .02) || k == 14) return at(i, j) to k
                dropped = dropped || now > .05
            }
            error("unreachable")
        }
        val (near, up) = end(1)
        val (far, down) = end(-1)
        val rise = near - far
        if (rise < .15) return own
        val outline = .5 - .3 * step(5.0, 10.0, (up + down).toDouble())
        val one = if ((own - far) / rise < outline) far else near
        return own + (one - own) * step(.15, .25, rise)
    }

    fun blur(src: Img, lights: Img, b: Bokeh, w: Int, h: Int): Img {
        val d = b.depth
        val guide = Img(d.width, d.height).each { x, y, o ->
            for (j in 0..2) for (i in 0..2) for (c in 0..2) o[c] += src.at((x + (i + .5) / 3) / d.width, (y + (j + .5) / 3) / d.height, c) / 9
            o[3] = settled(d, x, y)
        }
        val steady = Img(d.width, d.height).each { x, y, o ->
            fun relief(r: Int): Double {
                var lo = Double.MAX_VALUE
                var hi = -Double.MAX_VALUE
                for (j in -r..r) for (i in -r..r) guide.read(x + i, y + j, 3).toDouble().let { lo = min(lo, it); hi = max(hi, it) }
                return hi - lo
            }
            o[0] = 1 / (1 + (relief(1) / .025).pow(4))
            o[1] = relief(4)
        }
        val raw = Img(w, h).each { x, y, o ->
            val u = (x + .5) / w
            val v = (y + .5) / h
            val g = DoubleArray(3) { src.at(u, v, it) }
            val gx = u * d.width - .5
            val gy = v * d.height - .5
            val bx = floor(gx + .5).toInt()
            val by = floor(gy + .5).toInt()
            var sum = 0.0
            var ws = 1e-6
            for (j in -2..2) for (i in -2..2) {
                val p2 = (bx + i - gx).pow(2) + (by + j - gy).pow(2)
                val c2 = (0..2).sumOf { (guide.read(bx + i, by + j, it) - g[it]).pow(2) }
                val q = exp(-p2 * .45 - c2 * 70) + 1e-5 * exp(-p2)
                sum += guide.read(bx + i, by + j, 3) * q
                ws += q
            }
            var disp = sum / ws
            val edge = step(.04, .09, steady.read(bx, by, 1).toDouble())
            if (edge > 0) {
                val cx = floor(gx).toInt()
                val cy = floor(gy).toInt()
                val corners = listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1).map { (i, j) -> guide.read(cx + i, cy + j, 3).toDouble() }
                val fx = gx - cx
                val fy = gy - cy
                val smooth = (corners[0] * (1 - fx) + corners[1] * fx) * (1 - fy) + (corners[2] * (1 - fx) + corners[3] * fx) * fy
                val own = (smooth + corners.max()) / 2
                var settled = disp
                for (turn in 0..2) {
                    var a = 0.0
                    var n = 0.0
                    for (j in -4..4) for (i in -4..4) {
                        val t = guide.read(bx + i, by + j, 3).toDouble()
                        val p2 = (bx + i - gx).pow(2) + (by + j - gy).pow(2)
                        val c2 = (0..2).sumOf { (guide.read(bx + i, by + j, it) - g[it]).pow(2) }
                        var q = (exp(-c2 * 70) + .3 * exp(-((t - own) / .1).pow(2)) + 1e-5) * exp(-p2 * .12) * (steady.read(bx + i, by + j, 0) + 1e-3)
                        if (turn > 0) q *= exp(-((t - settled) / .05).pow(2)) + 1e-4
                        a += t * q
                        n += q
                    }
                    settled = a / max(n, 1e-12)
                }
                disp = disp * (1 - edge) + settled * edge
            }
            b.matte?.let {
                val m = it.at(u, v, 0) * (1 - step(.34, .50, abs(disp - b.focus)))
                val t = step(.35, .75, m)
                disp = disp * (1 - t) + b.focus * t
            }
            val l = DoubleArray(3) { lin(g[it]) }
            val scale = (1 + K * min(l.max(), 1.6).pow(4)) * (1 + 5 * step(.72, .97, g.max()) * lights.at(u, v, 0))
            for (c in 0..2) o[c] = l[c] * scale
            val e = b.focus - disp
            val a = ((abs(e) - .08) / .5).coerceIn(0.0, 1.0) * b.maxRadius
            o[3] = if (e >= 0) a else -a * .75
        }
        val l0 = Img(w, h).each { x, y, o ->
            for (c in 0..3) o[c] = raw.read(x, y, c).toDouble()
            if (o[3] <= 1) return@each
            val limit = o[3] - max(1.0, o[3] * .25)
            var ax = 0.0
            var ay = 0.0
            for (j in -2..2) for (i in -2..2) if (raw.read(x + i, y + j, 3) < limit) {
                ax -= i
                ay -= j
            }
            val length = sqrt(ax * ax + ay * ay)
            if (length == 0.0) return@each
            val found = (2..5).map { x + floor(ax / length * it + .5).toInt() to y + floor(ay / length * it + .5).toInt() }
                .filter { (i, j) -> raw.read(i, j, 3) >= limit }
            if (found.isNotEmpty()) for (c in 0..2) o[c] = found.sumOf { (i, j) -> raw.read(i, j, c).toDouble() } / found.size
        }
        fun reduce(s: Img) = Img((s.w + 1) / 2, (s.h + 1) / 2).each { x, y, o ->
            var ref = s.read(x * 2, y * 2, 3)
            for (k in 1..3) s.read(x * 2 + (k and 1), y * 2 + (k shr 1), 3).let { if (abs(it) > abs(ref)) ref = it }
            var ws = 0.0
            for (k in 0..3) {
                val q = exp(-.8 * abs(s.read(x * 2 + (k and 1), y * 2 + (k shr 1), 3) - ref)) + 1e-4
                for (c in 0..2) o[c] += s.read(x * 2 + (k and 1), y * 2 + (k shr 1), c) * q
                ws += q
            }
            for (c in 0..2) o[c] /= ws
            o[3] = ref.toDouble()
        }
        val l1 = reduce(l0)
        val l2 = reduce(l1)
        val t0 = Img((w + 15) / 16, (h + 15) / 16).each { x, y, o ->
            for (j in 0..3) for (i in 0..3) o[0] = max(o[0], -l2.read(x * 4 + i, y * 4 + j, 3).toDouble())
        }
        val t1 = Img(t0.w, t0.h).each { x, y, o ->
            for (j in -5..5) for (i in -5..5) {
                val r = t0.read(x + i, y + j, 0).toDouble()
                if (r > (max(abs(i), abs(j)) - 1) * 16) o[0] = max(o[0], r)
            }
        }
        val n = ApertureMask.SIZE
        val mask = Img(n, n, FloatArray(n * n * 4) { if (it % 4 == 0) (b.mask[it / 4].toInt() and 255) / 255f else 0f })
        val mean = ApertureMask.meanOverDisc(b.mask)
        val aspect = src.w.toDouble() / src.h
        val iso = 2 / sqrt(aspect * aspect + 1)
        return Img(w, h).each { x, y, o ->
            val cp = l0.read(x, y, 3).toDouble()
            val reach = max(abs(cp), t1.at((x + .5) / w, (y + .5) / h, 0))
            if (reach < .75) {
                for (c in 0..2) o[c] = l0.read(x, y, c).toDouble()
                return@each
            }
            val r = reach + .5
            val taps = (r * r * 3.2).coerceIn(24.0, b.taps)
            val lod = ln(max(r * sqrt(Math.PI / taps), 1.0)) / ln(2.0)
            val level = if (lod < .5) l0 else if (lod < 1.5) l1 else l2
            val area = Math.PI * r * r / taps
            val back = DoubleArray(3)
            val fore = DoubleArray(3)
            var bw = 0.0
            var fw = 0.0
            val pFore = step(.75, 2.0, -cp)
            fun sprite(ox: Double, oy: Double, rq: Double, u: Double, v: Double): Double {
                val px = -ox / rq
                val py = -oy / rq
                if (px * px + py * py >= 1.21) return 0.0
                var m = mask.at(px * .5 + .5, py * .5 + .5, 0)
                if (b.catEye > .001) {
                    val qx = px + (u - .5) * aspect * iso * b.catEye
                    val qy = py + (v - .5) * iso * b.catEye
                    m *= 1 - step(1 - 1 / rq, 1 + 1 / rq, sqrt(qx * qx + qy * qy) - .06)
                }
                return m
            }
            val s = DoubleArray(4)
            for (i in 0 until taps.toInt()) {
                val rad = r * sqrt((i + .5) / taps)
                val ox = cos(i * 2.39996323) * rad
                val oy = sin(i * 2.39996323) * rad
                val u = (x + .5 + ox) / w
                val v = (y + .5 + oy) / h
                if (u < 0 || v < 0 || u > 1 || v > 1) continue
                for (c in 0..3) s[c] = level.read((u * level.w).toInt(), (v * level.h).toInt(), c).toDouble()
                val cq = s[3]
                val isFore = step(.75, 2.0, -cq)
                if (isFore > 0) {
                    val rq = max(-cq, 1.0)
                    val q = isFore * sprite(ox, oy, rq, u, v) * area / (Math.PI * rq * rq * mean)
                    for (c in 0..2) fore[c] += s[c] * q
                    fw += q
                }
                if (isFore < 1) {
                    var rq = max(cq, 0.0)
                    if (cq > cp) rq = min(rq, max(cp, 0.0))
                    var q = if (rq > .6) sprite(ox, oy, rq, u, v) * area / (Math.PI * rq * rq) else 0.0
                    q = max(q, pFore * .02) * (1 - isFore)
                    for (c in 0..2) back[c] += s[c] * q
                    bw += q
                }
            }
            val own = (1 - pFore) * (1 - step(2.0, 5.0, cp)) / (Math.PI * max(cp * cp, 1.0))
            for (c in 0..2) back[c] += l0.read(x, y, c) * own
            bw += own
            val cover = if (bw <= 1e-5) 1.0 else (fw * 1.06).coerceIn(0.0, 1.0)
            for (c in 0..2) {
                val f = if (fw > 1e-5) fore[c] / fw else l0.read(x, y, c).toDouble()
                val g = if (bw > 1e-5) back[c] / bw else l0.read(x, y, c).toDouble()
                o[c] = g * (1 - cover) + f * cover
            }
            o[3] = max(step(.7, 2.2, abs(cp)), cover)
        }
    }

    fun probe(src: Img, w: Int, h: Int) = Img(w, h).each { x, y, o ->
        var best = -1.0
        var mean = 0.0
        for (j in 0..3) for (i in 0..3) {
            val c = DoubleArray(3) { src.at((x + (i + .5) / 4) / w, (y + (j + .5) / 4) / h, it) }
            val l = c[0] * .2126 + c[1] * .7152 + c[2] * .0722
            mean += l / 16
            if (l > best) {
                best = l
                c.copyInto(o)
            }
        }
        o[3] = mean
    }

    fun stars(src: Img, lights: Img, rays: List<Pair<Double, Double>>): Img {
        val s = min(1.0, 1440.0 / max(src.w, src.h))
        val w = (src.w * s).toInt()
        val h = (src.h * s).toInt()
        val bright = Img(w, h).each { x, y, o ->
            val l = lights.at((x + .5) / w, (y + .5) / h, 0)
            if (l > .004) for (j in 0..2) for (i in 0..2) {
                val c = DoubleArray(3) { src.at((x + (i + .5) / 3) / w, (y + (j + .5) / 3) / h, it) }
                for (k in 0..2) o[k] += lin(c[k]) * step(.80, .97, c.max()) * l / 9
            }
        }
        val fall = exp(-1 / (.030 * max(w, h)))
        var acc = Img(w, h)
        for ((dx, dy) in rays) {
            var cur = bright
            for (pass in 0..3) {
                val from = cur
                val sum = acc
                val stride = 1 shl 2 * pass
                cur = Img(w, h).each { x, y, o ->
                    for (i in 0..3) {
                        val d = (i * stride).toDouble()
                        val qx = x + .5 - dx * d
                        val qy = y + .5 - dy * d
                        if (qx < 0 || qy < 0 || qx > w || qy > h) break
                        val f = fall.pow(d)
                        val spread = doubleArrayOf(1.06, 1.0, .94)
                        for (c in 0..2) o[c] += f * from.at((x + .5 - dx * d * spread[c]) / w, (y + .5 - dy * d * spread[c]) / h, c)
                    }
                    if (pass == 3) for (c in 0..2) o[c] = o[c] * (1 - fall) * 14 + sum.read(x, y, c)
                }
            }
            acc = cur
        }
        return acc
    }

    fun composite(src: Img, blurred: Img?, stars: Img?, strength: Double, grain: Double, seed: Float) = Img(src.w, src.h).each { x, y, o ->
        val u = (x + .5) / src.w
        val v = (y + .5) / src.h
        var g = DoubleArray(3) { src.read(x, y, it).toDouble() }
        var a = 0.0
        val soft = DoubleArray(3)
        if (blurred != null) for (j in -1..1) for (i in -1..1) {
            val s = DoubleArray(4)
            blurred.at(u + i * 1.1 / blurred.w, v + j * 1.1 / blurred.h, s)
            val q = s[3].coerceIn(0.0, 1.0) * (if (i == 0) .5 else .25) * (if (j == 0) .5 else .25)
            for (c in 0..2) soft[c] += s[c] * q
            a += q
        }
        if (a > .002) {
            val mixed = DoubleArray(3) { soft[it] / a }
            val top = mixed.max()
            // Inverse of m (1 + k m^4) by bisection
            var lo = 0.0
            var hi = top
            repeat(60) { ((lo + hi) / 2).let { m -> if (m * (1 + K * m.pow(4)) > top) hi = m else lo = m } }
            val c = DoubleArray(3) { g[it] * (1 - a) + gam(min(1.0, if (top > 1e-5) mixed[it] * lo / top else mixed[it])) * a }
            val n = hash(x + seed, y + seed) + hash(x + seed + 71.7f, y + seed + 71.7f) + hash(x + seed + 153.1f, y + seed + 153.1f) - 1.5
            val l1 = c[0] * .2126 + c[1] * .7152 + c[2] * .0722
            g = DoubleArray(3) { c[it] + n * 2 * grain * a * (.35 + .65 * (1 - l1)) * step(0.0, .06, l1) }
        }
        if (stars != null && strength > 0) {
            val s = DoubleArray(3) { stars.at(u, v, it) * strength }
            if (s.max() > .0005) g = DoubleArray(3) { gam(1 - (1 - min(1.0, lin(g[it]))) * exp(-s[it])) }
        }
        g.copyInto(o)
        o[3] = 1.0
    }
}
