package com.auri.camera.ml.npu

import com.auri.camera.night.NightDenoiseCore
import com.auri.camera.night.NightWeights
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.floor

/** The networks of the app in the form LiteRT needs. Input and output are one NHWC tensor each. */
internal object NpuModels {
    /** Input [1, edge, edge, 13], output [1, edge, edge, 12]. */
    fun writeNight(onnx: ByteArray, edge: Int, file: File) {
        val g = TfliteGraph()
        val input = g.input(1, edge, edge, NightDenoiseCore.INPUT_CHANNELS)
        val layers = NightWeights(onnx).layers
        var x = input
        layers.forEachIndexed { i, layer ->
            val w = g.const(layer.outputs, 3, 3, layer.inputs) { channelsLast(floats(layer.weights), it, layer.outputs, layer.inputs, 3, 3) }
            val b = g.const(layer.outputs) { it.put(floats(layer.bias)) }
            x = g.conv(x, w, b, relu = i < layers.size - 1)
        }
        g.write(file, input, x)
    }

    /**
     * Depth Anything V2 Small for one picture size (multiples of 14): input [1, height, width, 3], output
     * [1, height, width, 1]. [graph] and [data] are `model_fp16.onnx` and `model_fp16.onnx_data`.
     */
    fun writeDepth(graph: ByteArray, data: ByteBuffer, width: Int, height: Int, file: File) = Depth(OnnxWeights(graph, data), width, height).write(file)

    private class Depth(val weights: OnnxWeights, val width: Int, val height: Int) {
        val g = TfliteGraph()
        val rows = height / PATCH
        val columns = width / PATCH
        val tokens = rows * columns

        fun vector(name: String) = g.const(weights.size(name)) { it.put(weights[name]) }

        fun kernel(name: String): Int {
            val (o, i, h, w) = weights.shape(name)
            return g.const(o, h, w, i) { channelsLast(weights[name], it, o, i, h, w) }
        }

        fun conv(x: Int, name: String, stride: Int = 1, same: Boolean = true, relu: Boolean = false): Int {
            val bias = if (weights.has("$name.bias")) vector("$name.bias") else g.const(weights.shape("$name.weight")[0]) { }
            return g.conv(x, kernel("$name.weight"), bias, stride, same, relu)
        }

        /** ONNX multiplies from the left, so its matrix is the transposed one. */
        fun dense(x: Int, name: String, bias: Int, scale: Float = 1f): Int {
            val (inputs, outputs) = weights.shape(name)
            val w = g.const(outputs, inputs) { out ->
                val v = weights[name]
                val row = FloatArray(inputs)
                for (o in 0 until outputs) {
                    for (i in 0 until inputs) row[i] = v[i * outputs + o] * scale
                    out.put(row)
                }
            }
            return g.dense(x, w, bias)
        }

        /** Computed at a sixteenth of the size: the squares must stay within half precision. */
        fun norm(x: Int, name: String): Int {
            val centred = g.mul(g.sub(x, g.lastMean(x)), g.const(1f / 16))
            val variance = g.add(g.lastMean(g.mul(centred, centred)), g.const(1e-6f / 256))
            return g.add(g.mul(g.mul(centred, g.inverseRoot(variance)), vector("$name.weight")), vector("$name.bias"))
        }

        fun attention(x: Int, layer: String): Int {
            val n = tokens + 1
            fun project(which: Int, scale: Float = 1f): Int {
                val bias = g.const(WIDTH) { out ->
                    val v = weights["$layer.attn.qkv_bias"]
                    for (i in 0 until WIDTH) out.put(v[which * WIDTH + i] * scale)
                }
                val p = dense(x, "$layer.attn.${"qkv"[which]}_proj.MatMul.weight", bias, scale)
                return g.transpose(g.reshape(p, 1, n, HEADS, WIDTH / HEADS), 0, 2, 1, 3)
            }
            val match = g.softmax(g.matmul(project(0, 0.125f), project(1), transposeB = true))
            val seen = g.reshape(g.transpose(g.matmul(match, project(2)), 0, 2, 1, 3), n, WIDTH)
            return dense(seen, "$layer.attn.out_proj.MatMul.weight", vector("$layer.attn.out_proj.Add.bias"))
        }

        /** The table was learned for 37 x 37 patches: cubic interpolation as in ONNX (a = -0.75, half pixels, border repeated). */
        fun positions(out: FloatBuffer) {
            val table = FloatArray(WIDTH * GRID * GRID).also { weights["$EMBEDDINGS/position_embeddings/patch_pos_bchw"].get(it) }
            val ys = cubic(rows)
            val xs = cubic(columns)
            for (y in 0 until rows) for (x in 0 until columns) for (c in 0 until WIDTH) {
                var sum = 0f
                for ((iy, wy) in ys[y]) for ((ix, wx) in xs[x]) sum += wy * wx * table[(c * GRID + iy) * GRID + ix]
                out.put(sum)
            }
        }

