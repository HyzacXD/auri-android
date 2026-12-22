package com.auri.camera.ml.npu

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.aperture.ApertureDepthMap
import com.auri.camera.aperture.DepthModel
import com.auri.camera.aperture.NpuDepthModel
import com.auri.camera.aperture.OnnxDepthModel
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.night.GpuTrial
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * No NPU here: LiteRT runs the converted networks on the processor. That proves that they compute what the app's own
 * networks compute, which is what the NPU is later measured against.
 */
@RunWith(AndroidJUnit4::class)
class NpuModelsInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "npu-test")

    private val state = File(context.noBackupFilesDir, "npu")

    @Before
    fun setUp() {
        clean()
    }

    @After
    fun clean() {
        Npu.simulated = null
        Npu.nnapi = false
        Npu.gpu = false
        dir.deleteRecursively()
        state.deleteRecursively()
    }

    private fun check(network: NpuNetwork) {
        InferenceEngines.init(context)
        val file = File(dir, "$network.tflite")
        var t = System.nanoTime()
        network.write(context, file)
        val written = (System.nanoTime() - t) / 1_000_000
        val input = NpuTrialService.sample(network)
        val expected = NpuTrialService.onProcessor(network, input)
        InferenceEngines.shared.unload(InferenceEngines.MODEL_DEPTH_ANYTHING)
        val got = LiteRtModel.onCpu(file).use { model ->
            t = System.nanoTime()
            model.run(input)
        }
        val error = NpuTrialService.difference(network, got, expected)
        val worst = got.indices.maxOf { kotlin.math.abs(got[it] - expected[it]) }
        Log.i("AuriNpu", "[TEST] $network: ${file.length()} bytes in $written ms, run ${(System.nanoTime() - t) / 1_000_000} ms, " +
            "error $error, worst $worst of ${expected.min()}..${expected.max()}")
        // Float32 on both sides: far closer than the limit for half precision
        assertTrue("$network: error $error, worst $worst", error < 0.05f)
        assertTrue(dir.list().orEmpty().none { it.endsWith(".part") })
    }

    @Test
    fun nightNetworkSurvivesConversion() = check(NpuNetwork.NIGHT)

    @Test
    fun depthNetworkSurvivesConversion() = check(NpuNetwork.DEPTH)

    @Test
    fun wrongResultsAreNotAccepted() {
        val expected = FloatArray(1000) { it / 100f }
        for (n in NpuNetwork.entries) {
            assertEquals(0f, NpuTrialService.difference(n, expected.clone(), expected))
            assertTrue(NpuTrialService.difference(n, FloatArray(1000), expected) > 1)
            assertTrue(NpuTrialService.difference(n, expected.reversedArray(), expected) > 1)
            assertTrue(NpuTrialService.difference(n, FloatArray(1000) { Float.NaN }, expected) > 1)
            assertTrue(NpuTrialService.difference(n, FloatArray(10), expected) > 1)
        }
    }

    @Test
    fun phoneWithoutNpuKeepsItsWay() {
        assertNull(NpuVendor.of(context))
        for (n in NpuNetwork.entries) assertNull(Npu.open(context, n))
        val report = Npu.report(context)
        assertTrue(report, "no usable NPU driver" in report && "Night AI: runs on " in report && "Depth: runs on processor" in report)
        NpuTrialService.startIfNeeded(context)
        for (n in NpuNetwork.entries) assertEquals(GpuTrial.Verdict.UNKNOWN, Npu.trial(context, n).verdict)
    }

    /** Lets the trial accept [network] on a pretended NPU, whatever this computer's speed. */
    private fun accept(network: NpuNetwork) {
        Npu.simulated = { LiteRtModel.onCpu(it) }
        network.write(context, Npu.file(context, network))
        Npu.trial(context, network).decide(GpuTrial.Verdict.FAST, 30f)
    }

    @Test
    fun trialDecidesOnceAndExplainsItself() {
        var loads = 0
        Npu.simulated = { LiteRtModel.onCpu(it).also { loads++ } }
        repeat(2) { NpuTrialService.attempt(context, NpuNetwork.NIGHT) }
        assertEquals(1, loads)
        val verdict = Npu.trial(context, NpuNetwork.NIGHT).verdict
        val report = Npu.report(context)
        Log.i("AuriNpu", "[TEST] $verdict\n$report")
        // The same arithmetic on the same processor: right, but not necessarily faster
        assertTrue(verdict != GpuTrial.Verdict.UNKNOWN)
        assertTrue(report, "error 0.0" in report && "ms, processor" in report)
        assertEquals("only an accepted file stays", verdict == GpuTrial.Verdict.FAST, Npu.file(context, NpuNetwork.NIGHT).exists())
    }

    @Test
    fun brokenDriverIsRejectedAndLeavesNothingBehind() {
        Npu.simulated = { throw UnsatisfiedLinkError("no driver") }
        NpuTrialService.attempt(context, NpuNetwork.NIGHT)
        assertEquals(GpuTrial.Verdict.REJECTED, Npu.trial(context, NpuNetwork.NIGHT).verdict)
        assertTrue("no driver" in Npu.report(context))
        assertFalse(Npu.file(context, NpuNetwork.NIGHT).exists())
        assertNull(Npu.open(context, NpuNetwork.NIGHT))
    }

    @Test
    fun trialThatKeepsCrashingIsNotRepeated() {
        Npu.simulated = { throw AssertionError("must not be loaded") }
        repeat(GpuTrial.MAX_UNFINISHED) { Npu.trial(context, NpuNetwork.DEPTH).begin() }
        assertEquals(GpuTrial.Verdict.REJECTED, Npu.trial(context, NpuNetwork.DEPTH).verdict)
        assertNull(Npu.open(context, NpuNetwork.DEPTH))
    }

    @Test
    fun trialProcessStartsAndEnds() {
        context.startService(Intent(context, NpuTrialService::class.java))
        val end = SystemClock.uptimeMillis() + 10_000
        fun alive() = context.getSystemService(ActivityManager::class.java).runningAppProcesses.any { it.processName.endsWith(":npu") }
        var seen = false
        while (SystemClock.uptimeMillis() < end && !(seen && !alive())) {
            seen = seen || alive()
            SystemClock.sleep(20)
        }
        assertTrue("never started", seen)
        assertFalse("still there", alive())
    }

    /** Depth goes to the GPU only when the NPU did not work out, and whatever the GPU does, a verdict and a reason come out. */
    @Test
    fun depthTriesTheGpuAfterTheNpu() {
        Npu.gpu = true
        Npu.simulated = { throw UnsatisfiedLinkError("no driver") }
        assertEquals(listOf(NpuRoute.LITERT, NpuRoute.GPU, NpuRoute.GPU_EXACT), Npu.routes(context, NpuNetwork.DEPTH))
        assertEquals("the night network has its own", listOf(NpuRoute.LITERT), Npu.routes(context, NpuNetwork.NIGHT))
        NpuTrialService.attempt(context, NpuNetwork.DEPTH)
        assertNull(Npu.untried(context, NpuNetwork.DEPTH))
        val report = Npu.report(context)
        Log.i("AuriNpu", "[TEST] $report")
        assertTrue(report, "no driver" in report && "GPU, 16-bit" in report)

        Npu.trial(context, NpuNetwork.DEPTH, NpuRoute.GPU).decide(GpuTrial.Verdict.FAST, 30f)
        assertTrue("Depth: runs on GPU, 16-bit" in Npu.report(context))
    }

    /** A driver that crashes takes only the trial's process along, and the settings tell what happened. */
    @Test
    fun crashOfTheTrialIsExplained() {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun pid() = manager.runningAppProcesses.find { it.processName.endsWith(":npu") }?.pid
        context.startService(Intent(context, NpuTrialService::class.java))
        val end = SystemClock.uptimeMillis() + 10_000
        var victim: Int? = null
        while (victim == null && SystemClock.uptimeMillis() < end) victim = pid()
        android.system.Os.kill(victim!!, android.system.OsConstants.SIGSEGV)
        Npu.simulated = { throw AssertionError("not used") }
        Npu.remark(context, NpuNetwork.DEPTH, "LiteRT trial ${Npu.UNFINISHED}: preparing it for the chip")
        while ("native" !in Npu.report(context) && SystemClock.uptimeMillis() < end + 5_000) SystemClock.sleep(100)
        val report = Npu.report(context)
        Log.i("AuriNpu", "[TEST] $report")
        assertTrue(report, "preparing it for the chip" in report && "crash in native code 11" in report)
        assertTrue(report, "SIGSEGV" in report)
    }

    @Test
    fun librariesLoadThroughLinks() {
        val library = File(context.applicationInfo.nativeLibraryDir, "liblitert_jni.so")
        assertTrue("libraries are not unpacked", library.exists())
        dir.mkdirs()
        val link = File(dir, library.name)
        Os.symlink(library.path, link.path)
        assertEquals(listOf(library.name), dir.listFiles().orEmpty().filter { it.isFile }.map { it.name })
        System.load(link.path)
    }

    /** With the sample driver of the emulator, which computes on the processor behind the interface of a real one. */
    @Test
    fun nightNetworkRunsThroughNnapi() {
        InferenceEngines.init(context)
        val input = NpuTrialService.sample(NpuNetwork.NIGHT)
        val expected = NpuTrialService.onProcessor(NpuNetwork.NIGHT, input)
        val got = NnapiModel(context).use { it.run(input) }
        val error = NpuTrialService.difference(NpuNetwork.NIGHT, got, expected)
        assertTrue("error $error", error < 1)
    }

    @Test
    fun nnapiFollowsWhenTheFirstRouteFails() {
        Npu.nnapi = true
        Npu.simulated = { throw UnsatisfiedLinkError("no driver") }
        assertEquals(listOf(NpuRoute.LITERT, NpuRoute.NNAPI), Npu.routes(context, NpuNetwork.NIGHT))
        assertEquals("depth has no such way", listOf(NpuRoute.LITERT), Npu.routes(context, NpuNetwork.DEPTH))
        NpuTrialService.attempt(context, NpuNetwork.NIGHT)
        assertNull(Npu.untried(context, NpuNetwork.NIGHT))
        val report = Npu.report(context)
        Log.i("AuriNpu", "[TEST] $report")
        assertTrue(report, "no driver" in report && "NNAPI" in report && "error 0." in report)

        Npu.trial(context, NpuNetwork.NIGHT, NpuRoute.NNAPI).decide(GpuTrial.Verdict.FAST, 30f)
        val input = NpuTrialService.sample(NpuNetwork.NIGHT)
        Npu.open(context, NpuNetwork.NIGHT)!!.use { assertEquals(input.size / 13 * 12, it.run(input)!!.size) }
    }

    private fun picture() = IntArray(ApertureDepthEstimator.INPUT_WIDTH * ApertureDepthEstimator.INPUT_HEIGHT) {
        val y = it / ApertureDepthEstimator.INPUT_WIDTH
        val x = it % ApertureDepthEstimator.INPUT_WIDTH
        if (x in 200..300 && y in 150..340) Color.rgb(180, 60, 40) else Color.rgb(90 + y / 4, 100 + y / 5, 160 - y / 5)
    }

    /** The other way must stay untouched while the NPU works, and take over when it stops. */
    private class Count(val inner: DepthModel) : DepthModel {
        var used = 0
        override fun warmUp() = Unit
        override fun predict(argb: IntArray, width: Int, height: Int) = inner.predict(argb, width, height).also { used++ }
    }

    /** The switch in the settings: it works at once, keeps what the trial found out, and the report says so. */
    @Test
    fun theUserCanTurnTheNpuOff() {
        accept(NpuNetwork.DEPTH)
        val slow = Count(object : DepthModel {
            override fun warmUp() = Unit
            override fun predict(argb: IntArray, width: Int, height: Int) = ApertureDepthMap(1, 1, floatArrayOf(7f))
        })
        val model = NpuDepthModel(context, slow)
        fun predict() = model.predict(picture(), ApertureDepthEstimator.INPUT_WIDTH, ApertureDepthEstimator.INPUT_HEIGHT)
        try {
            predict()
            assertEquals("on the NPU", 0, slow.used)
            assertTrue(Npu.allow(context, false))
            assertFalse("no change", Npu.allow(context, false))
            predict()
            assertEquals("not on the NPU", 1, slow.used)
            assertTrue("turned off in Settings" in Npu.report(context))
            Npu.gpu = true
            assertEquals(listOf(NpuRoute.GPU, NpuRoute.GPU_EXACT), Npu.routes(context, NpuNetwork.DEPTH))
            // A GPU that fails its trial meanwhile must not take the NPU's file along
            Npu.trial(context, NpuNetwork.DEPTH, NpuRoute.GPU_EXACT).decide(GpuTrial.Verdict.REJECTED)
            NpuTrialService.attempt(context, NpuNetwork.DEPTH)
            assertEquals(GpuTrial.Verdict.REJECTED, Npu.trial(context, NpuNetwork.DEPTH, NpuRoute.GPU).verdict)
            Npu.gpu = false
        } finally {
            Npu.allow(context, true)
        }
        predict()
        assertEquals("back without a new trial", 1, slow.used)
    }

    @Test
    fun depthMovesToTheNpuAndBack() {
        InferenceEngines.init(context)
        val w = ApertureDepthEstimator.INPUT_WIDTH
        val h = ApertureDepthEstimator.INPUT_HEIGHT
        val other = Count(OnnxDepthModel())
        accept(NpuNetwork.DEPTH)
        val onNpu = NpuDepthModel(context, other).apply { warmUp() }.predict(picture(), w, h)
        assertEquals(0, other.used)
        val expected = other.predict(picture(), w, h)
        InferenceEngines.shared.unload(InferenceEngines.MODEL_DEPTH_ANYTHING)
        assertTrue(expected.values.max() - expected.values.min() > 0.5f)
        assertTrue(NpuTrialService.difference(NpuNetwork.DEPTH, onNpu.values, expected.values) < 0.05f)

        Npu.simulated = { throw IllegalStateException("gone") }
        val constant = object : DepthModel {
            override fun warmUp() = Unit
            override fun predict(argb: IntArray, width: Int, height: Int) = ApertureDepthMap(1, 1, floatArrayOf(7f))
        }
        assertEquals(7f, NpuDepthModel(context, constant).predict(picture(), w, h).values[0])
        assertEquals(GpuTrial.Verdict.REJECTED, Npu.trial(context, NpuNetwork.DEPTH).verdict)
    }
}
