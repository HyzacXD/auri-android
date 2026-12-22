package com.auri.camera.ml.npu

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel

/**
 * Builds a float32 `.tflite` file, the only kind LiteRT reads. The app ships its networks as ONNX with half-precision
 * weights; writing the second form on the phone keeps the download small and the weights identical.
 *
 * Tensors are NHWC. Every operation returns the number of its output tensor.
 */
internal class TfliteGraph {
    private class Tensor(val shape: IntArray, val type: Int, val fill: ((ByteBuffer) -> Unit)?)
    private class Op(val code: Int, val version: Int, val optionsType: Int, val options: Table?, val inputs: IntArray, val output: Int)

    private val tensors = ArrayList<Tensor>()
    private val ops = ArrayList<Op>()

    fun shape(t: Int): IntArray = tensors[t].shape

    fun input(vararg shape: Int): Int = tensor(shape, FLOAT32, null)

    /** [fill] writes the values when the file is written, so that only one weight is in memory at a time. */
    fun const(vararg shape: Int, fill: (FloatBuffer) -> Unit): Int = tensor(shape, FLOAT32) { fill(it.asFloatBuffer()) }

    fun const(value: Float): Int = const(1) { it.put(value) }

    private fun ints(vararg values: Int): Int = tensor(intArrayOf(values.size), INT32) { it.asIntBuffer().put(values) }

    private fun tensor(shape: IntArray, type: Int, fill: ((ByteBuffer) -> Unit)?): Int {
        tensors.add(Tensor(shape, type, fill))
        return tensors.size - 1
    }

    private fun op(code: Int, optionsType: Int, options: Table?, shape: IntArray, vararg inputs: Int, version: Int = 1): Int {
        val out = tensor(shape, FLOAT32, null)
        ops.add(Op(code, version, optionsType, options, inputs, out))
        return out
    }

    /** [weights]: output, height, width, input. */
    fun conv(x: Int, weights: Int, bias: Int, stride: Int = 1, same: Boolean = true, relu: Boolean = false): Int {
        val (n, h, w) = shape(x)
        val k = shape(weights)
        fun size(i: Int, kernel: Int) = if (same) (i + stride - 1) / stride else (i - kernel) / stride + 1
        val options = Table(Byte8(if (same) 0 else 1), Int32(stride), Int32(stride), Byte8(if (relu) 1 else 0), Int32(1), Int32(1))
        return op(3, 1, options, intArrayOf(n, size(h, k[1]), size(w, k[2]), k[0]), x, weights, bias)
    }

    /** Kernel as large as the stride. [weights]: output, height, width, input. */
    fun upConv(x: Int, weights: Int, bias: Int, stride: Int): Int {
        val (n, h, w) = shape(x)
        val out = intArrayOf(n, h * stride, w * stride, shape(weights)[0])
        return op(67, 49, Table(Byte8(1), Int32(stride), Int32(stride), Byte8(0)), out, ints(*out), weights, x, bias, version = 3)
    }

    /** [x]: rows, inputs. [weights]: outputs, inputs. */
    fun dense(x: Int, weights: Int, bias: Int): Int =
        op(9, 8, Table(Byte8(0), Byte8(0), Byte8(0)), intArrayOf(shape(x)[0], shape(weights)[0]), x, weights, bias)

    fun add(a: Int, b: Int) = op(0, 11, Table(Byte8(0)), broadcast(a, b), a, b)
    fun mul(a: Int, b: Int) = op(18, 21, Table(Byte8(0)), broadcast(a, b), a, b)
    fun sub(a: Int, b: Int) = op(41, 28, Table(Byte8(0)), broadcast(a, b), a, b)

    private fun broadcast(a: Int, b: Int): IntArray {
        val x = shape(a)
        val y = shape(b)
        return IntArray(maxOf(x.size, y.size)) { i ->
            maxOf(x.getOrElse(x.size - maxOf(x.size, y.size) + i) { 1 }, y.getOrElse(y.size - maxOf(x.size, y.size) + i) { 1 })
        }
    }

    fun relu(x: Int) = op(19, 0, null, shape(x), x)
    fun gelu(x: Int) = op(150, 116, Table(Byte8(0)), shape(x), x)
    fun inverseRoot(x: Int) = op(76, 0, null, shape(x), x)
    fun softmax(x: Int) = op(25, 9, Table(Float32(1f)), shape(x), x)

    /** Mean of the last axis, which stays with size 1. */
    fun lastMean(x: Int): Int {
        val s = shape(x).clone().also { it[it.size - 1] = 1 }
        return op(40, 27, Table(Byte8(1)), s, x, ints(s.size - 1))
    }

    fun reshape(x: Int, vararg shape: Int): Int {
        require(shape.fold(1, Int::times) == shape(x).fold(1, Int::times)) { "${shape(x).toList()} to ${shape.toList()}" }
        return op(22, 17, Table(Ints(shape)), shape, x, ints(*shape))
    }

    fun transpose(x: Int, vararg order: Int): Int {
        val s = shape(x)
        return op(39, 26, Table(), IntArray(order.size) { s[order[it]] }, x, ints(*order))
    }

    /** a * b, or a * transposed b. */
    fun matmul(a: Int, b: Int, transposeB: Boolean = false): Int {
        val out = shape(a).clone()
        out[out.size - 1] = shape(b).let { if (transposeB) it[it.size - 2] else it.last() }
        return op(126, 101, Table(Byte8(0), Byte8(if (transposeB) 1 else 0)), out, a, b)
    }

    /** One below the other, along the first axis. */
    fun stack(a: Int, b: Int): Int {
        val s = shape(a).clone().also { it[0] += shape(b)[0] }
        return op(2, 10, Table(Int32(0), Byte8(0)), s, a, b)
    }

