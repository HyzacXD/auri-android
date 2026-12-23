package com.auri.camera.night

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.ml.npu.LiteRtModel
import com.auri.camera.ml.npu.Npu
import com.auri.camera.ml.npu.NpuNetwork
import com.auri.camera.ml.npu.TfliteGraph
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.FrameAligner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.FloatBuffer
import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class NightAccumulatorInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 640
    private val h = 480
    private var usedBefore = 0L

    @Before
    fun setUp() {
        GpuContext.init(context)
        usedBefore = GpuContext.stills.run { poolInUseBytes }
    }

    @After
    fun tearDown() = assertTrue("GPU images were never closed", GpuContext.stills.run { poolInUseBytes } <= usedBefore)

    private fun hash(x: Int, y: Int, s: Int): Float {
        var n = x * 374761393 + y * 668265263 + s * 1274126177
        n = (n xor (n ushr 13)) * 1274126177
        return ((n xor (n ushr 16)) and 0xFFFF) / 65535f
    }

    private fun smooth(x: Float, y: Float, s: Int): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        val fx = (x - ix).let { it * it * (3 - 2 * it) }
        val fy = (y - iy).let { it * it * (3 - 2 * it) }
        val a = hash(ix, iy, s) * (1 - fx) + hash(ix + 1, iy, s) * fx
        val b = hash(ix, iy + 1, s) * (1 - fx) + hash(ix + 1, iy + 1, s) * fx
        return a * (1 - fy) + b * fy
    }

    /** Linear light of a dim street: shapes, texture and two lamps. */
    private fun scene(x: Float, y: Float): Float {
        val lamp = listOf(200f to 120f, 470f to 200f).any { (lx, ly) -> (x - lx).pow(2) + (y - ly).pow(2) < 100 }
        if (lamp) return 1.2f
        return 0.05f + 0.035f * ((smooth(x / 37, y / 37, 1) - .5f) * 12).coerceIn(-1f, 1f) + 0.02f * smooth(x / 7, y / 7, 2)
    }

    private class Shot(
        val dx: Float = 0f, val dy: Float = 0f, val seed: Long = 1, val gain: Float = 1f, val noise: Float = 1f,
        val linear: Boolean = true, val near: Float = 0f, val change: (Int, Int, Float) -> Float = { _, _, v -> v }
    )

    private fun Gpu.shoot(s: Shot): GpuImage {
        val r = Random(s.seed)
        val data = FloatArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            // An object close to the camera moves further than the room behind it
            val extra = if (x in 60..300 && y in 60..420) s.near else 0f
            val v = s.change(x, y, scene(x + s.dx + extra, y + s.dy)) * s.gain
            for (c in 0..2) {
                val lin = max(0f, v * (1 - 0.08f * c) + r.nextGaussian().toFloat() * s.noise * sqrt(0.0012f * v + 1e-5f))
                data[(y * w + x) * 4 + c] = if (s.linear) lin else {
                    val e = lin.coerceIn(0f, 1f).let { if (it <= .0031308f) 12.92f * it else 1.055f * it.pow(1 / 2.4f) - .055f }
                    (e * 255 + .5f).toInt() / 255f
                }
            }
            data[(y * w + x) * 4 + 3] = 1f
        }
        return uploadFloats(w, h, data, linear = s.linear)
    }

    /** Photo of [shots] and the green channel as 0..255. */
    private fun photo(
        shots: List<Shot>, tripod: Boolean = false, neural: Float = 0f, highlight: Shot? = null, gain: Float = 1f, check: (NightAccumulator) -> Unit = {}
    ): IntArray = GpuContext.stills.run {
        val acc = NightAccumulator(context, w, h, 1600f)
        for (s in shots) shoot(s).use { acc.addFrame(this, it, tripod) }
        highlight?.let { s -> shoot(s).use { acc.mergeHighlightAnchor(this, it, tripod, gain) } }
        val out = acc.finish(this, neural)!!
        check(acc)
        val b = out.toBitmap()
        IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }.map { it shr 8 and 255 }.toIntArray()
    }

    private fun rms(a: IntArray, b: IntArray, x0: Int = 24, y0: Int = 24, x1: Int = w - 24, y1: Int = h - 24): Double {
        var s = 0.0
        for (y in y0 until y1) for (x in x0 until x1) s += (a[y * w + x] - b[y * w + x]).toDouble().pow(2)
        return sqrt(s / ((x1 - x0) * (y1 - y0)))
    }

    /** Overall shift, difference of 8x8 means (blotches) and of single pixels within them (grain). */
    private fun parts(a: IntArray, b: IntArray): String {
        var shift = 0.0
        var blotches = 0.0
        var grain = 0.0
        var n = 0
        for (y0 in 24 until h - 24 step 8) for (x0 in 24 until w - 24 step 8) {
            val d = DoubleArray(64) { i -> ((y0 + i / 8) * w + x0 + i % 8).let { (a[it] - b[it]).toDouble() } }
            val mean = d.average()
            shift += mean
            blotches += mean * mean
            grain += d.sumOf { (it - mean).pow(2) } / 64
            n++
        }
        shift /= n
        return "shift %.1f blotches %.1f grain %.1f".format(shift, sqrt(blotches / n - shift * shift), sqrt(grain / n))
    }

    private val clean by lazy { photo(listOf(Shot(noise = 0f)), tripod = true) }

    @Test
    fun networkReproducesItsReference() {
        val worst = NightNeuralDenoiser.getInstance(context).selfCheck()
        Log.i("AuriNight", "[TEST] self-check $worst")
        assertTrue("$worst", worst < 1e-2f)
    }

    @Test
    fun gpuNetworkReproducesItsReference() {
        val denoiser = NightNeuralDenoiser.getInstance(context)
        for (exact in listOf(false, true)) {
            val worst = GpuContext.stills.run { denoiser.selfCheck(this, exact) }
            Log.i("AuriNight", "[TEST] GPU self-check, exact $exact: $worst")
            assertTrue("$worst", worst < 1e-2f)
        }
    }

    @Test
    fun gpuTilesInBandsEqualTheCpu() {
        val denoiser = NightNeuralDenoiser.getInstance(context)
        val r = Random(3)
        val n = 64
        val input = FloatArray(13 * n * n) { r.nextFloat() }
        val cpu = denoiser.run(input, n)!!
        val net = NightWeights(context.assets.open(NightNeuralDenoiser.MODEL).use { it.readBytes() })
        GpuContext.stills.run {
            NightGpuNetwork(context, this, net, exact = false).use { g ->
                g.run(FloatArray(13 * 256), 16)  // another size before
                for (bands in listOf(1, 3, 32)) {
                    g.bands = bands
                    val got = g.run(input, n)
                    val worst = got.indices.maxOf { kotlin.math.abs(got[it] - cpu[it]) }
                    Log.i("AuriNight", "[TEST] GPU against CPU, $bands bands: $worst")
                    assertTrue("$bands bands: $worst", worst < 1e-2f)
                }
            }
        }
    }

    /** A small photo denoised by a phone whose GPU passed its trial before. */
    private fun denoiseWithTrustedGpu(): Triple<FloatArray, String, GpuTrial> {
        val n = 256 * 256
        val r = Random(5)
        fun plane() = FloatBuffer.wrap(FloatArray(n) { max(0f, 0.1f + 0.7f * (it % 256) / 256 + r.nextGaussian().toFloat() * 0.03f) })
        val source = NightDenoiseCore.Source(plane(), plane(), plane(), FloatBuffer.wrap(FloatArray(n) { 1f }), 256, 256)
        val out = FloatBuffer.allocate(3 * n)
        fun part(i: Int) = (out.duplicate().position(i * n).limit((i + 1) * n) as FloatBuffer).slice()
        val trial = GpuTrial(object : GpuTrial.Store {
            override fun get(): String? = null
            override fun put(value: String) = Unit
        }, "test").apply { decide(GpuTrial.Verdict.FAST, 40f) }
        val denoiser = NightNeuralDenoiser(context) {
            InferenceEngines.init(context)
            InferenceEngines.shared
        }
        denoiser.trial = trial
        assertTrue(GpuContext.stills.run { denoiser.denoise(this, source, NightDenoiseCore.Destination(part(0), part(1), part(2)), 1f) })
        return Triple(out.array(), denoiser.lastRunner, trial)
    }

    @Test
    fun photoOnTheGpuEqualsThePhotoAfterItsDriverFailed() {
        val (gpu, runner, trial) = denoiseWithTrustedGpu()
        assertEquals("gpu", runner)
        assertEquals(GpuTrial.Verdict.FAST, trial.verdict)
        val shader = "night_conv.comp"
        try {
            GpuContext.stills.run { registerShader(shader, "#version 310 es\nthis driver cannot compile it") }
            val (cpu, second, broken) = denoiseWithTrustedGpu()
            assertEquals("gpu, then cpu", second)
            assertEquals("never tried again", GpuTrial.Verdict.REJECTED, broken.verdict)
            val worst = gpu.indices.maxOf { kotlin.math.abs(gpu[it] - cpu[it]) }
            Log.i("AuriNight", "[TEST] GPU photo against CPU photo: $worst")
            assertTrue("$worst", worst < 5e-3f)
        } finally {
            val source = context.assets.open("shaders/$shader").use { it.readBytes().decodeToString() }
            GpuContext.stills.run { registerShader(shader, source) }
        }
    }

    @Test
    fun photoOnTheNpuEqualsThePhotoAfterItFailed() {
        val network = NpuNetwork.NIGHT
        val (expected, runner, _) = denoiseWithTrustedGpu()
        assertEquals("gpu", runner)
        try {
            Npu.simulated = { LiteRtModel.onCpu(it) }
            network.write(context, Npu.file(context, network))
            Npu.trial(context, network).decide(GpuTrial.Verdict.FAST, 30f)
            val (onNpu, first, gpu) = denoiseWithTrustedGpu()
            assertEquals("npu", first)
            assertEquals(GpuTrial.Verdict.FAST, gpu.verdict)
            assertEquals(GpuTrial.Verdict.FAST, Npu.trial(context, network).verdict)
            assertTrue(onNpu.indices.maxOf { abs(onNpu[it] - expected[it]) } < 0.02f)

            // Much slower than the GPU: leave it alone
            Npu.trial(context, network).decide(GpuTrial.Verdict.FAST, 9000f)
            assertEquals("gpu", denoiseWithTrustedGpu().second)

            // A driver that returns zeros: the photo must come out right all the same
            Npu.trial(context, network).decide(GpuTrial.Verdict.FAST, 30f)
            val g = TfliteGraph()
            val x = g.input(1, 256, 256, 13)
            g.write(Npu.file(context, network), x, g.conv(x, g.const(12, 1, 1, 13) { }, g.const(12) { }))
            val (saved, both, still) = denoiseWithTrustedGpu()
            assertEquals("npu, then gpu", both)
            assertEquals("the GPU is not to blame", GpuTrial.Verdict.FAST, still.verdict)
            assertEquals(GpuTrial.Verdict.REJECTED, Npu.trial(context, network).verdict)
            assertTrue(saved.indices.maxOf { abs(saved[it] - expected[it]) } < 1e-4f)
            assertEquals("gpu", denoiseWithTrustedGpu().second)
        } finally {
            Npu.simulated = null
            File(context.noBackupFilesDir, "npu").deleteRecursively()
        }
    }

    @Test
    fun handheldBurstGetsCleanerAndStaysSharp() {
        val shots = List(6) { Shot(dx = it * 1.7f, dy = it * -1.3f, seed = it + 1L) }
        val single = rms(photo(shots.take(1)), clean)
        val merged = rms(photo(shots) { assertEquals("rejected ${it.rejectedCount}", 6, it.frameCount) }, clean)
        Log.i("AuriNight", "[TEST] single $single merged $merged")
        assertTrue("single $single merged $merged", merged < single * 0.75)
    }

    @Test
    fun veryDarkHandheldBurstKeepsItsFrames() {
        // Too dark for feature points, and moved as far as a hand moves: 5 % of the picture
        val shots = List(6) { Shot(dx = it * 6.4f, dy = it * -4.3f, seed = it + 1L, gain = 0.35f, noise = 2.5f) }
        // The check for whole frames takes noise for a bad fit, even though nothing moved
        GpuContext.stills.run {
            shoot(shots[0]).use { a ->
                shoot(Shot(seed = 9, gain = 0.35f, noise = 2.5f)).use { b ->
                    val ev = FrameAligner.proxyEv(this, a)
                    assertEquals(null, FrameAligner.solve(this, AlignFrame(a, ev), AlignFrame(b, ev), 1600f, maxAcceptedMad = 18f))
                }
            }
        }
        val clean = photo(listOf(Shot(noise = 0f, gain = 0.35f)), tripod = true)
        // Noise cut off at black brightens every noisy photo; only a photo of equally noisy frames shows what is left to clean
        val truth = photo(List(20) { Shot(seed = 100L + it, gain = 0.35f, noise = 2.5f) }, tripod = true, neural = 0.85f)
        val one = photo(shots.take(1), neural = 0.85f)
        val single = rms(one, truth)
        val many = photo(shots, neural = 0.85f) {
            Log.i("AuriNight", "[TEST] very dark: ${it.frameCount} frames, ${it.effectiveFrames} effective")
            assertEquals(6, it.frameCount)
            assertTrue("${it.effectiveFrames}", it.effectiveFrames > 4.5f)
        }
        val merged = rms(many, truth)
        for ((name, p) in listOf("single" to one, "merged" to many, "20 frames" to truth)) {
            Log.i("AuriNight", "[TEST] very dark, $name: against clean ${parts(p, clean)}, against 20 frames ${parts(p, truth)}")
        }
        Log.i("AuriNight", "[TEST] very dark: single $single merged $merged")
        assertTrue("single $single merged $merged", merged < single * 0.8)
    }

    @Test
    fun nearObjectIsLinedUpOnItsOwn() {
        val shots = List(6) { Shot(dx = it * 0.8f, seed = it + 1L, near = if (it % 2 == 0) it * 1.5f else it * -1.5f) }
        val out = photo(shots) { assertTrue("${it.effectiveFrames}", it.effectiveFrames > 4.8f) }
        val single = photo(shots.take(1))
        val object_ = rms(out, clean, 90, 90, 270, 390)
        assertTrue("$object_", object_ < rms(single, clean, 90, 90, 270, 390) * 0.8)
    }

    @Test
    fun srgbFramesMergeLikeLinearOnes() {
        val out = photo(List(4) { Shot(dx = it * 1.2f, seed = it + 1L, linear = false) }) { assertEquals(4, it.frameCount) }
        val e = rms(out, clean)
        assertTrue("$e", e < 8)
    }

    @Test
    fun peopleWalkingThroughLeaveNoGhost() {
        // Not in the anchor, in a new place in each of the others
        val shots = List(5) { i ->
            Shot(seed = i + 1L) { x, y, v -> if (i > 0 && x in 60 + i * 40..90 + i * 40 && y in 260..400) 0.35f else v }
        }
        val still = photo(List(5) { Shot(seed = it + 1L) }, tripod = true)
        val e = rms(photo(shots, tripod = true), still, 60, 260, 290, 400)
        assertTrue("$e", e < 5)
    }

    @Test
    fun flickerIsEvenedOut() {
        val shots = List(4) { i -> Shot(seed = i + 1L, noise = 0.3f) { _, y, v -> if (i > 0) v * (if (y / 256 % 2 == 0) 1.12f else 0.9f) else v } }
        val e = rms(photo(shots, tripod = true), photo(List(4) { Shot(seed = it + 1L, noise = 0.3f) }, tripod = true))
        assertTrue("$e", e < 3)
    }

    @Test
    fun blurredAndForeignFramesAreRefused() {
        GpuContext.stills.run {
            NightAccumulator(context, w, h, 1600f).use { acc ->
                shoot(Shot()).use { assertTrue(acc.addFrame(this, it, false)) }
                shoot(Shot(seed = 2)).use { assertTrue(acc.addFrame(this, it, false)) }
                shoot(Shot(dx = 4000f, dy = 900f)).use { assertFalse("another scene", acc.addFrame(this, it, false)) }
                shoot(Shot { _, _, _ -> 0.05f }).use { assertFalse("blurred", acc.addFrame(this, it, true)) }
                assertEquals(2, acc.frameCount)
                assertEquals(2, acc.rejectedCount)
            }
        }
    }

    @Test
    fun highlightFrameBringsLampDetailBack() {
        val lamp = { x: Int, _: Int, v: Float -> if (v > 1f && x < 200) 0.5f else v }
        val plain = photo(List(2) { Shot(seed = it + 1L) }, tripod = true)
        val out = photo(List(2) { Shot(seed = it + 1L) }, tripod = true, highlight = Shot(linear = false, noise = 0f, change = lamp))
        fun spread(p: IntArray): Int {
            val v = (114..126).flatMap { y -> (194..206).map { x -> p[y * w + x] } }
            return v.max() - v.min()
        }
        assertTrue("${spread(plain)} -> ${spread(out)}", spread(out) > spread(plain) + 10)
        // Everything else stays
        assertTrue(rms(plain, out, 24, 260, w - 24, h - 24) < 0.5)
    }

    @Test
    fun linearHighlightFrameIsMatchedToTheStack() {
        // Two lamps: a filament of 4 in a globe of 1.6. The stack burns out at 1
        fun light(x: Int, y: Int, v: Float) = if (v <= 1f) v else if (listOf(200 to 120, 470 to 200).any { (a, b) -> abs(x - a) < 4 && abs(y - b) < 4 }) 4f else 1.6f
        val shots = List(3) { Shot(dx = it * 1.5f, seed = it + 1L) { x, y, v -> light(x + (it * 1.5f).toInt(), y, v).coerceAtMost(1f) } }
        val short = Shot(dx = 3f, seed = 9, gain = 0.25f) { x, y, v -> light(x + 3, y, v) }
        // A trace of AI denoise, as the classic denoiser smooths what lies inside lamps
        val plain = photo(shots, neural = 0.011f)
        val out = photo(shots, neural = 0.011f, highlight = short, gain = 4f)
        fun at(p: IntArray, x: Int, y: Int) = (-1..1).flatMap { j -> (-1..1).map { i -> p[(y + j) * w + x + i] } }.average()
        for ((x, y) in listOf(200 to 120, 470 to 200)) {
            Log.i("AuriNight", "[TEST] lamp at $x: plain ${at(plain, x, y)} ${at(plain, x + 7, y)}, with short frame ${at(out, x, y)} ${at(out, x + 7, y)}")
            assertTrue("filament and globe differ", at(out, x, y) > at(out, x + 7, y) + 4)
            assertTrue("no grey lamp", at(out, x + 7, y) > 215)
        }
        assertTrue("the street stays", rms(plain, out, 24, 260, w - 24, h - 24) < 0.5)
    }

    @Test
    fun aiDenoiseBeatsTheClassicOne() {
        val shots = List(3) { Shot(seed = it + 1L, noise = 2f) }
        // The truth must not have gone through the smoothing of either: a trace of AI amount skips the classic passes
        val truth = photo(listOf(Shot(noise = 0f)), tripod = true, neural = 0.011f) { assertTrue(it.usedNeuralDenoise) }
        val classic = rms(photo(shots, tripod = true) { assertFalse(it.usedNeuralDenoise) }, truth)
        val t = System.nanoTime()
        val neural = rms(photo(shots, tripod = true, neural = 1f) { assertTrue(it.usedNeuralDenoise) }, truth)
        Log.i("AuriNight", "[TEST] classic $classic neural $neural, ${(System.nanoTime() - t) / 1_000_000} ms")
        assertTrue("classic $classic neural $neural", neural < classic)
    }

    @Test
    fun largerCanvasThanTheFrames() {
        GpuContext.stills.run {
            val acc = NightAccumulator(context, w * 3 / 2, h * 3 / 2, 1600f)
            repeat(2) { i -> shoot(Shot(seed = i + 1L)).use { acc.addFrame(this, it, true) } }
            val b = acc.finish(this)!!.toBitmap()
            assertEquals(w * 3 / 2, b.width)
            for (p in listOf(0 to 0, b.width - 1 to b.height - 1)) assertTrue("black border", b.getPixel(p.first, p.second) and 0xFF00 > 0x800)
        }
    }
}