        fun cubic(size: Int): List<List<Pair<Int, Float>>> = List(size) { i ->
            val at = (i + 0.5f) * GRID / size - 0.5f
            val base = floor(at).toInt()
            val t = at - base
            val a = -0.75f
            fun near(d: Float) = ((a + 2) * d - (a + 3)) * d * d + 1
            fun far(d: Float) = ((a * d - 5 * a) * d + 8 * a) * d - 4 * a
            listOf(far(1 + t), near(t), near(1 - t), far(2 - t)).mapIndexed { k, w -> (base - 1 + k).coerceIn(0, GRID - 1) to w }
        }

        /** Two activations and convolutions around a shortcut. */
        fun residual(x: Int, name: String): Int =
            g.add(conv(conv(g.relu(x), "$name/conv1", relu = true), "$name/conv2"), x)

        /** A picture from the tokens after one of the layers. */
        fun picture(tokens: Int): Int = g.reshape(g.dropFirstRow(norm(tokens, "model.final_layernorm")), 1, rows, columns, WIDTH)

        /**
         * 3x3, every second pixel, one pixel of zeros on each side. "Same" padding does that only for odd sizes; for even
         * ones it adds the zeros at the end, so the kernel gets an empty row or column there and then sits right.
         */
        fun halve(x: Int, name: String): Int {
            val (o, i) = weights.shape("$name.weight")
            val h = if (rows % 2 == 0) 4 else 3
            val w = if (columns % 2 == 0) 4 else 3
            val k = g.const(o, h, w, i) { out ->
                val v = weights["$name.weight"]
                for (n in 0 until o) for (y in 0 until h) for (x1 in 0 until w) for (c in 0 until i) {
                    out.put(if (y < 3 && x1 < 3) v[((n * i + c) * 3 + y) * 3 + x1] else 0f)
                }
            }
            return g.conv(x, k, vector("$name.bias"), stride = 2)
        }

        /** ONNX stores input before output for this one. */
        fun enlarge(x: Int, name: String, stride: Int): Int {
            val (i, o, h, w) = weights.shape("$name.weight")
            val k = g.const(o, h, w, i) { out ->
                val v = weights["$name.weight"]
                for (n in 0 until o) for (y in 0 until h) for (x1 in 0 until w) for (c in 0 until i) out.put(v[((c * o + n) * h + y) * w + x1])
            }
            return g.upConv(x, k, vector("$name.bias"), stride)
        }

        fun write(file: File) {
            val input = g.input(1, height, width, 3)
            val patches = g.reshape(conv(input, "$EMBEDDINGS/patch_embeddings/Conv", PATCH, same = false), tokens, WIDTH)
            val first = g.const(1, WIDTH) { out ->
                val token = weights["$EMBEDDINGS/cls_token"]
                val place = weights["$EMBEDDINGS/position_embeddings/class_pos"]
                for (i in 0 until WIDTH) out.put(token[i] + place[i])
            }
            var x = g.stack(first, g.add(patches, g.const(tokens, WIDTH, fill = ::positions)))
            val pictures = ArrayList<Int>()
            for (i in 0 until LAYERS) {
                val layer = "model.layers.$i"
                x = g.add(x, attention(norm(x, "$layer.norm1_layernorm"), layer))
                val wide = g.gelu(dense(norm(x, "$layer.norm2_layernorm"), "$layer.mlp.fc1.MatMul.weight", vector("$layer.mlp.fc1.Add.bias")))
                x = g.add(x, dense(wide, "$layer.mlp.fc2.MatMul.weight", vector("$layer.mlp.fc2.Add.bias")))
                if (i % 3 == 2) pictures.add(picture(x))
            }

            val stage = "neck.reassemble_stage.layers"
            val levels = pictures.mapIndexed { i, p ->
                val narrow = conv(p, "$stage.$i.projection")
                val sized = when (i) {
                    0 -> enlarge(narrow, "$stage.0.resize", 4)
                    1 -> enlarge(narrow, "$stage.1.resize", 2)
                    2 -> narrow
                    else -> halve(narrow, "$stage.3.resize")
                }
                conv(sized, "/model/neck/convs/$i")
            }
            var y = -1
            for (i in 0..3) {
                val fusion = "/model/neck/fusion/$i"
                val level = levels[3 - i]
                val joined = if (i == 0) level else g.add(y, residual(level, "$fusion/residual_layer1"))
                val up = g.resize(residual(joined, "$fusion/residual_layer2"), rows shl i, columns shl i)
                y = conv(up, "$fusion/projection")
            }
            y = g.resize(conv(y, "/model/head/conv1"), height, width)
            y = conv(conv(y, "/model/head/conv2", relu = true), "/model/head/conv3", relu = true)
            g.write(file, input, y)
        }
    }

