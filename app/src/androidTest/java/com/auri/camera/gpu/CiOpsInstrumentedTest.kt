package com.auri.camera.gpu

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Instrumented verification of every `CiOps` filter at BOTH:
 * 1. Identity settings (output equals input within half-float tolerance).
 * 2. One hand-computed non-identity test value.
 */
@RunWith(AndroidJUnit4::class)
class CiOpsInstrumentedTest {

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private fun run1px(
        r: Float, g: Float, b: Float, a: Float = 1f,
        op: Gpu.(GpuImage) -> GpuImage
    ): FloatArray = GpuContext.stills.run {
        uploadFloats(1, 1, floatArrayOf(r, g, b, a), Fmt.RGBA16F).use { src ->
            op(src).use { out -> downloadFloats(out) }
        }
    }

    private fun assertRgba(expected: FloatArray, actual: FloatArray, tol: Float = 0.005f) {
        assertEquals("R", expected[0], actual[0], tol)
        assertEquals("G", expected[1], actual[1], tol)
        assertEquals("B", expected[2], actual[2], tol)
        assertEquals("A", expected[3], actual[3], tol)
    }

    @Test
    fun colorControlsIdentityAndHandComputed() {
        val id = run1px(0.8f, 0.4f, 0.2f) { CiOps.colorControls(this, it) }
        assertRgba(floatArrayOf(0.8f, 0.4f, 0.2f, 1f), id)

        // Hand-computed: luma = 0.2126*0.8 + 0.7152*0.4 + 0.0722*0.2 = 0.4706
        // sat=0 -> (0.4706, 0.4706, 0.4706); contrast=2, bright=0.1 -> (0.4706-0.5)*2 + 0.6 = 0.5412
        val out = run1px(0.8f, 0.4f, 0.2f) {
            CiOps.colorControls(this, it, saturation = 0f, brightness = 0.1f, contrast = 2.0f)
        }
        assertRgba(floatArrayOf(0.5412f, 0.5412f, 0.5412f, 1f), out)
    }

    @Test
    fun colorMatrixIdentityAndHandComputed() {
        val id = run1px(0.3f, 0.6f, 0.9f) { CiOps.colorMatrix(this, it) }
        assertRgba(floatArrayOf(0.3f, 0.6f, 0.9f, 1f), id)

        // Hand-computed: halation threshold (gain=2.8, bias=-1.85) on (0.2, 0.8, 1.0):
        // R: max(0, 2.8*0.2 - 1.85) = 0.0; G: 2.8*0.8 - 1.85 = 0.39; B: 2.8*1.0 - 1.85 = 0.95; A: 0.5
        val out = run1px(0.2f, 0.8f, 1.0f) {
            CiOps.colorMatrix(
                this, it,
                rVector = floatArrayOf(2.8f, 0f, 0f, 0f),
                gVector = floatArrayOf(0f, 2.8f, 0f, 0f),
                bVector = floatArrayOf(0f, 0f, 2.8f, 0f),
                aVector = floatArrayOf(0f, 0f, 0f, 0.5f),
                biasVector = floatArrayOf(-1.85f, -1.85f, -1.85f, 0f)
            )
        }
        assertRgba(floatArrayOf(0.0f, 0.39f, 0.95f, 0.5f), out)
    }

    @Test
    fun exposureAdjustIdentityAndHandComputed() {
        val id = run1px(0.25f, 0.5f, 0.75f) { CiOps.exposureAdjust(this, it, ev = 0f) }
        assertRgba(floatArrayOf(0.25f, 0.5f, 0.75f, 1f), id)

        // +1 EV doubles RGB (including extended range > 1.0!)
        val out = run1px(0.25f, 0.5f, 0.75f) { CiOps.exposureAdjust(this, it, ev = 1.0f) }
        assertRgba(floatArrayOf(0.5f, 1.0f, 1.5f, 1f), out)
    }

