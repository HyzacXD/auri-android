package com.auri.camera.raw

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.GpuContext
import com.auri.camera.multiframe.MergedPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** RAW Ultra Pixel on a burst whose true picture is known. */
@RunWith(AndroidJUnit4::class)
class RawSuperResInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 512
    private val h = 384
    private val noise = floatArrayOf(1e-4f, 1e-7f)
    private val wb = floatArrayOf(2f, 1f, 1f, 1.8f)

    @Before
    fun setUp() = GpuContext.init(context)

    /** Light at a place given in pixels of the first frame. */
    private fun scene(x: Double, y: Double, moved: Double, out: DoubleArray) {
        val r: Double
        val g: Double
        val b: Double
        if (x > 300 + moved && x < 380 + moved && y in 250.0..330.0) {
            // A thing that moves by itself
            val on = ((x - moved).toInt() / 8 + y.toInt() / 8) % 2 == 0
            r = if (on) .6 else .1; g = if (on) .15 else .3; b = .1
        } else if (x in 20.0..220.0 && y in 20.0..180.0) {
            // Red and blue cloth, 2.4 pixels per thread: colours a single frame cannot tell apart
            val v = .5 + .5 * sin(x * 2 * Math.PI / 4.8) * sin(y * 2 * Math.PI / 4.8)
            r = .5 * v + .06; g = .10 + .04 * v; b = .5 * (1 - v) + .06
        } else if (x in 260.0..490.0 && y in 20.0..200.0) {
            val d = (x - 375) * (x - 375) + (y - 110) * (y - 110)
            val v = .28 + .22 * cos(d * .0075)
            r = v; g = v * .9; b = v * .75
        } else if (x > 425 && y in 230.0..345.0) {
            r = .012; g = .012; b = .012
        } else if (y > 350) {
            r = .35; g = .35; b = .35
        } else {
            val v = .22 + .1 * sin(x * .11 + 2 * sin(y * .07)) + .06 * sin(x * .43 - y * .31)
            r = v * .8; g = v; b = v * .6
        }
        out[0] += r; out[1] += g; out[2] += b
    }

    private class Pose(val turn: Double, val x: Double, val y: Double, val moved: Double)

    private fun meta(cfa: CfaPattern) = RawMeta(
        cfa = cfa, blackLevel = floatArrayOf(64f, 64f, 64f, 64f), whiteLevel = 4095f, wbGains = wb,
        colorCorrectionTransform = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
        noiseProfile = FloatArray(8) { noise[it and 1] }, iso = 100f
    )

    private fun shoot(p: Pose, seed: Long, cfa: CfaPattern): RawFrame {
        val random = Random(seed)
        val c = DoubleArray(3)
        return RawReferenceCpu.packSyntheticFrame(w, h, cfa, RawFormat.RAW16, meta(cfa)) { x, y, ch, _ ->
            c.fill(0.0)
            for (j in 0..3) for (i in 0..3) {
                val u = x + (i + .5) / 4 - .5 - w / 2
                val v = y + (j + .5) / 4 - .5 - h / 2
                scene(cos(p.turn) * u - sin(p.turn) * v + w / 2 + p.x, sin(p.turn) * u + cos(p.turn) * v + h / 2 + p.y, p.moved, c)
            }
            val light = c[(ch + 1) / 2] / 16 / wb[ch]
            (light + random.nextGaussian() * sqrt(noise[0] * light + noise[1])).toFloat().coerceIn(0f, 1f)
        }
    }

    private fun burst(cfa: CfaPattern = CfaPattern.BGGR, moving: Double = 0.0): List<RawFrame> {
        val r = Random(7)
        fun u(range: Double) = (r.nextDouble() * 2 - 1) * range
        return List(6) { shoot(if (it == 0) Pose(0.0, 0.0, 0.0, 0.0) else Pose(u(.0015), u(4.0), u(4.0), moving * it), 50L + it, cfa) }
    }

    private fun truth(): IntArray {
        val c = DoubleArray(3)
        return IntArray(w * h * 4) {
            c.fill(0.0)
            for (j in 0..1) for (i in 0..1) scene((it % (2 * w) + (i + .5) / 2) / 2 - .5, (it / (2 * w) + (j + .5) / 2) / 2 - .5, 0.0, c)
            var p = 255
            for (k in 0..2) p = (p shl 8) or (gamma(c[k] / 4) * 255 + .5).toInt()
            p
        }
    }

    private fun gamma(v: Double) = if (v <= .0031308) v * 12.92 else 1.055 * Math.pow(v, 1 / 2.4) - .055

    private fun merge(frames: List<RawFrame>, orientation: Int = 1, style: RawDevelopmentStyle = RawDevelopmentStyle.PROCESS_ZERO, rows: Int = 512): MergedPhoto =
        GpuContext.stills.run { RawSuperRes.merge2x(this, frames, style, orientation, context.cacheDir, rows) }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    private fun pixels(m: MergedPhoto) = m.use { pixels(it.image.toBitmap()) }

    /** dB over a rectangle in pixels of the frames. */
    private fun psnr(a: IntArray, b: IntArray, r: IntArray): Double {
        var e = 0.0
        var n = 0
        for (y in r[1] * 2 until r[3] * 2) for (x in r[0] * 2 until r[2] * 2) for (s in intArrayOf(0, 8, 16)) {
            val d = (a[y * w * 2 + x] shr s and 255) - (b[y * w * 2 + x] shr s and 255)
            e += d * d
            n++
        }
        return 10 * log10(255.0 * 255.0 / max(e / n, 1e-9))
    }

    /** Noise in levels, for a plain area: the tone curve moves its brightness, which would hide the noise in [psnr]. */
    private fun noise(a: IntArray, r: IntArray): Double {
        var total = 0.0
        for (s in intArrayOf(0, 8, 16)) {
            val v = ArrayList<Int>()
            for (y in r[1] * 2 until r[3] * 2) for (x in r[0] * 2 until r[2] * 2) v += a[y * w * 2 + x] shr s and 255
            val mean = v.average()
            total += v.sumOf { (it - mean) * (it - mean) } / v.size
        }
        return sqrt(total / 3)
    }

    private val flat = intArrayOf(20, 356, 490, 378)
    private val black = intArrayOf(435, 240, 500, 335)
    private val areas = mapOf(
        "cloth" to intArrayOf(24, 24, 216, 176), "rings" to intArrayOf(264, 24, 486, 196),
        "leaves" to intArrayOf(20, 210, 280, 340)
    )
    private val mover = intArrayOf(290, 240, 420, 338)

    @Test
    fun recoversDetailAndColourForEveryPattern() {
        val truth = truth()
        for (cfa in CfaPattern.entries) {
            val frames = burst(cfa)
            val all = merge(frames)
            assertEquals("$cfa: frames merged", 6, all.alignedCount)
            val merged = pixels(all)
            val one = pixels(merge(frames.take(1)))
            for ((name, r) in areas) {
                val a = psnr(merged, truth, r)
                val b = psnr(one, truth, r)
                Log.i(TAG, "[TEST] $cfa $name merged %.1f dB, one frame %.1f dB".format(a, b))
                assertTrue("$cfa $name: $a against $b", a > b + (if (name == "cloth") 3.0 else 1.0))
            }
            val a = noise(merged, flat)
            val b = noise(one, flat)
            Log.i(TAG, "[TEST] $cfa noise merged %.2f, one frame %.2f".format(a, b))
            assertTrue("$cfa noise: $a against $b", a < b * .75)
        }
    }

    /** HQ RAW: merging measured colours against merging first and guessing colours afterwards. */
    @Test
    fun normalSizeIsClearerThanDemosaicing() {
        val large = truth()
        val truth = IntArray(w * h) { i ->
            var p = 0
            for (s in intArrayOf(0, 8, 16)) {
                val at = (i / w * 2) * w * 2 + i % w * 2
                p = p or ((listOf(at, at + 1, at + 2 * w, at + 2 * w + 1).sumOf { large[it] shr s and 255 } + 2) / 4 shl s)
            }
            p
        }
        fun psnr(a: IntArray, r: IntArray): Double {
            var e = 0.0
            for (y in r[1] until r[3]) for (x in r[0] until r[2]) for (s in intArrayOf(0, 8, 16)) {
                val d = (a[y * w + x] shr s and 255) - (truth[y * w + x] shr s and 255)
                e += d * d
            }
            return 10 * log10(255.0 * 255.0 / max(e / (3.0 * (r[3] - r[1]) * (r[2] - r[0])), 1e-9))
        }
        for (moving in listOf(0.0, 6.0)) {
            val frames = burst(moving = moving)
            val style = RawDevelopmentStyle.PROCESS_ZERO
            val new = GpuContext.stills.run { RawSuperRes.develop(this, frames, style).use { pixels(download(it)) } }
            val seams = GpuContext.stills.run { RawSuperRes.develop(this, frames, style, stripRows = 128).use { pixels(download(it)) } }
            val old = GpuContext.stills.run { RawDeveloper.developBurst(this, frames, style, preferredRefIndex = 0, printTiming = false).use { pixels(download(it.image)) } }
            for ((name, r) in areas + ("mover" to mover)) {
                val a = psnr(new, r)
                val b = psnr(old, r)
                Log.i(TAG, "[TEST] normal size, moving $moving, $name: new %.1f dB, old %.1f dB".format(a, b))
                assertTrue("$name: $a against $b", a > b - 1)
            }
            var seam = 0
            for (i in new.indices) for (s in intArrayOf(0, 8, 16)) seam = max(seam, abs((new[i] shr s and 255) - (seams[i] shr s and 255)))
            assertTrue("strips differ by $seam", seam <= 2)
        }
    }

    @Test
    fun movingThingsAreAsCleanAsInOneFrame() {
        val truth = truth()
        val frames = burst(moving = 6.0)
        val a = psnr(pixels(merge(frames)), truth, mover)
        val b = psnr(pixels(merge(frames.take(1))), truth, mover)
        Log.i(TAG, "[TEST] moving thing: merged %.1f dB, one frame %.1f dB".format(a, b))
        assertTrue("$a against $b", a > b - 1)
    }

    @Test
    fun turnsAndStripsMakeNoDifference() {
        val frames = burst().take(3)
        val upright = pixels(merge(frames))
        val strips = pixels(merge(frames, rows = 256))
        var seam = 0
        for (i in upright.indices) for (s in intArrayOf(0, 8, 16)) seam = max(seam, abs((upright[i] shr s and 255) - (strips[i] shr s and 255)))
        assertTrue("strips differ by $seam", seam <= 2)
        for (o in 2..8) merge(frames, o).use { m ->
            val lab = m.lab
            val turned = GpuContext.stills.run {
                val source = Bitmap.createBitmap(upright, w * 2, h * 2, Bitmap.Config.ARGB_8888)
                upload(source).use { RawDeveloper.applyOrientationShader(this, it, o).use { t -> download(t) } }
            }
            assertEquals("$o", turned.width to turned.height, m.width to m.height)
            for ((what, b) in listOf("photo" to m.image.toBitmap(), "Lab copy" to lab)) {
                val x = pixels(turned)
                val y = pixels(b)
                var worst = 0
                for (i in x.indices) for (s in intArrayOf(0, 8, 16)) worst = max(worst, abs((x[i] shr s and 255) - (y[i] shr s and 255)))
                assertTrue("orientation $o, $what: differs by $worst", worst <= 1)
            }
        }
    }

    /** The look lifts shadows and their noise with them. */
    @Test
    fun blackThingsStayClean() {
        val frames = burst()
        val large = noise(pixels(merge(frames, style = RawDevelopmentStyle.RAW_HDR)), black)
        val small = GpuContext.stills.run {
            RawDeveloper.developBurst(this, frames, RawDevelopmentStyle.RAW_HDR, preferredRefIndex = 0, printTiming = false).use { download(it.image) }
        }
        // Every pixel twice in both directions, for the same way of measuring
        val same = noise(pixels(Bitmap.createScaledBitmap(small, w * 2, h * 2, false)), black)
        Log.i(TAG, "[TEST] noise in black: %.2f, HQ RAW %.2f".format(large, same))
        assertTrue("$large against $same", large < same * .75)
    }

    /** The look must be the one of HQ RAW, only larger. */
    @Test
    fun looksLikeHqRaw() {
        val frames = burst()
        for (style in listOf(RawDevelopmentStyle.RAW_HDR, RawDevelopmentStyle.NATIVE_LIGHT)) {
            val large = merge(frames, style = style).use { m ->
                GpuContext.stills.run { m.image.rows(this, 0, h * 2).use { CiOps.reduceBlocks(this, it, 32, pad = 0).use { s -> downloadFloats(s) } } }
            }
            val small = GpuContext.stills.run {
                RawDeveloper.developBurst(this, frames, style, preferredRefIndex = 0, printTiming = false).use {
                    CiOps.reduceBlocks(this, it.image, 16, pad = 0).use { s -> downloadFloats(s) }
                }
            }
            assertEquals(small.size, large.size)
            var sum = 0.0
            for (i in small.indices) sum += abs(small[i].coerceIn(0f, 1f) - large[i])
            val mean = sum / (small.size * .75) * 255
            Log.i(TAG, "[TEST] $style: brightness and colour differ by %.2f of 255 on average".format(mean))
            assertTrue("$style: $mean", mean < 6)
        }
    }

    private companion object {
        const val TAG = "RawSuperResTest"
    }
}
