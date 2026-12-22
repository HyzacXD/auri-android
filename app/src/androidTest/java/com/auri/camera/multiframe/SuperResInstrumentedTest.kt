package com.auri.camera.multiframe

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/** `scripts/superres/harness.cpp`: a synthetic burst whose true high-resolution picture is known. */
@RunWith(AndroidJUnit4::class)
class SuperResInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 320
    private val h = 240

    @Before
    fun setUp() = GpuContext.init(context)

    private fun lin(v: Double) = if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
    private fun gam(v: Double) = if (v <= .0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - .055

    /** Zone plate, slanted bars, fine lines, a flat patch and a moving disc, in linear light. */
    private fun scene(x: Double, y: Double, shift: Double, out: DoubleArray) {
        var v = .22
        if (x < 150 && y < 150) v = .30 + .22 * cos(((x - 20) * (x - 20) + (y - 20) * (y - 20)) * .0085)
        else if (x >= 160 && y < 110) v = if ((x * .966 + y * .259) % 7 < 3.5) .08 else .55
        else if (x >= 160 && y < 150) v = if ((x + .13 * y) % 2.6 < 1.3) .12 else .42
        val dx = x - (80 + shift)
        val dy = y - 195
        if (dx * dx + dy * dy < 24 * 24) {
            out[0] += .62
            out[1] += if ((x - shift) % 6 < 3) .10 else .3
            out[2] += .08
        } else {
            out[0] += v
            out[1] += v * .92
            out[2] += v * .8
        }
    }

    private class Pose(val a: Double, val tx: Double, val ty: Double, val gain: Double, val move: Double)

    private fun Pose.toScene() = SRMatrix(
        doubleArrayOf(
            cos(a), -sin(a), w / 2.0 + tx - cos(a) * w / 2 + sin(a) * h / 2,
            sin(a), cos(a), h / 2.0 + ty - sin(a) * w / 2 - cos(a) * h / 2, 0.0, 0.0, 1.0
        )
    )

    /** Mean light over a square pixel. */
    private fun area(m: SRMatrix, move: Double, x: Double, y: Double, size: Double): DoubleArray {
        val c = DoubleArray(3)
        for (j in 0 until 6) for (i in 0 until 6) {
            val u = x + ((i + .5) / 6 - .5) * size
            val v = y + ((j + .5) / 6 - .5) * size
            scene(m.x(u, v), m.y(u, v), move, c)
        }
        for (k in 0..2) c[k] /= 36.0
        return c
    }

    private fun pack(c: DoubleArray): Int {
        var p = 255
        for (k in 0..2) p = (p shl 8) or (c[k].coerceIn(0.0, 1.0) * 255 + .5).toInt()
        return p
    }

    private fun shoot(p: Pose, noise: Double, seed: Long): MappedImage {
        val r = Random(seed)
        val m = p.toScene()
        val px = IntArray(w * h) {
            val c = area(m, p.move, (it % w).toDouble(), (it / w).toDouble(), 1.0)
            pack(DoubleArray(3) { k -> gam(c[k] * p.gain) + r.nextGaussian() * noise })
        }
        return MappedImage.from(context.cacheDir, Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
    }

    private fun burst(move: Double, gain: Double): Pair<BurstFrame, List<BurstMerger.AlignedFrame>> {
        val r = Random(5)
        fun u(range: Double) = (r.nextDouble() * 2 - 1) * range
        val anchor = shoot(Pose(0.0, 0.0, 0.0, 1.0, 0.0), .008, 100)
        return anchor to (1..5).map { k ->
            val p = Pose(u(.006), u(3.0), u(3.0), gain, move * k)
            BurstMerger.AlignedFrame(shoot(p, .008, 100L + k), p.toScene().inverse!!, (1 / gain).toFloat(), 1f)
        }
    }

    private fun merge(b: Pair<BurstFrame, List<BurstMerger.AlignedFrame>>, rows: Int = 256): IntArray {
        val out = GpuContext.stills.run { SuperResEngine.merge2x(this, b.first, b.second, 100f, context.cacheDir, rows) }
        val bmp = out.image.toBitmap()
        return IntArray(w * h * 4).also { bmp.getPixels(it, 0, w * 2, 0, 0, w * 2, h * 2) }
    }

    /** Over a rectangle in anchor pixels. */
    private fun psnr(a: IntArray, b: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var e = 0.0
        var n = 0
        for (y in y0 * 2 until y1 * 2) for (x in x0 * 2 until x1 * 2) for (s in intArrayOf(0, 8, 16)) {
            val d = ((a[y * w * 2 + x] shr s) and 255) - ((b[y * w * 2 + x] shr s) and 255)
            e += d * d
            n++
        }
        return 10 * log10(255.0 * 255.0 / max(e / n, 1e-9))
    }

    @Test
    fun recoversDetailWithoutSeamsOrGhosts() {
        val identity = SRMatrix.IDENTITY
        val truth = IntArray(w * h * 4) {
            val c = area(identity, 0.0, (it % (w * 2) + .5) / 2 - .5, (it / (w * 2) + .5) / 2 - .5, .5)
            pack(DoubleArray(3) { k -> gam(c[k]) })
        }
        val still = burst(0.0, 1.0)
        val sr = merge(still)
        val cubic = merge(still.first to emptyList())
        val log = StringBuilder()
        fun check(ok: Boolean, what: String, a: Double, b: Double) {
            log.append("${if (ok) "ok  " else "FAIL"} $what %.2f vs %.2f\n".format(a, b))
        }
        for ((name, r) in listOf(
            "zone plate" to intArrayOf(6, 6, 144, 144), "slanted bars" to intArrayOf(166, 6, 312, 104),
            "fine lines" to intArrayOf(166, 114, 312, 146), "flat" to intArrayOf(200, 170, 312, 232)
        )) {
            val a = psnr(sr, truth, r[0], r[1], r[2], r[3])
            val b = psnr(cubic, truth, r[0], r[1], r[2], r[3])
            check(a > b + (if (name == "flat") 2.0 else .5), name, a, b)
        }
        val strips = merge(still, 62)
        var seam = 0
        for (i in sr.indices) for (s in intArrayOf(0, 8, 16)) seam = max(seam, abs((sr[i] shr s and 255) - (strips[i] shr s and 255)))
        check(seam <= 1, "strips leave no seams", seam.toDouble(), 1.0)
        val dim = psnr(merge(burst(0.0, .9)), sr, 6, 6, 312, 232)
        check(dim > 34, "darker frames are matched, not mixed in", dim, 34.0)
        val moving = merge(burst(5.0, 1.0))
        val m = psnr(moving, truth, 50, 165, 150, 225)
        val c = psnr(cubic, truth, 50, 165, 150, 225)
        check(m > c - .7, "a moving disc is as clean as the anchor alone", m, c)
        android.util.Log.i("SuperResTest", "\n$log")
        assertTrue("\n$log", !log.contains("FAIL"))
    }
}
