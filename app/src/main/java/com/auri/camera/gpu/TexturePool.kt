package com.auri.camera.gpu

import android.opengl.GLES30
import android.opengl.GLES31
import java.util.ArrayDeque

/**
 * Thread-safe, byte-budgeted pool of immutable 2D OpenGL ES textures keyed by `(width, height, format)`.
 *
 * Recycling via [GpuImage.close] is safe from any thread: evicted textures are queued and deleted on
 * the owning GL thread during the next [acquire], [flushPendingDeletes], or [trimOnGlThread] call.
 *
 * Also tracks the most recent foreign-context reader [SyncSlot] per pooled entry so reusing a
 * texture on its owning context issues a server-side `glWaitSync` before overwriting (preventing
 * cross-context write-after-read hazards).
 */
internal class TexturePool(
    private val owner: GpuContext,
    /** Free textures kept for reuse. A budget below what one frame needs makes the driver allocate them anew every time. */
    @Volatile var budgetBytes: Long = DEFAULT_BUDGET_BYTES
) {
    data class Key(val width: Int, val height: Int, val format: Fmt)

    private class Entry(
        val tex: Int,
        val key: Key,
        val bytes: Long,
        @Volatile var lastReadSync: SyncSlot? = null
    )

    private val lock = Any()
    private val freeByKey = HashMap<Key, ArrayDeque<Entry>>()
    private val lruOrder = ArrayDeque<Entry>() // head = oldest, tail = newest
    private val pendingDeletes = ArrayList<Int>()
    private val pendingBufferDeletes = ArrayList<Int>()

    private var _cachedBytes: Long = 0L
    private var _inUseBytes: Long = 0L
    private var _hits: Long = 0L
    private var _misses: Long = 0L

    val cachedBytes: Long get() = synchronized(lock) { _cachedBytes }
    val inUseBytes: Long get() = synchronized(lock) { _inUseBytes }
    val hitCount: Long get() = synchronized(lock) { _hits }
    val missCount: Long get() = synchronized(lock) { _misses }

    /** Must be called on the owning GL thread. */
    fun acquire(
        width: Int,
        height: Int,
        format: Fmt,
        linear: Boolean,
        onForeignReaderWait: (SyncSlot) -> Unit
    ): GpuImage {
        require(width > 0 && height > 0) { "Invalid GpuImage dimensions: ${width}x${height}" }
        flushPendingDeletes()

        val key = Key(width, height, format)
        val reused: Entry? = synchronized(lock) {
            val bucket = freeByKey[key]
            // Another context may have given a texture back in the middle of the work that reads it
            val entry = bucket?.lastOrNull { e -> e.lastReadSync?.let { it.producer !== owner && it.isOpen } != true }
            if (entry != null) bucket.remove(entry)
            if (entry != null) {
                lruOrder.remove(entry)
                _cachedBytes -= entry.bytes
                _inUseBytes += entry.bytes
                _hits++
                entry
            } else {
                _misses++
                null
            }
        }

        if (reused != null) {
            val foreignRead = reused.lastReadSync
            if (foreignRead != null) {
                reused.lastReadSync = null
                if (foreignRead.producer !== owner) {
                    onForeignReaderWait(foreignRead)
                }
            }
            return wrap(reused, linear)
        }

        val tex = allocateTexture(width, height, format)
        val bytes = width.toLong() * height.toLong() * format.bytesPerPixel.toLong()
        val entry = Entry(tex, key, bytes)
        synchronized(lock) {
            _inUseBytes += bytes
        }
        return wrap(entry, linear)
    }

    private fun wrap(entry: Entry, linear: Boolean): GpuImage =
        GpuImage(
            tex = entry.tex,
            width = entry.key.width,
            height = entry.key.height,
            format = entry.key.format,
            linear = linear,
            owner = owner,
            onForeignReadCallback = { slot -> entry.lastReadSync = slot },
            onClose = { recycle(entry) }
        )

    /** Safe to call from any thread. */
    private fun recycle(entry: Entry) {
        synchronized(lock) {
            _inUseBytes = (_inUseBytes - entry.bytes).coerceAtLeast(0L)
            if (budgetBytes <= 0L || entry.bytes > budgetBytes) {
                pendingDeletes.add(entry.tex)
                return
            }
            freeByKey.getOrPut(entry.key) { ArrayDeque() }.addLast(entry)
            lruOrder.addLast(entry)
            _cachedBytes += entry.bytes

            while (_cachedBytes > budgetBytes && lruOrder.isNotEmpty()) {
                val oldest = lruOrder.removeFirst()
                freeByKey[oldest.key]?.remove(oldest)
                _cachedBytes -= oldest.bytes
                pendingDeletes.add(oldest.tex)
            }
        }
    }

    /** Schedules an externally owned texture (e.g., [Lut3D]) for deletion on the GL thread. */
    fun deferDeleteTexture(tex: Int) {
        if (tex == 0) return
        synchronized(lock) {
            pendingDeletes.add(tex)
        }
    }

    /** Schedules a GL buffer (e.g., [GpuBuffer]) for deletion on the GL thread. */
    fun deferDeleteBuffer(bufferId: Int) {
        if (bufferId == 0) return
        synchronized(lock) {
            pendingBufferDeletes.add(bufferId)
        }
    }

    /** Evicts cached textures down to [targetBytes] and deletes them on the GL thread. */
    fun trimOnGlThread(targetBytes: Long = 0L) {
        synchronized(lock) {
            while (_cachedBytes > targetBytes && lruOrder.isNotEmpty()) {
                val oldest = lruOrder.removeFirst()
                freeByKey[oldest.key]?.remove(oldest)
                _cachedBytes -= oldest.bytes
                pendingDeletes.add(oldest.tex)
            }
        }
        flushPendingDeletes()
    }

    /** Deletes all queued and cached textures on the GL thread (called on context shutdown). */
    fun destroyAllOnGlThread() {
        trimOnGlThread(0L)
    }

    /** Must be called on the owning GL thread. */
    fun flushPendingDeletes() {
        val texToDelete: IntArray
        val bufToDelete: IntArray
        synchronized(lock) {
            if (pendingDeletes.isEmpty() && pendingBufferDeletes.isEmpty()) return
            texToDelete = pendingDeletes.toIntArray()
            pendingDeletes.clear()
            bufToDelete = pendingBufferDeletes.toIntArray()
            pendingBufferDeletes.clear()
        }
        if (texToDelete.isNotEmpty()) {
            GLES31.glDeleteTextures(texToDelete.size, texToDelete, 0)
            GlChecks.checkGl("glDeleteTextures(pool)")
        }
        if (bufToDelete.isNotEmpty()) {
            GLES31.glDeleteBuffers(bufToDelete.size, bufToDelete, 0)
            GlChecks.checkGl("glDeleteBuffers(pool)")
        }
    }

    private fun allocateTexture(width: Int, height: Int, format: Fmt): Int {
        val ids = IntArray(1)
        GLES31.glGenTextures(1, ids, 0)
        val tex = ids[0]
        if (tex == 0) {
            throw GpuException("glGenTextures returned 0 for ${width}x${height} $format")
        }
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, tex)
        // Immutable storage is REQUIRED for ES 3.1 compute shader glBindImageTexture!
        GLES30.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, format.internalFormat, width, height)
        val filter = if (format.supportsLinearFilter) GLES31.GL_LINEAR else GLES31.GL_NEAREST
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, filter)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, filter)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        GlChecks.checkGl("allocateTexture(${width}x${height}, $format)")
        return tex
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 192L * 1024L * 1024L
        const val PREVIEW_BUDGET_BYTES: Long = 64L * 1024L * 1024L
    }
}