    @Test
    fun gammaAdjustIdentityAndHandComputed() {
        val id = run1px(0.0f, 0.5f, 0.8f) { CiOps.gammaAdjust(this, it, power = 1f) }
        assertRgba(floatArrayOf(0.0f, 0.5f, 0.8f, 1f), id)

        // power=2.0: 0^2 = 0 (guards pow(0,2) NaN!), 0.5^2 = 0.25, 0.8^2 = 0.64
        val out = run1px(0.0f, 0.5f, 0.8f) { CiOps.gammaAdjust(this, it, power = 2.0f) }
        assertRgba(floatArrayOf(0.0f, 0.25f, 0.64f, 1f), out)
    }

    @Test
    fun vibranceIdentityAndHandComputed() {
        val id = run1px(0.3f, 0.4f, 0.5f) { CiOps.vibrance(this, it, amount = 0f) }
        assertRgba(floatArrayOf(0.3f, 0.4f, 0.5f, 1f), id)

        // Hand-computed on cool muted blue (0.3, 0.4, 0.5) where r < g < b (skinProtect = 1.0):
        // luma = 0.2126*0.3 + 0.7152*0.4 + 0.0722*0.5 = 0.38596
        // sat = 0.5 - 0.3 = 0.2; scale = 1 + 0.5 * (1 - 0.2) = 1.4
        // out = luma + (rgb - luma) * 1.4 = (0.26558, 0.40562, 0.54562)
        val out = run1px(0.3f, 0.4f, 0.5f) { CiOps.vibrance(this, it, amount = 0.5f) }
        assertRgba(floatArrayOf(0.2656f, 0.4056f, 0.5456f, 1f), out)
    }

    @Test
    fun toneCurveIdentityAndHandComputed() {
        val id = run1px(0.15f, 0.5f, 0.85f) { CiOps.toneCurve(this, it) }
        assertRgba(floatArrayOf(0.15f, 0.5f, 0.85f, 1f), id)

        // Raised midpoint (0.5 -> 0.75) passes exactly through every knot!
        val out = run1px(0.0f, 0.5f, 1.0f) {
            CiOps.toneCurve(
                this, it,
                p0 = Point2F(0f, 0f),
                p1 = Point2F(0.25f, 0.4f),
                p2 = Point2F(0.5f, 0.75f),
                p3 = Point2F(0.75f, 0.9f),
                p4 = Point2F(1f, 0.98f)
            )
        }
        assertRgba(floatArrayOf(0.0f, 0.75f, 0.98f, 1f), out)
    }

    @Test
    fun temperatureAndTintIdentityAndHandComputed() {
        val id = run1px(0.4f, 0.5f, 0.6f) {
            CiOps.temperatureAndTint(this, it, 6500f, 0f, 6500f, 0f)
        }
        assertRgba(floatArrayOf(0.4f, 0.5f, 0.6f, 1f), id)

        // Hand-computed Bradford matrix for leica_blue (6500, 0) -> (9300, 0) on (0.5, 0.5, 0.5)
        val mat = TemperatureTintMath.adaptationMatrixColumnMajor(6500f, 0f, 9300f, 0f)
        val expectedRgb = TemperatureTintMath.applyLinearRgb(mat, 0.5f, 0.5f, 0.5f)
        val out = run1px(0.5f, 0.5f, 0.5f) {
            CiOps.temperatureAndTint(this, it, 6500f, 0f, 9300f, 0f)
        }
        assertRgba(floatArrayOf(expectedRgb[0], expectedRgb[1], expectedRgb[2], 1f), out, tol = 0.008f)
        assertTrue("Expected cooler blue shift", out[2] > out[0] + 0.05f)
    }

    @Test
    fun sepiaToneIdentityAndHandComputed() {
        val id = run1px(0.8f, 0.4f, 0.2f) { CiOps.sepiaTone(this, it, intensity = 0f) }
        assertRgba(floatArrayOf(0.8f, 0.4f, 0.2f, 1f), id)

        // Hand-computed at intensity=1.0 on (0.8, 0.4, 0.2):
        // R = 0.393*0.8 + 0.769*0.4 + 0.189*0.2 = 0.6598
        // G = 0.349*0.8 + 0.686*0.4 + 0.168*0.2 = 0.5872
        // B = 0.272*0.8 + 0.534*0.4 + 0.131*0.2 = 0.4574
        val out = run1px(0.8f, 0.4f, 0.2f) { CiOps.sepiaTone(this, it, intensity = 1.0f) }
        assertRgba(floatArrayOf(0.6598f, 0.5872f, 0.4574f, 1f), out)
    }

