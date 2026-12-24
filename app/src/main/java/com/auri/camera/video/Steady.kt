package com.auri.camera.video

import com.auri.camera.longexp.FrameTracker
import com.auri.camera.multiframe.GrayImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** A rotation. */
internal class Quat(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(o: Quat) = Quat(
        w * o.w - x * o.x - y * o.y - z * o.z, w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x, w * o.z + x * o.y - y * o.x + z * o.w
    )

    val inverse get() = Quat(w, -x, -y, -z)

    fun unit(): Quat = sqrt(w * w + x * x + y * y + z * z).let { Quat(w / it, x / it, y / it, z / it) }

    /** Axis times angle, the short way round. */
    fun log(): DoubleArray {
        val s = if (w < 0) -1.0 else 1.0
        val n = sqrt(x * x + y * y + z * z)
        val k = if (n < 1e-9) 2.0 * s else 2 * acos(min(1.0, w * s)) / n * s
        return doubleArrayOf(x * k, y * k, z * k)
    }

    /** Row by row. */
    fun matrix() = doubleArrayOf(
        1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y), 2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
        2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)
    )

    companion object {
        val IDENTITY = Quat(1.0, 0.0, 0.0, 0.0)

        fun exp(x: Double, y: Double, z: Double): Quat {
            val a = sqrt(x * x + y * y + z * z)
            val k = if (a < 1e-9) 0.5 else sin(a / 2) / a
            return Quat(cos(a / 2), x * k, y * k, z * k)
        }
    }
}

/**
 * How the camera was turned over the last seconds. Axes as in the upright picture: x right, y down, z into the scene; a
 * mirrored front picture has its own mirrored ones.
 */
internal class GyroLog(private val front: Boolean) {
    private val times = LongArray(SIZE)
    private val turns = arrayOfNulls<Quat>(SIZE)
    private var count = 0L
    private var rate: DoubleArray? = null

    @get:Synchronized
    val newest: Long get() = if (count == 0L) Long.MIN_VALUE else times[((count - 1) % SIZE).toInt()]

    /** Measurements a second lately; 0 until there are enough. */
    @get:Synchronized
    val frequency: Double get() = if (count < 50) 0.0 else 49e9 / (newest - times[((count - 50) % SIZE).toInt()])

    /** Rotation rates as Android reports them, in rad/s around the axes of the phone. */
    @Synchronized
    fun add(t: Long, x: Double, y: Double, z: Double) {
        if (count > 0 && t <= newest) return
        val now = if (front) doubleArrayOf(-x, y, -z) else doubleArrayOf(x, -y, -z)
        val before = rate
        val gap = if (count == 0L) 0L else t - newest
        val last = if (count == 0L) Quat.IDENTITY else turns[((count - 1) % SIZE).toInt()]!!
        val q = if (before == null || gap > 200_000_000) last else {
            val k = gap / 2e9
            (last * Quat.exp((now[0] + before[0]) * k, (now[1] + before[1]) * k, (now[2] + before[2]) * k)).unit()
        }
        rate = now
        val i = (count % SIZE).toInt()
        times[i] = t
        turns[i] = q
        count++
    }

    /** From the picture to a space that does not turn. Outside of what is known: the nearest known. */
    @Synchronized
    fun at(t: Long): Quat {
        if (count == 0L) return Quat.IDENTITY
        var lo = max(0L, count - SIZE)
        var hi = count - 1
        if (t <= times[(lo % SIZE).toInt()]) return turns[(lo % SIZE).toInt()]!!
        if (t >= times[(hi % SIZE).toInt()]) return turns[(hi % SIZE).toInt()]!!
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (times[(mid % SIZE).toInt()] <= t) lo = mid else hi = mid
        }
        val a = turns[(lo % SIZE).toInt()]!!
        val b = turns[(hi % SIZE).toInt()]!!
        val t0 = times[(lo % SIZE).toInt()]
        val part = (t - t0).toDouble() / (times[(hi % SIZE).toInt()] - t0)
        val d = (a.inverse * b).log()
        return a * Quat.exp(d[0] * part, d[1] * part, d[2] * part)
    }

    private companion object {
        /** Some seconds at 200 to 500 a second. */
        const val SIZE = 4096
    }
}

/** When the rows of a frame saw the scene: start of the first row's exposure, exposure time, first to last row of the sensor. */
internal class FrameClock(val start: Long, val exposure: Long, val skew: Long) {
    val middle get() = start + (exposure + skew) / 2
}

