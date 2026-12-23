package com.auri.camera.multiframe

import android.graphics.Bitmap
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** One picture of a burst, readable in rows so that large bursts never sit on the GPU as a whole. */
interface BurstFrame : AutoCloseable {
    val width: Int
    val height: Int
    /** Linear light that may exceed 1.0 (developed RAW), instead of sRGB. */
    val linear: Boolean
    /** Rows `[y0, y0 + count)` as a new image. */
    fun rows(gpu: Gpu, y0: Int, count: Int): GpuImage
}

/** A developed picture that already is on the GPU; it stays the caller's. */
class GpuFrame(private val image: GpuImage) : BurstFrame {
    override val width get() = image.width
    override val height get() = image.height
    override val linear get() = image.linear
    override fun rows(gpu: Gpu, y0: Int, count: Int): GpuImage = CiOps.crop(gpu, image, 0, y0, width, count)
    override fun close() = Unit
}

/**
 * sRGB RGBA8 picture in a mapped temporary file: its pages can be written out and dropped under memory pressure, unlike
 * heap memory. The file is deleted right after mapping, so nothing is left behind even after a crash.
 */
class MappedImage private constructor(override val width: Int, override val height: Int, buffer: ByteBuffer) : BurstFrame {
    private var pixels: ByteBuffer? = buffer
    override val linear get() = false

    /** RGBA bytes of rows `[y0, y0 + count)`, shared with this picture. */
    internal fun slice(y0: Int, count: Int): ByteBuffer {
        require(y0 >= 0 && count > 0 && y0 + count <= height) { "rows $y0+$count of $height" }
        val all = checkNotNull(pixels) { "closed" }.duplicate()
        all.position(y0 * width * 4)
        all.limit((y0 + count) * width * 4)
        return all.slice().order(ByteOrder.nativeOrder())
    }

    override fun rows(gpu: Gpu, y0: Int, count: Int): GpuImage = gpu.upload(width, count, Fmt.RGBA8, slice(y0, count))

    /** Writes [part], as wide as this picture, from row [y0] on. */
    fun write(part: Bitmap, y0: Int) {
        require(part.width == width && part.config == Bitmap.Config.ARGB_8888)
        part.copyPixelsToBuffer(slice(y0, part.height))
    }

    /** Writes [part] with its top left corner at ([x], [y]). */
    fun write(part: Bitmap, x: Int, y: Int) {
        if (x == 0 && part.width == width) return write(part, y)
        require(x >= 0 && y >= 0 && x + part.width <= width && y + part.height <= height && part.config == Bitmap.Config.ARGB_8888)
        val row = part.width * 4
        val from = ByteBuffer.allocateDirect(row * part.height).also { part.copyPixelsToBuffer(it) }
        val to = checkNotNull(pixels) { "closed" }.duplicate()
        for (r in 0 until part.height) {
            from.limit((r + 1) * row).position(r * row)
            to.position(((y + r) * width + x) * 4)
            to.put(from)
        }
    }

    fun toBitmap(): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        .also { it.copyPixelsFromBuffer(slice(0, height)) }

    /** Drops the reference; the system reclaims the file with the mapping. */
    override fun close() {
        pixels = null
    }

    companion object {
        @Throws(IOException::class)
        fun create(directory: File, width: Int, height: Int): MappedImage {
            val bytes = width.toLong() * height * 4
            require(bytes in 1..Int.MAX_VALUE) { "${width}x$height" }
            val file = File.createTempFile("auri_merge", ".rgba", directory)
            try {
                val map = RandomAccessFile(file, "rw").use {
                    it.setLength(bytes)
                    it.channel.map(FileChannel.MapMode.READ_WRITE, 0, bytes)
                }
                return MappedImage(width, height, map)
            } finally {
                file.delete()
            }
        }

        @Throws(IOException::class)
        fun from(directory: File, bitmap: Bitmap): MappedImage {
            val source = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
            try {
                return create(directory, bitmap.width, bitmap.height).also { it.write(source, 0) }
            } finally {
                if (source !== bitmap) source.recycle()
            }
        }
    }
}