    @Test
    fun sharpenLuminanceIdentityAndHandComputed() {
        // 5x1 horizontal impulse: [0.2, 0.2, 0.8, 0.2, 0.2]
        val w = 5
        val pixels = FloatArray(w * 4) { i ->
            val x = i / 4
            val ch = i % 4
            if (ch == 3) 1f else if (x == 2) 0.8f else 0.2f
        }
        GpuContext.stills.run {
            uploadFloats(w, 1, pixels, Fmt.RGBA16F).use { src ->
                // Identity at sharpness = 0
                CiOps.sharpenLuminance(this, src, sharpness = 0f, radius = 1.6f).use { id ->
                    val got = downloadFloats(id)
                    assertEquals(0.8f, got[2 * 4], 0.005f)
                    assertEquals(0.2f, got[0], 0.005f)
                }

                // Hand-computed at sharpness = 1.0, radius = 1.0 (sigma = 0.5):
                // Discrete Gaussian weights for sigma=0.5: w0 ~ 0.78657, w1 ~ 0.10648, w2 ~ 0.00026
                // At center pixel x=2: blurred = 0.78657*0.8 + (1 - 0.78657)*0.2 = 0.67194
                // sharpened = 0.8 + 1.0 * (0.8 - 0.67194) = 0.92806
                val weights = GaussianKernel.discreteWeights(0.5f)
                val expectedBlur = weights[0] * 0.8f + (1f - weights[0]) * 0.2f
                val expectedSharp = 0.8f + (0.8f - expectedBlur)
                CiOps.sharpenLuminance(this, src, sharpness = 1.0f, radius = 1.0f).use { sh ->
                    val got = downloadFloats(sh)
                    assertEquals(expectedSharp, got[2 * 4], 0.01f)
                }
            }
        }
    }

    @Test
    fun gaussianBlurIdentityAndHandComputed() {
        // 7x1 impulse at x=3
        val w = 7
        val pixels = FloatArray(w * 4) { i ->
            val x = i / 4
            val ch = i % 4
            if (ch == 3) 1f else if (x == 3) 1.0f else 0.0f
        }
        GpuContext.stills.run {
            uploadFloats(w, 1, pixels, Fmt.RGBA16F).use { src ->
                // Identity at radius = 0
                CiOps.gaussianBlur(this, src, radius = 0f).use { id ->
                    val got = downloadFloats(id)
                    assertEquals(1.0f, got[3 * 4], 0.004f)
                    assertEquals(0.0f, got[2 * 4], 0.004f)
                }

                // Hand-computed sigma = 1.0: center equals w[0], neighbor x=2 equals w[1]
                val w1 = GaussianKernel.discreteWeights(1.0f)
                CiOps.gaussianBlur(this, src, radius = 1.0f).use { blurred ->
                    val got = downloadFloats(blurred)
                    assertEquals(w1[0], got[3 * 4], 0.008f)
                    assertEquals(w1[1], got[2 * 4], 0.008f)
                    assertEquals(w1[1], got[4 * 4], 0.008f)
                }
            }
        }
    }