/** The upright picture: size and focal length in pixels, and where along it time runs. */
internal class FrameShape(
    val width: Int, val height: Int, val focal: Double,
    /** The sensor's rows follow each other along x, from right to left, as in a phone held upright. */
    val rowsAlongX: Boolean = true, val rowsReversed: Boolean = true,
    /** Share of the sensor's rows that the picture shows. */
    val visibleRows: Double = 0.75
)

/**
 * Where each part of a steady picture comes from: one 3x3 matrix (row by row, output pixel to source pixel) for each of
 * [COUNT] stripes along the direction in which the sensor reads its rows. Pixels between two stripes mix both.
 */
internal object Bands {
    const val COUNT = 12

    fun plain(margin: Double, w: Int, h: Int): Array<DoubleArray> {
        val k = 1 - 2 * margin
        return Array(COUNT) { doubleArrayOf(k, 0.0, w / 2.0 * (1 - k), 0.0, k, h / 2.0 * (1 - k), 0.0, 0.0, 1.0) }
    }

    /** How far beyond its reserve a picture reaches: 1 = exactly to the edge. */
    fun reach(bands: Array<DoubleArray>, shape: FrameShape, margin: Double): Double {
        val w = shape.width.toDouble()
        val h = shape.height.toDouble()
        var worst = 0.0
        for (i in 0 until COUNT) {
            val along = (i / (COUNT - 1.0)).let { if (shape.rowsReversed) 1 - it else it }
            for (side in 0..1) {
                val x = if (shape.rowsAlongX) along * w else side * w
                val y = if (shape.rowsAlongX) side * h else along * h
                val (sx, sy) = apply(bands[i], x, y)
                worst = max(worst, max(abs(sx - w / 2) - w / 2 * (1 - 2 * margin), 0.0) / (w * margin))
                worst = max(worst, max(abs(sy - h / 2) - h / 2 * (1 - 2 * margin), 0.0) / (h * margin))
            }
        }
        return worst
    }

    fun apply(m: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val z = m[6] * x + m[7] * y + m[8]
        return (m[0] * x + m[1] * y + m[2]) / z to (m[3] * x + m[4] * y + m[5]) / z
    }

    /** As a 3 x [COUNT] picture for the shaders. */
    fun texels(bands: Array<DoubleArray>) = FloatArray(COUNT * 12) { i -> if (i % 4 == 3) 1f else bands[i / 12][i % 12 / 4 * 3 + i % 4].toFloat() }
}

/** Gives the matrices of [Bands] for a frame; [ahead]: the newest moment that may be used, which makes a steadier path. */
internal interface SteadyPath {
    fun bands(clock: FrameClock, shape: FrameShape, ahead: Long): Array<DoubleArray>
}

internal object Smoothing {
    /** Up to half of the reserve everything is allowed; the rest is approached but never used up. */
    fun soft(reach: Double) = if (reach <= 0.5) reach else 0.5 + 0.45 * tanh((reach - 0.5) / 0.45)

    /**
     * Seconds of the smoothing. A phone that is turned on purpose gets less of it, or the picture would lag behind and then
     * hurry after it. [turning]: rad/s, shake averaged out.
     */
    fun sigma(longest: Double, turning: Double) = longest / (1 + (turning / 0.35).let { it * it })

    /** Weighted mean of [value] around [t]; the past never counts further back than the future reaches times three. */
    inline fun around(t: Long, ahead: Long, sigma: Double, size: Int, value: (Long) -> DoubleArray): DoubleArray {
        val sum = DoubleArray(size)
        var weights = 0.0
        val reach = (sigma * 2.5e9).toLong()
        val step = max(4_000_000L, reach / 40)
        var s = -(reach / step) * step
        while (s <= reach && t + s <= max(t, ahead)) {
            val w = exp(-0.5 * (s / 1e9 / sigma).let { it * it })
            val v = value(t + s)
            for (i in 0 until size) sum[i] += v[i] * w
            weights += w
            s += step
        }
        for (i in 0 until size) sum[i] /= weights
        return sum
    }
}

/**
 * Steady pictures from the gyroscope, after Karpenko et al., "Digital Video Stabilization and Rolling Shutter Correction
 * using Gyroscopes": every row is turned from where the camera pointed to where a calm camera would have pointed.
 */
