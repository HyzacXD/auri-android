package com.auri.camera.video

import com.auri.camera.multiframe.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/** Shake made of sines, as a gyroscope and a rolling camera would see it. */
class SteadyTest {
    private val ms = 1_000_000L
    private val shape = FrameShape(1080, 1920, 1500.0)

    /** Angles in rad around x, y, z of the picture at [s] seconds. */
    private val shake = { s: Double ->
        doubleArrayOf(0.008 * sin(2 * PI * 3.1 * s) + 0.003 * sin(2 * PI * 7 * s), 0.009 * sin(2 * PI * 2.3 * s + 1), 0.006 * sin(2 * PI * 1.9 * s + 2))
    }

    /** Fills [log] from the true path; [late] nanoseconds are added to its clock. */
    private fun gyro(late: Long = 0, seconds: Double = 6.0, path: (Double) -> DoubleArray): GyroLog = GyroLog(front = false).also { log ->
        var before: Quat? = null
        for (i in 0..(seconds * 400).toInt()) {
            val s = i / 400.0
            val a = turn(path, s - 0.00125)
            val b = turn(path, s + 0.00125)
            val r = (a.inverse * b).log()
            // The picture's y and z point against the phone's
            log.add((s * 1e9).toLong() + late, r[0] / 0.0025, -r[1] / 0.0025, -r[2] / 0.0025)
            before = b
        }
        assertNotNull(before)
    }

    private fun turn(path: (Double) -> DoubleArray, s: Double) = path(s).let { Quat.exp(it[0], it[1], it[2]) }

    /** Where a point of the scene, a direction, is in the steady picture. */
    private fun place(bands: Array<DoubleArray>, clock: FrameClock, path: (Double) -> DoubleArray, d: DoubleArray, shape: FrameShape = this.shape): Pair<Double, Double> {
        // Look for the output pixel whose source is the place where the camera saw the point
        var x = shape.width / 2.0
        var y = shape.height / 2.0
        repeat(12) {
            val along = 1 - x / shape.width
            val f = (along * (Bands.COUNT - 1)).coerceIn(0.0, Bands.COUNT - 1.001)
            val i = f.toInt()
            val m = DoubleArray(9) { k -> bands[i][k] * (1 - (f - i)) + bands[i + 1][k] * (f - i) }
            val (sx, sy) = Bands.apply(m, x, y)
            val t = clock.middle + (clock.skew * shape.visibleRows * (along - 0.5)).toLong()
            val r = turn(path, t / 1e9).inverse.matrix()
            val v = Gamut.times(r, d)
            val tx = shape.focal * v[0] / v[2] + shape.width / 2.0
            val ty = shape.focal * v[1] / v[2] + shape.height / 2.0
            x += (tx - sx) / m[0]
            y += (ty - sy) / m[4]
        }
        return x to y
    }

    private fun jitter(track: List<Pair<Double, Double>>) =
        track.windowed(3).map { (a, b, c) -> hypot(a.first - 2 * b.first + c.first, a.second - 2 * b.second + c.second) }.average()

    private fun clock(frame: Int) = FrameClock(1_000 * ms + frame * 33_333_333L, 8 * ms, 20 * ms)

    @Test
    fun gyroAnglesAreAddedUpCorrectly() {
        val log = gyro(path = shake)
        for (s in listOf(1.0, 2.5, 4.2)) {
            val seen = (log.at((0.5e9).toLong()).inverse * log.at((s * 1e9).toLong())).log()
            val truth = (turn(shake, 0.5).inverse * turn(shake, s)).log()
            for (i in 0..2) assertEquals(truth[i], seen[i], 2e-4)
        }
        assertEquals(400.0, log.frequency, 5.0)
    }

    @Test
    fun shakeDisappearsAndEveryRowIsStraightened() {
        val log = gyro(path = shake)
        val path = GyroPath(log, margin = 0.08)
        val points = listOf(doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(0.2, -0.4, 1.0), doubleArrayOf(-0.25, 0.4, 1.0))
        for (p in points) {
            val raw = ArrayList<Pair<Double, Double>>()
            val live = ArrayList<Pair<Double, Double>>()
            val best = ArrayList<Pair<Double, Double>>()
            for (n in 0 until 90) {
                val c = clock(n)
                raw += place(Bands.plain(0.08, shape.width, shape.height).let { b -> Array(b.size) { b[0] } }, c, shake, p)
                live += place(path.bands(c, shape, c.middle), c, shake, p)
                best += place(path.bands(c, shape, c.middle + 400 * ms), c, shake, p)
            }
            assertTrue("live ${jitter(live)} of ${jitter(raw)}", jitter(live) < jitter(raw) * 0.35)
            assertTrue("recorded ${jitter(best)} of ${jitter(raw)}", jitter(best) < jitter(raw) * 0.10)
        }
    }

