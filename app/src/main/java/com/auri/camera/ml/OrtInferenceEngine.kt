package com.auri.camera.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import java.util.LinkedHashSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * ONNX Runtime [InferenceEngine] running on the plain CPU backend by default (XNNPACK is opt-in, see [InferenceBackend]).
 *
 * Never enables vendor execution providers (NNAPI, QNN, NeuroPilot) by default. Sessions are
 * lazily created per model name, cached safely across threads, and closed deterministically on
 * [unload] or [close].
 */
class OrtInferenceEngine(
    private val modelResolver: ModelResolver,
    private val policySelector: InferencePolicySelector = InferencePolicySelector.DEFAULT
) : InferenceEngine {

    private class ManagedSession(
        val session: OrtSession,
        val activeBackend: InferenceBackend
    ) {
        val rwLock = ReentrantReadWriteLock()
        @Volatile
        var closed: Boolean = false
    }

    private val closed = AtomicBoolean(false)
    private val sessionLock = Any()
    private val sessions = ConcurrentHashMap<String, ManagedSession>()

    /** Returns the active backend used for a loaded model, or `null` if not loaded yet. */
    fun activeBackendFor(modelName: String): InferenceBackend? = sessions[modelName]?.activeBackend

    override fun isModelAvailable(modelName: String): Boolean {
        if (closed.get()) return false
        return sessions.containsKey(modelName) || modelResolver.isAvailable(modelName)
    }

    override fun warmUp(modelName: String) {
        getOrCreateSession(modelName)
    }

    override fun run(
        modelName: String,
        inputs: Map<String, FloatTensor>,
        outputNames: List<String>
    ): Map<String, FloatTensor> {
        check(!closed.get()) { "OrtInferenceEngine has been closed" }
        val managed = getOrCreateSession(modelName)
        val readLock = managed.rwLock.readLock()
        readLock.lock()
        try {
            if (managed.closed || closed.get()) {
                throw InferenceException("Session for model '$modelName' has been closed")
            }
            val env = OrtEnvironment.getEnvironment()

            val ortInputs = LinkedHashMap<String, OnnxTensor>(inputs.size)
            try {
                for ((name, tensor) in inputs) {
                    ortInputs[name] = OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(tensor.data),
                        tensor.shape
                    )
                }

                val result = if (outputNames.isEmpty()) {
                    managed.session.run(ortInputs)
                } else {
                    managed.session.run(ortInputs, LinkedHashSet(outputNames))
                }

                result.use { res ->
                    val outputs = LinkedHashMap<String, FloatTensor>(res.size())
                    for (entry in res) {
                        val value = entry.value
                        val tensor = value as? OnnxTensor
                            ?: throw InferenceException(
                                "Model '$modelName' output '${entry.key}' is not a dense tensor (${value::class.java.name})"
                            )
                        val shape = tensor.info.shape.copyOf()
                        val buf = tensor.floatBuffer
                            ?: throw InferenceException(
                                "Model '$modelName' output '${entry.key}' is not float32 (type=${tensor.info.type})"
                            )
                        val dup = buf.duplicate()
                        val floats = FloatArray(dup.remaining())
                        dup.get(floats)
                        outputs[entry.key] = FloatTensor(shape, floats)
                    }
                    return outputs
                }
            } catch (e: InferenceException) {
                throw e
            } catch (e: Throwable) {
                throw InferenceException("Inference failed for model '$modelName'", e)
            } finally {
                for (tensor in ortInputs.values) {
                    try {
                        tensor.close()
                    } catch (_: Throwable) {
                        // Best-effort cleanup of native input tensors
                    }
                }
            }
        } finally {
            readLock.unlock()
        }
    }

    override fun unload(modelName: String) {
        val removed = synchronized(sessionLock) {
            sessions.remove(modelName)
        }
        removed?.let { closeManagedSafely(it) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose = synchronized(sessionLock) {
            val copy = sessions.values.toList()
            sessions.clear()
            copy
        }
        for (managed in toClose) {
            closeManagedSafely(managed)
        }
    }

    private fun getOrCreateSession(modelName: String): ManagedSession {
        check(!closed.get()) { "OrtInferenceEngine has been closed" }
        sessions[modelName]?.let { return it }

        synchronized(sessionLock) {
            check(!closed.get()) { "OrtInferenceEngine has been closed" }
            sessions[modelName]?.let { return it }

            val file = modelResolver.modelFile(modelName)
            val bytes = if (file != null) ByteArray(0) else modelResolver.loadBytes(modelName)
                ?: throw InferenceException("Model '$modelName' not found by ModelResolver")
            val policy = policySelector.select(modelName)
            val env = OrtEnvironment.getEnvironment()
            val managed = createSession(env, modelName, bytes, file, policy)
            sessions[modelName] = managed
            return managed
        }
    }

    private fun createSession(
        env: OrtEnvironment,
        modelName: String,
        bytes: ByteArray,
        file: File?,
        policy: InferencePolicy
    ): ManagedSession {
        val wantXnnpack = policy.backend == InferenceBackend.ORT_CPU_XNNPACK &&
            OrtEnvironment.getAvailableProviders().contains(OrtProvider.XNNPACK)

        if (wantXnnpack) {
            try {
                val session = createSessionWithBackend(env, bytes, file, policy, useXnnpack = true)
                return ManagedSession(session, InferenceBackend.ORT_CPU_XNNPACK)
            } catch (e: OrtException) {
                if (!policy.allowCpuFallback) {
                    throw InferenceException("Failed to create XNNPACK session for '$modelName'", e)
                }
            }
        }

        try {
            val session = createSessionWithBackend(env, bytes, file, policy, useXnnpack = false)
            return ManagedSession(session, InferenceBackend.ORT_CPU)
        } catch (e: Throwable) {
            throw InferenceException("Failed to create CPU ORT session for '$modelName'", e)
        }
    }

    private fun createSessionWithBackend(
        env: OrtEnvironment,
        bytes: ByteArray,
        file: File?,
        policy: InferencePolicy,
        useXnnpack: Boolean
    ): OrtSession {
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(policy.intraOpNumThreads)
            opts.setInterOpNumThreads(policy.interOpNumThreads)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            if (useXnnpack) {
                opts.addXnnpack(mapOf("intra_op_num_threads" to policy.intraOpNumThreads.toString()))
            }
            return if (file != null) env.createSession(file.path, opts) else env.createSession(bytes, opts)
        }
    }

    private fun closeManagedSafely(managed: ManagedSession) {
        val writeLock = managed.rwLock.writeLock()
        writeLock.lock()
        try {
            if (managed.closed) return
            managed.closed = true
            try {
                managed.session.close()
            } catch (_: Throwable) {
                // Best-effort native release
            }
        } finally {
            writeLock.unlock()
        }
    }
}

