package com.auri.camera.gpu

import android.opengl.GLES30
import android.opengl.GLES31
import com.auri.camera.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Global GPU runtime switches.
 */
object GpuConfig {
    /** Enables `glGetError()` checks after GL calls. Defaults to `BuildConfig.DEBUG`. */
    @Volatile
    var debugChecks: Boolean = BuildConfig.DEBUG
}

/**
 * Producer-side OpenGL ES 3.0+ fence sync slot for zero-stall cross-context resource sharing
 * (OpenGL ES 3.1 §5.3.1).
 *
 * The producing [GpuContext] creates a `GL_SYNC_GPU_COMMANDS_COMPLETE` fence and calls `glFlush()`
 * at batch exit, sealing this slot. Any consuming context in the same EGL share group calls
 * [waitOnConsumer], issuing a server-side `glWaitSync` without stalling the CPU thread. Signaled
 * fences are reclaimed non-blockingly on the producer thread via [tryReclaimOnProducer].
 */
internal class SyncSlot(
    val id: Long,
    val producer: GpuContext
) {
    private val lock = Any()

    @Volatile
    private var sync: Long = 0L

    @Volatile
    private var completed: Boolean = false

    fun sealOnProducer(glSync: Long) {
        synchronized(lock) {
            if (completed) {
                if (glSync != 0L) GLES30.glDeleteSync(glSync)
            } else {
                sync = glSync
            }
        }
    }

    /**
     * Issues a server-side `glWaitSync` on the calling consumer context's GL thread.
     * Returns `true` if a wait was issued, or `false` if the producer work was already known complete.
     */
    fun waitOnConsumer(): Boolean {
        if (completed) return false
        synchronized(lock) {
            if (completed) return false
            val s = sync
            if (s != 0L) {
                GLES30.glWaitSync(s, 0, GLES30.GL_TIMEOUT_IGNORED)
                return true
            }
        }
        return false
    }

    /**
     * Non-blocking poll on the producer's GL thread (`timeout = 0`). Reclaims the `GLsync` handle
     * once the GPU has signaled completion so long-running sessions never leak sync objects.
     */
    fun tryReclaimOnProducer(): Boolean {
        synchronized(lock) {
            val s = sync
            if (s == 0L) return completed
            val status = GLES30.glClientWaitSync(s, 0, 0L)
            if (status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED) {
                GLES30.glDeleteSync(s)
                sync = 0L
                completed = true
                return true
            }
            return false
        }
    }

    /** The batch is still being put together: nobody can wait for it yet. */
    val isOpen: Boolean get() = !completed && sync == 0L

    /** Destroys any live `GLsync` handle during producer context teardown. */
    fun destroyOnProducer() {
        synchronized(lock) {
            val s = sync
            if (s != 0L) {
                GLES30.glDeleteSync(s)
                sync = 0L
            }
            completed = true
        }
    }
}

/**
 * Pixel formats supported by [GpuImage] and OpenGL ES 3.1 compute `imageStore`.
 *
 * All four formats are core ES 3.1 texture and image formats. Note that 32-bit float formats
 * ([RGBA32F], [R32F]) use `GL_NEAREST` filtering by default because linear filtering of 32F
 * textures is optional in ES 3.1.
 */
enum class Fmt(
    val internalFormat: Int,
    val glFormat: Int,
    val glType: Int,
    val bytesPerPixel: Int,
    val channels: Int,
    val glslLayoutFormat: String,
    val supportsLinearFilter: Boolean
) {
    RGBA8(
        internalFormat = GLES30.GL_RGBA8,
        glFormat = GLES30.GL_RGBA,
        glType = GLES30.GL_UNSIGNED_BYTE,
        bytesPerPixel = 4,
        channels = 4,
        glslLayoutFormat = "rgba8",
        supportsLinearFilter = true
    ),
    RGBA16F(
        internalFormat = GLES30.GL_RGBA16F,
        glFormat = GLES30.GL_RGBA,
        glType = GLES30.GL_HALF_FLOAT,
        bytesPerPixel = 8,
        channels = 4,
        glslLayoutFormat = "rgba16f",
        supportsLinearFilter = true
    ),
    RGBA32F(
        internalFormat = GLES30.GL_RGBA32F,
        glFormat = GLES30.GL_RGBA,
        glType = GLES30.GL_FLOAT,
        bytesPerPixel = 16,
        channels = 4,
        glslLayoutFormat = "rgba32f",
        supportsLinearFilter = false
    ),
    R32F(
        internalFormat = GLES30.GL_R32F,
        glFormat = GLES30.GL_RED,
        glType = GLES30.GL_FLOAT,
        bytesPerPixel = 4,
        channels = 1,
        glslLayoutFormat = "r32f",
        supportsLinearFilter = false
    );
}

/**
 * GPU-resident 2D texture adhering to the Auri pixel contract:
 * - Default grading format: encoded sRGB, [Fmt.RGBA16F], alpha = 1, origin top-left, row 0 = top.
 * - Linear-light data is always marked `[linear] = true` and must never be passed to grading.
 *
 * Closing a pooled [GpuImage] returns its texture to the owning [TexturePool] and is safe to call
 * from any thread (idempotent).
 */
