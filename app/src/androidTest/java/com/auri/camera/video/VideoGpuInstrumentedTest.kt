package com.auri.camera.video

import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.GpuContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Every step a video frame takes on the GPU, checked against numbers. */
@RunWith(AndroidJUnit4::class)
class VideoGpuInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var gpu: GpuContext

    @Before
    fun setUp() {
        GpuContext.init(context)
        gpu = GpuContext.preview
    }

    @After
    fun tearDown() {
        context.contentResolver.delete(
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "${android.provider.MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(context.packageName)
        )
    }

    /** The shader against the published formulas in LogCurves.kt. */
    @Test
    fun logColoursAreThoseOfTheFormulas() {
        val n = 256
        val data = FloatArray(n * 4) { i ->
            val v = (i / 4) / (n - 1f)
            when (i % 4) { 0 -> v; 1 -> v * 0.8f + 0.05f; 2 -> 1 - v * 0.6f; else -> 1f }
        }
        for (source in LightSource.entries) for (curve in VideoCurve.entries.drop(1)) {
            val out = gpu.run {
                uploadFloats(n, 1, data, Fmt.RGBA32F).use { i -> VideoRenderer.colour(this, i, source, curve, if (source == LightSource.CARRIER) 2f else 1f).use { downloadFloats(it) } }
            }
            val m = (if (source == LightSource.HLG) Gamut.REC2020 else Gamut.REC709).matrixTo(curve.gamut)
            var worst = 0.0
            for (x in 0 until n) {
                val light = DoubleArray(3) { c ->
                    val y = data[x * 4 + c].toDouble()
                    when (source) {
                        LightSource.APPROXIMATE -> VideoCurve.STANDARD.decode(y)
                        LightSource.CARRIER -> 2 * Carrier.decode(y)
                        LightSource.HLG -> VideoCurve.HLG.decode(y)
                    }
                }
                for (c in 0..2) {
                    val want = curve.encode(m[c * 3] * light[0] + m[c * 3 + 1] * light[1] + m[c * 3 + 2] * light[2]).coerceIn(0.0, 1.0)
                    worst = maxOf(worst, abs(want - out[x * 4 + c]))
                }
            }
            assertTrue("$source to $curve is off by $worst", worst < 0.002)
        }
    }

    /** Middle grey at the same brightness whichever way the light was carried. */
    @Test
    fun viewAssistShowsNormalContrast() {
        val grey = VideoCurve.STANDARD.encode(0.18).toFloat()
        val y = FloatArray(4) { VideoCurve.HLG.encode(0.18).toFloat() }
        val out = gpu.run { uploadFloats(1, 1, y, Fmt.RGBA32F).use { i -> VideoRenderer.colour(this, i, LightSource.HLG, null).use { downloadFloats(it) } } }
        for (c in 0..2) assertEquals(grey, out[c], 0.01f)
        // The shader and the exported LUTs show the same
        for (contrast in ViewContrast.entries) for (light in listOf(0.01, 0.05, 0.18, 0.6, 2.0)) {
            val signal = FloatArray(4) { VideoCurve.HLG.encode(light).toFloat() }
            val seen = gpu.run { uploadFloats(1, 1, signal, Fmt.RGBA32F).use { i -> VideoRenderer.colour(this, i, LightSource.HLG, null, 1f, contrast).use { downloadFloats(it) } } }
            assertEquals("$contrast $light", contrast.encode(light).toFloat(), seen[1], 0.004f)
        }
    }

    private val w = 480
    private val h = 272

    /** Something with edges and texture, moving to the left with the camera. Edges are about two pixels wide, as behind any lens. */
    private fun scene(x: Double, y: Double): Double {
        val block = 0.39 + 0.11 * tanh(8 * sin(x * Math.PI / 37)) * tanh(8 * sin(y * Math.PI / 29))
        return block + 0.08 * sin(x * 0.31 + y * 0.12) + 0.06 * sin(y * 0.47 - x * 0.05)
    }

    private class Shown(val clean: FloatArray, val noisy: FloatArray)

    private fun frame(t: Int, sigma: Double, random: Random): Shown {
        val clean = FloatArray(w * h * 4) { 1f }
        val noisy = FloatArray(w * h * 4) { 1f }
        val cx = 60 + 9.0 * t
        for (y in 0 until h) for (x in 0 until w) {
            // A dark disc crosses the picture against the movement of the camera
            val disc = 0.5 - 0.5 * tanh(hypot(x - cx, y - 130.0) - 32)
            val v = 0.12 * disc + scene(x + 3.3 * t + 200, y + 0.7 * t) * (1 - disc)
            for (c in 0..2) {
                clean[(y * w + x) * 4 + c] = v.toFloat()
                noisy[(y * w + x) * 4 + c] = (v + sigma * random.nextGaussian()).coerceIn(0.0, 1.0).toFloat()
            }
        }
        return Shown(clean, noisy)
    }

    private fun error(a: FloatArray, b: FloatArray, inside: (Int, Int) -> Boolean): Double {
        var sum = 0.0
        var n = 0
        for (y in 16 until h - 16) for (x in 16 until w - 16) if (inside(x, y)) {
            val d = (a[(y * w + x) * 4 + 1] - b[(y * w + x) * 4 + 1]).toDouble()
            sum += d * d
            n++
        }
        return sqrt(sum / n)
    }

    /** A moving camera, and something moving in front of it: noise goes, nothing leaves a trail. */
    @Test
    fun noiseGoesAndNothingLeavesATrail() {
        val sigma = 0.03
        val random = Random(5)
        val frames = 26
        val denoiser = VideoDenoiser()
        var out = FloatArray(0)
        var last = Shown(out, out)
        for (t in 0 until frames) {
            last = frame(t, sigma, random)
            out = gpu.run { uploadFloats(w, h, last.noisy, Fmt.RGBA16F).use { downloadFloats(denoiser.next(this, it, 10)) } }
            if (t == 0) assertTrue("first frame is broken", out.all { it.isFinite() })
            val merged = (0 until w * h).sumOf { out[it * 4 + 3] * 16.0 } / (w * h)
            Log.i("AuriVideoTest", "frame $t: noise ${error(out, last.clean) { _, _ -> true }}, frames $merged, measured ${denoiser.level}")
        }
        gpu.run { denoiser.close() }
        val cx = 60 + 9.0 * (frames - 1)
        fun disc(x: Int, y: Int, r: Double) = hypot(x - cx, y - 130.0) < r
        val before = error(last.noisy, last.clean) { _, _ -> true }
        val still = error(out, last.clean) { x, y -> !disc(x, y, 60.0) && !(abs(y - 130) < 40 && x < cx) }
        // Where the disc was during the last frames
        val trail = error(out, last.clean) { x, y -> abs(y - 130) < 32 && x < cx - 34 && x > cx - 90 }
        Log.i("AuriVideoTest", "noise $before -> $still, trail $trail")
        assertTrue("noise $before became $still", still < before * 0.36)
        assertTrue("trail $trail of noise $before", trail < before * 0.7)
    }

    /** A clean video must come out as it went in. */
    @Test
    fun cleanPicturesStaySharp() {
        val denoiser = VideoDenoiser()
        val random = Random(1)
        var out = FloatArray(0)
        var last = Shown(out, out)
        for (t in 0 until 12) {
            last = frame(t, 0.0, random)
            out = gpu.run { uploadFloats(w, h, last.noisy, Fmt.RGBA16F).use { downloadFloats(denoiser.next(this, it, 10)) } }
        }
        gpu.run { denoiser.close() }
        val off = error(out, last.clean) { _, _ -> true }
        Log.i("AuriVideoTest", "clean picture changed by $off")
        assertTrue("changed by $off", off < 0.012)
    }

    /** The shader moves pixels where the calculation in Steady.kt says. */
    @Test
    fun steadyPictureFollowsItsMatrices() {
        val gyro = GyroLog(front = false)
        for (i in 0..400) gyro.add(i * 5_000_000L, 0.5 * sin(i * 0.11), 0.4 * sin(i * 0.17), 0.6 * sin(i * 0.07))
        val shape = FrameShape(w, h, 400.0)
        val bands = GyroPath(gyro, 0.1).bands(FrameClock(1_000_000_000, 10_000_000, 25_000_000), shape, 1_400_000_000)
        val ramp = FloatArray(w * h * 4) { i -> when (i % 4) { 0 -> (i / 4 % w + 0.5f) / w; 1 -> (i / 4 / w + 0.5f) / h; else -> 1f } }
        val out = gpu.run {
            uploadFloats(w, h, ramp, Fmt.RGBA16F).use { src ->
                uploadFloats(3, Bands.COUNT, Bands.texels(bands), Fmt.RGBA32F).use { b ->
                    image(w, h).use { o ->
                        dispatch("vd_warp.comp", listOf(o), listOf(src, b)) { bool("uRowsAlongX", true); bool("uRowsReversed", true) }
                        barrier()
                        downloadFloats(o)
                    }
                }
            }
        }
        var moved = 0.0
        for ((x, y) in listOf(5 to 5, 240 to 136, 400 to 30, 100 to 250, 470 to 260)) {
            val at = (1 - (x + 0.5) / w) * (Bands.COUNT - 1)
            val i = at.toInt().coerceAtMost(Bands.COUNT - 2)
            val m = DoubleArray(9) { bands[i][it] * (1 - (at - i)) + bands[i + 1][it] * (at - i) }
            val (sx, sy) = Bands.apply(m, x + 0.5, y + 0.5)
            assertEquals("x at $x, $y", sx, out[(y * w + x) * 4] * w.toDouble(), 0.6)
            assertEquals("y at $x, $y", sy, out[(y * w + x) * 4 + 1] * h.toDouble(), 0.6)
            moved = maxOf(moved, abs(sx - (x + 0.5) * 0.8 - w * 0.1))
        }
        assertTrue("the test has to move something: $moved", moved > 1)
    }

    /** A person of skin colour in front of green: darker surroundings, warmer skin, and the look stays off the skin. */
    @Test
    fun portraitGradesSkinAndSurroundingsApart() {
        val skin = floatArrayOf(0.78f, 0.57f, 0.45f, 1f)
        val leaf = floatArrayOf(0.25f, 0.45f, 0.2f, 1f)
        fun isPerson(x: Int) = x > w / 2
        val plain = FloatArray(w * h * 4) { i -> (if (isPerson(i / 4 % w)) skin else leaf)[i % 4] }
        // A look that turns everything blue
        val look = FloatArray(plain.size) { i -> when (i % 4) { 0 -> plain[i] * 0.7f; 2 -> minOf(1f, plain[i] * 1.5f); else -> plain[i] } }
        val mw = 60
        val mh = 34
        val mask = FloatArray(mw * mh * 4) { i -> if (i % 4 == 3) 1f else 1 / (1 + exp(-(i / 4 % mw - mw / 2 - 1f) * 0.8f)) }
        val guide = FloatArray(mw * mh * 4) { i -> (if (i / 4 % mw >= mw / 2) skin else leaf)[i % 4] }
        val out = gpu.run {
            val inputs = listOf(uploadFloats(w, h, look, Fmt.RGBA16F), uploadFloats(w, h, plain, Fmt.RGBA16F), uploadFloats(mw, mh, mask, Fmt.RGBA16F), uploadFloats(mw, mh, guide, Fmt.RGBA16F))
            image(w, h).use { o ->
                dispatch("vd_portrait.comp", listOf(o), inputs) {
                    float("uSkinProtect", 1f); float("uSkinWarmth", 0f); float("uSkinLight", 0f); float("uAroundLight", -0.5f); float("uAroundColour", -1f)
                }
                barrier()
                downloadFloats(o).also { inputs.forEach { i -> i.close() } }
            }
        }
        fun at(x: Int) = FloatArray(3) { out[(h / 2 * w + x) * 4 + it] }
        val face = at(w * 3 / 4)
        assertEquals("the hue of the skin is back", skin[2] / skin[0], face[2] / face[0], 0.03f)
        val around = at(w / 4)
        assertEquals("surroundings without colour", around[0], around[2], 0.01f)
        assertTrue("surroundings darker: ${around[1]}", around[1] < 0.38f)
        // The mask is far coarser than the picture; the edge must not be
        val edge = (w / 2 - 12..w / 2 + 12).filter { x -> at(x).let { it[0] - it[2] } in 0.05f..0.25f }
        assertTrue("soft edge of ${edge.size} pixels", edge.size <= 3)
    }

    /** Four colours, one in each corner, through the encoder and back: upright in the player, for the selfie not mirrored. */
    @Test
    fun filesPlayUprightWithTheRightColours() {
        for ((orientation, mirrored) in listOf(90 to false, 270 to true)) for (codec in VideoCodec.entries) {
            if (!VideoEncoder.encodes(codec, 640, 360, 30)) continue
            val plan = VideoPlan(null, 30, VideoCurve.STANDARD, null, codec, tenBit = false, maker = false, optical = false, margin = 0.0)
            val file = MovieFile(context, 1, orientation)
            val encoder = VideoEncoder(plan, 640, 360, file)
            encoder.start()
            // Top left red, top right green, bottom left blue, bottom right white
            val corners = listOf(floatArrayOf(0.8f, 0.1f, 0.1f, 1f), floatArrayOf(0.1f, 0.7f, 0.1f, 1f), floatArrayOf(0.1f, 0.1f, 0.8f, 1f), floatArrayOf(0.9f, 0.9f, 0.9f, 1f))
            val picture = FloatArray(360 * 640 * 4) { i -> corners[(if (i / 4 % 360 < 180) 0 else 1) + if (i / 4 / 360 < 320) 0 else 2][i % 4] }
            val shape = FrameShape(360, 640, 480.0)
            gpu.run {
                val surface = EncoderSurface(gpu, encoder.surface, false)
                uploadFloats(360, 640, picture, Fmt.RGBA16F).use { p ->
                    uploadFloats(3, Bands.COUNT, Bands.texels(Bands.plain(0.0, 360, 640)), Fmt.RGBA32F).use { b ->
                        for (i in 0 until 30) surface.draw(p, b, shape, EncoderSurface.toUpright(orientation, mirrored), i * 33_333_333L)
                    }
                }
                surface.close()
            }
            runBlocking { encoder.finish() }
            encoder.release()
            assertEquals(null, encoder.failure)
            assertTrue("$codec is not a file", file.close(keep = true))
            MediaMetadataRetriever().apply { setDataSource(context, file.uri) }.use { r ->
                assertEquals("$orientation", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                assertTrue("$codec: $ms ms", ms in 930..1_040)
                val b = r.getFrameAtTime(500_000)!!
                assertEquals("upright", 360 to 640, b.width to b.height)
                for (i in 0..3) {
                    val want = corners[if (mirrored) i xor 1 else i]
                    val c = b.getPixel(if (i % 2 == 0) 90 else 270, if (i < 2) 160 else 480)
                    val got = listOf(Color.red(c), Color.green(c), Color.blue(c))
                    for (k in 0..2) assertEquals("$codec, $orientation°, corner $i: $got", want[k] * 255, got[k].toFloat(), 14f)
                }
            }
        }
    }

    /** Each frame has one colour, takes the GPU a while and gives its memory to the next one at once: none may show parts of another. */
    @Test
    fun framesAreNeitherUnfinishedNorOverwritten() {
        val w = 720
        val h = 1280
        val n = 24
        val plan = VideoPlan(null, 30, VideoCurve.STANDARD, null, VideoCodec.AVC, tenBit = false, maker = false, optical = false, margin = 0.0)
        val file = MovieFile(context, 1, 0)
        val encoder = VideoEncoder(plan, w, h, file)
        encoder.start()
        val shape = FrameShape(w, h, 900.0)
        gpu.run {
            val surface = EncoderSurface(gpu, encoder.surface, false)
            uploadFloats(3, Bands.COUNT, Bands.texels(Bands.plain(0.0, w, h)), Fmt.RGBA32F).use { b ->
                for (i in 0 until n) {
                    val v = if (i % 2 == 0) 0.2f else 0.8f
                    uploadFloats(w, h, FloatArray(w * h * 4) { if (it % 4 == 3) 1f else v }, Fmt.RGBA16F).use { p ->
                        com.auri.camera.gpu.CiOps.gaussianBlur(this, p, 12f).use { surface.draw(it, b, shape, EncoderSurface.toUpright(0, false), i * 33_333_333L) }
                    }
                }
            }
            surface.close()
        }
        runBlocking { encoder.finish() }
        encoder.release()
        assertTrue(file.close(keep = true))
        MediaMetadataRetriever().apply { setDataSource(context, file.uri) }.use { r ->
            for (i in 0 until n) {
                val c = r.getFrameAtIndex(i)!!
                val seen = (0 until 12 * 20).map { Color.green(c.getPixel(it % 12 * (w / 12) + 30, it / 12 * (h / 20) + 30)) }
                assertEquals("frame $i", (if (i % 2 == 0) 0.2f else 0.8f) * 255, seen.average().toFloat(), 14f)
                assertTrue("frame $i from ${seen.min()} to ${seen.max()}", seen.max() - seen.min() < 14)
            }
        }
    }

    /** Asking the driver for the memory of a 4K frame again and again takes longer than all the work in it. */
    @Test
    fun a4KFrameUsesTheMemoryOfTheLastOne() {
        val app = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val plan = VideoPlan(VideoSize.UHD, 30, VideoCurve.STANDARD, null, VideoCodec.HEVC, tenBit = false, maker = false, optical = false, margin = 0.06)
        val renderer = VideoRenderer(context, gpu, com.auri.camera.engine.ImagePipeline.getInstance(app), plan, mirrored = false, sensorOrientation = 90, path = null, budget = 300_000_000)
        val look = FrameLook(com.auri.camera.model.RenderParams(filterKey = "m9"), 100f, VideoParams(), 0)
        try {
            var before = 0L
            repeat(8) { n ->
                if (n == 4) before = gpu.pool.missCount
                gpu.run {
                    image(2160, 3840).use { f -> renderer.frame(this, f, FrameClock(n * 33_000_000L, 0, 0), FrameShape(2160, 3840, 2900.0), look).close() }
                }
            }
            assertEquals("new textures in four frames", 0L, gpu.pool.missCount - before)
        } finally {
            renderer.close()
        }
        assertTrue("given back afterwards", gpu.pool.cachedBytes <= 64L * 1024 * 1024)
    }

    /** From a frame with a ring of another colour around the part that belongs to the film: nothing of the ring, and nothing missing. */
    @Test
    fun aCutFilmHasNothingOfTheRest() {
        for (shapeOfFilm in listOf(VideoShape.SQUARE, VideoShape.XPAN)) {
            val cut = VideoCut.of(Pixels(1280, 960), shapeOfFilm) { VideoEncoder.encodes(VideoCodec.AVC, it.long, it.short, 30) }
            val plan = VideoPlan(null, 30, VideoCurve.STANDARD, null, VideoCodec.AVC, tenBit = false, maker = false, optical = false, margin = 0.0, shape = shapeOfFilm, whole = true, cut = cut)
            val file = MovieFile(context, 1, 90)
            val encoder = VideoEncoder(plan, cut.film.long, cut.film.short, file)
            encoder.start()
            val w = 960
            val h = 1280
            val (keepX, keepY) = plan.kept(sideways = true)
            val x0 = (w * (1 - keepX) / 2).toInt()
            val y0 = (h * (1 - keepY) / 2).toInt()
            // Red outside, green in a frame of 24 pixels just inside, blue in the middle
            val picture = FloatArray(w * h * 4) { i ->
                val inside = minOf(i / 4 % w - x0, w - x0 - 1 - i / 4 % w, i / 4 / w - y0, h - y0 - 1 - i / 4 / w)
                val c = if (inside < 0) 0 else if (inside < 24) 1 else 2
                if (i % 4 == 3) 1f else if (i % 4 == c) 0.8f else 0.1f
            }
            gpu.run {
                val surface = EncoderSurface(gpu, encoder.surface, false)
                uploadFloats(w, h, picture, Fmt.RGBA16F).use { p ->
                    uploadFloats(3, Bands.COUNT, Bands.texels(Bands.plain(0.0, w, h)), Fmt.RGBA32F).use { b ->
                        for (i in 0 until 10) surface.draw(p, b, FrameShape(w, h, 900.0), EncoderSurface.toUpright(90, false, cut), i * 33_333_333L)
                    }
                }
                surface.close()
            }
            runBlocking { encoder.finish() }
            encoder.release()
            assertTrue(file.close(keep = true))
            MediaMetadataRetriever().apply { setDataSource(context, file.uri) }.use { r ->
                val b = r.getFrameAtTime(100_000)!!
                assertEquals("$shapeOfFilm", cut.film.short to cut.film.long, b.width to b.height)
                fun main(x: Int, y: Int) = b.getPixel(x, y).let { c -> listOf(Color.red(c), Color.green(c), Color.blue(c)) }.let { it.indexOf(it.max()) }
                for ((x, y) in listOf(8 to b.height / 2, b.width - 9 to b.height / 2, b.width / 2 to 8, b.width / 2 to b.height - 9)) assertEquals("$shapeOfFilm edge $x $y", 1, main(x, y))
                for ((x, y) in listOf(40 to b.height / 2, b.width / 2 to b.height - 41)) assertEquals("$shapeOfFilm inside $x $y", 2, main(x, y))
            }
        }
    }

    /** After the recording the later frames are there too: less noise than from the past alone, above all where something was just uncovered. */
    @Test
    fun laterFramesHelp() {
        val random = Random(5)
        val all = (0 until 22).map { frame(it, 0.03, random) }
        val now = 18
        val before = VideoDenoiser()
        val after = VideoDenoiser()
        val (past, both) = gpu.run {
            for (t in 0..now) uploadFloats(w, h, all[t].noisy, Fmt.RGBA16F).use { before.next(this, it, 10) }
            val past = uploadFloats(w, h, all[now].noisy, Fmt.RGBA16F).use { downloadFloats(VideoDenoiser().use { d -> for (t in 0..now) uploadFloats(w, h, all[t].noisy, Fmt.RGBA16F).use { i -> d.next(this, i, 10) }; com.auri.camera.gpu.CiOps.copy(this, d.next(this, it, 10)) }) }
            after.restart(before)
            for (t in all.lastIndex downTo now + 1) uploadFloats(w, h, all[t].noisy, Fmt.RGBA16F).use { after.next(this, it, 10) }
            past to before.join(this, after).use { downloadFloats(it) }
        }
        gpu.run {
            before.close()
            after.close()
        }
        val cx = 60 + 9.0 * now
        fun still(x: Int, y: Int) = hypot(x - cx, y - 130.0) > 60 && !(abs(y - 130) < 40 && x < cx)
        fun trail(x: Int, y: Int) = abs(y - 130) < 32 && x < cx - 34 && x > cx - 90
        val clean = all[now].clean
        val noise = error(all[now].noisy, clean) { _, _ -> true }
        val s = error(past, clean, ::still) to error(both, clean, ::still)
        val t = error(past, clean, ::trail) to error(both, clean, ::trail)
        Log.i("AuriVideoTest", "noise $noise; still: past ${s.first}, both ${s.second}; uncovered: past ${t.first}, both ${t.second}")
        assertTrue("still $s", s.second < s.first * 0.95)
        assertTrue("uncovered $t", t.second < t.first * 0.9)
    }

    /** A noisy film becomes a clean one of the same size, length and place of every pixel, and the first stays as it was. */
    @Test
    fun aFinishedFilmIsCleaned() {
        val random = Random(9)
        val n = 24
        val plan = VideoPlan(null, 30, VideoCurve.STANDARD, null, VideoCodec.AVC, tenBit = false, maker = false, optical = false, margin = 0.0)
        val file = MovieFile(context, 1, 90)
        val encoder = VideoEncoder(plan, w, h, file, 3.0)
        encoder.start()
        val all = (0 until n).map { frame(it, 0.04, random) }
        gpu.run {
            val surface = EncoderSurface(gpu, encoder.surface, false)
            uploadFloats(3, Bands.COUNT, Bands.texels(Bands.plain(0.0, w, h)), Fmt.RGBA32F).use { b ->
                for (i in 0 until n) uploadFloats(w, h, all[i].noisy, Fmt.RGBA16F).use { surface.draw(it, b, FrameShape(w, h, 400.0), EncoderSurface.toUpright(0, false), 500_000_000L + i * 33_333_333L) }
            }
            surface.close()
        }
        runBlocking { encoder.finish() }
        encoder.release()
        assertTrue(file.close(keep = true))
        val own = GpuContext("cleaning", lowPriority = true)
        val seen = ArrayList<Float>()
        val clean = try {
            runBlocking { CleaningPass(context, own, file.uri, VideoDenoise.STRONG, plan, 3.0, ahead = 3, pace = { }) { seen += it }.run() }
        } finally {
            own.close()
        }
        assertEquals("told of every frame", n, seen.size)
        MediaMetadataRetriever().apply { setDataSource(context, file.uri) }.use { a ->
            MediaMetadataRetriever().apply { setDataSource(context, clean) }.use { b ->
                for (key in listOf(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT, MediaMetadataRetriever.METADATA_KEY_DURATION, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                    assertEquals("$key", a.extractMetadata(key), b.extractMetadata(key))
                val ratios = ArrayList<Double>()
                for (i in listOf(0, 12, n - 1)) {
                    // Players turn it by 90 degrees
                    fun errorOf(r: MediaMetadataRetriever): Double {
                        val p = r.getFrameAtIndex(i)!!
                        assertEquals(h to w, p.width to p.height)
                        val px = FloatArray(w * h * 4) { k -> Color.green(p.getPixel(h - 1 - k / 4 / w, k / 4 % w)) / 255f }
                        return error(px, all[i].clean) { _, _ -> true }
                    }
                    val x = errorOf(a)
                    val y = errorOf(b)
                    Log.i("AuriVideoTest", "film frame $i: noise $x -> $y")
                    ratios += y / x
                }
                assertTrue("$ratios", ratios[0] < 0.75 && ratios[1] < 0.55 && ratios[2] < 0.75)
            }
        }
    }
}
