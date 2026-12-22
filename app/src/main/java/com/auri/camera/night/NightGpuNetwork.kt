package com.auri.camera.night

import android.content.Context
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.GlChecks
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.min

/**
 * The night network as compute shaders (`night_conv.comp`), one dispatch per layer. Only for the thread of [gpu].
 * GPU memory for a tile of the photo: about 30 MB.
 */
internal class NightGpuNetwork(context: Context, private val gpu: Gpu, net: NightWeights, exact: Boolean) : AutoCloseable {
    private class Step(val base: Int, val inputs: Int, val outputs: Int)

    private val shader = if (exact) "night_conv_exact.comp" else "night_conv.comp"
    private val steps = ArrayList<Step>()
    private val weights: GpuBuffer
    val layers get() = steps.size
    private var edge = 0
    private var maps: List<GpuImage> = emptyList()
    private var result: GpuImage? = null
    private var staging: ByteBuffer = ByteBuffer.allocate(0)

    /** Each layer is split into this many dispatches, so that a slow GPU still draws the screen in between. */
    var bands = 1

    init {
        if (exact) {
            val source = context.assets.open("shaders/night_conv.comp").use { it.readBytes().decodeToString() }
            gpu.registerShader(shader, source.replace("mediump", "highp"))
        }
        var size = 0
        for (l in net.layers) {
            val i = slices(l.inputs)
            val o = slices(l.outputs)
            steps.add(Step(size, i, o))
            size += o * i * 18 + o
        }
        val packed = ByteBuffer.allocateDirect(size * 16).order(ByteOrder.nativeOrder())
        for ((l, s) in net.layers.zip(steps)) {
            val start = s.base * 16
            for (o in 0 until l.outputs) {
                for (i in 0 until l.inputs) for (k in 0 until 9) {
                    val matrix = ((o / 4 * s.inputs + i / 4) * 9 + k) * 32
                    packed.putShort(start + matrix + i % 4 * 8 + o % 4 * 2, l.weights.getShort(((o * l.inputs + i) * 9 + k) * 2))
                }
                packed.putShort(start + (s.outputs * s.inputs * 18 + o / 4) * 16 + o % 4 * 2, l.bias.getShort(o * 2))
            }
        }
        weights = gpu.buffer(packed.capacity(), packed)
    }

    /** As [NightDenoiseCore.Inference]; [n] must be a multiple of 16. Throws when the GPU reports an error. */
    fun run(input: FloatArray, n: Int): FloatArray {
        require(n % 16 == 0)
        allocate(n)
        val area = n * n
        // Input slices side by side; channels 14 to 16 stay zero
        val floats = staging.asFloatBuffer()
        for (c in 0 until NightDenoiseCore.INPUT_CHANNELS) for (y in 0 until n) {
            var at = (y * n * IN_COLUMNS + c / 4 * n) * 4 + c % 4
            for (i in c * area + y * n until c * area + y * n + n) {
                floats.put(at, input[i])
                at += 4
            }
        }
        val out = result!!
        gpu.upload(n * IN_COLUMNS, n, Fmt.RGBA16F, staging).use { first ->
            for ((i, s) in steps.withIndex()) {
                val last = i == steps.lastIndex
                val from = if (i == 0) first else maps[(i + 1) % 2]
                val columns = if (last) OUT_COLUMNS else COLUMNS
                val rows = (s.outputs + columns - 1) / columns * n
                val band = (ceil(rows.toDouble() / bands / 8).toInt() * 8).coerceAtLeast(8)
                for (y in 0 until rows step band) {
                    gpu.dispatch(
                        shader, listOf(if (last) out else maps[i % 2]), listOf(from, weights), n * columns / 16, (min(band, rows - y) + 7) / 8
                    ) {
                        int("uEdge", n)
                        int("uSrcSlices", s.inputs)
                        int("uSrcColumns", if (i == 0) IN_COLUMNS else COLUMNS)
                        int("uDstSlices", s.outputs)
                        int("uDstColumns", columns)
                        int("uBase", s.base)
                        int("uY0", y)
                        bool("uRelu", !last)
                    }
                }
            }
            val texels = gpu.downloadFloats(out)
            GlChecks.checkGl("night network", force = true)
            return FloatArray(NightDenoiseCore.OUTPUT_CHANNELS * area).also {
                for (c in 0 until NightDenoiseCore.OUTPUT_CHANNELS) for (y in 0 until n) {
                    var at = (y * n * OUT_COLUMNS + c / 4 * n) * 4 + c % 4
                    for (x in c * area + y * n until c * area + y * n + n) {
                        it[x] = texels[at]
                        at += 4
                    }
                }
            }
        }
    }

    private fun allocate(n: Int) {
        if (n == edge) return
        release()
        maps = listOf(gpu.image(n * COLUMNS, n * ROWS), gpu.image(n * COLUMNS, n * ROWS))
        result = gpu.image(n * OUT_COLUMNS, n)
        staging = ByteBuffer.allocateDirect(n * n * IN_COLUMNS * 16).order(ByteOrder.nativeOrder())
        edge = n
    }

    private fun release() {
        maps.forEach { it.close() }
        maps = emptyList()
        result?.close()
        result = null
        edge = 0
    }

    override fun close() {
        release()
        weights.close()
    }

    companion object {
        // 24 slices of 96 channels; with tiles of 256 the atlas is 1536 wide, below the 2048 every GPU supports
        private const val COLUMNS = 6
        private const val ROWS = 4
        private const val IN_COLUMNS = 4
        private const val OUT_COLUMNS = 3

        private fun slices(channels: Int) = (channels + 3) / 4
    }
}
