package com.auri.camera.ml

/**
 * Shared neural-network execution contract used by all Auri inference lanes.
 *
 * Models are addressed by logical name (or asset path), take named [FloatTensor] inputs, and
 * return named [FloatTensor] outputs. Backend selection is delegated to an [InferencePolicySelector]
 * so future NPU offloading can be introduced behind this interface without changing callers.
 */
interface InferenceEngine : AutoCloseable {

    /** Loads and caches the session for [modelName] ahead of first inference. */
    fun warmUp(modelName: String)

    /**
     * Executes [modelName] with [inputs].
     *
     * When [outputNames] is empty, all graph outputs are returned; otherwise only the named
     * outputs are fetched and returned in the result map.
     */
    fun run(
        modelName: String,
        inputs: Map<String, FloatTensor>,
        outputNames: List<String> = emptyList()
    ): Map<String, FloatTensor>

    /** Returns `true` if [modelName] is already loaded or resolvable for loading. */
    fun isModelAvailable(modelName: String): Boolean

    /** Unloads the cached session for [modelName] if present. */
    fun unload(modelName: String)
}

/**
 * Exception raised when a model cannot be loaded or fails during execution.
 */
open class InferenceException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