/**
 * Process-wide shared [InferenceEngine] holder, initialized once from [Context].
 */
object InferenceEngines {
    const val MODEL_M9_DISTILL_LOWRES = "m9_distill_lowres"
    /** Depth Anything V2 Small, half-precision weights (Apache 2.0, onnx-community export). */
    const val MODEL_DEPTH_ANYTHING = "depth_anything_v2_small_fp16"

    private val defaultModelAliases = mapOf(
        MODEL_M9_DISTILL_LOWRES to "leica_engine/m9_distill_lowres.onnx"
    )

    private val lock = Any()

    @Volatile
    private var resolver: AssetModelResolver? = null

    @Volatile
    private var engine: InferenceEngine? = null

    /**
     * Initializes the shared ONNX Runtime [InferenceEngine] from application assets.
     * Safe to call multiple times (subsequent calls are no-ops unless [reset] was called).
     */
    fun init(
        context: Context,
        policySelector: InferencePolicySelector = InferencePolicySelector.DEFAULT
    ) {
        if (engine != null) return
        synchronized(lock) {
            if (engine != null) return
            val app = context.applicationContext
            val assetResolver = AssetModelResolver(app.assets, defaultModelAliases, File(app.noBackupFilesDir, "models"))
            assetResolver.registerSplitAsset(MODEL_DEPTH_ANYTHING, "leica_engine/depth/model_fp16.onnx")
            resolver = assetResolver
            engine = OrtInferenceEngine(assetResolver, policySelector)
        }
    }

    /** Registers a logical model alias pointing to an asset path for any lane to use. */
    fun registerAsset(modelName: String, assetPath: String) {
        resolver?.registerAsset(modelName, assetPath)
    }

    val isInitialized: Boolean get() = engine != null

    val shared: InferenceEngine
        get() = engine
            ?: error("InferenceEngines.init(context) must be called before accessing InferenceEngines.shared")

    /** Returns [shared] if initialized, or `null` otherwise. */
    fun sharedOrNull(): InferenceEngine? = engine

    /** Replaces or resets the shared engine (intended for tests). */
    internal fun resetForTest() {
        val old = synchronized(lock) {
            val prev = engine
            engine = null
            resolver = null
            prev
        }
        old?.close()
    }
}