    /** A matrix without its first row. */
    fun dropFirstRow(x: Int): Int {
        val (rows, columns) = shape(x)
        return op(
            45, 32, Table(Int32(0), Int32(0), Int32(0), Int32(0), Int32(0)), intArrayOf(rows - 1, columns),
            x, ints(1, 0), ints(rows, columns), ints(1, 1)
        )
    }

    /** Bilinear; the corner pixels stay where they are. */
    fun resize(x: Int, height: Int, width: Int): Int {
        val s = shape(x)
        return op(23, 15, Table(null, null, Byte8(1), Byte8(0)), intArrayOf(s[0], height, width, s[3]), x, ints(height, width), version = 3)
    }

    /** Appears under its final name only when it is complete. */
    fun write(file: File, input: Int, output: Int) {
        val codes = ops.map { it.code to it.version }.distinct()
        val constants = tensors.filter { it.fill != null }
        val model = Table(
            Int32(3),
            Tables(codes.map { (code, version) -> Table(Byte8(minOf(code, 127)), null, Int32(version), Int32(code)) }),
            Tables(listOf(Table(
                Tables(tensors.mapIndexed { i, t ->
                    Table(Ints(t.shape), Byte8(t.type), Int32(if (t.fill == null) 0 else constants.indexOf(t) + 1), Text("t$i"))
                }),
                Ints(intArrayOf(input)),
                Ints(intArrayOf(output)),
                Tables(ops.map {
                    Table(
                        Int32(codes.indexOf(it.code to it.version)), Ints(it.inputs), Ints(intArrayOf(it.output)),
                        if (it.options == null) null else Byte8(it.optionsType), it.options
                    )
                }),
                Text("main")
            ))),
            Text("Auri"),
            Tables(listOf(Table()) + constants.map { Table(Bytes(4 * it.shape.fold(1, Int::times), it.fill!!)) })
        )
        val part = File(file.path + ".part")
        file.parentFile?.mkdirs()
        RandomAccessFile(part, "rw").use { out ->
            out.setLength(0)
            val room = constants.sumOf { 4L * it.shape.fold(1, Int::times) + 64 } + 512L * (tensors.size + ops.size) + 4096
            val map = out.channel.map(FileChannel.MapMode.READ_WRITE, 0, room)
            map.order(ByteOrder.LITTLE_ENDIAN)
            map.position(4)
            map.put("TFL3".toByteArray())
            map.putInt(0, model.write(map))
            map.force()
            out.setLength((map.position() + 3L) / 4 * 4)
            out.fd.sync()
        }
        check(part.renameTo(file)) { "cannot write ${file.name}" }
    }

    companion object {
        private const val FLOAT32 = 0
        private const val INT32 = 2
    }
}

// MARK: - FlatBuffers, written from front to back: a child always follows the offset that points at it

private sealed interface Field
private class Byte8(val value: Int) : Field
private class Int32(val value: Int) : Field
private class Float32(val value: Float) : Field

private sealed interface Node : Field {
    /** Returns where the object starts. */
    fun write(b: ByteBuffer): Int
}

private fun ByteBuffer.align(to: Int, ahead: Int = 0) {
    while ((position() + ahead) % to != 0) put(0)
}

/** Offsets count from the place where they stand. */
private fun ByteBuffer.point(at: Int, target: Node) {
    val start = target.write(this)
    putInt(at, start - at)
}

/** Fields in the order of the schema; `null` leaves the default. */
private class Table(vararg val fields: Field?) : Node {
    override fun write(b: ByteBuffer): Int {
        b.align(4)
        val index = b.position()
        b.putShort((4 + 2 * fields.size).toShort())
        b.putShort((4 + 4 * fields.count { it != null }).toShort())
        var at = 4
        for (f in fields) {
            b.putShort((if (f == null) 0 else at).toShort())
            if (f != null) at += 4
        }
        b.align(4)
        val start = b.position()
        b.putInt(start - index)
        val children = ArrayList<Pair<Int, Node>>()
        for (f in fields) when (f) {
            null -> {}
            is Byte8 -> b.putInt(f.value and 255)
            is Int32 -> b.putInt(f.value)
            is Float32 -> b.putFloat(f.value)
            is Node -> {
                children.add(b.position() to f)
                b.putInt(0)
            }
        }
        for ((place, child) in children) b.point(place, child)
        return start
    }
}

private class Tables(val items: List<Table>) : Node {
    override fun write(b: ByteBuffer): Int {
        b.align(4)
        val start = b.position()
        b.putInt(items.size)
        repeat(items.size) { b.putInt(0) }
        items.forEachIndexed { i, t -> b.point(start + 4 + 4 * i, t) }
        return start
    }
}

private class Ints(val values: IntArray) : Node {
    override fun write(b: ByteBuffer): Int {
        b.align(4)
        val start = b.position()
        b.putInt(values.size)
        values.forEach(b::putInt)
        return start
    }
}

private class Text(val value: String) : Node {
    override fun write(b: ByteBuffer): Int {
        b.align(4)
        val start = b.position()
        val bytes = value.toByteArray()
        b.putInt(bytes.size)
        b.put(bytes)
        b.put(0)
        return start
    }
}

/** Weights, aligned to 16 bytes as the schema demands. */
private class Bytes(val size: Int, val fill: (ByteBuffer) -> Unit) : Node {
    override fun write(b: ByteBuffer): Int {
        b.align(16, ahead = 4)
        val start = b.position()
        b.putInt(size)
        val end = b.position() + size
        fill(b.slice().order(ByteOrder.LITTLE_ENDIAN).apply { limit(size) })
        b.position(end)
        return start
    }
}
