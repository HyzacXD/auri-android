package com.auri.camera.ml.npu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import com.auri.camera.night.NightDenoiseCore
import com.auri.camera.night.NightNeuralDenoiser
import java.nio.FloatBuffer
import java.util.EnumSet

/** A network on an accelerator, channels last on both sides. Throws what its runtime throws. Not for several threads at once. */
internal interface NpuModel : AutoCloseable {
    /** No operation is left to the processor. */
    val isWholeOnNpu: Boolean
    fun run(input: FloatArray): FloatArray
}

/**
 * The night network through Android's own Neural Networks API. Deprecated since Android 15, but it reaches the drivers a
 * phone's maker installed, for example on Exynos, without a library of the chip's maker inside the app. The driver
 * decides whether that is the NPU, the DSP or the GPU. The depth network has operations and half precision weights that
 * ONNX Runtime does not hand to NNAPI.
 */
internal class NnapiModel(context: Context) : NpuModel {
    private val environment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    /** Otherwise the session could not have been created. */
    override val isWholeOnNpu get() = true

    init {
        val network = context.assets.open(NightNeuralDenoiser.MODEL).use { it.readBytes() }
        session = OrtSession.SessionOptions().use { options ->
            // Fail instead of quietly using the processor: neither ONNX Runtime's own code nor NNAPI's
            options.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.CPU_DISABLED))
            // Drivers want to know every size beforehand
            for ((name, size) in listOf("h" to EDGE, "w" to EDGE)) options.setSymbolicDimensionValue(name, size)
            environment.createSession(network, options)
        }
    }

    override fun run(input: FloatArray): FloatArray {
        val shape = longArrayOf(1, NightDenoiseCore.INPUT_CHANNELS.toLong(), EDGE, EDGE)
        val data = FloatBuffer.wrap(NpuTrialService.channelsFirst(input, NightDenoiseCore.INPUT_CHANNELS))
        return OnnxTensor.createTensor(environment, data, shape).use { tensor ->
            session.run(mapOf("input" to tensor)).use { result ->
                val out = (result[0] as OnnxTensor).floatBuffer
                NpuTrialService.channelsLast(FloatArray(out.remaining()).also(out::get), NightDenoiseCore.OUTPUT_CHANNELS)
            }
        }
    }

    override fun close() = session.close()

    private companion object {
        const val EDGE = NightDenoiseCore.TILE / 2L
    }
}
