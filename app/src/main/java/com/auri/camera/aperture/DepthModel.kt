package com.auri.camera.aperture

import android.content.Context
import com.auri.camera.ml.FloatTensor
import com.auri.camera.ml.InferenceEngine
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.ml.InferenceException
import com.auri.camera.ml.npu.Npu
import com.auri.camera.ml.npu.NpuNetwork

/** Estimates relative inverse depth from one picture. */
interface DepthModel {
    /** Loads the model ahead of the first use. Blocking; throws when it cannot be loaded. */
    fun warmUp()

    /** [argb]: opaque sRGB pixels, row 0 = top. Blocking. */
    fun predict(argb: IntArray, width: Int, height: Int): ApertureDepthMap
}

/** On the NPU where it proved itself ([Npu]), otherwise or when that fails through [other]. */
internal class NpuDepthModel(private val context: Context, private val other: DepthModel = OnnxDepthModel()) : DepthModel {
    private var npu: Npu.Session? = null
    private var asked = 0L
    private var changes = Npu.changes

    /** The trial may end while the app runs, so ask again now and then. */
    private fun session(): Npu.Session? {
        if (changes != Npu.changes) {
            // The switch in the settings: choose again
            changes = Npu.changes
            npu?.close()
            npu = null
            asked = 0
        }
        val now = System.nanoTime()
        if (npu == null && (asked == 0L || now - asked > 5_000_000_000)) {
            asked = now
            npu = Npu.open(context, NpuNetwork.DEPTH)
        }
        return npu
    }

    @Synchronized
    override fun warmUp() {
        if (session() == null) other.warmUp()
    }

    @Synchronized
    override fun predict(argb: IntArray, width: Int, height: Int): ApertureDepthMap {
        val start = System.nanoTime()
        fun done(runner: String) = Npu.used(context, NpuNetwork.DEPTH, runner, (System.nanoTime() - start) / 1_000_000, keep = false)
        if (width == ApertureDepthEstimator.INPUT_WIDTH && height == ApertureDepthEstimator.INPUT_HEIGHT) session()?.let { npu ->
            val x = FloatArray(argb.size * 3)
            for (i in argb.indices) for (c in 0..2) x[3 * i + c] = ((argb[i] shr (16 - 8 * c) and 255) / 255f - MEAN[c]) / DEVIATION[c]
            val out = npu.run(x)
            if (out != null && out.size == argb.size && out.all { it.isFinite() }) return ApertureDepthMap(width, height, out).also { done(if (npu.route.isGpu) npu.route.label else "NPU") }
            if (out != null) npu.reject("no depth in the result")
            this.npu = null
        }
        return other.predict(argb, width, height).also { done("processor") }
    }

    private companion object {
        val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        val DEVIATION = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}

/** Depth Anything V2 Small through the shared ONNX Runtime engine. Width and height must be multiples of 14. */
class OnnxDepthModel(
    private val modelName: String = InferenceEngines.MODEL_DEPTH_ANYTHING,
    private val engine: () -> InferenceEngine = { InferenceEngines.shared }
) : DepthModel {
    // One run already uses every thread the policy allows
    private val lock = Any()

    override fun warmUp() = engine().warmUp(modelName)

    override fun predict(argb: IntArray, width: Int, height: Int): ApertureDepthMap {
        require(width % PATCH == 0 && height % PATCH == 0 && argb.size == width * height) { "${width}x$height" }
        val n = width * height
        val x = FloatArray(n * 3)
        for (i in 0 until n) {
            val p = argb[i]
            x[i] = ((p shr 16 and 255) / 255f - 0.485f) / 0.229f
            x[n + i] = ((p shr 8 and 255) / 255f - 0.456f) / 0.224f
            x[2 * n + i] = ((p and 255) / 255f - 0.406f) / 0.225f
        }
        val shape = longArrayOf(1, 3, height.toLong(), width.toLong())
        val out = synchronized(lock) { engine().run(modelName, mapOf(INPUT to FloatTensor(shape, x)), listOf(OUTPUT)) }
        val depth = out[OUTPUT] ?: throw InferenceException("$modelName returned no $OUTPUT")
        val h = depth.shape[depth.rank - 2].toInt()
        val w = depth.shape[depth.rank - 1].toInt()
        return ApertureDepthMap(w, h, depth.data)
    }

    companion object {
        const val PATCH = 14
        private const val INPUT = "pixel_values"
        private const val OUTPUT = "predicted_depth"
    }
}