internal class GyroPath(
    private val gyro: GyroLog, private val margin: Double, private val longest: Double = 0.45,
    /** Added to the camera's times to get the gyroscope's. */
    private val delay: () -> Long = { 0L },
    /** Shift of the picture by the optical stabilisation, in pixels of the shape. */
    private val lensShift: ((Long) -> Pair<Double, Double>)? = null
) : SteadyPath {
    override fun bands(clock: FrameClock, shape: FrameShape, ahead: Long): Array<DoubleArray> {
        val d = delay()
        val t = clock.middle + d
        val here = gyro.at(t)
        val back = here.inverse
        val known = min(ahead + d, gyro.newest)
        val span = 250_000_000L
        val from = gyro.at(t - span)
        val to = gyro.at(min(t + span, max(t, known)))
        val turning = (from.inverse * to).log().let { sqrt(it[0] * it[0] + it[1] * it[1] + it[2] * it[2]) } / ((min(t + span, max(t, known)) - t + span) / 1e9)
        val sigma = max(0.02, Smoothing.sigma(longest, turning))
        val wish = Smoothing.around(t, known, sigma, 3) { (back * gyro.at(it)).log() }

        fun build(share: Double): Array<DoubleArray> {
            val calm = here * Quat.exp(wish[0] * share, wish[1] * share, wish[2] * share)
            return Array(Bands.COUNT) { i ->
                val row = t + (clock.skew * shape.visibleRows * (i / (Bands.COUNT - 1.0) - 0.5)).toLong()
                val shift = lensShift?.invoke(row - d) ?: (0.0 to 0.0)
                warp((gyro.at(row).inverse * calm).matrix(), shape, shift)
            }
        }

        val full = build(1.0)
        val reach = Bands.reach(full, shape, margin)
        if (reach <= 0.5) return full
        var share = Smoothing.soft(reach) / reach
        var out = build(share)
        // Fast shaking inside one frame does not shrink with the share, so the edge is checked again
        repeat(6) {
            if (Bands.reach(out, shape, margin) <= 1.0) return out
            share *= 0.7
            out = build(share)
        }
        return if (Bands.reach(out, shape, margin) <= 1.0) out else Bands.plain(margin, shape.width, shape.height)
    }

    private fun warp(r: DoubleArray, s: FrameShape, shift: Pair<Double, Double>): DoubleArray {
        val k = (1 - 2 * margin) / s.focal
        val cx = s.width / 2.0
        val cy = s.height / 2.0
        // Pixel to direction, turn, direction to pixel
        val a = DoubleArray(9)
        for (row in 0..2) {
            a[row * 3] = r[row * 3] * k
            a[row * 3 + 1] = r[row * 3 + 1] * k
            a[row * 3 + 2] = r[row * 3 + 2] - (r[row * 3] * cx + r[row * 3 + 1] * cy) * k
        }
        val px = cx + shift.first
        val py = cy + shift.second
        return DoubleArray(9) { i -> if (i < 3) s.focal * a[i] + px * a[6 + i] else if (i < 6) s.focal * a[i] + py * a[3 + i] else a[i] }
    }
}

/** Steady pictures from the movement seen in them, for phones whose gyroscope is missing or keeps another time. */
internal class SeenPath(private val margin: Double, private val longest: Double = 0.45) : SteadyPath {
    /** Shift as a share of the width, angle, and logarithm of the size, all added up since the beginning. */
    private class Stop(val t: Long, val v: DoubleArray)

    private val stops = ArrayDeque<Stop>()
    private var before: GrayImage? = null

    /** The movement since the frame before, in pixels of [picture], or `null` when it could not be told. */
    @Synchronized
    fun add(picture: GrayImage, clock: FrameClock): Pair<Double, Double>? {
        val last = stops.lastOrNull()
        val old = before?.takeIf { it.width == picture.width && it.height == picture.height }
        before = picture
        val map = old?.let { FrameTracker(it).find(picture, SRMatrix.IDENTITY) }
        val cx = picture.width / 2.0
        val cy = picture.height / 2.0
        val dx = map?.let { it.x(cx, cy) - cx } ?: 0.0
        val dy = map?.let { it.y(cx, cy) - cy } ?: 0.0
        val turn = map?.let { atan2(it.m[3] - it.m[1], it.m[0] + it.m[4]) } ?: 0.0
        val size = map?.let { ln(hypot(it.m[0] + it.m[4], it.m[3] - it.m[1]) / 2) } ?: 0.0
        val v = last?.v ?: DoubleArray(4)
        stops.addLast(Stop(clock.middle, doubleArrayOf(v[0] + dx / picture.width, v[1] + dy / picture.width, v[2] + turn, v[3] + size)))
        while (stops.size > 200) stops.removeFirst()
        return if (map == null) null else dx to dy
    }

