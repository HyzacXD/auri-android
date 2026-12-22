package com.auri.camera.night

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The convolutions of `iro_night_denoise.onnx`, read from the model itself so that GPU and CPU can never differ. */
internal class NightWeights(model: ByteArray) {
    /** Half floats: [weights] in the order output, input, row, column; one [bias] per output. */
    class Layer(val inputs: Int, val outputs: Int, val weights: ByteBuffer, val bias: ByteBuffer)

    val layers: List<Layer>

    init {
        val tensors = HashMap<String, ByteBuffer>()
        fields(ByteBuffer.wrap(model)) { field, graph ->
            if (field == 7) fields(graph) { f, tensor -> if (f == 5) read(tensor).let { tensors[it.first] = it.second } }
        }
        layers = (0 until tensors.size / 2).map { i ->
            val w = requireNotNull(tensors["w${i}_f16"])
            val b = requireNotNull(tensors["b${i}_f16"])
            val outputs = b.remaining() / 2
            Layer(w.remaining() / (2 * 9 * outputs), outputs, w, b)
        }
        require(layers.size > 1 && layers.first().inputs == NightDenoiseCore.INPUT_CHANNELS)
        require(layers.last().outputs == NightDenoiseCore.OUTPUT_CHANNELS)
        for ((a, b) in layers.zipWithNext()) require(a.outputs == b.inputs)
    }

    private fun read(tensor: ByteBuffer): Pair<String, ByteBuffer> {
        var name = ""
        var raw = ByteBuffer.allocate(0)
        fields(tensor) { field, data ->
            if (field == 8) name = ByteArray(data.remaining()).also { data.get(it) }.decodeToString()
            if (field == 9) raw = data.order(ByteOrder.LITTLE_ENDIAN)
        }
        return name to raw
    }

    /** Calls [each] with every length-delimited field of a protobuf message. */
    private fun fields(message: ByteBuffer, each: (Int, ByteBuffer) -> Unit) {
        while (message.hasRemaining()) {
            val key = varint(message)
            when (key and 7) {
                0 -> varint(message)
                2 -> {
                    val size = varint(message)
                    each(key ushr 3, message.slice().apply { limit(size) })
                    message.position(message.position() + size)
                }
                else -> throw IllegalArgumentException("unexpected field in the night network")
            }
        }
    }

    private fun varint(b: ByteBuffer): Int {
        var out = 0L
        var shift = 0
        do {
            val v = b.get().toInt()
            out = out or ((v and 127).toLong() shl shift)
            shift += 7
        } while (v < 0)
        return out.toInt()
    }
}
