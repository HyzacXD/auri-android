package com.auri.camera.longexp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.LongExposureMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** Frames are sRGB; expectations are worked out by hand in linear light. */
@RunWith(AndroidJUnit4::class)
class LongExposureInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 320
    private val h = 600  // two strips
    private var usedBefore = 0L

    @Before
    fun setUp() {
        GpuContext.init(context)
        usedBefore = GpuContext.stills.run { poolInUseBytes }
    }

    @After
    fun tearDown() = assertTrue("GPU images were never closed", GpuContext.stills.run { poolInUseBytes } <= usedBefore)

    private fun lin(v: Double) = if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
    private fun gam(v: Double) = if (v <= .0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - .055

    private fun Gpu.frame(f: (Int, Int) -> Int): GpuImage {
        val data = FloatArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val c = f(x, y)
            for (k in 0..2) data[(y * w + x) * 4 + k] = (c shr (16 - 8 * k) and 255) / 255f
            data[(y * w + x) * 4 + 3] = 1f
        }
        return uploadFloats(w, h, data)
    }

    /** Unscaled preview, before the denoiser, as r, g, b per pixel. */
    private fun expose(mode: LongExposureMode, frames: Int, tripod: Boolean = true, f: (Int, Int, Int) -> Int): FloatArray =
        GpuContext.stills.run {
            LongExposureAccumulator(context, w, h, mode).use { acc ->
                for (n in 0 until frames) frame { x, y -> f(n, x, y) }.use { acc.addFrame(this, it, tripod) }
                assertEquals(frames, acc.frameCount)
                acc.preview(this, maxEdge = h)!!.use { downloadFloats(it) }
            }
        }

    private fun FloatArray.at(x: Int, y: Int, c: Int) = this[(y * w + x) * 4 + c].toDouble()

    private val dark = 0x202428
    private val light = 0xE0A060

    /** A light that crosses the picture, 40 px further in each of 8 frames, in both strips. */
    private fun passing(n: Int, x: Int, y: Int) = if (x / 40 == n && (y in 100..109 || y in 540..549)) light else dark

    /** Reference of every mode for the crossing light, from the Swift source. */
    private fun expected(mode: LongExposureMode, c: Int): Double {
        fun ch(v: Int, k: Int) = lin((v shr (16 - 8 * k) and 255) / 255.0)
        fun ss(a: Double, b: Double, x: Double) = ((x - a) / (b - a)).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        fun y(v: DoubleArray) = .2126 * v[0] + .7152 * v[1] + .0722 * v[2]
        val peak = DoubleArray(3) { ch(light, it) }
        // Near-white light counts up to three times in the mean
        fun lift(v: Double) = v / (1 - v * 2 / 3)
        val out = DoubleArray(3) { ((lift(ch(light, it)) + 7 * lift(ch(dark, it))) / 8).let { v -> v / (1 + v * 2 / 3) } }
        val over = y(peak) - y(out)
        val k = when (mode) {
            LongExposureMode.NEON_TRAILS -> ss(.05, .22, over)
            LongExposureMode.LIGHT_PAINTING -> ss(.03, .08, over)
            LongExposureMode.STAR_TRAILS -> max(ss(.015, .09, over), ss(.04, .28, y(peak)) * ss(.01, .05, over))
            LongExposureMode.STARRY_SKY -> ss(.06, .22, over) * .45
            else -> 0.0
        }
        for (i in 0..2) out[i] += (peak[i] - out[i]) * k
        val mean = (if (mode == LongExposureMode.SILKY_WATER) 3.1 else 3.2) / 3
        out[0] *= 1 + ((if (mode == LongExposureMode.SILKY_WATER) 1.1 else 1.2) / mean - 1) * .12
        out[2] *= 1 + (.9 / mean - 1) * .12
        val l = y(out)
        if (l > .86) for (i in 0..2) out[i] *= (.86 + .14 * tanh((l - .86) / .14)) / l
        return gam(out[c].coerceIn(0.0, 1.0))
    }

    private fun checkTrail(mode: LongExposureMode) {
        val px = expose(mode, 8, f = ::passing)
        // Silky Water fills in the way between frames, so that the ends of the way count more or less than one frame
        val places = if (mode == LongExposureMode.SILKY_WATER) listOf(140, 180) else listOf(20, 140, 300)
        val most = if (mode == LongExposureMode.SILKY_WATER) 8.0 else 1.5
        for (y in listOf(105, 545)) for (x in places) for (c in 0..2) {
            assertEquals("$mode $x,$y channel $c", expected(mode, c), px.at(x, y, c), most / 255)
        }
        // Nothing moved here
        val still = lin(0x24 / 255.0)
        assertEquals(gam(still), px.at(160, 300, 1), 1.5 / 255)
    }

    @Test
    fun neonTrailsKeepTheMovingLight() = checkTrail(LongExposureMode.NEON_TRAILS)

    @Test
    fun lightPaintingKeepsTheMovingLight() = checkTrail(LongExposureMode.LIGHT_PAINTING)

    @Test
    fun starTrailsKeepTheMovingLight() = checkTrail(LongExposureMode.STAR_TRAILS)

    @Test
    fun starrySkyKeepsPartOfThePeak() = checkTrail(LongExposureMode.STARRY_SKY)

    @Test
    fun silkyWaterIsThePlainMean() = checkTrail(LongExposureMode.SILKY_WATER)

    @Test
    fun crowdVanishesFromStillBackground() {
        // One person crosses 12 frames; every place is covered at most once
        val px = expose(LongExposureMode.MOVING_CROWD, 12) { n, x, y -> if (n > 0 && x in n * 24..n * 24 + 9 && y in 200..209) 0xF0F0F0 else 0x606060 }
        for (n in 1..11) assertEquals("frame $n", 0x60 / 255.0, px.at(n * 24 + 5, 205, 1), 2.0 / 255)
        // Where a whole block keeps moving, the blurred crowd shows instead
        val busy = expose(LongExposureMode.MOVING_CROWD, 12) { n, x, y -> if (x < 128 && y in 256..383 && (x / 8 + n) % 2 == 0) 0xC0C0C0 else 0x404040 }
        val both = gam((lin(0xC0 / 255.0) + lin(0x40 / 255.0)) / 2)
        assertEquals(both, busy.at(60, 300, 1), 3.0 / 255)
        assertEquals(both, busy.at(68, 300, 1), 3.0 / 255)
    }

    /** Water with glints on it that moves 12 pixels from frame to frame, beside a wall that stands still. */
    @Test
    fun silkyWaterIsSmoothInDaylight() {
        fun scene(moved: Double, x: Int, y: Int): Int {
            if (y < 200) return grey(texture(x.toDouble(), y.toDouble()))
            val u = x - moved
            val row = (y / 40) * 23.0
            val glint = hypot((u + row).mod(80.0) - 40, (y % 40) - 20.0) < 4
            return if (glint) 0xE8E8E8 else grey(0.22 + 0.05 * sin(u / 13 + y / 17.0) + 0.04 * sin(y / 9.0 - u / 29))
        }
        val frames = 9
        val smooth = expose(LongExposureMode.SILKY_WATER, frames) { n, x, y -> scene(12.0 * n, x, y) }
        // The same time without gaps
        val truth = expose(LongExposureMode.SILKY_WATER, (frames - 1) * 12 + 1) { n, x, y -> scene(n.toDouble(), x, y) }
        fun lift(v: Double) = v / (1 - v * 2 / 3)
        var copies = 0.0
        var filled = 0.0
        for (y in 230..560) for (x in 120..280) {
            val m = (0 until frames).sumOf { lift(lin((scene(12.0 * it, x, y) and 255) / 255.0)) } / frames
            copies += (gam(m / (1 + m * 2 / 3)) - truth.at(x, y, 1)).pow(2)
            filled += (smooth.at(x, y, 1) - truth.at(x, y, 1)).pow(2)
        }
        val better = kotlin.math.sqrt(copies / filled)
        android.util.Log.i("AuriLongExp", "[TEST] smooth water: $better times closer to a real exposure than separate copies")
        assertTrue("only $better times better", better > 2)
        for (y in 20..185 step 5) for (x in 10..310 step 5) assertEquals("wall $x,$y", (scene(0.0, x, y) and 255) / 255.0, smooth.at(x, y, 1), 2.5 / 255)
    }

    // MARK: - Hand-held

    private fun texture(x: Double, y: Double): Double =
        0.35 + 0.12 * sin(x / 9 + sin(y / 23) * 2) + 0.12 * sin(y / 11 + sin(x / 31) * 2) + (if (sin(x / 40) * sin(y / 37) > .3) .2 else 0.0)

    private fun grey(v: Double) = (v.coerceIn(0.0, 1.0) * 255 + .5).toInt() * 0x10101

    private fun handheldError(mode: LongExposureMode): Double {
        val px = expose(mode, 6, tripod = false) { n, x, y -> grey(texture(x + n * 1.5, y - n * 1.0)) }
        var worst = 0.0
        for (y in 40 until h - 40) for (x in 40 until w - 40) worst += abs(px.at(x, y, 1) - texture(x.toDouble(), y.toDouble()))
        return worst / ((h - 80) * (w - 80)) * 255
    }

    @Test
    fun handheldFramesAreShiftedBack() = handheldError(LongExposureMode.SILKY_WATER).let { assertTrue("$it/255", it < 3) }

    @Test
    fun handheldSkyIsAligned() = handheldError(LongExposureMode.STARRY_SKY).let { assertTrue("$it/255", it < 4) }

    @Test
    fun framesOfAPhoneThatWasMovedAwayAreLeftOut() {
        for (mode in listOf(LongExposureMode.SILKY_WATER, LongExposureMode.STARRY_SKY)) GpuContext.stills.run {
            LongExposureAccumulator(context, w, h, mode).use { acc ->
                fun add(dx: Double) = frame { x, y -> grey(texture(x + dx, y.toDouble())) }.use { acc.addFrame(this, it, false) }
                for (n in 0..3) assertTrue("$mode $n", add(n * 1.0))
                assertFalse("$mode far away", add(170.0))
                assertTrue("$mode back again", add(2.0))
                assertEquals(5, acc.frameCount)
            }
        }
    }

    @Test
    fun driftingStarsDrawTrailsAndSurviveTheDenoiser() {
        val stars = List(20) { (it * 97 % 260 + 20) to (it * 211 % 540 + 30) }
        fun sky(n: Int, x: Int, y: Int): Int {
            val lit = stars.any { (sx, sy) -> hypot(x - sx - n * 2.0, (y - sy).toDouble()) < 1.2 }
            return if (lit) 0xF0F0E8 else 0x0C0E14
        }
        val px = expose(LongExposureMode.STAR_TRAILS, 10) { n, x, y -> sky(n, x, y) }
        for ((x, y) in stars.take(8)) for (d in listOf(0, 9, 18)) assertTrue("trail at ${x + d},$y", px.at(x + d, y, 1) > .7)
        val photo = GpuContext.stills.run {
            val acc = LongExposureAccumulator(context, w, h, LongExposureMode.STAR_TRAILS)
            repeat(10) { n -> frame { x, y -> sky(n, x, y) }.use { acc.addFrame(this, it, true) } }
            acc.finish(this)!!
        }.toBitmap()
        assertEquals(w to h, photo.width to photo.height)
        for ((x, y) in stars.take(8)) assertTrue(photo.getPixel(x + 9, y) and 255 > 120)
        assertTrue(photo.getPixel(5, 5) and 255 < 30)
    }

    /** A tail light 20 px long that moves 40 px in each frame, exposed the whole time: some places see it in two frames. */
    @Test
    fun trailsAreNotCutBetweenFrames() {
        fun lit(n: Int, x: Int): Double {
            // Share of the frame in which the light covers x
            val from = max((x - 20) / 40.0, n.toDouble())
            val to = minOf(x / 40.0, n + 1.0)
            return max(0.0, to - from)
        }
        val px = expose(LongExposureMode.NEON_TRAILS, 8) { n, x, y ->
            val v = if (y in 100..119) 0.01 + 0.8 * lit(n, x) else 0.01
            grey(gam(v))
        }
        val trail = (60..240).map { lin(px.at(it, 110, 1)) }
        assertTrue("from ${trail.min()} to ${trail.max()}", trail.min() > trail.max() * 0.8)
        assertTrue("bright ${trail.average()}", trail.average() > 0.33)
    }

    @Test
    fun noiseIsNotATrail() {
        val r = java.util.Random(3)
        for (mode in listOf(LongExposureMode.NEON_TRAILS, LongExposureMode.LIGHT_PAINTING, LongExposureMode.STAR_TRAILS)) {
            val px = GpuContext.stills.run {
                // Large enough for the noise to be measured
                LongExposureAccumulator(context, 640, 640, mode).use { acc ->
                    repeat(24) {
                        val data = FloatArray(640 * 640 * 4) { i -> if (i % 4 == 3) 1f else gam((0.03 + r.nextGaussian() * 0.012).coerceIn(0.0, 1.0)).toFloat() }
                        uploadFloats(640, 640, data).use { acc.addFrame(this, it, true) }
                    }
                    acc.preview(this, maxEdge = 640)!!.use { downloadFloats(it) }
                }
            }
            val bright = (0 until 640 * 640).count { lin(px[it * 4 + 1].toDouble()) > 0.045 } / (640.0 * 640)
            assertTrue("$mode: $bright of the picture", bright < 0.002)
        }
    }

    @Test
    fun aSharpPhotoGivesDetailOnlyWhereNothingMoved() {
        fun fine(x: Double, y: Double) = 0.10 * sin(x * 1.9) * sin(y * 1.7 + 0.4)
        val merged = GpuContext.stills.run {
            LongExposureAccumulator(context, w, h, LongExposureMode.SILKY_WATER).use { acc ->
                for (n in 0 until 12) frame { x, y ->
                    // Water below, different in every frame; above, a wall whose finest pattern these frames cannot show
                    grey(if (y >= 400) 0.45 + 0.2 * sin(x / 6.0 + n * 2.1 + sin(y / 5.0 + n)) else texture(x.toDouble(), y.toDouble()))
                }.use { acc.addFrame(this, it, true) }
                val data = FloatArray(w * 2 * h * 2 * 4) { i ->
                    val x = (i / 4 % (w * 2) - .5) / 2
                    val y = (i / 4 / (w * 2) - .5) / 2
                    // Darker than the exposure
                    if (i % 4 == 3) 1f else (0.85 * (if (y >= 400) 0.45 + 0.2 * sin(x / 6 + 1 + sin(y / 5)) else texture(x, y) * (1 + fine(x, y)))).coerceIn(0.0, 1.0).toFloat()
                }
                uploadFloats(w * 2, h * 2, data).use { photo ->
                    val place = acc.place(this, photo)
                    assertTrue("the photo was not found", place != null)
                    acc.steady(this)!!.use { steady -> acc.finish(this)!!.use { SharpLayer.apply(this, context, it, photo, place!!, steady) } }
                }
            }
        }.use { it.toBitmap() }
        assertEquals(w * 2 to h * 2, merged.width to merged.height)
        // How much of the photo's finest pattern arrived
        fun share(rows: IntRange): Double {
            var both = 0.0
            var own = 0.0
            for (py in rows) for (px in 80 until 560) {
                val f = fine((px - .5) / 2, (py - .5) / 2)
                both += f * (merged.getPixel(px, py) and 255) / 255.0
                own += f * f * 0.40
            }
            return both / own
        }
        assertTrue("wall ${share(100..700)}", share(100..700) > 0.6)
        // Waves of the one moment of the photo must not appear in the smooth water
        var rough = 0.0
        for (py in 880..1150 step 3) for (px in 80 until 540) rough += abs((merged.getPixel(px, py) and 255) - (merged.getPixel(px + 19, py) and 255))
        assertTrue("water ${rough / (91 * 460)}", rough / (91 * 460) < 12)
    }

    /** Not a limit, but the time to look at when a phone misses frames. */
    @Test
    fun followsEveryFrameOfAShakyHand() {
        val px = expose(LongExposureMode.NEON_TRAILS, 20, tripod = false) { n, x, y ->
            val a = n * 0.0012
            grey(texture(x + n * 0.8 - y * a, y - n * 0.6 + x * a))
        }
        var sum = 0.0
        for (y in 60 until h - 60) for (x in 60 until w - 60) sum += abs(px.at(x, y, 1) - texture(x.toDouble(), y.toDouble()))
        val error = sum / ((h - 120) * (w - 120)) * 255
        assertTrue("$error/255", error < 3)
    }

    @Test
    fun previewIsSmallAndNothingComesFromNothing() {
        GpuContext.stills.run {
            LongExposureAccumulator(context, w, h, LongExposureMode.NEON_TRAILS).use { acc ->
                assertNull(acc.preview(this))
                assertNull(acc.finish(this))
                frame { _, _ -> 0x808080 }.use { acc.addFrame(this, it, true) }
                acc.preview(this, maxEdge = 200)!!.use {
                    assertEquals(w / 3 to h / 3, it.width to it.height)
                    val v = downloadFloats(it)
                    // Rows from both strips
                    for (y in listOf(0, 169, 172, 199)) assertEquals(0x80 / 255f, v[(y * it.width + 50) * 4 + 1], 1.5f / 255)
                }
            }
        }
    }
}