    private fun at(t: Long): DoubleArray {
        val i = stops.indexOfLast { it.t <= t }
        if (i < 0) return stops.firstOrNull()?.v ?: DoubleArray(4)
        val a = stops[i]
        val b = stops.getOrNull(i + 1) ?: return a.v
        val k = (t - a.t).toDouble() / (b.t - a.t)
        return DoubleArray(4) { a.v[it] + (b.v[it] - a.v[it]) * k }
    }

    @Synchronized
    override fun bands(clock: FrameClock, shape: FrameShape, ahead: Long): Array<DoubleArray> {
        if (stops.isEmpty()) return Bands.plain(margin, shape.width, shape.height)
        val t = clock.middle
        val known = min(ahead, stops.last().t)
        val here = at(t)
        val span = 250_000_000L
        val a = at(t - span)
        val b = at(min(t + span, max(t, known)))
        // A width is about 65 degrees across for a main camera held upright
        val turning = hypot(b[0] - a[0], b[1] - a[1]) * 1.1 / ((min(t + span, max(t, known)) - t + span) / 1e9)
        val calm = Smoothing.around(t, known, max(0.02, Smoothing.sigma(longest, turning)), 4) { at(it) }

        fun build(share: Double): Array<DoubleArray> {
            val d = DoubleArray(4) { (here[it] - calm[it]) * share }
            val k = (1 - 2 * margin) * exp(d[3])
            val c = cos(d[2]) * k
            val s = sin(d[2]) * k
            val cx = shape.width / 2.0
            val cy = shape.height / 2.0
            val m = doubleArrayOf(
                c, -s, cx - c * cx + s * cy + d[0] * shape.width, s, c, cy - s * cx - c * cy + d[1] * shape.width, 0.0, 0.0, 1.0
            )
            return Array(Bands.COUNT) { m }
        }

        val full = build(1.0)
        val reach = Bands.reach(full, shape, margin)
        if (reach <= 0.5) return full
        var share = Smoothing.soft(reach) / reach
        var out = build(share)
        repeat(6) {
            if (Bands.reach(out, shape, margin) <= 1.0) return out
            share *= 0.7
            out = build(share)
        }
        return Bands.plain(margin, shape.width, shape.height)
    }
}

/**
 * Compares the gyroscope with the movement seen between frames. The camera and the gyroscope may be some milliseconds
 * apart, which is enough to make a picture swim, and on some phones they do not fit together at all.
 */
internal class GyroCheck(private val gyro: GyroLog) {
    /** [delay]: nanoseconds from the camera's time to the gyroscope's. */
    class Verdict(val delay: Long, val fits: Boolean, val agreement: Double)

    private class Step(val from: Long, val to: Long, val x: Double, val y: Double)

    private val steps = ArrayList<Step>()

    /** Movement of the middle of the picture between two frames, in focal lengths. */
    fun add(from: Long, to: Long, x: Double, y: Double) {
        if (to - from !in 1..150_000_000) return
        steps += Step(from, to, x, y)
        if (steps.size > 120) steps.removeAt(0)
    }

    /** `null` until the phone has moved enough to tell. */
    fun verdict(): Verdict? {
        if (steps.size < 30) return null
        // Turning evenly fits any delay: only changes of the movement tell something
        val changes = steps.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.average()
        if (changes < LEAST_CHANGE) return null
        var best = 0L
        var least = Double.MAX_VALUE
        val total = steps.sumOf { it.x * it.x + it.y * it.y }
        for (ms in -40..40) {
            val d = ms * 1_000_000L
            val e = steps.sumOf { s ->
                val m = (gyro.at(s.to + d).inverse * gyro.at(s.from + d)).matrix()
                val x = m[2] / m[8] - s.x
                val y = m[5] / m[8] - s.y
                x * x + y * y
            }
            if (e < least) {
                least = e
                best = d
            }
        }
        val agreement = 1 - least / total
        return Verdict(best, agreement > 0.75 && abs(best) < 40_000_000, agreement)
    }

    private companion object {
        const val LEAST_CHANGE = 0.0006
    }
}
