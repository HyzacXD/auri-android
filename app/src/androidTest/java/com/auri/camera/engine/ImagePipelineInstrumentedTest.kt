package com.auri.camera.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.aperture.ApertureParams
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.ColorAdjust
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.FrameStyle
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.PaletteSelection
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SceneTier
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class ImagePipelineInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var pipeline: ImagePipeline
    private var usedBefore = 0L

    @Before
    fun setUp() {
        GpuContext.init(context)
        pipeline = ImagePipeline.getInstance(context)
        usedBefore = GpuContext.stills.run { poolInUseBytes }
    }

    @After
    fun tearDown() {
        val left = GpuContext.stills.run { poolInUseBytes } - usedBefore
        assertTrue("$left bytes of GPU images were never closed", left <= 0)
        pipeline.apertureHook = null
        pipeline.customNeuralStyleEngine = null
    }

    /** Smooth light, texture, chroma noise, hard edges and small lamps; [dark] scales it to a night scene. */
    private fun scene(w: Int, h: Int, dark: Float = 1f): Bitmap {
        val px = IntArray(w * h)
        var seed = 12345
        for (y in 0 until h) for (x in 0 until w) {
            seed = seed * 1103515245 + 12345
            val n = ((seed ushr 16 and 255) - 128) / 128f * 0.05f
            val n2 = ((seed ushr 8 and 255) - 128) / 128f * 0.05f
            val gx = x.toFloat() / w
            val gy = y.toFloat() / h
            var r = 0.15f + 0.6f * gx + 0.08f * sin(x * 0.21f) + n
            var g = 0.20f + 0.4f * gy + 0.08f * sin(y * 0.17f + x * 0.05f) + n2
            var b = 0.55f - 0.35f * gx * gy - n
            if ((x / 97 + y / 61) % 5 == 0) {
                r *= 0.4f
                g *= 0.7f
            }
            r *= dark
            g *= dark
            b *= dark
            if ((x % 311) < 14 && (y % 173) < 14) {
                r = 1f
                g = 0.96f
                b = 0.9f
            }
            fun i(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            px[y * w + x] = Color.rgb(i(r), i(g), i(b))
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun maxDiff(a: IntArray, b: IntArray): Int {
        assertEquals(a.size, b.size)
        var m = 0
        for (i in a.indices) for (s in intArrayOf(0, 8, 16)) m = max(m, abs((a[i] shr s and 255) - (b[i] shr s and 255)))
        return m
    }

    private fun grade(src: Bitmap, p: RenderParams, iso: Float = 100f): IntArray = GpuContext.stills.run {
        upload(src).use { img -> pipeline.applyGrading(this, img, p, iso).use { download(it).pixels() } }
    }

    // MARK: - Strips

    /** Wide enough for glow radii of a real large photo, low enough for the emulator. */
    private fun assertStripsMatch(name: String, p: RenderParams, iso: Float, dark: Float, expectedPasses: Int) {
        val src = scene(4096, 700, dark)
        // Each picture takes the next grain seed, so both sides start from the same one
        val stills = GpuContext.stills
        val engine = LeicaApkEngine.shared
        while (engine.nextMadridFrameNumber() != 41f) Unit
        val whole = grade(src, p, iso)
        while (engine.nextMadridFrameNumber() != 41f) Unit
        var passes = -1
        val strips = stills.run {
            pipeline.gradeInStrips(this, BitmapSource(src, Rect(0, 0, src.width, src.height)), p, iso, coreRows = 192) {
                passes = it
            }
        }.pixels()
        val diff = maxDiff(whole, strips)
        assertTrue("$name: strips differ from the whole image by $diff/255", diff <= 1)
        assertEquals("$name: measuring passes", expectedPasses, passes)
        assertTrue("$name: nothing happened", maxDiff(src.pixels(), whole) > 3)
    }

    private val everything = ColorAdjust(
        contrast = 12.0, temperature = 9.0, tint = -6.0, saturation = 8.0, sharpness = 60.0,
        vignetteBoost = 25.0, grainBoost = 40.0, halationBoost = 60.0
    )

    @Test
    fun stripsMatch_neuralM9WithAllEffects() = assertStripsMatch(
        "m9", RenderParams(
            filterKey = "leica_m9_neural", authenticLighting = true, adjust = everything, exposureEV = 0.3,
            palette = PaletteSelection(tone = 20.0, color = -15.0)
        ), 100f, 1f, expectedPasses = 6 // scene, light, neural scene, network, reference tone, halation
    )

    @Test
    fun stripsMatch_nightStackPortrait() = assertStripsMatch(
        "night", RenderParams(filterKey = "pstyle_vintage".takeIf { k -> LutCatalog.shared.byKey(k).key == k } ?: firstPortrait(),
            isNightStack = true, sceneTier = SceneTier.DARK, adjust = ColorAdjust(grainBoost = 50.0, vignetteBoost = 30.0)),
        1600f, 0.25f, expectedPasses = 3 // scene, noise, person mask
    )

    @Test
    fun stripsMatch_monopan() = assertStripsMatch(
        "m3", RenderParams(filterKey = "leica_m3_monopan"), 800f, 0.6f, expectedPasses = 3 // scene, noise, neural scene
    )

    @Test
    fun stripsMatch_cameraLookWithLeicaStyle() = assertStripsMatch(
        "look", RenderParams(filterKey = "cl_ricoh_gr3", leicaStyle = LeicaGlobalStyle.AUTHENTIC), 100f, 1f,
        expectedPasses = 1
    )

    @Test
    fun stripsMatch_softGlow() = assertStripsMatch(
        "glow", RenderParams(filterKey = "leica_90_soft"), 100f, 1f, expectedPasses = 2 // scene, bloom
    )

    @Test
    fun stripsMatch_adaptiveLeicaColor() = assertStripsMatch(
        "v3", RenderParams(filterKey = "lv3_2"), 100f, 1f, expectedPasses = 2 // scene, reference tone
    )

    private fun firstPortrait() =
        LutCatalog.shared.all().first { LeicaFilterPipeline.resolve(it) == LeicaFilterPipeline.PortraitLeica }.key

    // MARK: - Stages

    @Test
    fun untouchedOriginalIsBitExact() {
        val src = scene(320, 200)
        assertArrayEquals(src.pixels(), grade(src, RenderParams()))
    }

    @Test
    fun exposureIsInLinearStops() {
        val src = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(100, 60, 30)) }
        val out = grade(src, RenderParams(exposureEV = 1.0))[0]
        fun oneStop(v: Int): Int {
            val c = v / 255.0
            val lin = 2 * if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            return ((if (lin <= 0.0031308) lin * 12.92 else 1.055 * lin.pow(1 / 2.4) - 0.055) * 255 + 0.5).toInt()
        }
        assertEquals(oneStop(100).toFloat(), Color.red(out).toFloat(), 1f)
        assertEquals(oneStop(60).toFloat(), Color.green(out).toFloat(), 1f)
        assertEquals(oneStop(30).toFloat(), Color.blue(out).toFloat(), 1f)
    }

    /** Rebuilds the full-resolution Authentic look from engine calls in the order of `applyAuthenticLeicaApkLook`. */
    @Test
    fun authenticStyleRunsTheIosStages() {
        val src = scene(400, 300)
        val got = grade(src, RenderParams(leicaStyle = LeicaGlobalStyle.AUTHENTIC))
        while (LeicaApkEngine.shared.nextMadridFrameNumber() != 0f) Unit
        val expected = GpuContext.stills.run {
            val leica = LeicaApkEngine.shared
            val s = 0.90
            val img = upload(src)
            val m = leica.analyzeScene(this, img, 100f, 1.0 / 120, 1.8)
            var x: GpuImage = img
            fun step(next: (GpuImage) -> GpuImage) {
                val out = next(x)
                x.close()
                x = out
            }
            step { i -> leica.applyFilmInput(this, i, m, 100f).use { CiOps.dissolve(this, i, it, (s * 0.85).toFloat()) } }
            step { CiOps.colorCube(this, it, leica.b43Cube!!.uploadLut3D(this), (s * 0.85).toFloat()) }
            step { i -> leica.applyLeicaDaylight(this, i, m).use { CiOps.dissolve(this, i, it, (s * 0.78).toFloat()) } }
            step {
                LeicaParamsShadingEngine.shared.applyAdaptiveLookupAndShading(
                    this, it, useM3 = false, metrics = m, zoomRatio = 1f, lutStrength = (0.25 * s).toFloat(),
                    shadingStrength = (0.55 * s).toFloat()
                )
            }
            step { LeicaIpeAeEngine.getInstance(context).applyIpeColorAndGamma(this, it, m, 1f, (0.22 * s).toFloat()) }
            step { leica.applyMadridFinish(this, it, 0.62f, 0f) }
            x.use { download(it).pixels() }
        }
        val diff = maxDiff(expected, got)
        assertTrue("differs by $diff", diff <= 1)
    }

    @Test
    fun adaptiveReferenceToneIsConnectedToTheNeuralLook() {
        val hook = LeicaApkEngine.shared.adaptiveReferenceToneHook!!
        val strengths = ArrayList<Double>()
        LeicaApkEngine.shared.adaptiveReferenceToneHook = { g, i, m, s -> strengths += s; hook(g, i, m, s) }
        try {
            val src = scene(320, 240)
            val with = grade(src, RenderParams(filterKey = "leica_m9_neural"))
            grade(src, RenderParams(filterKey = "leica_m9_vibrant"))
            assertEquals(listOf(0.55, 0.42), strengths)
            LeicaApkEngine.shared.adaptiveReferenceToneHook = null
            val without = grade(src, RenderParams(filterKey = "leica_m9_neural"))
            assertTrue("reference tone changes nothing", maxDiff(with, without) > 3)
        } finally {
            LeicaApkEngine.shared.adaptiveReferenceToneHook = hook
        }
    }

    @Test
    fun savedRecipeEqualsItsParts() {
        val src = scene(320, 240)
        val recipe = com.auri.camera.model.SavedPreset(
            "t_${System.nanoTime()}", "t", "leica_sepia", 0.8, 0, PaletteSelection(tone = 30.0), ColorAdjust(contrast = 20.0)
        )
        LutCatalog.shared.saveUserPreset(recipe)
        try {
            val a = grade(src, RenderParams(filterKey = "preset_${recipe.id}", filterStrength = 0.5))
            val b = grade(
                src, RenderParams(
                    filterKey = "leica_sepia", filterStrength = 0.4, palette = PaletteSelection(tone = 30.0),
                    adjust = ColorAdjust(contrast = 20.0)
                )
            )
            assertTrue(maxDiff(a, b) <= 1)
        } finally {
            LutCatalog.shared.deleteCustomEntry(LutCatalog.shared.byKey("preset_${recipe.id}"))
        }
    }

    @Test
    fun everyFilterChangesThePictureInBothPaths() {
        val src = scene(160, 120)
        val before = src.pixels()
        for (isPreview in listOf(false, true)) {
            (if (isPreview) GpuContext.preview else GpuContext.stills).run {
                upload(src).use { img ->
                    val used = poolInUseBytes
                    for (entry in LutCatalog.shared.all()) {
                        if (entry.key == "original" || entry.savedPreset != null) continue
                        val out = pipeline.applyGrading(this, img, RenderParams(filterKey = entry.key), 100f, isPreview)
                        val diff = maxDiff(before, out.use { download(it) }.pixels())
                        assertTrue("${entry.key} preview=$isPreview does nothing", diff > 1)
                        assertEquals("${entry.key} preview=$isPreview leaks", used, poolInUseBytes)
                    }
                }
            }
        }
    }

    @Test
    fun viewfinderFramesReuseTextures() = GpuContext.preview.run {
        upload(scene(640, 480)).use { img ->
            val p = RenderParams(
                filterKey = "leica_vibrant", leicaStyle = LeicaGlobalStyle.AUTHENTIC, authenticLighting = true,
                adjust = ColorAdjust(contrast = 10.0), palette = PaletteSelection(10.0, 10.0)
            )
            repeat(5) { pipeline.applyGrading(this, img, p, isPreview = true).close() }
            val total = poolCachedBytes + poolInUseBytes
            repeat(40) { pipeline.applyGrading(this, img, p, isPreview = true).close() }
            assertEquals(total, poolCachedBytes + poolInUseBytes)
        }
    }

    // MARK: - Crop, aperture hook, rendering

    @Test
    fun cropFollowsTheLongEdge() {
        fun size(w: Int, h: Int, b: CaptureBody) = ImagePipeline.cropToBody(w, h, b).let { it.width() to it.height() }
        assertEquals(4032 to 1489, size(4032, 3024, CaptureBody.XPAN))
        assertEquals(1489 to 4032, size(3024, 4032, CaptureBody.XPAN))
        assertEquals(3024 to 3024, size(4032, 3024, CaptureBody.RATIO_11))
        assertEquals(4032 to 3024, size(4032, 3024, CaptureBody.PHOTO_43))
        assertEquals(4032 to 2268, size(4032, 3024, CaptureBody.RATIO_169))
        // 767.5 rows from the bottom round up to 768, so 767 remain above
        assertEquals(Rect(0, 767, 4032, 2256), ImagePipeline.cropToBody(4032, 3024, CaptureBody.XPAN))
        assertEquals(Rect(0, 0, 1, 1), ImagePipeline.cropToBody(1, 1, CaptureBody.XPAN))
    }

    @Test
    fun apertureRunsFirstAndGetsTheValuesOfThePhoto() {
        var seen: RenderParams? = null
        var seenIso = 0f
        pipeline.apertureHook = ApertureHook { gpu: Gpu, input: GpuImage, p: RenderParams, iso: Float, _: Boolean ->
            seen = p
            seenIso = iso
            CiOps.colorMatrix(gpu, input, rVector = floatArrayOf(0f, 0f, 0f, 0f))
        }
        val exif = ExifMetadata(exposureTime = 0.5, fNumber = 2.4, iso = 400, focusMirrored = true)
        val params = RenderParams(aperture = ApertureParams(enabled = true, focusX = 0.2, focusY = 0.6))
        val out = GpuContext.stills.run { pipeline.renderFull(this, scene(200, 150), params, exif) }
        assertEquals(0, Color.red(out.getPixel(50, 50)))
        assertEquals(0.5, seen!!.exposureSec, 0.0)
        assertEquals(2.4, seen!!.lensAperture, 0.0)
        assertEquals(0.8, seen!!.aperture.focusX!!, 1e-9)
        assertEquals(400f, seenIso, 0f)
    }

    @Test
    fun renderCropsGradesAndFrames() {
        val src = scene(1200, 900)
        val p = RenderParams(
            filterKey = "leica_sepia", body = CaptureBody.XPAN, frameStyle = FrameStyle.LEICA_CLASSIC_WHITE, showLunaBadge = true
        )
        GpuContext.stills.run {
            val plain = pipeline.renderFull(this, src, p, ExifMetadata(), applyFrame = false)
            assertEquals(1200 to 443, plain.width to plain.height)
            val framed = pipeline.renderFull(this, src, p, ExifMetadata())
            assertEquals(1200, framed.width)
            assertTrue(framed.height > 443)
            assertArrayEquals(plain.pixels(), Bitmap.createBitmap(framed, 0, 0, 1200, 443).pixels())
        }
    }

    @Test
    fun doubleExposureCoversTheSmallerPicture() {
        val a = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 0, 0)) }
        val b = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(0, 100, 0)) }
        val out = ImagePipelinePhotos.blendDoubleExposure(a, b)
        assertEquals(200 to 150, out.width to out.height)
        val c = out.getPixel(100, 75)
        assertEquals(ImagePipelinePhotos.blended(200, 0), Color.red(c))
        assertEquals(ImagePipelinePhotos.blended(0, 100), Color.green(c))
        assertEquals(0, Color.blue(c))
    }
}