class GpuImage internal constructor(
    val tex: Int,
    val width: Int,
    val height: Int,
    val format: Fmt,
    val linear: Boolean,
    internal val owner: GpuContext?,
    private val onForeignReadCallback: ((SyncSlot) -> Unit)?,
    private val onClose: ((GpuImage) -> Unit)?
) : AutoCloseable {

    /**
     * Public constructor matching the Core API contract for wrapping an externally managed texture.
     */
    constructor(
        tex: Int,
        width: Int,
        height: Int,
        format: Fmt,
        linear: Boolean
    ) : this(tex, width, height, format, linear, owner = null, onForeignReadCallback = null, onClose = null)

    private val closed = AtomicBoolean(false)

    /** Most recent producer fence covering writes to this texture (for cross-context sharing). */
    @Volatile
    internal var writeSync: SyncSlot? = null

    /** Approximate GPU storage size in bytes for this texture. */
    val byteSize: Long get() = width.toLong() * height.toLong() * format.bytesPerPixel.toLong()

    /** True once [close] has been invoked. */
    val isClosed: Boolean get() = closed.get()

    internal fun recordForeignReader(slot: SyncSlot) {
        onForeignReadCallback?.invoke(slot)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose?.invoke(this)
        }
    }

    override fun toString(): String =
        "GpuImage(tex=$tex, ${width}x${height}, fmt=$format, linear=$linear, closed=${closed.get()})"
}

/**
 * GPU-resident 3D color lookup table (`GL_TEXTURE_3D`, `GL_RGBA16F`, `GL_LINEAR`, `GL_CLAMP_TO_EDGE`).
 *
 * Axis convention matches Core Image `CIColorCube` and `.cube` files: R varies fastest (X/S),
 * G next (Y/T), B slowest (Z/R). Safe to share read-only across contexts in the same EGL share
 * group (such as [GpuContext.stills] and [GpuContext.preview]).
 */
class Lut3D internal constructor(
    val tex: Int,
    val size: Int,
    private val onClose: ((Lut3D) -> Unit)?
) : AutoCloseable {

    constructor(tex: Int, size: Int) : this(tex, size, onClose = null)

    private val closed = AtomicBoolean(false)

    /** Producer fence covering the upload of this 3D LUT (for cross-context sharing). */
    @Volatile
    internal var writeSync: SyncSlot? = null

    val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose?.invoke(this)
        }
    }

    override fun toString(): String = "Lut3D(tex=$tex, size=${size}^3, closed=${closed.get()})"
}

/**
 * GPU shader storage buffer object (SSBO) helper for compute stages needing structured read/write
 * buffers (histograms, reductions, neural weights). Pass in [Gpu.dispatch] `inputs` to bind to
 * sequential `std430` buffer bindings starting at 0.
 */
class GpuBuffer internal constructor(
    val id: Int,
    val byteSize: Int,
    private val onClose: ((GpuBuffer) -> Unit)?
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    /** Most recent producer fence covering writes to this SSBO (for cross-context sharing). */
    @Volatile
    internal var writeSync: SyncSlot? = null

    val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose?.invoke(this)
        }
    }
}

/**
 * Wrapper allowing a [GpuImage] in [Gpu.dispatch] `inputs` to be bound as a `readonly` `image2D`
 * unit (starting after `out` image bindings) instead of a `sampler2D` texture unit.
 */
data class ReadOnlyImage(val image: GpuImage)

/**
 * Wrapper allowing a [GpuImage] in [Gpu.dispatch] `inputs` to override filtering mode
 * (`GL_LINEAR` vs `GL_NEAREST`) for a specific binding without mutating long-lived defaults.
 */
data class SampledImage(
    val image: GpuImage,
    val linearFilter: Boolean = image.format.supportsLinearFilter
)

/**
 * Base exception for OpenGL ES / EGL errors.
 */
open class GpuException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Raised when a GLSL shader fails to compile or link, carrying the driver log and line-numbered
 * annotated shader source for quick debugging.
 */
class ShaderCompileException(
    val shaderName: String,
    val infoLog: String,
    val annotatedSource: String
) : GpuException("Shader '$shaderName' compilation/link failed:\n$infoLog\n\n$annotatedSource")

/**
 * Pure-Kotlin IEEE-754 binary16 (half-float) <-> binary32 (float) conversions, usable in both
 * JVM unit tests and Android runtime without requiring API-specific `android.util.Half`.
 */
object Float16Codec {
    fun floatToHalfBits(value: Float): Short {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xFF
        val mant = bits and 0x7FFFFF

        if (exp == 0xFF) {
            return if (mant == 0) {
                (sign or 0x7C00).toShort()
            } else {
                (sign or 0x7C00 or (mant ushr 13) or 1).toShort()
            }
        }

        val halfExp = exp - 127 + 15
        if (halfExp >= 0x1F) {
            return (sign or 0x7C00).toShort()
        }
        if (halfExp <= 0) {
            if (halfExp < -10) return sign.toShort()
            val fullMant = mant or 0x800000
            val shift = 14 - halfExp
            var halfMant = fullMant ushr shift
            val roundBit = 1 shl (shift - 1)
            val sticky = fullMant and (roundBit - 1)
            if ((fullMant and roundBit) != 0 && (sticky != 0 || (halfMant and 1) != 0)) {
                halfMant++
            }
            return (sign or halfMant).toShort()
        }

        val halfMant = mant ushr 13
        val roundBit = 0x1000
        val sticky = mant and 0xFFF
        var res = sign or (halfExp shl 10) or halfMant
        if ((mant and roundBit) != 0 && (sticky != 0 || (halfMant and 1) != 0)) {
            res++
        }
        return res.toShort()
    }

    fun halfBitsToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h and 0x8000) shl 16
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF

        val fBits = when (exp) {
            0 -> {
                if (mant == 0) {
                    sign
                } else {
                    var m = mant
                    var e = 127 - 14
                    while ((m and 0x400) == 0) {
                        m = m shl 1
                        e--
                    }
                    m = m and 0x3FF
                    sign or (e shl 23) or (m shl 13)
                }
            }
            0x1F -> {
                sign or 0x7F800000 or (mant shl 13)
            }
            else -> {
                sign or ((exp - 15 + 127) shl 23) or (mant shl 13)
            }
        }
        return Float.fromBits(fBits)
    }
}
