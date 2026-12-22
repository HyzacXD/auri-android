package com.auri.camera.night

import android.content.Context
import android.opengl.GLES31
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.auri.camera.BuildConfig
import com.auri.camera.gpu.Gpu
import com.auri.camera.ml.FloatTensor
import com.auri.camera.ml.InferenceEngine
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.ml.npu.Npu
import com.auri.camera.ml.npu.NpuNetwork
import com.auri.camera.ml.npu.NpuTrialService
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Runs the night network (`iro_night_denoise.onnx`, 0.85 M weights, written by `scripts/night_denoise_to_onnx.py`) for
 * [NightDenoiseCore]: on the NPU or the GPU where they proved themselves ([Npu], [GpuTrial]), otherwise or when those
 * fail on the CPU.
 * Architecture and starting weights: cszn/KAIR, MIT.
 */
internal class NightNeuralDenoiser(private val context: Context, private val engine: () -> InferenceEngine) {
    private var usable: Boolean? = null
    internal var trial: GpuTrial? = null

    /** What did the last photo; for logs and tests. */
    var lastRunner = ""
        private set

    /** `false`: nothing usable was written, use the classic denoiser. Only on the thread of [gpu]. */
    @Synchronized
    fun denoise(gpu: Gpu, source: NightDenoiseCore.Source, dst: NightDenoiseCore.Destination, amount: Float): Boolean {
        val noise = NightDenoiseCore.estimateNoise(source) ?: return false
        val start = SystemClock.elapsedRealtime()
        val trial = trial ?: newTrial().also { trial = it }
        var network: NightGpuNetwork? = null
        var npu = Npu.open(context, NpuNetwork.NIGHT)
        // A quarter of a tile was timed on the GPU
        if (npu != null && trial.verdict != GpuTrial.Verdict.REJECTED && trial.millis > 0 && trial.millis * 4 < npu.millis) {
            npu.close()
            npu = null
        }
        try {
            if (npu == null && trial.verdict == GpuTrial.Verdict.UNKNOWN) attempt(trial, gpu)
            // The CPU's own check waits until the CPU is needed
            val cpu = NightDenoiseCore.Inference { input, n -> if (isUsable()) run(input, n) else null }
            val runners = ArrayList<NightDenoiseCore.Inference>()
            val onNpu = npu?.let { n -> NightDenoiseCore.Inference { input, _ -> npuTile(n, input) } }
            onNpu?.let(runners::add)
            if (trial.verdict == GpuTrial.Verdict.FAST || trial.verdict == GpuTrial.Verdict.EXACT) {
                trial.begin()
                network = guarded { open(gpu, trial.verdict == GpuTrial.Verdict.EXACT) }
                network?.let { g ->
                    // A quarter of a tile was timed: at most about 20 ms per dispatch
                    g.bands = ceil(trial.millis * 4 / g.layers / 20).toInt().coerceIn(1, 32)
                    runners.add { input, n -> guarded { g.run(input, n) } }
                }
                if (network == null) trial.decide(GpuTrial.Verdict.REJECTED)
            }
            runners.add(cpu)
            val names = runners.map { if (it === onNpu) "npu" else if (it === cpu) "cpu" else "gpu" }
            lastRunner = names.first()
            val done = NightDenoiseCore.denoise(source, dst, noise, amount, runners) { failed ->
                val next = names.getOrNull(runners.indexOf(failed) + 1)
                if (next != null) {
                    Log.w(TAG, "$lastRunner failed during a photo, $next continues")
                    lastRunner += ", then $next"
                }
                if (failed === onNpu) npu?.reject("wrong result in a photo") else if (failed !== cpu) trial.decide(GpuTrial.Verdict.REJECTED)
            }
            val took = SystemClock.elapsedRealtime() - start
            Log.i(TAG, "night network: $lastRunner, $took ms")
            Npu.used(context, NpuNetwork.NIGHT, lastRunner, took, keep = true)
            return done
        } finally {
            npu?.close()
            guarded { network?.close() }
            trial.end()
            engine().unload(MODEL)
        }
    }