    @Test
    fun theCropNeverShowsAnEdge() {
        // Violent shaking, a quick turn and a stop
        val wild = { s: Double -> doubleArrayOf(0.12 * sin(2 * PI * 4 * s), (if (s < 2) 0.0 else if (s < 3) (s - 2) * 1.2 else 1.2) + 0.08 * sin(2 * PI * 5 * s), 0.1 * sin(9 * s)) }
        val log = gyro(path = wild)
        for (margin in listOf(0.06, 0.10)) for (n in 0 until 130) {
            val c = clock(n)
            val b = GyroPath(log, margin).bands(c, shape, c.middle + 300 * ms)
            assertTrue("frame $n: ${Bands.reach(b, shape, margin)}", Bands.reach(b, shape, margin) <= 1.0001)
        }
    }

    @Test
    fun anIntendedTurnIsFollowed() {
        val pan = { s: Double -> doubleArrayOf(0.0, s * 0.5, 0.0) }
        val log = gyro(path = pan)
        val c = clock(60)
        val b = GyroPath(log, 0.08).bands(c, shape, c.middle + 400 * ms)
        val (x, _) = Bands.apply(b[6], 540.0, 960.0)
        assertEquals("the picture lags behind", 540.0, x, 0.08 * 1080 * 0.5)
    }

    @Test
    fun theDelayOfTheGyroscopeIsFound() {
        for (late in listOf(-12 * ms, 0L, 17 * ms)) {
            val log = gyro(late, path = shake)
            val check = GyroCheck(log)
            val r = Random(1)
            assertNull(check.verdict())
            for (n in 0 until 90) {
                val a = clock(n).middle
                val b = clock(n + 1).middle
                val m = (turn(shake, b / 1e9).inverse * turn(shake, a / 1e9)).matrix()
                check.add(a, b, m[2] / m[8] + r.nextGaussian() * 2e-4, m[5] / m[8] + r.nextGaussian() * 2e-4)
            }
            val v = check.verdict()!!
            assertTrue("agreement ${v.agreement}", v.fits)
            assertTrue("${v.delay} for $late", abs(v.delay - late) <= 2 * ms)
        }
    }

    @Test
    fun aGyroscopeThatDoesNotFitIsNotTrusted() {
        val check = GyroCheck(gyro(path = shake))
        val r = Random(2)
        for (n in 0 until 90) check.add(clock(n).middle, clock(n + 1).middle, r.nextGaussian() * 0.004, r.nextGaussian() * 0.004)
        assertFalse(check.verdict()!!.fits)
    }

    @Test
    fun aMirroredFrontPictureIsTurnedTheOtherWay() {
        val log = GyroLog(front = true)
        // The phone turns to the left around its long axis: the scene moves right for the back camera, and left in the mirrored selfie
        for (i in 0..100) log.add(i * 5 * ms, 0.0, 0.2, 0.0)
        val m = (log.at(500 * ms).inverse * log.at(0)).matrix()
        val back = GyroLog(front = false)
        for (i in 0..100) back.add(i * 5 * ms, 0.0, 0.2, 0.0)
        val b = (back.at(500 * ms).inverse * back.at(0)).matrix()
        assertTrue("back ${b[2]}", b[2] > 0.05)
        assertTrue("front ${m[2]}", m[2] < -0.05)
    }

    @Test
    fun movementSeenInThePictureReplacesTheGyroscope() {
        val w = 288
        val h = 512
        fun scene(x: Double, y: Double) = 0.4 + 0.10 * sin(x / 5 + sin(y / 13) * 2) + 0.10 * sin(y / 6 + sin(x / 17) * 2)
        val path = SeenPath(0.08)
        val small = FrameShape(w, h, 400.0)
        val offsets = (0 until 60).map { n -> 5 * sin(n * 0.9) + 2 * sin(n * 2.1) to 4 * sin(n * 1.3 + 1) }
        val clocks = (0 until 60).map { clock(it) }
        offsets.forEachIndexed { n, (dx, dy) ->
            path.add(GrayImage(w, h, FloatArray(w * h) { scene(it % w - dx, (it / w).toDouble() - dy).toFloat() }), clocks[n])
        }
        val steady = offsets.mapIndexedNotNull { n, (dx, dy) ->
            if (n !in 10..45) return@mapIndexedNotNull null
            val (x, y) = Bands.apply(path.bands(clocks[n], small, clocks[n].middle + 400 * ms)[0], w / 2.0, h / 2.0)
            x - dx to y - dy
        }
        val raw = offsets.subList(10, 46)
        assertTrue("${jitter(steady)} of ${jitter(raw)}", jitter(steady) < jitter(raw) * 0.2)
    }
}
