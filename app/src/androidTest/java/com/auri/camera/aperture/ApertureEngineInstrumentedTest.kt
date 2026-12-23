package com.auri.camera.aperture

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.GradeSource
import com.auri.camera.engine.PersonMaskData
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.RenderParams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/** The whole effect against [ApertureReference], with a known depth in place of the network. */
@RunWith(AndroidJUnit4::class)
class ApertureEngineInstrumentedTest {
    private val gpu = GpuContext.stills
    private val w = 400
    private val h = 300
    private var clock = 10_000L
    private var modelRuns = 0
    private var matte: PersonMaskData? = null
    private val direct = Executor { it.run() }
    private var before = 0L

    /** Near post on the left, subject in the middle, far wall. */
    private fun depthAt(u: Double, v: Double): Float =
        if (u in 0.12..0.24) 1f else if ((u - .55) * (u - .55) / .02 + (v - .6) * (v - .6) / .12 < 1) .55f else .05f

    private val model = object : DepthModel {
        override fun warmUp() = Unit
        override fun predict(argb: IntArray, width: Int, height: Int): ApertureDepthMap {
            modelRuns++
            return ApertureDepthMap(width, height, FloatArray(width * height) { depthAt((it % width + .5) / width, (it / width + .5) / height) })
        }
    }

    private fun estimator() = ApertureDepthEstimator(model, { _, _, _ -> null }, { _, _ -> matte }, { clock }, direct)
    private fun engine(e: ApertureDepthEstimator = estimator()) = ApertureEngine(e, { clock }, { 7f }, direct)