    private fun npuTile(npu: Npu.Session, input: FloatArray): FloatArray? =
        npu.run(NpuTrialService.channelsLast(input, NightDenoiseCore.INPUT_CHANNELS))
            ?.let { NpuTrialService.channelsFirst(it, NightDenoiseCore.OUTPUT_CHANNELS) }

    // MARK: - GPU

    private fun newTrial(): GpuTrial {
        val prefs = context.getSharedPreferences("auri_gpu", Context.MODE_PRIVATE)
        val store = object : GpuTrial.Store {
            override fun get() = prefs.getString("night", null)
            override fun put(value: String) {
                prefs.edit().putString("night", value).commit()
            }
        }
        val driver = listOf(GLES31.GL_VENDOR, GLES31.GL_RENDERER, GLES31.GL_VERSION).joinToString { GLES31.glGetString(it).orEmpty() }
        return GpuTrial(store, "$driver, ${Build.FINGERPRINT}, ${BuildConfig.VERSION_CODE}")
    }

    /** Decides whether the GPU agrees with the reference and the CPU and is faster. Takes about a second, once per phone. */
    private fun attempt(trial: GpuTrial, gpu: Gpu) {
        trial.begin()
        val edge = 128
        val area = edge * edge
        val random = Random(1)
        val input = FloatArray(NightDenoiseCore.INPUT_CHANNELS * area) { if (it < 12 * area) random.nextFloat() else 0.1f }
        val expected = if (isUsable()) run(input, edge) else null
        val cpu = if (expected != null) fastest { run(input, edge) } else Float.POSITIVE_INFINITY
        for (verdict in listOf(GpuTrial.Verdict.FAST, GpuTrial.Verdict.EXACT)) {
            var gpuTime = Float.POSITIVE_INFINITY
            val error = guarded {
                open(gpu, verdict == GpuTrial.Verdict.EXACT).use { g ->
                    val reference = worst { x, n -> g.run(x, n) }
                    if (!(reference < TOLERANCE)) return@use reference
                    // A sixteenth of the work first: a hopelessly slow GPU must not hold up the photo
                    val small = FloatArray(NightDenoiseCore.INPUT_CHANNELS * 32 * 32)
                    if (fastest { g.run(small, 32) } > cpu / 4) return@use reference
                    val got = g.run(input, edge)
                    gpuTime = fastest { g.run(input, edge) }
                    if (expected == null) reference else maxOf(reference, difference(got, expected, 0))
                }
            } ?: Float.POSITIVE_INFINITY
            Log.i(TAG, "GPU trial $verdict: error $error, $gpuTime ms, CPU $cpu ms")
            val found = "GPU %.0f ms, processor %.0f ms, error %.2f of the limit".format(java.util.Locale.US, gpuTime, cpu, error / TOLERANCE)
            context.getSharedPreferences("auri_gpu", Context.MODE_PRIVATE).edit().putString("night_found", found).apply()
            if (error < TOLERANCE) {
                trial.decide(if (gpuTime < cpu * 0.9f) verdict else GpuTrial.Verdict.REJECTED, gpuTime)
                trial.end()
                return
            }
        }
        trial.decide(GpuTrial.Verdict.REJECTED)
        trial.end()
    }

    private fun open(gpu: Gpu, exact: Boolean) =
        NightGpuNetwork(context, gpu, NightWeights(context.assets.open(MODEL).use { it.readBytes() }), exact)

    /** Largest difference of the GPU from the reference. */
    internal fun selfCheck(gpu: Gpu, exact: Boolean): Float = open(gpu, exact).use { g -> worst { x, n -> g.run(x, n) } }

    private inline fun fastest(block: () -> Unit): Float = (0..1).minOf {
        val t = System.nanoTime()
        block()
        (System.nanoTime() - t) / 1e6f
    }

    /** `null` when [block] fails; whatever a driver throws must not cost the photo. */
    private inline fun <T> guarded(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.e(TAG, "night network on the GPU", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "night network on the GPU", e)
        null
    }

    // MARK: - Checks

