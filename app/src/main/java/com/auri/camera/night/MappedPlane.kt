package com.auri.camera.night

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.stream.IntStream

/**
 * Float32 plane in a mapped temporary file, so a night stack does not count as heap and its pages can be written out.
 * The file is deleted right after mapping.
 */
internal class MappedPlane private constructor(floats: FloatBuffer) : AutoCloseable {
    private var buffer: FloatBuffer? = floats
    val floats: FloatBuffer get() = checkNotNull(buffer) { "closed" }

    /** Drops the reference; the system reclaims file and mapping with it. */
    override fun close() {
        buffer = null
    }

    companion object {
        /** `null` when the storage has no room. */
        fun create(directory: File, count: Int): MappedPlane? {
            val bytes = count * 4L
            var file: File? = null
            return try {
                file = File.createTempFile("auri_night", ".f32", directory)
                RandomAccessFile(file, "rw").use {
                    it.setLength(bytes)
                    // Reserve the space now: writing to a mapped page without room would kill the process
                    Os.posix_fallocate(it.fd, 0, bytes)
                    MappedPlane(it.channel.map(FileChannel.MapMode.READ_WRITE, 0, bytes).order(ByteOrder.nativeOrder()).asFloatBuffer())
                }
            } catch (_: IOException) {
                null
            } catch (_: ErrnoException) {
                null
            } finally {
                file?.delete()
            }
        }

        fun inMemory(count: Int) = MappedPlane(ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer())
    }
}

/** Runs [body] for every row in `0 until rows` on all cores. */
internal inline fun parallelRows(rows: Int, crossinline body: (Int) -> Unit) =
    IntStream.range(0, rows).parallel().forEach { body(it) }
