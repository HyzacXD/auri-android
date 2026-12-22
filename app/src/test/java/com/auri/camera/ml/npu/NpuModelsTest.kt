package com.auri.camera.ml.npu

import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.night.NightDenoiseCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Writes the two networks as the phone does. With `AURI_NPU_MODELS` set to a folder they stay there, for the chip makers'
 * compilers on a computer.
 */
class NpuModelsTest {
    private val assets = listOf(File("src/main/assets/leica_engine"), File("app/src/main/assets/leica_engine")).first { it.exists() }

    private fun written(name: String, weights: Long, write: (File) -> Unit) {
        val kept = System.getenv("AURI_NPU_MODELS")?.let(::File)
        val file = if (kept != null) File(kept, "$name.tflite") else File.createTempFile(name, ".tflite")
        try {
            write(file)
            val head = ByteArray(8).also { b -> file.inputStream().use { it.read(b) } }
            assertEquals("TFL3", head.decodeToString(4, 8))
            assertTrue("${file.length()}", file.length() in weights..weights + weights / 10)
        } finally {
            if (kept == null) file.delete()
        }
    }

    @Test
    fun night() = written("night", 3_400_000) {
        NpuModels.writeNight(File(assets, "iro_night_denoise.onnx").readBytes(), NightDenoiseCore.TILE / 2, it)
    }

    @Test
    fun depth() = written("depth", 98_000_000) { file ->
        val data = RandomAccessFile(File(assets, "depth/model_fp16.onnx_data"), "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
        NpuModels.writeDepth(
            File(assets, "depth/model_fp16.onnx").readBytes(), data, ApertureDepthEstimator.INPUT_WIDTH, ApertureDepthEstimator.INPUT_HEIGHT, file
        )
    }

    @Test
    fun halfPrecision() {
        for ((bits, value) in listOf(0x3c00 to 1f, 0xc000 to -2f, 0x7bff to 65504f, 0x0001 to 5.9604645e-8f, 0x3555 to 0.33325195f, 0x8000 to -0f)) {
            assertEquals(value, NpuModels.halfToFloat(bits.toShort()), 0f)
        }
        assertEquals(Float.POSITIVE_INFINITY, NpuModels.halfToFloat(0x7c00), 0f)
    }
}