    /** Before any photo depends on it, the network must reproduce the bundled reference output on this device. */
    private fun isUsable(): Boolean = usable ?: (selfCheck() < TOLERANCE).also {
        usable = it
        if (!it) Log.e(TAG, "night network failed its self-check")
    }

    /** Largest difference of the CPU from the reference. */
    internal fun selfCheck(): Float = worst(::run)

    private fun worst(network: NightDenoiseCore.Inference): Float {
        val bytes = context.assets.open("leica_engine/iro_night_denoise_check.bin").use { it.readBytes() }
        val values = FloatArray(bytes.size / 4).also {
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
        }
        val inputs = NightDenoiseCore.INPUT_CHANNELS * 16 * 16
        if (values.size != inputs + NightDenoiseCore.OUTPUT_CHANNELS * 16 * 16) return Float.POSITIVE_INFINITY
        return difference(network.run(values.copyOf(inputs), 16) ?: return Float.POSITIVE_INFINITY, values, inputs)
    }

    /** Largest difference of [got] from [expected], which starts at [offset]. */
    private fun difference(got: FloatArray, expected: FloatArray, offset: Int): Float {
        if (got.size != expected.size - offset) return Float.POSITIVE_INFINITY
        var worst = 0f
        for (i in got.indices) {
            val d = abs(got[i] - expected[offset + i])
            worst = if (d.isFinite()) max(worst, d) else return Float.POSITIVE_INFINITY
        }
        return worst
    }

    internal fun run(input: FloatArray, edge: Int): FloatArray? = try {
        val shape = longArrayOf(1, NightDenoiseCore.INPUT_CHANNELS.toLong(), edge.toLong(), edge.toLong())
        engine().run(MODEL, mapOf("input" to FloatTensor(shape, input)), listOf("output"))["output"]?.data
    } catch (e: Exception) {
        Log.e(TAG, "night network", e)
        null
    }

    /** What the settings say about the GPU. */
    class GpuReport(val isTested: Boolean, val isUsed: Boolean, val text: String)

    companion object {
        private const val TAG = "AuriNight"

        /** From what the trial stored; needs no GPU. */
        fun gpuReport(context: Context): GpuReport {
            val prefs = context.getSharedPreferences("auri_gpu", Context.MODE_PRIVATE)
            val parts = prefs.getString("night", null)?.split('|', limit = 4)
            // An update of the app or the system asks again
            val isCurrent = parts?.size == 4 && parts[3].endsWith("${Build.FINGERPRINT}, ${BuildConfig.VERSION_CODE}")
            val verdict = if (isCurrent) GpuTrial.Verdict.entries.find { it.name == parts!![0] } else null
            val hasDied = isCurrent && (parts!![1].toIntOrNull() ?: 0) >= GpuTrial.MAX_UNFINISHED
            val driver = if (isCurrent) parts!![3].substringBefore(", ${Build.FINGERPRINT}") else ""
            val found = prefs.getString("night_found", null)?.let { " · $it" }.orEmpty()
            return when {
                hasDied -> GpuReport(true, false, "not used, the app died while using it · $driver$found")
                verdict == GpuTrial.Verdict.FAST -> GpuReport(true, true, "passed with 16-bit arithmetic · $driver$found")
                verdict == GpuTrial.Verdict.EXACT -> GpuReport(true, true, "passed with 32-bit arithmetic · $driver$found")
                verdict == GpuTrial.Verdict.REJECTED -> GpuReport(true, false, "tested and not used · $driver$found")
                else -> GpuReport(false, false, "not tested yet, only needed when the NPU is not used")
            }
        }
        private const val TOLERANCE = 0.02f
        const val MODEL = "leica_engine/iro_night_denoise.onnx"

        @Volatile
        private var instance: NightNeuralDenoiser? = null

        fun getInstance(context: Context): NightNeuralDenoiser = instance ?: synchronized(this) {
            instance ?: NightNeuralDenoiser(context.applicationContext) {
                InferenceEngines.init(context.applicationContext)
                InferenceEngines.shared
            }.also { instance = it }
        }
    }
}
