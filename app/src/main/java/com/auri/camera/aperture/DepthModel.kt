package com.auri.camera.aperture

import com.auri.camera.ml.FloatTensor
import com.auri.camera.ml.InferenceEngine
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.ml.InferenceException

/** Estimates relative inverse depth from one picture. An NPU version can replace the default without other changes. */
interface DepthModel {
    /** Loads the model ahead of the first use. Blocking; throws when it cannot be loaded. */
    fun warmUp()

    /** [argb]: opaque sRGB pixels, row 0 = top. Blocking. */
    fun predict(argb: IntArray, width: Int, height: Int): ApertureDepthMap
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
