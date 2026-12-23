package com.auri.camera.multiframe

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.RenderParams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

@RunWith(AndroidJUnit4::class)
class BurstMergerInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val merger = BurstMerger(context.cacheDir)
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

    // MARK: - Synthetic hand-held pictures

    private fun hash(x: Int, y: Int, s: Int): Double {
        var n = x * 374761393 + y * 668265263 + s * 1274126177
        n = (n xor (n ushr 13)) * 1274126177
        return ((n xor (n ushr 16)) and 0xFFFF) / 65535.0
    }

    private fun smooth(x: Double, y: Double, s: Int): Double {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        val fx = (x - ix).let { it * it * (3 - 2 * it) }
        val fy = (y - iy).let { it * it * (3 - 2 * it) }
        val a = hash(ix, iy, s) * (1 - fx) + hash(ix + 1, iy, s) * fx
        val b = hash(ix, iy + 1, s) * (1 - fx) + hash(ix + 1, iy + 1, s) * fx
        return a * (1 - fy) + b * fy
    }

    /** Linear light: coarse shapes with sharp borders plus texture, never repeating. */
    private fun scene(x: Double, y: Double, s: Int): Double {
        val shapes = ((smooth(x / 37, y / 37, s) - 0.5) * 12).coerceIn(-1.0, 1.0)
        return 0.22 + 0.13 * shapes + 0.10 * (smooth(x / 9, y / 9, s + 1) - .5) + 0.10 * (smooth(x / 3.1, y / 3.1, s + 2) - .5)
    }

    private fun move(w: Int, h: Int, dx: Double, dy: Double, deg: Double): SRMatrix {
        val c = cos(deg * Math.PI / 180)
        val s = sin(deg * Math.PI / 180)
        return SRMatrix.translation((w - 1) / 2.0 + dx, (h - 1) / 2.0 + dy) *
            SRMatrix(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0)) * SRMatrix.translation(-(w - 1) / 2.0, -(h - 1) / 2.0)
    }

    /** Linear light of a picture whose pixel q shows scene point `anchorToMoving^-1(q)`. */
    private fun light(w: Int, h: Int, anchorToMoving: SRMatrix, seed: Int): DoubleArray {
        val back = anchorToMoving.inverse!!
        return DoubleArray(w * h) {
            val x = (it % w).toDouble()
            val y = (it / w).toDouble()
            scene(back.x(x, y), back.y(x, y), seed)
        }
    }

    private fun jpegLike(l: DoubleArray, w: Int, h: Int, gain: Double, noise: Double, seed: Long): MappedImage {
        val r = Random(seed)
        val px = IntArray(w * h) {
            var p = 255
            for (k in 0..2) {
                val v = gam(max(0.0, l[it] * gain * (1 - 0.12 * k))) + r.nextGaussian() * noise
                p = (p shl 8) or (v.coerceIn(0.0, 1.0) * 255 + .5).toInt()
            }
            p
        }
        return MappedImage.from(context.cacheDir, Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
    }

    private fun MappedImage.pixels(): IntArray =
        toBitmap().let { b -> IntArray(width * height).also { b.getPixels(it, 0, width, 0, 0, width, height) } }

    private fun rms(a: IntArray, b: IntArray, w: Int, border: Int): Double {
        val h = a.size / w
        var e = 0.0
        var n = 0
        for (y in border until h - border) for (x in border until w - border) for (s in intArrayOf(0, 8, 16)) {
            val d = (a[y * w + x] shr s and 255) - (b[y * w + x] shr s and 255)
            e += d * d
            n++
        }
        return sqrt(e / n)
    }

    private val shake = listOf(Triple(4.3, -2.6, 0.12), Triple(-3.7, 5.4, -0.2), Triple(1.5, 7.2, 0.05), Triple(-8.4, -1.1, 0.3))

    // MARK: - Whole merges

    @Test
    fun alignmentIsAccurateAndMergingRemovesNoise() {
        val w = 720
        val h = 540
        val clean = jpegLike(light(w, h, SRMatrix.IDENTITY, 1), w, h, 1.0, 0.0, 0)
        val noise = 0.02
        val anchor = jpegLike(light(w, h, SRMatrix.IDENTITY, 1), w, h, 1.0, noise, 1)
        val frames = ArrayList<MappedImage>().apply { add(anchor) }
        var worst = 0.0
        shake.forEachIndexed { i, (dx, dy, deg) ->
            val truth = move(w, h, dx, dy, deg)
            // Frame 2 is a little darker, as between two frames of auto exposure
            frames += jpegLike(light(w, h, truth, 1), w, h, if (i == 1) 0.9 else 1.0, noise, 2L + i)
            GpuContext.stills.run {
                anchor.rows(this, 0, h).use { a ->
                    frames.last().rows(this, 0, h).use { m ->
                        val got = FrameAligner.solve(this, AlignFrame(a, rollOff = false), AlignFrame(m, rollOff = false), 400f)
                        assertNotNull("frame $i", got)
                        for (x in listOf(0.0, w - 1.0)) for (y in listOf(0.0, h - 1.0)) {
                            val f = got!!.anchorToMoving
                            worst = max(worst, hypot(f.x(x, y) - truth.x(x, y), f.y(x, y) - truth.y(x, y)))
                        }
                    }
                }
            }
        }
        android.util.Log.i("BurstTest", "worst corner error $worst px")
        assertTrue("corner error $worst px", worst < 0.15)

        val merged = GpuContext.stills.run { merger.merge(this, frames, iso = 400f)!! }
        assertEquals(5, merged.alignedCount)
        assertEquals(w to h, merged.lab.width to merged.lab.height)
        val before = rms(anchor.pixels(), clean.pixels(), w, 20)
        val after = rms(merged.image.pixels(), clean.pixels(), w, 20)
        android.util.Log.i("BurstTest", "noise $before -> $after")
        assertTrue("noise $before -> $after", after < before * 0.62)
        val lab = IntArray(w * h).also { merged.lab.getPixels(it, 0, w, 0, 0, w, h) }
        assertEquals("the Lab copy is the unsharpened merge", 0.0, rms(lab, merged.image.pixels(), w, 0), 0.0)
        merged.close()
    }

    /** Fixed limits took strong noise for movement and left the anchor as noisy as it was. */
    @Test
    fun strongNoiseStillMerges() {
        val w = 720
        val h = 540
        val noise = 0.05
        val clean = jpegLike(light(w, h, SRMatrix.IDENTITY, 1), w, h, 1.0, 0.0, 0)
        val frames = listOf(SRMatrix.IDENTITY).plus(shake.map { (dx, dy, deg) -> move(w, h, dx, dy, deg) })
            .mapIndexed { i, m -> jpegLike(light(w, h, m, 1), w, h, 1.0, noise, 20L + i) }
        GpuContext.stills.run { merger.merge(this, frames, iso = 1600f)!! }.use { merged ->
            val before = rms(frames[0].pixels(), clean.pixels(), w, 20)
            val after = rms(merged.image.pixels(), clean.pixels(), w, 20)
            android.util.Log.i("BurstTest", "strong noise $before -> $after with ${merged.alignedCount} frames")
            assertEquals(5, merged.alignedCount)
            assertTrue("noise $before -> $after", after < before * 0.58)
        }
    }

    @Test
    fun superResolutionEndToEnd() {
        val w = 480
        val h = 360
        val frames = ArrayList<MappedImage>()
        frames += jpegLike(light(w, h, SRMatrix.IDENTITY, 4), w, h, 1.0, 0.006, 1)
        shake.forEachIndexed { i, (dx, dy, deg) ->
            frames += jpegLike(light(w, h, move(w, h, dx + .4 * i, dy, deg), 4), w, h, 1.0, 0.006, 2L + i)
        }
        val up = SRMatrix.pixelScale(2.0)
        val truth = jpegLike(light(w * 2, h * 2, up, 4), w * 2, h * 2, 1.0, 0.0, 0).pixels()
        val (many, one) = GpuContext.stills.run {
            merger.merge(this, frames, upscale = 2.0)!! to merger.merge(this, frames.take(1), upscale = 2.0)!!
        }
        assertEquals(5, many.alignedCount)
        assertEquals(w * 2 to h * 2, many.width to many.height)
        assertEquals(1, one.alignedCount)
        val a = rms(many.image.pixels(), truth, w * 2, 40)
        val b = rms(one.image.pixels(), truth, w * 2, 40)
        android.util.Log.i("BurstTest", "2x error: burst $a, one enlarged frame $b")
        assertTrue("burst $a, one enlarged frame $b", a < b * 0.9)
    }

    @Test
    fun badFramesAreLeftOut() {
        val w = 480
        val h = 360
        val anchor = jpegLike(light(w, h, SRMatrix.IDENTITY, 1), w, h, 1.0, 0.006, 1)
        val good = jpegLike(light(w, h, move(w, h, 3.0, 2.0, 0.1), 1), w, h, 1.0, 0.006, 2)
        val other = jpegLike(light(w, h, SRMatrix.IDENTITY, 50), w, h, 1.0, 0.006, 3)
        val turned = jpegLike(light(h, w, SRMatrix.IDENTITY, 1), h, w, 1.0, 0.006, 4)
        val far = jpegLike(light(w, h, move(w, h, 90.0, 0.0, 0.0), 1), w, h, 1.0, 0.006, 5)
        val l = light(w, h, SRMatrix.IDENTITY, 1)
        val blurred = jpegLike(DoubleArray(w * h) { i ->
            val y = i / w
            var s = 0.0
            for (k in -12..12) s += l[y * w + (i % w + k).coerceIn(0, w - 1)]
            s / 25
        }, w, h, 1.0, 0.0, 6)
        GpuContext.stills.run {
            assertEquals(2, merger.merge(this, listOf(anchor, good, other, turned, far, blurred))!!.alignedCount)
            // Alone with hopeless frames: exactly the anchor, unsharpened
            val alone = merger.merge(this, listOf(anchor, other, turned))!!
            assertEquals(1, alone.alignedCount)
            assertEquals(0.0, rms(alone.image.pixels(), anchor.pixels(), w, 0), 0.0)
            // A blurred first frame gives way to a sharp one
            val b = merger.merge(this, listOf(blurred, anchor, good))!!
            assertEquals(2, b.alignedCount)
            assertTrue(rms(b.image.pixels(), anchor.pixels(), w, 20) < 6)
            assertNull(merger.merge(this, emptyList()))
        }
    }

    /** Someone walks through: the merge must show them once. */
    @Test
    fun movingSubjectLeavesNoGhost() {
        val w = 480
        val h = 360
        fun shot(i: Int): MappedImage {
            val m = if (i == 0) SRMatrix.IDENTITY else move(w, h, 2.0 * i, -1.5 * i, 0.05 * i)
            val l = light(w, h, m, 1)
            for (y in 120 until 240) for (x in 0 until 60) {
                val cx = 180 + 25 * i + x
                l[y * w + cx] = if ((x / 10 + y / 10) % 2 == 0) 0.8 else 0.5
            }
            return jpegLike(l, w, h, 1.0, 0.004, 9L + i)
        }
        val frames = (0..3).map { shot(it) }
        val out = GpuContext.stills.run { merger.merge(this, frames)!! }
        assertEquals(4, out.alignedCount)
        val a = out.image.pixels()
        val b = frames[0].pixels()
        var worst = 0
        for (y in 125 until 235) for (x in 170 until 330) worst = max(worst, abs(Color.green(a[y * w + x]) - Color.green(b[y * w + x])))
        assertTrue("differs from the anchor by $worst", worst < 26)
    }

    // MARK: - Kernels against a reference

    /** Straight from the Swift text of `mergeMultiFrameCI`, in double precision. */
    private fun fuseReference(base: DoubleArray, movs: List<DoubleArray>, w: Int, h: Int, gains: List<Double>, sharp: List<Double>, thr0: Double, linear: Boolean): DoubleArray {
        fun perceptual(l: Double) = max(0.0, l).let { if (it <= 1) gam(it) * 255 else 255 + (it - 1) * 180 }
        fun light(v: Double) = if (linear) max(0.0, v) else lin(v)
        val pb = DoubleArray(base.size) { if (linear) perceptual(base[it]) else base[it] * 255 }
        val acc = DoubleArray(base.size) { light(base[it]) }
        val sum = DoubleArray(w * h) { 1.0 }
        movs.forEachIndexed { f, mov ->
            val pm = DoubleArray(mov.size) { perceptual(light(mov[it]) * gains[f]) }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                fun at(a: DoubleArray, dx: Int, dy: Int, c: Int) = a[((y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)) * 3 + c]
                var patch = 0.0
                for (dy in -1..1) for (dx in -1..1) for (c in 0..2) patch += abs(at(pm, dx, dy, c) - at(pb, dx, dy, c))
                var diff = (0..2).maxOf { abs(pm[i * 3 + it] - pb[i * 3 + it]) }
                val bright = if (linear) (0..2).any { light(base[i * 3 + it]) >= .75 || light(mov[i * 3 + it]) * gains[f] >= .75 }
                else (0..2).any { Math.round(base[i * 3 + it] * 255) >= 225 || Math.round(mov[i * 3 + it] * 255) >= 225 }
                if (bright) diff = max(diff, (0..2).maxOf { abs(light(mov[i * 3 + it]) * gains[f] - light(base[i * 3 + it])) * 255 })
                val grad = min(510.0, (0..2).maxOf { abs(at(pb, 1, 0, it) - at(pb, -1, 0, it)) + abs(at(pb, 0, 1, it) - at(pb, 0, -1, it)) })
                val luma = min(255.0, .299 * pb[i * 3] + .587 * pb[i * 3 + 1] + .114 * pb[i * 3 + 2])
                val thr = max(5.0, thr0 * sqrt(1 + luma / 255) * (.45 + .55 / (1 + grad / 36)))
                val u = max(patch / 27, diff * .78) / (thr * 1.3)
                if (u < 1) {
                    val wt = (1 - u * u) * (1 - u * u) * sharp[f]
                    for (c in 0..2) acc[i * 3 + c] += light(mov[i * 3 + c]) * gains[f] * wt
                    sum[i] += wt
                }
            }
        }
        return DoubleArray(base.size) {
            var v = max(0.0, acc[it] / sum[it / 3])
            if (linear && v > .85) v = .85 + .15 * tanh((v - .85) / .15)
            gam(min(1.0, v))
        }
    }

    private fun Gpu.fuse(base: GpuImage, movs: List<GpuImage>, gains: List<Double>, sharp: List<Double>, thr: Double, linear: Boolean): FloatArray {
        val w = base.width
        val h = base.height
        return buffer(w * h * 16).use { acc ->
            for (i in -1 until movs.size) {
                dispatch("mf_fuse.comp", emptyList(), listOf(base, if (i < 0) base else movs[i], acc), (w + 15) / 16, (h + 15) / 16) {
                    ivec2("uSize", w, h)
                    int("uPadTop", 0)
                    bool("uAnchorPass", i < 0)
                    bool("uLinear", linear)
                    float("uGain", if (i < 0) 1f else gains[i].toFloat())
                    float("uSharp", if (i < 0) 1f else sharp[i].toFloat())
                    float("uPatchThr", thr.toFloat())
                }
                barrier()
            }
            image(w, h).use { out ->
                dispatch("mf_finalize.comp", listOf(out), listOf(acc)) { bool("uRollOff", linear) }
                barrier()
                downloadFloats(out)
            }
        }
    }

    @Test
    fun fusionMatchesTheReference() {
        val w = 72
        val h = 56
        val r = Random(3)
        for (linear in listOf(false, true)) {
            val peak = if (linear) 2.2 else 1.0
            fun q(v: Double) = if (linear) v else Math.round(v.coerceIn(0.0, 1.0) * 255) / 255.0
            val base = DoubleArray(w * h * 3) {
                val x = it / 3 % w
                val y = it / 3 / w
                q(if (x / 9 % 3 == 0) peak * y / h else (.1 + .7 * x / w) * (if (y / 7 % 2 == 0) 1.0 else .55) * (1 - it % 3 * .15))
            }
            val gains = listOf(1.0, 1.12, 0.9)
            val sharp = listOf(1.0, .8, .45)
            val movs = gains.mapIndexed { f, g ->
                DoubleArray(base.size) {
                    val x = it / 3 % w
                    var v = if (linear) base[it] / g else gam(min(1.0, lin(base[it]) / g))
                    v += r.nextGaussian() * .012 * (f + 1)
                    if (x in 20 + f * 8..30 + f * 8) v += .12 * (f + 1)
                    q(v)
                }
            }
            val want = fuseReference(base, movs, w, h, gains, sharp, 12.0, linear)
            val got = GpuContext.stills.run {
                fun put(a: DoubleArray) = uploadFloats(
                    w, h, FloatArray(w * h * 4) { if (it % 4 == 3) 1f else a[it / 4 * 3 + it % 4].toFloat() }, Fmt.RGBA32F, linear
                )
                val b = put(base)
                val m = movs.map { put(it) }
                fuse(b, m, gains, sharp, 12.0, linear).also {
                    b.close()
                    m.forEach { x -> x.close() }
                }
            }
            var worst = 0.0
            for (i in want.indices) worst = max(worst, abs(want[i] - got[i / 3 * 4 + i % 3]))
            assertTrue("linear=$linear: ${worst * 255}/255", worst * 255 <= 1.0)
        }
    }

    /** Developed RAW frames: linear light above 1.0 is averaged before the roll-off. */
    @Test
    fun linearFramesKeepTheirHighlights() {
        val w = 480
        val h = 360
        val out = GpuContext.stills.run {
            val images = (0..2).map { i ->
                val m = if (i == 0) SRMatrix.IDENTITY else move(w, h, 2.0 * i, -3.0, 0.1)
                val l = light(w, h, m, 1)
                val r = Random(i.toLong())
                uploadFloats(w, h, FloatArray(w * h * 4) {
                    if (it % 4 == 3) 1f else (l[it / 4] * 2.4 + r.nextGaussian() * .01).toFloat()
                }, linear = true)
            }
            val merged = merger.merge(this, images.map { GpuFrame(it) })!!
            images.forEach { it.close() }
            merged
        }
        assertEquals(3, out.alignedCount)
        val truth = light(w, h, SRMatrix.IDENTITY, 1)
        val px = out.image.pixels()
        var worst = 0.0
        for (y in 20 until h - 20) for (x in 20 until w - 20) {
            var v = truth[y * w + x] * 2.4
            if (v < .2) continue // the noise added here is large in encoded shadows
            if (v > .85) v = .85 + .15 * tanh((v - .85) / .15)
            worst = max(worst, abs(Color.red(px[y * w + x]) / 255.0 - gam(min(1.0, max(0.0, v)))))
        }
        assertTrue("off by $worst", worst < 0.09)
    }

    // MARK: - Output

    @Test
    fun rowsOfTheResultMatchTheWholeAndCanBeGraded() {
        val w = 480
        val h = 700
        val frames = listOf(
            jpegLike(light(w, h, SRMatrix.IDENTITY, 1), w, h, 1.0, 0.004, 1),
            jpegLike(light(w, h, move(w, h, 1.3, 2.6, 0.0), 1), w, h, 1.0, 0.004, 2)
        )
        GpuContext.stills.run {
            merger.merge(this, frames)!!.use { photo ->
                assertEquals(2, photo.alignedCount)
                val whole = photo.rows(this, 0, h).use { downloadFloats(it) }
                val part = photo.rows(this, 300, 340).use { downloadFloats(it) }
                var worst = 0f
                for (i in part.indices) worst = max(worst, abs(part[i] - whole[300 * w * 4 + i]))
                assertTrue("$worst", worst < 1e-3f)
                val graded = ImagePipeline.getInstance(context)
                    .renderFull(this, photo, RenderParams(filterKey = "leica_sepia"), ExifMetadata(), applyFrame = false)
                assertTrue(graded.width in 1..w && graded.height in 1..h)
            }
        }
    }
}
