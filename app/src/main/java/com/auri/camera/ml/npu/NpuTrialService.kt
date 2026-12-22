package com.auri.camera.ml.npu

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.ml.FloatTensor
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.night.GpuTrial
import com.auri.camera.night.NightDenoiseCore
import com.auri.camera.night.NightNeuralDenoiser
import java.util.Locale
import java.util.Random
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * Compiles the networks for the NPU and tries them, once per app and system version. In a process of its own (`:npu`):
 * a vendor driver that crashes, hangs or eats memory must not take the camera with it.
 */
class NpuTrialService : Service() {
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker == null) worker = thread(name = "Auri-NpuTrial") {
            val watch = thread(name = "Auri-NpuWatch", isDaemon = true) {
                try {
                    Thread.sleep(LIMIT_MS)
                    Log.e(TAG, "the trial hangs")
                    Process.killProcess(Process.myPid())
                } catch (_: InterruptedException) {
                }
            }
            for (network in NpuNetwork.entries) attempt(this, network)
            watch.interrupt()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        // Gives everything the driver holds back to the system
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "AuriNpu"
        private const val LIMIT_MS = 240_000L

        /** Call it while the app is on screen and has nothing urgent to do. */
        fun startIfNeeded(context: Context) {
            if (!Npu.hasRoutes(context)) return
            // Two trials that never ended: the crash also kept the file from being deleted
            for (n in NpuNetwork.entries) {
                if (Npu.possible(context, n).all { Npu.trial(context, n, it).verdict == GpuTrial.Verdict.REJECTED }) Npu.file(context, n).delete()
            }
            if (NpuNetwork.entries.all { Npu.untried(context, it) == null }) return
            try {
                context.startService(Intent(context, NpuTrialService::class.java))
            } catch (e: IllegalStateException) {
                Log.i(TAG, "in the background, the trial has to wait")
            }
        }

        internal fun attempt(context: Context, network: NpuNetwork) {
            var before = ""
            while (true) {
                val route = Npu.untried(context, network) ?: return
                before += attempt(context, network, route, before) + "; "
            }
        }

        /** Returns what it found out; [before] is what an earlier route did. */
        private fun attempt(context: Context, network: NpuNetwork, route: NpuRoute, before: String): String {
            val trial = Npu.trial(context, network, route)
            val file = Npu.file(context, network)
            var found = ""
            fun stage(what: String) = Npu.remark(context, network, "$before${route.label} trial ${Npu.UNFINISHED}: $what")
            var kept = false
            trial.begin()
            try {
                stage("writing the network")
                file.parentFile?.listFiles { f -> f.name.startsWith(network.name.lowercase() + "-") && f.name.endsWith(".tflite") && f != file }?.forEach { it.delete() }
                // Preparing leaves the camera its share; measuring must be fair to both sides
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                if (route.needsFile && !file.exists()) network.write(context, file)
                stage("preparing it for the chip")
                var start = System.nanoTime()
                val input = sample(network)
                var load = 0f
                var npu = 0f
                var whole = false
                val got = Npu.load(context, network, route).use { model ->
                    load = millis(start)
                    stage("first run")
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                    whole = model.isWholeOnNpu
                    start = System.nanoTime()
                    val result = model.run(input)
                    val first = millis(start)
                    result.also { npu = (if (first > 3_000) 0..0 else 0..2).minOf { start = System.nanoTime(); model.run(input); millis(start) } }
                }
                // Only now, so that both never need memory at the same time
                stage("comparing with the processor")
                InferenceEngines.init(context)
                val expected = onProcessor(network, input)
                val cpu = (0..1).minOf { start = System.nanoTime(); onProcessor(network, input); millis(start) }
                val error = difference(network, got, expected)
                kept = error < 1 && npu < cpu * 0.9f
                trial.decide(if (kept) GpuTrial.Verdict.FAST else GpuTrial.Verdict.REJECTED, npu)
                // Right but too slow: more exact would be slower still
                if (route == NpuRoute.GPU && error < 1 && !kept) Npu.trial(context, network, NpuRoute.GPU_EXACT).decide(GpuTrial.Verdict.REJECTED)
                found = "%s %.0f ms, processor %.0f ms, error %.2f of the limit, %s, prepared in %.1f s"
                    .format(Locale.US, route.label, npu, cpu, error, if (whole) "complete" else "in part", load / 1000)
            } catch (e: Throwable) {
                Log.e(TAG, network.label, e)
                trial.decide(GpuTrial.Verdict.REJECTED)
                found = "${route.label} failed: $e"
            }
            Npu.remark(context, network, before + found)
            trial.end()
            // An NPU that works but is switched off still needs it
            if (Npu.possible(context, network).none { Npu.trial(context, network, it).verdict == GpuTrial.Verdict.FAST }) file.delete()
            return found
        }

        private fun millis(start: Long) = (System.nanoTime() - start) / 1e6f

        /** Something the network was made for, channels last. */
        internal fun sample(network: NpuNetwork): FloatArray {
            val random = Random(1)
            return when (network) {
                NpuNetwork.NIGHT -> {
                    val area = (NightDenoiseCore.TILE / 2).let { it * it }
                    FloatArray(NightDenoiseCore.INPUT_CHANNELS * area) { if (it % 13 < 12) random.nextFloat() else 0.1f }
                }
                NpuNetwork.DEPTH -> {
                    val w = ApertureDepthEstimator.INPUT_WIDTH
                    val h = ApertureDepthEstimator.INPUT_HEIGHT
                    // Ground up to a horizon with a box on it
                    FloatArray(3 * w * h) {
                        val x = it / 3 % w
                        val y = it / 3 / w
                        val c = it % 3
                        val v = when {
                            x in 200..320 && y in 180..340 -> 0.6f - 0.2f * c
                            y < h / 2 -> 0.55f + 0.15f * c
                            else -> 0.45f + 0.15f * sin(x * 0.08f) * sin(4000f / (y - h / 2 + 20))
                        }
                        (v + 0.02f * random.nextFloat() - 0.45f) / 0.226f
                    }
                }
            }
        }

        /** The same network the way the app runs it without an NPU; channels last on both sides. */
        internal fun onProcessor(network: NpuNetwork, input: FloatArray): FloatArray = when (network) {
            NpuNetwork.NIGHT -> {
                val edge = NightDenoiseCore.TILE / 2
                val shape = longArrayOf(1, NightDenoiseCore.INPUT_CHANNELS.toLong(), edge.toLong(), edge.toLong())
                val out = InferenceEngines.shared.run(
                    NightNeuralDenoiser.MODEL, mapOf("input" to FloatTensor(shape, channelsFirst(input, NightDenoiseCore.INPUT_CHANNELS))), listOf("output")
                )
                channelsLast(out.getValue("output").data, NightDenoiseCore.OUTPUT_CHANNELS)
            }
            NpuNetwork.DEPTH -> {
                val shape = longArrayOf(
                    1, 3, ApertureDepthEstimator.INPUT_HEIGHT.toLong(), ApertureDepthEstimator.INPUT_WIDTH.toLong()
                )
                InferenceEngines.shared.run(
                    InferenceEngines.MODEL_DEPTH_ANYTHING, mapOf("pixel_values" to FloatTensor(shape, channelsFirst(input, 3))), listOf("predicted_depth")
                ).getValue("predicted_depth").data
            }
        }

        /** 1 is the most that is accepted. Depth is relative, so there only its own range counts. */
        internal fun difference(network: NpuNetwork, got: FloatArray, expected: FloatArray): Float {
            if (got.size != expected.size || got.any { !it.isFinite() }) return Float.POSITIVE_INFINITY
            var worst = 0f
            var sum = 0.0
            for (i in got.indices) abs(got[i] - expected[i]).let {
                worst = max(worst, it)
                sum += it
            }
            if (network == NpuNetwork.NIGHT) return worst / 0.02f
            val range = max(1e-3f, expected.max() - expected.min())
            return max(worst / range / 0.15f, (sum / got.size).toFloat() / range / 0.01f)
        }

        internal fun channelsFirst(v: FloatArray, channels: Int): FloatArray {
            val area = v.size / channels
            val out = FloatArray(v.size)
            for (c in 0 until channels) for (i in 0 until area) out[c * area + i] = v[i * channels + c]
            return out
        }

        internal fun channelsLast(v: FloatArray, channels: Int): FloatArray {
            val area = v.size / channels
            val out = FloatArray(v.size)
            for (c in 0 until channels) for (i in 0 until area) out[i * channels + c] = v[c * area + i]
            return out
        }
    }
}