    @Test
    fun bilinearResizeUpscaleReplicatesEdges() {
        // 2x1 -> 8x1: srcPos = (x + 0.5) / 4 - 0.5, so x = 0, 1 lie before the first pixel centre and
        // x = 6, 7 after the last one; both sides must replicate the edge pixel.
        val out = GpuContext.stills.run {
            uploadFloats(2, 1, floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f, 1f, 1f), Fmt.RGBA16F).use { src ->
                image(8, 1, Fmt.RGBA16F).use { dst ->
                    dispatch("ci_bilinear_resize.comp", listOf(dst), listOf(src))
                    barrier()
                    downloadFloats(dst)
                }
            }
        }
        val expected = floatArrayOf(0f, 0f, 0.125f, 0.375f, 0.625f, 0.875f, 1f, 1f)
        for (x in 0 until 8) assertEquals("x=$x", expected[x], out[x * 4], 0.002f)
    }

    @Test
    fun bloomIdentityAndHandComputed() {
        val id = run1px(0.8f, 0.8f, 0.8f) { CiOps.bloom(this, it, radius = 4f, intensity = 0f) }
        assertRgba(floatArrayOf(0.8f, 0.8f, 0.8f, 1f), id)

        // Uniform 0.8 image: blurred = 0.8 -> glow = 0.8^2 * 0.5 = 0.32
        // screen = 1 - (1 - 0.8) * (1 - 0.32) = 1 - 0.2 * 0.68 = 0.864
        val out = run1px(0.8f, 0.8f, 0.8f) { CiOps.bloom(this, it, radius = 2f, intensity = 0.5f) }
        assertRgba(floatArrayOf(0.864f, 0.864f, 0.864f, 1f), out)
    }

    @Test
    fun highlightShadowAdjustIdentityAndHandComputed() {
        val id = run1px(0.2f, 0.5f, 0.9f) {
            CiOps.highlightShadowAdjust(this, it, shadowAmount = 0f, highlightAmount = 1f)
        }
        assertRgba(floatArrayOf(0.2f, 0.5f, 0.9f, 1f), id)

        // Hand-computed shadow lift on grey (0.2, 0.2, 0.2), shadow=0.5, highlight=1.0:
        // gain = 2^(0.5 * 1.2 * (1 - 0.2)^2) = 2^(0.384) = 1.30495 -> 0.2 * 1.30495 = 0.26099
        val expectedShadow = (0.2 * 2.0.pow(0.5 * 1.2 * 0.64)).toFloat()
        val lifted = run1px(0.2f, 0.2f, 0.2f) {
            CiOps.highlightShadowAdjust(this, it, shadowAmount = 0.5f, highlightAmount = 1.0f)
        }
        assertRgba(floatArrayOf(expectedShadow, expectedShadow, expectedShadow, 1f), lifted)

        // Hand-computed highlight recovery on grey (0.9, 0.9, 0.9), shadow=0.0, highlight=0.5 (h=0.5):
        // gain = 2^(-0.5 * 0.85 * 0.81) = 2^(-0.34425) = 0.78772 -> 0.9 * 0.78772 = 0.70895
        val expectedHl = (0.9 * 2.0.pow(-0.5 * 0.85 * 0.81)).toFloat()
        val recovered = run1px(0.9f, 0.9f, 0.9f) {
            CiOps.highlightShadowAdjust(this, it, shadowAmount = 0.0f, highlightAmount = 0.5f)
        }
        assertRgba(floatArrayOf(expectedHl, expectedHl, expectedHl, 1f), recovered)
    }

    @Test
    fun screenBlendIdentityAndHandComputed() {
        GpuContext.stills.run {
            uploadFloats(1, 1, floatArrayOf(0.4f, 0.5f, 0.8f, 1f), Fmt.RGBA16F).use { bg ->
                // Identity: black foreground
                uploadFloats(1, 1, floatArrayOf(0f, 0f, 0f, 1f), Fmt.RGBA16F).use { black ->
                    CiOps.screenBlend(this, black, bg).use { id ->
                        assertRgba(floatArrayOf(0.4f, 0.5f, 0.8f, 1f), downloadFloats(id))
                    }
                }
                // Hand-computed: fg=(0.5, 0.2, 0.0), bg=(0.4, 0.5, 0.8)
                // 1-(1-0.4)*(1-0.5)=0.7; 1-(1-0.5)*(1-0.2)=0.6; 1-(1-0.8)*(1-0.0)=0.8
                uploadFloats(1, 1, floatArrayOf(0.5f, 0.2f, 0.0f, 1f), Fmt.RGBA16F).use { fg ->
                    CiOps.screenBlend(this, fg, bg).use { out ->
                        assertRgba(floatArrayOf(0.7f, 0.6f, 0.8f, 1f), downloadFloats(out))
                    }
                }
            }
        }
    }

    @Test
    fun softLightBlendIdentityAndHandComputed() {
        GpuContext.stills.run {
            uploadFloats(1, 1, floatArrayOf(0.64f, 0.25f, 0.5f, 1f), Fmt.RGBA16F).use { bg ->
                // Identity: 0.5 neutral gray foreground
                uploadFloats(1, 1, floatArrayOf(0.5f, 0.5f, 0.5f, 1f), Fmt.RGBA16F).use { neutral ->
                    CiOps.softLightBlend(this, neutral, bg).use { id ->
                        assertRgba(floatArrayOf(0.64f, 0.25f, 0.5f, 1f), downloadFloats(id))
                    }
                }
                // Hand-computed W3C Soft Light with fg=(0.75, 0.25, 1.0), bg=(0.64, 0.25, 0.5):
                // R: cs=0.75>0.5, cb=0.64>0.25 -> D=sqrt(0.64)=0.8 -> 0.64 + 0.5*(0.8-0.64) = 0.72
                // G: cs=0.25<=0.5 -> 0.25 - 0.5*0.25*0.75 = 0.15625
                // B: cs=1.0>0.5, cb=0.5>0.25 -> D=sqrt(0.5) -> 0.5 + 1.0*(sqrt(0.5)-0.5) = sqrt(0.5) = 0.7071
                uploadFloats(1, 1, floatArrayOf(0.75f, 0.25f, 1.0f, 1f), Fmt.RGBA16F).use { fg ->
                    CiOps.softLightBlend(this, fg, bg).use { out ->
                        assertRgba(floatArrayOf(0.72f, 0.15625f, sqrt(0.5f), 1f), downloadFloats(out))
                    }
                }
            }
        }
    }

    @Test
    fun dissolveIdentityAndHandComputed() {
        GpuContext.stills.run {
            uploadFloats(1, 1, floatArrayOf(0.2f, 0.4f, 0.6f, 1f), Fmt.RGBA16F).use { a ->
                uploadFloats(1, 1, floatArrayOf(0.6f, 0.8f, 0.2f, 1f), Fmt.RGBA16F).use { b ->
                    CiOps.dissolve(this, a, b, time = 0f).use { id0 ->
                        assertRgba(floatArrayOf(0.2f, 0.4f, 0.6f, 1f), downloadFloats(id0))
                    }
                    // Hand-computed time=0.25: (0.3, 0.5, 0.5, 1.0)
                    CiOps.dissolve(this, a, b, time = 0.25f).use { mix25 ->
                        assertRgba(floatArrayOf(0.3f, 0.5f, 0.5f, 1f), downloadFloats(mix25))
                    }
                }
            }
        }
    }

    @Test
    fun additionIdentityAndHandComputed() {
        GpuContext.stills.run {
            uploadFloats(1, 1, floatArrayOf(0.2f, 0.3f, 0.4f, 1f), Fmt.RGBA16F).use { bg ->
                uploadFloats(1, 1, floatArrayOf(0f, 0f, 0f, 1f), Fmt.RGBA16F).use { black ->
                    CiOps.addition(this, black, bg).use { id ->
                        assertRgba(floatArrayOf(0.2f, 0.3f, 0.4f, 1f), downloadFloats(id))
                    }
                }
                uploadFloats(1, 1, floatArrayOf(0.3f, 0.4f, 0.5f, 1f), Fmt.RGBA16F).use { fg ->
                    CiOps.addition(this, fg, bg).use { out ->
                        assertRgba(floatArrayOf(0.5f, 0.7f, 0.9f, 1f), downloadFloats(out))
                    }
                }
            }
        }
    }

    @Test
    fun colorCubeIdentityAndHandComputed() {
        // Build a 9x9x9 channel-swap LUT: (r, g, b) -> (b, r, g)
        val n = 9
        val swapBuf = ByteBuffer.allocateDirect(n * n * n * 16).order(ByteOrder.nativeOrder())
        val fb = swapBuf.asFloatBuffer()
        val inv = 1f / (n - 1)
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    fb.put(b * inv)
                    fb.put(r * inv)
                    fb.put(g * inv)
                    fb.put(1f)
                }
            }
        }
        swapBuf.rewind()

        GpuContext.stills.run {
            lut3d(n, swapBuf).use { swapLut ->
                uploadFloats(1, 1, floatArrayOf(0.25f, 0.5f, 0.75f, 1f), Fmt.RGBA16F).use { src ->
                    // Identity at strength = 0
                    CiOps.colorCube(this, src, swapLut, strength = 0f).use { id ->
                        assertRgba(floatArrayOf(0.25f, 0.5f, 0.75f, 1f), downloadFloats(id))
                    }
                    // Hand-computed strength = 1.0 -> (0.75, 0.25, 0.5)
                    CiOps.colorCube(this, src, swapLut, strength = 1f).use { swapped ->
                        assertRgba(floatArrayOf(0.75f, 0.25f, 0.5f, 1f), downloadFloats(swapped))
                    }
                }
            }
        }
    }

    @Test
    fun lanczosScaleIdentityAndHandComputed() {
        val w = 4
        val h = 4
        val pixels = FloatArray(w * h * 4) { i ->
            val p = i / 4
            val ch = i % 4
            when (ch) {
                0 -> 0.4f
                1 -> 0.6f
                2 -> 0.8f
                else -> 1.0f
            }
        }
        GpuContext.stills.run {
            uploadFloats(w, h, pixels, Fmt.RGBA16F).use { src ->
                // Identity at scale=1, aspectRatio=1
                CiOps.lanczosScale(this, src, scale = 1f, aspectRatio = 1f).use { id ->
                    assertEquals(w, id.width)
                    assertEquals(h, id.height)
                    val got = downloadFloats(id)
                    assertRgba(floatArrayOf(0.4f, 0.6f, 0.8f, 1f), got.sliceArray(0..3))
                }
                // Hand-computed 2x upscale of constant color preserves exact value and doubles dims
                CiOps.lanczosScale(this, src, scale = 2f, aspectRatio = 1f).use { up ->
                    assertEquals(8, up.width)
                    assertEquals(8, up.height)
                    val got = downloadFloats(up)
                    assertRgba(floatArrayOf(0.4f, 0.6f, 0.8f, 1f), got.sliceArray(20..23))
                }
            }

            // Hand-computed 0.5x downscale of 2x2 checkerboard (0.2 and 0.8) -> average = 0.5
            val check = floatArrayOf(
                0.2f, 0.2f, 0.2f, 1f,  0.8f, 0.8f, 0.8f, 1f,
                0.8f, 0.8f, 0.8f, 1f,  0.2f, 0.2f, 0.2f, 1f
            )
            uploadFloats(2, 2, check, Fmt.RGBA16F).use { src ->
                CiOps.lanczosScale(this, src, scale = 0.5f, aspectRatio = 1f).use { down ->
                    assertEquals(1, down.width)
                    assertEquals(1, down.height)
                    assertRgba(floatArrayOf(0.5f, 0.5f, 0.5f, 1f), downloadFloats(down))
                }
            }
        }
    }

    @Test
    fun perspectiveTransformIdentityAndHandComputed() {
        val w = 6
        val h = 4
        val pixels = FloatArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 4
                pixels[i + 0] = x / 5f
                pixels[i + 1] = y / 3f
                pixels[i + 2] = 0.5f
                pixels[i + 3] = 1.0f
            }
        }
        GpuContext.stills.run {
            uploadFloats(w, h, pixels, Fmt.RGBA16F).use { src ->
                // Identity quad
                CiOps.perspectiveTransform(this, src).use { id ->
                    val got = downloadFloats(id)
                    for (i in pixels.indices) {
                        assertEquals("Identity perspective mismatch at $i", pixels[i], got[i], 0.005f)
                    }
                }

                // Hand-computed translation (+2, +1):
                // Output (0, 0) is out-of-frame -> transparent black (0, 0, 0, 0)
                // Output (2, 1) receives source (0, 0) -> (0.0, 0.0, 0.5, 1.0)
                // Output (4, 2) receives source (2, 1) -> (0.4, 0.3333, 0.5, 1.0)
                CiOps.perspectiveTransform(
                    this, src,
                    topLeft = Point2F(2f, 1f),
                    topRight = Point2F(w + 2f, 1f),
                    bottomLeft = Point2F(2f, h + 1f),
                    bottomRight = Point2F(w + 2f, h + 1f)
                ).use { shifted ->
                    val got = downloadFloats(shifted)
                    assertRgba(floatArrayOf(0f, 0f, 0f, 0f), got.sliceArray(0..3))
                    val idx21 = (1 * w + 2) * 4
                    assertRgba(floatArrayOf(0f, 0f, 0.5f, 1f), got.sliceArray(idx21 until idx21 + 4))
                    val idx42 = (2 * w + 4) * 4
                    assertRgba(floatArrayOf(0.4f, 1f / 3f, 0.5f, 1f), got.sliceArray(idx42 until idx42 + 4))
                }
            }
        }
    }

    @Test
    fun randomNoiseDeterminismAndHandComputedPcg3d() {
        val w = 32
        val h = 32
        val seed = 1337
        GpuContext.stills.run {
            val a = CiOps.randomNoise(this, w, h, seed = seed).use { downloadFloats(it) }
            val b = CiOps.randomNoise(this, w, h, seed = seed).use { downloadFloats(it) }
            // Deterministic identity for same seed
            for (i in a.indices) assertEquals(a[i], b[i], 0f)

            // Hand-computed pixel (7, 11) matches CPU PcgRandom.hashRgb bit-for-bit (within fp16 rounding)
            val expected = PcgRandom.hashRgb(7, 11, seed)
            val idx = (11 * w + 7) * 4
            assertRgba(floatArrayOf(expected[0], expected[1], expected[2], 1f), a.sliceArray(idx until idx + 4))

            // Uniformity check over 32x32
            var sum = 0.0
            for (p in 0 until w * h) sum += a[p * 4]
            assertTrue("Expected mean near 0.5, got ${sum / (w * h)}", abs(sum / (w * h) - 0.5) < 0.06)
        }
    }

    @Test
    fun srgbTransferRoundTripAndHandComputed() {
        val srgbVal = 0.5f
        val expectedLin = TemperatureTintMath.srgbToLinear(srgbVal) // 0.214041
        GpuContext.stills.run {
            uploadFloats(1, 1, floatArrayOf(srgbVal, 0.02f, 1.0f, 1.0f), Fmt.RGBA16F, linear = false).use { src ->
                CiOps.srgbToLinear(this, src).use { lin ->
                    assertTrue(lin.linear)
                    val linPx = downloadFloats(lin)
                    assertEquals(expectedLin, linPx[0], 0.002f)
                    assertEquals(0.02f / 12.92f, linPx[1], 0.001f)
                    assertEquals(1.0f, linPx[2], 0.002f)

                    CiOps.linearToSrgb(this, lin).use { back ->
                        assertEquals(false, back.linear)
                        assertRgba(floatArrayOf(srgbVal, 0.02f, 1.0f, 1.0f), downloadFloats(back))
                    }
                }
            }
        }
    }

    /** A lamp cut off by the corner: past the edge the blur must continue the edge pixels, not an average near them. */
    @Test
    fun wideBlurContinuesTheEdgePixels() = GpuContext.stills.run {
        val w = 1024
        val h = 700
        val lampX = 14
        val lampY = h - 8
        fun below(z: Double): Double { // normal distribution
            val n = 2000
            return (0 until n).sumOf { k -> (-8 + (z + 8) * (k + 0.5) / n).let { kotlin.math.exp(-it * it / 2) } } *
                (z + 8) / n / kotlin.math.sqrt(2 * Math.PI)
        }
        val data = FloatArray(w * h * 4) { i ->
            if (i % 4 == 3 || (i / 4 % w < lampX && i / 4 / w >= lampY)) 1f else 0f
        }
        uploadFloats(w, h, data).use { src ->
            for (sigma in floatArrayOf(13f, 49.15f, 137.6f)) CiOps.gaussianBlur(this, src, sigma).use { out ->
                val got = downloadFloats(out)
                for (y in intArrayOf(560, 640, 690, 699)) for (x in intArrayOf(0, 40, 200)) {
                    val exact = below((lampX - x - 0.5) / sigma) * (1 - below((lampY - y - 0.5) / sigma))
                    assertEquals("sigma $sigma at $x,$y", exact.toFloat(), got[(y * w + x) * 4], 0.004f)
                }
            }
        }
    }
}
