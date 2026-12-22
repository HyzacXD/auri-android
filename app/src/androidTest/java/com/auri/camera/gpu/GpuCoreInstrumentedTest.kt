package com.auri.camera.gpu

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
class GpuCoreInstrumentedTest {

    @Before
    fun setUp() {
        GpuContext.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    @Test
    fun uploadDownloadBitmapRoundTrip() {
        val w = 13
        val h = 9
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = (x * 19) % 256
                val g = (y * 27) % 256
                val b = ((x + y) * 13) % 256
                bmp.setPixel(x, y, Color.argb(255, r, g, b))
            }
        }

        val out = GpuContext.stills.run {
            upload(bmp).use { gpuImg ->
                assertEquals(Fmt.RGBA16F, gpuImg.format)
                assertEquals(false, gpuImg.linear)
                download(gpuImg)
            }
        }

        assertEquals(w, out.width)
        assertEquals(h, out.height)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val expected = bmp.getPixel(x, y)
                val actual = out.getPixel(x, y)
                assertEquals("R mismatch at ($x,$y)", Color.red(expected), Color.red(actual))
                assertEquals("G mismatch at ($x,$y)", Color.green(expected), Color.green(actual))
                assertEquals("B mismatch at ($x,$y)", Color.blue(expected), Color.blue(actual))
                assertEquals("A mismatch at ($x,$y)", 255, Color.alpha(actual))
            }
        }
        bmp.recycle()
        out.recycle()
    }

    @Test
    fun uploadDownloadFloatsRoundTripAndExtendedRange() {
        val w = 4
        val h = 3
        val rgba = FloatArray(w * h * 4)
        for (i in 0 until w * h) {
            rgba[i * 4 + 0] = -0.5f + i * 0.25f // tests negative and > 1.0 extended range
            rgba[i * 4 + 1] = 0.125f * i
            rgba[i * 4 + 2] = 1.75f - 0.1f * i
            rgba[i * 4 + 3] = 1.0f
        }

        // RGBA16F
        val out16 = GpuContext.stills.run {
            uploadFloats(w, h, rgba, Fmt.RGBA16F, linear = true).use { img ->
                assertTrue(img.linear)
                downloadFloats(img)
            }
        }
        for (i in rgba.indices) {
            assertEquals("RGBA16F mismatch at $i", rgba[i], out16[i], 0.005f)
        }

        // RGBA32F
        val out32 = GpuContext.stills.run {
            uploadFloats(w, h, rgba, Fmt.RGBA32F, linear = true).use { img ->
                downloadFloats(img)
            }
        }
        for (i in rgba.indices) {
            assertEquals("RGBA32F mismatch at $i", rgba[i], out32[i], 1e-5f)
        }

        // R32F
        val single = FloatArray(w * h) { it * 0.37f }
        val outR = GpuContext.stills.run {
            uploadFloats(w, h, single, Fmt.R32F, linear = true).use { img ->
                downloadFloats(img)
            }
        }
        for (i in 0 until w * h) {
            assertEquals("R32F R mismatch at $i", single[i], outR[i * 4 + 0], 1e-5f)
            assertEquals("R32F A mismatch at $i", 1.0f, outR[i * 4 + 3], 1e-5f)
        }
    }

    @Test
    fun orientationRowZeroIsTop() {
        val w = 8
        val h = 8
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val color = when {
                    y == 0 -> Color.RED         // TOP row = pure RED
                    y == h - 1 -> Color.BLUE    // BOTTOM row = pure BLUE
                    else -> Color.GREEN
                }
                bmp.setPixel(x, y, color)
            }
        }

        GpuContext.stills.run {
            upload(bmp).use { img ->
                // 1. Float readback: row 0 must be RED, row h-1 must be BLUE
                val floats = downloadFloats(img)
                assertEquals(1f, floats[0], 0.01f)
                assertEquals(0f, floats[1], 0.01f)
                assertEquals(0f, floats[2], 0.01f)

                val botIdx = (h - 1) * w * 4
                assertEquals(0f, floats[botIdx + 0], 0.01f)
                assertEquals(0f, floats[botIdx + 1], 0.01f)
                assertEquals(1f, floats[botIdx + 2], 0.01f)

                // 2. Compute shader gl_GlobalInvocationID.y == 0 must also read TOP row (RED)
                CiOps.crop(this, img, x = 0, y = 0, width = w, height = 1).use { topStrip ->
                    val topFloats = downloadFloats(topStrip)
                    assertEquals(1f, topFloats[0], 0.01f)
                    assertEquals(0f, topFloats[2], 0.01f)
                }

                // 3. Downloaded bitmap preserves row 0 = RED, row h-1 = BLUE
                val dl = download(img)
                assertEquals(Color.RED, dl.getPixel(3, 0))
                assertEquals(Color.BLUE, dl.getPixel(3, h - 1))
                dl.recycle()
            }
        }
        bmp.recycle()
    }

    @Test
    fun texturePoolReuseAndTrim() {
        GpuContext.stills.run {
            trimPool(0L)
            assertEquals(0L, poolCachedBytes)

            val firstTex: Int
            val expectedBytes: Long
            image(32, 24, Fmt.RGBA16F, linear = false).use { a ->
                firstTex = a.tex
                expectedBytes = a.byteSize
                assertTrue(firstTex > 0)
            }
            assertEquals(expectedBytes, poolCachedBytes)

            // Re-acquiring same dimensions & format must return the exact pooled texture ID
            image(32, 24, Fmt.RGBA16F, linear = true).use { b ->
                assertEquals("Expected pooled texture reuse", firstTex, b.tex)
                assertEquals(true, b.linear)
                assertEquals(0L, poolCachedBytes)
            }

            // Different dimensions must allocate a distinct texture ID
            image(32, 24, Fmt.RGBA16F).use { a ->
                image(16, 16, Fmt.RGBA16F).use { c ->
                    assertNotEquals(a.tex, c.tex)
                }
            }

            trimPool(0L)
            assertEquals(0L, poolCachedBytes)
        }
    }

    @Test
    fun reentrantRunSubmitAndShareGroupLut3d() = runBlocking {
        // Re-entrant run() on the same context thread must not deadlock
        val nested = GpuContext.stills.run {
            GpuContext.stills.run { 42 }
        }
        assertEquals(42, nested)

        // submit() works from coroutines
        val submitted = GpuContext.preview.submit { 99 }
        assertEquals(99, submitted)

        // Lut3D created on stills is usable on preview (same EGL share group)
        val lut = GpuContext.stills.run {
            val n = 17
            val buf = makeIdentityLutBuffer(n)
            lut3d(n, buf)
        }
        try {
            val sample = floatArrayOf(0.25f, 0.50f, 0.75f, 1.0f)
            val out = GpuContext.preview.run {
                uploadFloats(1, 1, sample, Fmt.RGBA16F).use { src ->
                    CiOps.colorCube(this, src, lut, strength = 1.0f).use { graded ->
                        downloadFloats(graded)
                    }
                }
            }
            assertEquals(0.25f, out[0], 0.005f)
            assertEquals(0.50f, out[1], 0.005f)
            assertEquals(0.75f, out[2], 0.005f)
        } finally {
            lut.close()
        }
    }

    @Test
    fun crossContextDispatchedGpuImageBothDirections60Times() {
        val fillShader = """
            #version 310 es
            precision highp float;
            precision highp int;
            precision highp image2D;
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
            layout(rgba16f, binding = 0) writeonly uniform highp image2D uOut;
            uniform vec4 uColor;
            void main() {
                ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
                ivec2 sz = imageSize(uOut);
                if (gid.x >= sz.x || gid.y >= sz.y) return;
                imageStore(uOut, gid, uColor);
            }
        """.trimIndent()
        GpuContext.registerGlobalShader("__test_fill_solid.comp", fillShader)

        val startStillsInUse = GpuContext.stills.run { poolInUseBytes }
        val startPreviewInUse = GpuContext.preview.run { poolInUseBytes }

        for (i in 1..60) {
            val r = (i % 17) / 20.0f + 0.05f
            val g = ((i * 3) % 19) / 24.0f + 0.05f
            val b = ((i * 7) % 13) / 16.0f + 0.05f

            // Direction 1: dispatched on stills -> consumed by compute dispatch on preview
            val fromStills = GpuContext.stills.run {
                val img = image(16, 16, Fmt.RGBA16F)
                dispatch("__test_fill_solid.comp", listOf(img), emptyList()) {
                    vec4("uColor", r, g, b, 1.0f)
                }
                img
            }
            val doubledOnPreview = GpuContext.preview.run {
                fromStills.use { foreign ->
                    CiOps.exposureAdjust(this, foreign, ev = 1.0f).use { res ->
                        downloadFloats(res)
                    }
                }
            }
            assertEquals("stills->preview R iter $i", r * 2f, doubledOnPreview[0], 0.01f)
            assertEquals("stills->preview G iter $i", g * 2f, doubledOnPreview[1], 0.01f)
            assertEquals("stills->preview B iter $i", b * 2f, doubledOnPreview[2], 0.01f)

            // Direction 2: dispatched on preview -> consumed by compute dispatch on stills
            val fromPreview = GpuContext.preview.run {
                val img = image(16, 16, Fmt.RGBA16F)
                dispatch("__test_fill_solid.comp", listOf(img), emptyList()) {
                    vec4("uColor", b, r, g, 1.0f)
                }
                img
            }
            val brightenedOnStills = GpuContext.stills.run {
                fromPreview.use { foreign ->
                    CiOps.colorControls(this, foreign, saturation = 1f, brightness = 0.1f, contrast = 1f).use { res ->
                        downloadFloats(res)
                    }
                }
            }
            assertEquals("preview->stills R iter $i", b + 0.1f, brightenedOnStills[0], 0.01f)
            assertEquals("preview->stills G iter $i", r + 0.1f, brightenedOnStills[1], 0.01f)
            assertEquals("preview->stills B iter $i", g + 0.1f, brightenedOnStills[2], 0.01f)
        }

        assertEquals(startStillsInUse, GpuContext.stills.run { poolInUseBytes })
        assertEquals(startPreviewInUse, GpuContext.preview.run { poolInUseBytes })
    }

    @Test
    fun crossContextGpuBufferSharingBothDirections() {
        val writeBufShader = """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x = 1, local_size_y = 1, local_size_z = 1) in;
            layout(std430, binding = 0) buffer Buf { vec4 val; } uBuf;
            uniform vec4 uWrite;
            void main() {
                uBuf.val = uWrite;
            }
        """.trimIndent()
        val readBufShader = """
            #version 310 es
            precision highp float;
            precision highp int;
            precision highp image2D;
            layout(local_size_x = 1, local_size_y = 1, local_size_z = 1) in;
            layout(std430, binding = 0) readonly buffer Buf { vec4 val; } uBuf;
            layout(rgba16f, binding = 0) writeonly uniform highp image2D uOut;
            void main() {
                imageStore(uOut, ivec2(0, 0), uBuf.val);
            }
        """.trimIndent()
        GpuContext.registerGlobalShader("__test_write_ssbo.comp", writeBufShader)
        GpuContext.registerGlobalShader("__test_read_ssbo.comp", readBufShader)

        val sharedBuf = GpuContext.stills.run {
            val b = buffer(16)
            dispatch("__test_write_ssbo.comp", emptyList(), listOf(b), groupsX = 1, groupsY = 1) {
                vec4("uWrite", 0.3f, 0.6f, 0.9f, 1.0f)
            }
            b
        }
        try {
            // Read on preview, then overwrite on preview
            val seenOnPreview = GpuContext.preview.run {
                image(1, 1, Fmt.RGBA16F).use { out ->
                    dispatch("__test_read_ssbo.comp", listOf(out), listOf(sharedBuf))
                    val px = downloadFloats(out)
                    dispatch("__test_write_ssbo.comp", emptyList(), listOf(sharedBuf), groupsX = 1, groupsY = 1) {
                        vec4("uWrite", 0.8f, 0.2f, 0.4f, 1.0f)
                    }
                    px
                }
            }
            assertEquals(0.3f, seenOnPreview[0], 0.005f)
            assertEquals(0.6f, seenOnPreview[1], 0.005f)
            assertEquals(0.9f, seenOnPreview[2], 0.005f)

            // Read updated SSBO back on stills
            val seenOnStills = GpuContext.stills.run {
                image(1, 1, Fmt.RGBA16F).use { out ->
                    dispatch("__test_read_ssbo.comp", listOf(out), listOf(sharedBuf))
                    downloadFloats(out)
                }
            }
            assertEquals(0.8f, seenOnStills[0], 0.005f)
            assertEquals(0.2f, seenOnStills[1], 0.005f)
            assertEquals(0.4f, seenOnStills[2], 0.005f)
        } finally {
            sharedBuf.close()
        }
    }

    @Test
    fun submitCancellationClosesReturnedResourcesAndCollections() = runBlocking {
        val startInUse = GpuContext.stills.run { poolInUseBytes }

        // Case 1: Cancelled WHILE block is executing on GL thread (single GpuImage)
        run {
            val entered = CountDownLatch(1)
            val allowFinish = CountDownLatch(1)
            val createdRef = AtomicReference<GpuImage>()
            val callerReceived = java.util.concurrent.atomic.AtomicBoolean(false)
            val job = launch(Dispatchers.Default) {
                val res: GpuImage = GpuContext.stills.submit {
                    val img = image(64, 64, Fmt.RGBA16F)
                    createdRef.set(img)
                    entered.countDown()
                    allowFinish.await(5, TimeUnit.SECONDS)
                    img
                }
                callerReceived.set(true)
                res.close()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            allowFinish.countDown()
            job.join()

            // Fence on the GL queue so the cancelled block has definitely returned & cleaned up
            val afterInUse = GpuContext.stills.run { poolInUseBytes }
            assertEquals("Caller should not receive result after cancellation", false, callerReceived.get())
            assertTrue("Returned GpuImage must be closed on cancellation", createdRef.get().isClosed)
            assertEquals(startInUse, afterInUse)
        }

        // Case 2: Cancelled WHILE block is executing (List & Pair of GpuImage/Lut3D/GpuBuffer)
        run {
            val entered = CountDownLatch(1)
            val allowFinish = CountDownLatch(1)
            val img1Ref = AtomicReference<GpuImage>()
            val img2Ref = AtomicReference<GpuImage>()
            val lutRef = AtomicReference<Lut3D>()
            val bufRef = AtomicReference<GpuBuffer>()
            val callerReceived = java.util.concurrent.atomic.AtomicBoolean(false)
            val job = launch(Dispatchers.Default) {
                val bundle: Pair<List<GpuImage>, Pair<Lut3D, GpuBuffer>> = GpuContext.stills.submit {
                    val i1 = image(32, 32, Fmt.RGBA16F)
                    val i2 = image(32, 32, Fmt.RGBA16F)
                    val l = lut3d(4, makeIdentityLutBuffer(4))
                    val b = buffer(64)
                    img1Ref.set(i1); img2Ref.set(i2); lutRef.set(l); bufRef.set(b)
                    entered.countDown()
                    allowFinish.await(5, TimeUnit.SECONDS)
                    Pair(listOf(i1, i2), Pair(l, b))
                }
                callerReceived.set(true)
                bundle.first.forEach { it.close() }
                bundle.second.first.close()
                bundle.second.second.close()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            allowFinish.countDown()
            job.join()

            val afterInUse = GpuContext.stills.run { poolInUseBytes }
            assertEquals(false, callerReceived.get())
            assertTrue(img1Ref.get().isClosed)
            assertTrue(img2Ref.get().isClosed)
            assertTrue(lutRef.get().isClosed)
            assertTrue(bufRef.get().isClosed)
            assertEquals(startInUse, afterInUse)
        }

        // Case 3: Cancelled in the window BETWEEN cont.resume(result) and dispatch to caller
        run {
            val paused = PausableDispatcher()
            val submittedToGl = CountDownLatch(1)
            val resumedQueued = CountDownLatch(1)
            val createdRef = AtomicReference<GpuImage>()
            val callerReceived = java.util.concurrent.atomic.AtomicBoolean(false)
            var initialDispatched = false

            paused.onDispatch = {
                if (initialDispatched) resumedQueued.countDown()
            }

            val job = launch(paused) {
                val res: GpuImage = GpuContext.stills.submit {
                    val img = image(48, 48, Fmt.RGBA16F)
                    createdRef.set(img)
                    submittedToGl.countDown()
                    img
                }
                callerReceived.set(true)
                res.close()
            }
            // Start the coroutine so it suspends on submit()
            initialDispatched = true
            paused.drainOne()
            assertTrue(submittedToGl.await(5, TimeUnit.SECONDS))
            // Wait until GL thread has called cont.resume(result, onCancellation) and queued resumption
            assertTrue(resumedQueued.await(5, TimeUnit.SECONDS))
            // Cancel BEFORE the queued resumption runs on the caller's dispatcher!
            job.cancel()
            paused.drainAll()
            job.join()

            assertEquals("Caller must not receive result when cancelled before dispatch", false, callerReceived.get())
            assertTrue("onCancellation handler must close GpuImage", createdRef.get().isClosed)
            assertEquals(startInUse, GpuContext.stills.run { poolInUseBytes })
        }
    }

    @Test
    fun closeRacingWithRunAndSubmitFailsPromptlyWithoutHanging() = runBlocking {
        // Explicit post-close check for both run() and submit()
        val closedCtx = GpuContext("test-closed-direct", share = GpuContext.stills)
        assertEquals(7, closedCtx.run { 7 })
        assertEquals(11, closedCtx.submit { 11 })
        closedCtx.close()
        closedCtx.close() // idempotent

        try {
            closedCtx.run { 1 }
            fail("Expected IllegalStateException from run() after close()")
        } catch (_: IllegalStateException) {
            // expected
        }
        try {
            closedCtx.submit { 1 }
            fail("Expected IllegalStateException from submit() after close()")
        } catch (_: IllegalStateException) {
            // expected
        }

        // Concurrent race between close(), run(), and submit() across 8 rounds
        val unexpectedFailure = AtomicReference<Throwable?>(null)
        val rejectedCount = AtomicInteger(0)
        for (round in 0 until 8) {
            val ctx = GpuContext("test-race-$round", share = GpuContext.stills)
            val workers = 6
            val startGate = CountDownLatch(1)
            val doneGate = CountDownLatch(workers + 1)

            // 4 threads hammering run()
            for (w in 0 until 4) {
                Thread {
                    try {
                        startGate.await()
                        for (k in 0 until 10) {
                            try {
                                ctx.run { image(4, 4).use { it.width } }
                            } catch (_: IllegalStateException) {
                                rejectedCount.incrementAndGet()
                                break
                            }
                        }
                    } catch (t: Throwable) {
                        unexpectedFailure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }.start()
            }

            // 2 coroutines hammering submit()
            for (w in 0 until 2) {
                launch(Dispatchers.Default) {
                    try {
                        startGate.await()
                        for (k in 0 until 10) {
                            try {
                                ctx.submit { image(4, 4).use { it.height } }
                            } catch (_: IllegalStateException) {
                                rejectedCount.incrementAndGet()
                                break
                            }
                        }
                    } catch (t: Throwable) {
                        unexpectedFailure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }

            // Closer thread racing concurrently
            Thread {
                try {
                    startGate.await()
                    Thread.sleep(round.toLong())
                    ctx.close()
                } catch (t: Throwable) {
                    unexpectedFailure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }.start()

            startGate.countDown()
            assertTrue(
                "Round $round hung while racing run()/submit() with close()",
                doneGate.await(10, TimeUnit.SECONDS)
            )
            unexpectedFailure.get()?.let { throw AssertionError("Unexpected failure in close race", it) }
        }
        assertTrue("Expected at least one racing call to be rejected cleanly", rejectedCount.get() > 0)
    }

    @Test
    fun shaderCompileErrorReportsLineNumbers() {
        GpuContext.stills.run {
            registerShader(
                "__test_broken.comp",
                """
                #version 310 es
                precision highp float;
                layout(local_size_x = 1, local_size_y = 1) in;
                void main() {
                    float x = undefined_variable_xyz;
                }
                """.trimIndent()
            )
            image(2, 2, Fmt.RGBA16F).use { out ->
                try {
                    dispatch("__test_broken.comp", listOf(out), emptyList())
                    fail("Expected ShaderCompileException")
                } catch (e: ShaderCompileException) {
                    assertTrue("Expected line numbers in message:\n${e.message}", e.annotatedSource.contains("   5:"))
                    assertTrue("Expected shader name in message", e.message!!.contains("__test_broken.comp"))
                }
            }
        }
    }

    @Test
    fun lut3dIdentityPreservesDiverseColors() {
        val colors = floatArrayOf(
            0.0f, 0.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 1.0f,
            0.25f, 0.50f, 0.75f, 1.0f,
            0.13f, 0.67f, 0.91f, 1.0f
        )
        GpuContext.stills.run {
            lut3d(17, makeIdentityLutBuffer(17)).use { idLut ->
                uploadFloats(4, 1, colors, Fmt.RGBA16F).use { src ->
                    CiOps.colorCube(this, src, idLut, strength = 1.0f).use { out ->
                        val got = downloadFloats(out)
                        for (i in colors.indices) {
                            assertEquals("Identity LUT mismatch at $i", colors[i], got[i], 0.004f)
                        }
                    }
                }
            }
        }
    }

    private class PausableDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        @Volatile
        var onDispatch: (() -> Unit)? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
            onDispatch?.invoke()
        }

        fun drainOne() {
            queue.poll()?.run()
        }

        fun drainAll() {
            while (true) {
                val r = queue.poll() ?: break
                r.run()
            }
        }
    }

    companion object {
        fun makeIdentityLutBuffer(size: Int): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(size * size * size * 16).order(ByteOrder.nativeOrder())
            val fb = buf.asFloatBuffer()
            val inv = 1.0f / (size - 1).toFloat()
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        fb.put(r * inv)
                        fb.put(g * inv)
                        fb.put(b * inv)
                        fb.put(1.0f)
                    }
                }
            }
            buf.rewind()
            return buf
        }
    }
}