    private const val PATCH = 14
    private const val WIDTH = 384
    private const val HEADS = 6
    private const val LAYERS = 12
    private const val GRID = 37
    private const val EMBEDDINGS = "/model/embeddings"

    /** Output, input, row, column to output, row, column, input. */
    private fun channelsLast(v: FloatBuffer, out: FloatBuffer, outputs: Int, inputs: Int, h: Int, w: Int) {
        val row = FloatArray(inputs)
        for (o in 0 until outputs) for (y in 0 until h) for (x in 0 until w) {
            for (i in 0 until inputs) row[i] = v[((o * inputs + i) * h + y) * w + x]
            out.put(row)
        }
    }

    fun floats(half: ByteBuffer): FloatBuffer {
        val s = half.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatBuffer.wrap(FloatArray(s.remaining()) { halfToFloat(s[it]) })
    }

    fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xffff
        val e = bits shr 10 and 31
        val m = bits and 1023
        val v = when (e) {
            0 -> m / 16777216f
            31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> Float.fromBits(e + 112 shl 23 or (m shl 13))
        }
        return if (bits and 0x8000 != 0) -v else v
    }
}

/** The weights of an ONNX graph by name, whether they lie in the graph itself or in its data file. */
internal class OnnxWeights(graph: ByteArray, private val data: ByteBuffer) {
    private class Weight(val shape: IntArray, val half: Boolean, val bytes: ByteBuffer)

    private val all = HashMap<String, Weight>()

    init {
        fields(ByteBuffer.wrap(graph)) { field, model, _ ->
            if (field == 7) fields(model!!) { f, tensor, _ -> if (f == 5) read(tensor!!) }
        }
    }

    fun has(name: String) = find(name) != null
    fun shape(name: String): IntArray = need(name).shape
    fun size(name: String): Int = shape(name).fold(1, Int::times)

    operator fun get(name: String): FloatBuffer = need(name).let {
        if (it.half) NpuModels.floats(it.bytes) else it.bytes.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    }

    private fun need(name: String) = requireNotNull(find(name)) { "$name is not in the model" }

    /** `depth_fp16_to_fp32_graph.py` renamed the half-precision ones. */
    private fun find(name: String) = all[name + "_fp16"] ?: all[name]

    private fun read(tensor: ByteBuffer) {
        val shape = ArrayList<Int>()
        var type = 0
        var name = ""
        var raw: ByteBuffer? = null
        val place = HashMap<String, String>()
        fields(tensor) { field, bytes, number ->
            when (field) {
                1 -> if (bytes == null) shape.add(number.toInt()) else while (bytes.hasRemaining()) shape.add(varint(bytes).toInt())
                2 -> type = number.toInt()
                8 -> name = text(bytes!!)
                9 -> raw = bytes
                13 -> {
                    var key = ""
                    fields(bytes!!) { f, v, _ -> if (f == 1) key = text(v!!) else place[key] = text(v!!) }
                }
            }
        }
        if (type != FLOAT && type != HALF) return
        val bytes = place["offset"]?.toInt()?.let { offset ->
            data.duplicate().apply { position(offset).limit(offset + place.getValue("length").toInt()) }.slice()
        } ?: raw ?: return
        all[name] = Weight(shape.toIntArray(), type == HALF, bytes)
    }

    private fun text(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }.decodeToString()

    private fun fields(message: ByteBuffer, each: (Int, ByteBuffer?, Long) -> Unit) {
        while (message.hasRemaining()) {
            val key = varint(message).toInt()
            when (key and 7) {
                0 -> each(key ushr 3, null, varint(message))
                1 -> message.position(message.position() + 8)
                2 -> {
                    val size = varint(message).toInt()
                    each(key ushr 3, message.slice().apply { limit(size) }, 0)
                    message.position(message.position() + size)
                }
                5 -> message.position(message.position() + 4)
                else -> throw IllegalArgumentException("unexpected field in the model")
            }
        }
    }

    private fun varint(b: ByteBuffer): Long {
        var out = 0L
        var shift = 0
        do {
            val v = b.get().toInt()
            out = out or ((v and 127).toLong() shl shift)
            shift += 7
        } while (v < 0)
        return out
    }

    private companion object {
        const val FLOAT = 1
        const val HALF = 10
    }
}
