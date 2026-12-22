package com.auri.camera.ml.npu

import android.content.Context
import android.content.ContextWrapper
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.NpuAcceleratorProvider
import java.io.File

/** One loaded `.tflite` network with one input and one output. Throws what LiteRT throws. Not for several threads at once. */
internal class LiteRtModel private constructor(private val environment: Environment, private val model: CompiledModel) : NpuModel {
    private val inputs = model.createInputBuffers()
    private val outputs = model.createOutputBuffers()

    override val isWholeOnNpu: Boolean get() = model.isNonCpuFullyAccelerated()

    override fun run(input: FloatArray): FloatArray {
        inputs[0].writeFloat(input)
        model.run(inputs, outputs)
        return outputs[0].readFloat()
    }

    override fun close() {
        (inputs + outputs).forEach { it.close() }
        model.close()
        environment.close()
    }

    companion object {
        /** On the NPU of [vendor]. Compiles the network on the first call, later calls find the result in [cache]. */
        fun onNpu(context: Context, vendor: NpuVendor, file: File, cache: File): LiteRtModel {
            val libraries = vendor.libraryFolder(context)
            val provider = object : NpuAcceleratorProvider {
                override fun isDeviceSupported() = true
                override fun isLibraryReady() = true
                override suspend fun downloadLibrary() {}
                override fun getLibraryDir() = libraries.path
            }
            cache.mkdirs()
            val own = object : ContextWrapper(context.applicationContext) {
                override fun getCacheDir() = cache
            }
            val options = CompiledModel.Options(Accelerator.NPU, Accelerator.CPU)
            if (vendor == NpuVendor.QUALCOMM) {
                options.qualcommOptions = CompiledModel.QualcommOptions(htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST)
            }
            return open(Environment.create(own, provider, emptyMap(), true), file, options) { environment ->
                // Without this LiteRT would quietly use the processor for everything
                check(Accelerator.NPU in environment.getAvailableAccelerators()) { "LiteRT found no NPU" }
            }
        }

        /** On the GPU, through OpenCL where the phone has it, else OpenGL. The compiled programs stay in [cache]. */
        fun onGpu(file: File, exact: Boolean, cache: File): LiteRtModel {
            cache.mkdirs()
            val options = CompiledModel.Options(Accelerator.GPU, Accelerator.CPU)
            options.gpuOptions = CompiledModel.GpuOptions(
                precision = if (exact) CompiledModel.GpuOptions.Precision.FP32 else CompiledModel.GpuOptions.Precision.FP16,
                // The viewfinder draws on the same GPU and goes first
                priority = CompiledModel.GpuOptions.Priority.LOW,
                serializationDir = cache.path,
                modelCacheKey = file.nameWithoutExtension + if (exact) "-32" else "-16",
                serializeProgramCache = true
            )
            return open(Environment.create(), file, options) { environment ->
                check(Accelerator.GPU in environment.getAvailableAccelerators()) { "LiteRT found no GPU" }
            }
        }

        /** On the processor, to check a converted network anywhere. */
        fun onCpu(file: File): LiteRtModel = open(Environment.create(), file, CompiledModel.Options.CPU) {}

        private fun open(environment: Environment, file: File, options: CompiledModel.Options, check: (Environment) -> Unit): LiteRtModel {
            var model: CompiledModel? = null
            try {
                check(environment)
                model = CompiledModel.create(file.path, options, environment)
                return LiteRtModel(environment, model)
            } catch (e: Throwable) {
                model?.close()
                environment.close()
                throw e
            }
        }
    }
}
