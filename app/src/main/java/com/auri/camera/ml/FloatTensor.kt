package com.auri.camera.ml

/**
 * Dense row-major float32 tensor with explicit shape (e.g. NCHW `[1, 3, H, W]`).
 */
class FloatTensor(
    val shape: LongArray,
    val data: FloatArray
) {
    val rank: Int get() = shape.size
    val elementCount: Int

    init {
        require(shape.isNotEmpty()) { "FloatTensor shape must not be empty" }
        var total = 1L
        for (dim in shape) {
            require(dim > 0L) { "FloatTensor dimensions must be positive, got ${shape.contentToString()}" }
            total = Math.multiplyExact(total, dim)
            require(total <= Int.MAX_VALUE.toLong()) {
                "FloatTensor element count exceeds Int.MAX_VALUE: $total"
            }
        }
        elementCount = total.toInt()
        require(data.size == elementCount) {
            "FloatTensor data length (${data.size}) does not match shape ${shape.contentToString()} ($elementCount)"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FloatTensor) return false
        return shape.contentEquals(other.shape) && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * shape.contentHashCode() + data.contentHashCode()

    override fun toString(): String = "FloatTensor(shape=${shape.contentToString()}, size=${data.size})"
}
