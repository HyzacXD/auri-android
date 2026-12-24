package com.auri.camera.detail

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.GpuContext
import com.auri.camera.multiframe.MappedImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10

@RunWith(AndroidJUnit4::class)
class DetailInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 640
    private val h = 700

    @Before
    fun setUp() = GpuContext.init(context)

    /** Overlapping boxes and strokes of all sizes, drawn eight times finer and then averaged as a sensor does. */
    private val sharp: FloatArray by lazy {
        val r = Random(5)
        val v = FloatArray(w * h) { 0.45f }
        repeat(900) {
            val x0 = r.nextDouble() * w; val y0 = r.nextDouble() * h
            val a = 2 + r.nextDouble() * r.nextDouble() * 90; val b = 2 + r.nextDouble() * r.nextDouble() * 90
            val c = r.nextFloat()
            for (y in y0.toInt()..(y0 + b).toInt().coerceAtMost(h - 1)) for (x in x0.toInt()..(x0 + a).toInt().coerceAtMost(w - 1)) {
                val cover = (minOf(x + 1.0, x0 + a) - maxOf(x.toDouble(), x0)).coerceAtLeast(0.0) * (minOf(y + 1.0, y0 + b) - maxOf(y.toDouble(), y0)).coerceAtLeast(0.0)
                v[y * w + x] += ((c - v[y * w + x]) * cover).toFloat()
            }
        }
        v
    }

    private fun soften(v: FloatArray, sx: Double, sy: Double): FloatArray {
        fun pass(v: FloatArray, s: Double, step: Int, n: Int, at: (Int) -> Int): FloatArray {
            val k = DoubleArray(13) { exp(-(it - 6.0) * (it - 6.0) / (2 * s * s)) }
            val sum = k.sum()
            return FloatArray(v.size) { i -> var t = 0.0; for (j in -6..6) { val p = (at(i) + j).coerceIn(0, n - 1); t += k[j + 6] * v[i + (p - at(i)) * step] }; (t / sum).toFloat() }
        }
        return pass(pass(v, sx, 1, w) { it % w }, sy, w, h) { it / w }
    }

    private fun rgba(v: FloatArray) = FloatArray(v.size * 4) { if (it % 4 == 3) 1f else v[it / 4] }
    private fun psnr(a: FloatArray, b: FloatArray): Double {
        var e = 0.0
        for (i in a.indices) e += (a[i] - b[i]).toDouble() * (a[i] - b[i])
        return -10 * log10(e / a.size)
    }

    @Test
    fun undoesTheSoftnessItFinds() {
        for ((sx, sy, noise) in listOf(Triple(0.8, 0.8, 0.0), Triple(1.1, 0.6, 0.004), Triple(0.5, 0.5, 0.01), Triple(0.3, 0.3, 0.0))) {
            val r = Random(9)
            val soft = soften(sharp, sx, sy).let { s -> FloatArray(s.size) { (s[it] + r.nextGaussian() * noise).toFloat() } }
            GpuContext.stills.run {
                uploadFloats(w, h, rgba(soft)).use { image ->
                    val blur = Deblur.measure(this, w, h, 1.2f) { y, n -> CiOps.crop(this, image, 0, y, w, n) }
                    val before = psnr(soft, sharp)
                    val v = if (blur == null) soft else Deblur.apply(this, image, blur).use { downloadFloats(it) }.let { d -> FloatArray(w * h) { d[it * 4] } }
                    val after = psnr(v, sharp)
                    Log.i("DetailTest", "[TEST] softened $sx x $sy, noise $noise: found ${Deblur.describe(blur)}, %.1f -> %.1f dB".format(before, after))
                    assertTrue("$sx $sy: $before -> $after", after > before - 0.3)
                    if (sx > 0.7) {
                        assertNotNull(blur)
                        assertTrue("$before -> $after", after > before + 1)
                    }
                }
            }
        }
    }

    @Test
    fun picturesOutsideTheGpuTurnOutTheSame() {
        val look = LocalTone.Look(0.78f, 0.7f, 0.03f) { it * it }
        GpuContext.stills.run {
            uploadFloats(w, h, rgba(sharp), Fmt.RGBA16F).use { image ->
                val whole = LocalTone.apply(this, image) { look }.use { downloadFloats(it) }
                MappedImage.from(context.cacheDir, download(image)).use { m ->
                    LocalTone.apply(this, m) { look }
                    val parts = m.slice(0, h)
                    for (i in 0 until w * h step 7) assertEquals("$i", whole[i * 4] * 255, (parts.get(i * 4).toInt() and 255).toFloat(), 6f)
                }
            }
        }
    }

    @Test
    fun ditheringKeepsTheMean() = GpuContext.stills.run {
        val v = FloatArray(256 * 64 * 4) { if (it % 4 == 3) 1f else if (it / 4 % 256 < 128) 100.3f / 255 else 100f / 255 }
        uploadFloats(256, 64, v).use { a ->
            val p = CiOps.dither(this, a).use { downloadFloats(it) }
            var sum = 0.0
            for (y in 0 until 64) for (x in 0 until 256) {
                val c = p[(y * 256 + x) * 4] * 255
                if (x < 128) sum += c else assertEquals(100f, c, 0.01f)
            }
            assertTrue("${sum / 8192}", abs(sum / 8192 - 100.3) < 0.05)
        }
    }
}
