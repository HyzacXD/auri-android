package com.auri.camera.ml

/**
 * Execution backends supported by [InferenceEngine].
 *
 * Only CPU and XNNPACK via ONNX Runtime exist right now;
 * NPU/vendor execution providers (QNN, NeuroPilot, NNAPI) are intentionally omitted.
 */
enum class InferenceBackend {
    /**
     * ONNX Runtime CPU with the XNNPACK execution provider. Opt-in per model only: in ONNX Runtime 1.20.0 its
     * bilinear Resize kernel reads an overwritten pointer table and crashes the process after some runs
     * (reproduced with the full m9_distill.onnx). Never use it for a graph with a linear Resize.
     */
    ORT_CPU_XNNPACK,

    /** Plain ONNX Runtime CPU execution provider (default). */
    ORT_CPU
}

/**
 * Backend and threading configuration chosen by [InferencePolicySelector] for each model.
 */
data class InferencePolicy(
    val backend: InferenceBackend = InferenceBackend.ORT_CPU,
    val intraOpNumThreads: Int = defaultIntraOpThreads(),
    val interOpNumThreads: Int = 1,
    val allowCpuFallback: Boolean = true
) {
    init {
        require(intraOpNumThreads >= 1) { "intraOpNumThreads must be >= 1, got $intraOpNumThreads" }
        require(interOpNumThreads >= 1) { "interOpNumThreads must be >= 1, got $interOpNumThreads" }
    }

    companion object {
        val DEFAULT: InferencePolicy = InferencePolicy()

        fun defaultIntraOpThreads(): Int =
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }
}

/**
 * Policy callback selecting the execution backend and thread budget for a named model.
 */
fun interface InferencePolicySelector {
    fun select(modelName: String): InferencePolicy

    companion object {
        val DEFAULT: InferencePolicySelector = InferencePolicySelector { InferencePolicy.DEFAULT }
    }
}
