package com.auri.camera.gpu

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * GPU command interface valid only on the owning [GpuContext]'s thread (inside [GpuContext.run] or
 * [GpuContext.submit]).
 */
interface Gpu {
    /**
     * Acquires a pooled 2D texture of size [w]×[h] with pixel format [fmt] and color-space flag
     * [linear]. Callers own the returned [GpuImage] and must [GpuImage.close] it when done.
     */
    fun image(w: Int, h: Int, fmt: Fmt = Fmt.RGBA16F, linear: Boolean = false): GpuImage

    /**
     * Uploads an Android [Bitmap] into a pooled [Fmt.RGBA16F] (`linear = false`, origin top-left,
     * row 0 = top) [GpuImage]. Non-`ARGB_8888` bitmaps are converted automatically; premultiplied
     * alpha is unpremultiplied into straight RGBA.
     */
    fun upload(bitmap: Bitmap): GpuImage

    /**
     * Uploads raw pixel bytes (row 0 = top, tightly packed) into a pooled [GpuImage].
     *
     * Supported buffer layouts:
     * - [Fmt.RGBA8]: `w * h * 4` unsigned bytes.
     * - [Fmt.RGBA16F]: `w * h * 8` half-float bytes (`GL_HALF_FLOAT`) OR `w * h * 16` float32 bytes (`GL_FLOAT`).
     * - [Fmt.RGBA32F]: `w * h * 16` float32 bytes (`GL_FLOAT`).
     * - [Fmt.R32F]: `w * h * 4` float32 bytes (`GL_FLOAT`).
     */
    fun upload(w: Int, h: Int, fmt: Fmt, data: ByteBuffer, linear: Boolean = false): GpuImage

    /**
     * Downloads [img] into an `ARGB_8888` [Bitmap] (row 0 = top). Values are clamped to `[0, 1]`.
     */
    fun download(img: GpuImage): Bitmap

    /**
     * Downloads [img] into a packed RGBA [FloatArray] (`width * height * 4` floats, row 0 = top),
     * preserving extended-range negative and `> 1.0` values. For [Fmt.R32F], each pixel is returned
     * as `(r, 0f, 0f, 1f)`.
     */
    fun downloadFloats(img: GpuImage): FloatArray

    /** As [downloadFloats], but without waiting for the GPU now. */
    fun downloadLater(img: GpuImage): Readback

    /**
     * Uploads a 3D color lookup table of dimension `size × size × size` into a `GL_TEXTURE_3D`
     * `RGBA16F` texture with hardware trilinear (`GL_LINEAR`) filtering and `GL_CLAMP_TO_EDGE`.
     *
     * [rgba] uses R-fastest, G-middle, B-slowest layout (matching Core Image `CIColorCube` and
     * `.cube` files) and accepts Float32 (`size^3 * 16` bytes), Half16 (`size^3 * 8` bytes), or
     * Uint8 (`size^3 * 4` bytes).
     */
    fun lut3d(size: Int, rgba: ByteBuffer): Lut3D

    /**
     * Dispatches compute shader [shader] (loaded from `assets/shaders/<shader>` or registered in
     * memory).
     *
     * Binding conventions:
     * - [out] images bind to write-only `image2D` units `0 .. out.lastIndex`.
     * - [inputs] bind sequentially by resource kind:
     *   - [GpuImage], [SampledImage], and [Lut3D] bind to sampler texture units `0, 1, ...`
     *     (`layout(binding = N) uniform sampler2D / sampler3D`).
     *   - [ReadOnlyImage] binds to read-only `image2D` units starting at `out.size`.
     *   - [GpuBuffer] binds to `std430` SSBO units `0, 1, ...`.
     * - Workgroup count is computed automatically from `out[0]` dimensions and the shader's
     *   declared `local_size_x/y/z`.
     */
    fun dispatch(
        shader: String,
        out: List<GpuImage>,
        inputs: List<Any>,
        uniforms: Uniforms.() -> Unit = {}
    )

    /**
     * Issues an OpenGL ES 3.1 memory barrier making compute image, SSBO, and texture writes visible
     * to subsequent shader stages, texture fetches, and framebuffer operations.
     */
    fun barrier()

    // --- Documented API additions (safe extensions over ARCHITECTURE.md Core API) ---

    /**
     * Overload of [dispatch] with explicit workgroup counts ([groupsX], [groupsY], [groupsZ]),
     * for reduction/histogram shaders or custom tiling independent of `out[0]` dimensions.
     */
    fun dispatch(
        shader: String,
        out: List<GpuImage>,
        inputs: List<Any>,
        groupsX: Int,
        groupsY: Int,
        groupsZ: Int = 1,
        uniforms: Uniforms.() -> Unit = {}
    )

    /**
     * Convenience helper that uploads a tightly packed RGBA [FloatArray] (or single-channel array
     * for [Fmt.R32F]) directly into a pooled [GpuImage] without manual [ByteBuffer] boilerplate.
     */
    fun uploadFloats(
        w: Int,
        h: Int,
        data: FloatArray,
        fmt: Fmt = Fmt.RGBA16F,
        linear: Boolean = false
    ): GpuImage

    /**
     * Allocates a `GL_SHADER_STORAGE_BUFFER` of [byteSize] bytes, optionally initialized from [data].
     */
    fun buffer(byteSize: Int, data: ByteBuffer? = null): GpuBuffer

    /**
     * Registers or overrides a compute shader's GLSL source in this context (primarily for tests
     * and runtime-generated kernels).
     */
    fun registerShader(name: String, source: String)

    /** Current bytes held idle in this context's texture pool. */
    val poolCachedBytes: Long

    /** Current bytes checked out in active [GpuImage] instances from this context's pool. */
    val poolInUseBytes: Long

    /** Configured byte budget for idle pooled textures. */
    val poolBudgetBytes: Long

    /** Evicts idle pooled textures down to [targetBytes] (default `0`, releasing all idle textures). */
    fun trimPool(targetBytes: Long = 0L)
}

/** A picture on its way from the GPU, for the thread that asked for it. [take] waits for it if need be; both free its memory. */
interface Readback : AutoCloseable {
    fun take(): FloatArray
}