    /** Dark room with lamps on the wall, seen in the encoded picture. */
    private val scene = Img(w, h).each { x, y, o ->
        val u = (x + .5) / w
        val v = (y + .5) / h
        val d = depthAt(u, v)
        val base = if (d > .9f) doubleArrayOf(.45, .2, .12) else if (d > .5f) doubleArrayOf(.5, .42, .36) else doubleArrayOf(.12, .13, .18)
        val t = if ((x / 6 + y / 6) % 2 == 0) 1.0 else .8
        for (c in 0..2) o[c] = base[c] * t
        for ((lx, ly) in LAMPS) {
            if (d > .1f) continue
            val r = sqrt(((x - lx) * (x - lx) + (y - ly) * (y - ly)).toDouble())
            val g = if (r < 2.6) 1.0 else .1 + .5 * exp(-(r - 2.6) / 4)
            for (c in 0..2) o[c] = max(o[c], g * doubleArrayOf(1.0, .97, .9)[c])
        }
        o[3] = 1.0
    }

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
        before = gpu.run { poolInUseBytes }
    }

    private fun Gpu.scene() = uploadFloats(w, h, scene.px)

    private fun params(a: ApertureParams) = RenderParams(aperture = a.copy(enabled = true), exposureSec = 1.0 / 30)

    private fun render(e: ApertureEngine, a: ApertureParams, iso: Float = 800f): Img? = gpu.run {
        scene().use { s -> e.apply(this, s, params(a), iso, false)?.use { Img(it.width, it.height, downloadFloats(it)) } }
    }

    private fun reference(a: ApertureParams): Img {
        val optics = ApertureOptics.resolve(a)
        val k = ApertureLightMap.LONG_EDGE.toFloat() / w
        val pw = (w * k).toInt()
        val ph = (h * k).toInt()
        val map = ApertureLightMap.detect(ApertureReference.probe(scene, pw, ph).px, pw, ph, ApertureLightMap.ev100(800f, 1.0 / 30))
        assertEquals("lamps found", LAMPS.size, map.lights.size)
        val lights = Img(pw, ph, FloatArray(pw * ph * 4) { if (it % 4 == 0) (map.mask[it / 4].toInt() and 255) / 255f else 0f })
        val turn = Math.toRadians(a.rotationDeg)
        val blurred = if (optics.blurFraction * w <= 1.5) null else {
            val (bw, bh) = ApertureOptics.bokehBuffer(w, h)
            val depth = model.predict(IntArray(0), 518, 392).normalized()
            val round = Math.round(optics.roundness * 100) / 100.0
            val mask = ApertureMask.bake(a.style.spec, round, Math.round(turn * 1000) / 1000.0)
            val m = matte?.let { p -> Img(p.width, p.height, FloatArray(p.width * p.height * 4) { p.confidences[it / 4] }) }
            ApertureReference.blur(
                scene, lights,
                ApertureReference.Bokeh(depth, depth.focusDisparity(a.uprightFocus, null).toDouble(), optics.blurFraction * bw, mask, optics.catEye, 600.0, m),
                bw, bh
            )
        }
        val stars = if (optics.rayStrength > .01) ApertureReference.stars(scene, lights, ApertureMask.rayDirections(a.style.spec, turn)) else null
        return ApertureReference.composite(scene, blurred, stars, optics.rayStrength, .0035 * sqrt(8.0), 7f)
    }

    private fun compare(what: String, a: Img, b: Img, worstAllowed: Double) {
        var worst = 0.0
        var sum = 0.0
        var at = 0
        for (i in a.px.indices) if (i % 4 != 3) {
            val d = abs(a.px[i] - b.px[i]) * 255.0
            sum += d
            if (d > worst) {
                worst = d
                at = i / 4
            }
        }
        Log.i("AuriAperture", "[TEST] $what worst %.2f at ${at % a.w},${at / a.w} mean %.4f".format(worst, sum / a.px.size * 4 / 3))
        assertTrue("$what: $worst at ${at % a.w},${at / a.w}", worst <= worstAllowed)
    }

    @Test
    fun everyStyleMatchesTheReference() {
        val e = engine()
        for (style in ApertureStyle.entries) {
            val a = ApertureParams(style = style, fStop = if (style.ordinal % 2 == 0) 1.2 else 2.8, creative = true, rotationDeg = style.ordinal * 7.0)
            compare(style.rawValue, render(e, a)!!, reference(a), 2.0)
        }
        assertNull(e.lastError)
        gpu.run { e.releaseGpuCaches() }
        assertEquals("GPU images left behind", before, gpu.run { poolInUseBytes })
    }

    @Test
    fun starsAlonePhysicalApertureAndPeople() {
        val e = engine()
        val f16 = ApertureParams(style = ApertureStyle.HEX6, fStop = 16.0)
        compare("f/16", render(e, f16)!!, reference(f16), 2.0)
        assertEquals("f/16 needs no depth", 0, modelRuns)
        val f4 = ApertureParams(style = ApertureStyle.OCT8, fStop = 4.0, focusX = .18, focusY = .5)
        compare("f/4, near focus", render(e, f4)!!, reference(f4), 2.0)
        matte = PersonMaskData(64, 48, FloatArray(64 * 48) { if (it % 64 in 28..44) .9f else 0f })
        val f12 = ApertureParams(fStop = 1.2, focusX = .55, focusY = .6)
        // A new engine: the first one remembers that nobody was in this picture
        compare("person", render(engine(), f12)!!, reference(f12), 2.0)
    }

    /** The network draws edges several texels wide and beside the real ones; a bright subject must not fray into the dark for that. */
    @Test
    fun softDepthEdgesLeaveNoGlow() {
        val size = 1200
        val edge = 600
        val soft = object : DepthModel {
            override fun warmUp() = Unit
            override fun predict(argb: IntArray, width: Int, height: Int) = ApertureDepthMap(width, height, FloatArray(width * height) {
                // 5 texels wide, its middle 1.5 texels inside the subject; a strip at the top gives the full range
                if (it / width < 8) 1f else .1f + .45f * (((it / width + .5f) - (edge.toFloat() / size * height + 1.5f)) / 5 + .5f).coerceIn(0f, 1f)
            })
        }
        val e = engine(ApertureDepthEstimator(soft, { _, _, _ -> null }, { _, _ -> null }, { clock }, direct))
        val picture = Img(size, size).each { _, y, o -> for (c in 0..2) o[c] = if (y < edge) .08 else .92 }
        val out = gpu.run {
            uploadFloats(size, size, picture.px).use { s ->
                e.apply(this, s, params(ApertureParams(fStop = 1.4, focusX = .5, focusY = .8, starburst = 0.0)), 50f, false)!!
                    .use { Img(size, size, downloadFloats(it)) }
            }
        }
        val glow = (edge - 40 until edge - 6).maxOf { y -> (400..800 step 7).maxOf { out.read(it, y, 1) } }
        val dim = (edge + 6 until edge + 40).minOf { y -> (400..800 step 7).minOf { out.read(it, y, 1) } }
        Log.i("AuriAperture", "[TEST] beside a soft edge: dark up to $glow, bright from $dim")
        assertTrue("glow $glow", glow < .12f)
        assertTrue("frayed to $dim", dim > .86f)
    }

    /** A sheet a little out of focus before a far, dark room: its outline must stay a straight line, not break into steps. */
    @Test
    fun slightlyBlurredEdgesStaySmooth() = straightOutline(.12f)

    @Test
    fun blurredEdgesStaySmooth() = straightOutline(.2f)

    /** The sheet's outline is [behind] further away than the focus. */
    private fun straightOutline(behind: Float) {
        val wide = 3200
        val high = 640
        fun line(y: Float) = 1700 + .6f * y
        val sheet = object : DepthModel {
            override fun warmUp() = Unit
            override fun predict(argb: IntArray, width: Int, height: Int) = ApertureDepthMap(width, height, FloatArray(width * height) {
                val x = (it % width + .5f) / width * wide
                val y = (it / width + .5f) / height * high
                val inside = ((line(y) - x) * width / wide + .5f).coerceIn(0f, 1f)
                // In focus on the left, a little behind that at the outline; a strip at the top gives the full range
                if (it / width < 10) 1f else inside * (.8f - behind * (x - 500) / 500).coerceIn(.8f - behind, .8f)
            })
        }
        val e = engine(ApertureDepthEstimator(sheet, { _, _, _ -> null }, { _, _ -> null }, { clock }, direct))
        val picture = Img(wide, high).each { x, y, o -> for (c in 0..2) o[c] = if (x + .5f < line(y + .5f)) .85 else .05 }
        val out = gpu.run {
            uploadFloats(wide, high, picture.px).use { s ->
                e.apply(this, s, params(ApertureParams(fStop = 1.2, focusX = .12, focusY = .5, starburst = 0.0)), 50f, false)!!
                    .use { Img(wide, high, downloadFloats(it)) }
            }
        }
        val beside = (100 until high - 100).map { y ->
            val x = (line(y + .5f).toInt() + 40 downTo 0).first { out.read(it, y, 1) > .45f }
            val a = out.read(x, y, 1)
            x + (a - .45f) / (a - out.read(x + 1, y, 1)) - line(y + .5f)
        }
        val wander = beside.max() - beside.min()
        val step = beside.zipWithNext { a, b -> abs(a - b) }.max()
        Log.i("AuriAperture", "[TEST] outline $behind behind the focus wanders by $wander px, steps $step px")
        assertTrue("outline wanders by $wander px", wander < 1.5f)
        assertTrue("steps of $step px", step < .3f)
    }

    /** The network draws a rounded or shiny rim as a long slope. It belongs to the sheet and must not blur into the room. */
    @Test
    fun roundedRimIsNotSmeared() {
        val wide = 3200
        val high = 640
        fun line(y: Float) = 1700 + .6f * y
        val sheet = object : DepthModel {
            override fun warmUp() = Unit
            override fun predict(argb: IntArray, width: Int, height: Int) = ApertureDepthMap(width, height, FloatArray(width * height) {
                val inward = (line((it / width + .5f) / height * high) - (it % width + .5f) / width * wide) * width / wide
                if (it / width < 10) 1f else if (inward > 0) .8f * (.55f + .45f * (inward / 9).coerceAtMost(1f)) else 0f
            })
        }
        val e = engine(ApertureDepthEstimator(sheet, { _, _, _ -> null }, { _, _ -> null }, { clock }, direct))
        val picture = Img(wide, high).each { x, y, o -> for (c in 0..2) o[c] = if (x + .5f < line(y + .5f)) .85 else .05 }
        val out = gpu.run {
            uploadFloats(wide, high, picture.px).use { s ->
                e.apply(this, s, params(ApertureParams(fStop = 1.2, focusX = .12, focusY = .5, starburst = 0.0)), 50f, false)!!
                    .use { Img(wide, high, downloadFloats(it)) }
            }
        }
        fun at(d: Int) = (100 until high - 100).map { out.read((line(it + .5f) + d).toInt(), it, 1) }.average()
        Log.i("AuriAperture", "[TEST] rounded rim: ${at(20)} beside it, ${at(-12)} on it")
        assertEquals("light of the rim on the room", .05, at(20), .03)
        assertEquals("the rim itself", .85, at(-12), .03)
    }

    @Test
    fun offAndSharpLeaveThePictureAlone() {
        val e = engine()
        gpu.run {
            scene().use {
                assertNull(e.apply(this, it, RenderParams(), 100f, false))
                assertNull("f/16 in daylight without rays", e.apply(this, it, params(ApertureParams(fStop = 16.0, starburst = 0.0)), 100f, false))
            }
        }
        val out = render(e, ApertureParams(fStop = 1.2, focusX = .55, focusY = .6), iso = 50f)!! // hardly any grain
        // In the focal plane nothing changes at all; the wall loses its checks
        var worst = 0f
        for (y in 165..195) for (x in 205..235) for (c in 0..2) worst = max(worst, abs(out.read(x, y, c) - scene.read(x, y, c)))
        assertTrue("subject changed by $worst", worst < .5f / 255)
        fun spread(i: Img) = (320..380).map { i.read(it, 270, 1) }.let { it.max() - it.min() }
        assertTrue("${spread(out)} of ${spread(scene)}", spread(out) < spread(scene) * .6f)
    }

    @Test
    fun rowsOfALargePhotoEqualTheWhole() {
        // Large enough that the half-size copy still feeds full-size blur and star layers, as with 50 MP
        val big = 3200
        val tall = 2400
        val e = engine()
        val p = params(ApertureParams(fStop = 1.2, style = ApertureStyle.HEX6, creative = true))
        gpu.run {
            scene().use { s ->
                CiOps.lanczosScale(this, s, outputWidth = big, outputHeight = tall).use { photo ->
                    val source = object : GradeSource {
                        override val width = big
                        override val height = tall
                        override fun rows(gpu: Gpu, y0: Int, y1: Int): GpuImage = CiOps.crop(gpu, photo, 0, y0, big, y1 - y0)
                    }
                    fun GpuImage.part(y0: Int) = CiOps.crop(this@run, this, 0, y0, big, 150).use { Img(big, 150, downloadFloats(it)) }
                    e.lens(this, source, p, 800f)!!.use { lens ->
                        val whole = e.apply(this, photo, p, 800f, false)!!
                        val all = lens.rows(this, 0, tall)
                        try {
                            for (y0 in intArrayOf(0, 450, 607, 2250)) {
                                val rows = lens.rows(this, y0, y0 + 150).use { Img(big, 150, downloadFloats(it)) }
                                compare("rows $y0", rows, all.part(y0), 0.01)
                                // Analyzed at half size, only the rims of lamp discs may move, by a fraction of a pixel
                                val direct = whole.part(y0)
                                val off = (0 until big * 150).count { i -> (0..2).any { abs(rows.px[i * 4 + it] - direct.px[i * 4 + it]) * 255 > 2 } }
                                Log.i("AuriAperture", "[TEST] half-size analysis: %.3f %% of pixels differ by more than 2".format(off / 4800.0))
                                assertTrue("$off", off < 4800)
                                compare("half-size analysis $y0", rows, direct, 40.0)
                            }
                        } finally {
                            whole.close()
                            all.close()
                        }
                    }
                }
            }
        }
        assertNull(e.lastError)
    }

    @Test
    fun viewfinderNeverWaitsAndCatchesUp() {
        val est = estimator()
        val e = engine(est)
        // Phone turned to landscapeLeft: the picture arrives sideways, the network sees it upright
        val p = params(ApertureParams(fStop = 1.2, style = ApertureStyle.HEX6, creative = true, orientation = 1))
        fun frame(): Boolean = gpu.run {
            scene().use { s -> e.apply(this, s, p, 800f, true)?.use { true } ?: false }
        }.also { clock += 33 }
        assertTrue("no scene yet", !frame())
        assertEquals("first frame only hands over", 0, modelRuns)
        frame()
        assertEquals(1, modelRuns)
        assertTrue("effect within three frames", frame())
        repeat(30) { assertTrue(frame()) }
        assertTrue("$modelRuns runs in 33 frames", modelRuns in 6..9)
        clock += 5000
        assertTrue("stale scene is dropped", !frame())
        e.resetLiveCaches()
        gpu.run { e.releaseGpuCaches() }
        assertEquals("GPU images left behind", before, gpu.run { poolInUseBytes })
        assertNull(e.lastError)
    }

    @Test
    fun slowModelStillDelivers() {
        val waiting = ArrayDeque<Runnable>()
        val est = ApertureDepthEstimator(model, { _, _, _ -> null }, { _, _ -> null }, { clock }, { waiting.add(it) })
        fun next(): ApertureDepthEstimator.Scene? = gpu.run { scene().use { est.previewScene(this, it, ApertureParams(enabled = true)) } }.also { clock += 100 }
        repeat(40) { assertNull(next()) }
        assertEquals("only one estimate at a time", 1, waiting.size)
        waiting.removeFirst().run()
        assertNotNull(next())
        est.resetPreview()
        assertNull(next())
        est.resetPreview()
    }

    @Test
    fun depthCameraSetsTheScale() {
        val est = estimator()
        val seen = ArrayList<Boolean>()
        est.onDepthSensorChange = { seen.add(it) }
        val dioptre = ApertureDepthMap(160, 120, FloatArray(160 * 120) { depthAt((it % 160 + .5) / 160, (it / 160 + .5) / 120) + .3f })
        gpu.run {
            scene().use { s ->
                val a = ApertureParams(enabled = true, focusX = .55, focusY = .6)
                val still = est.analyzeStill(this, s, a.copy(metricDepth = dioptre))!!
                assertTrue(still.metric)
                assertEquals(.85f / 1.2f, still.focus, .02f)
                repeat(2) {
                    est.submitDepthFrame(dioptre, 0)
                    est.previewScene(this, s, a)
                }
                assertTrue(est.previewScene(this, s, a)!!.metric)
            }
        }
        assertEquals(listOf(true), seen)
        clock += 1000
        assertNull("stale", est.recentDepthFrame(0))
        est.clearDepthSensor()
        assertEquals(listOf(true, false), seen)
        est.resetPreview()
    }

    @After
    fun matteOff() {
        matte = null
    }

    private companion object {
        val LAMPS = listOf(330 to 60, 370 to 130, 160 to 50, 30 to 60)
    }
}
