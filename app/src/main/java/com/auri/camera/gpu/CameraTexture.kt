package com.auri.camera.gpu

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLES31
import android.os.Handler
import java.util.concurrent.atomic.AtomicBoolean

/**
 * External-OES camera input that converts frames arriving on a [SurfaceTexture] into top-left
 * (`row 0 = top`), encoded sRGB, [Fmt.RGBA16F] [GpuImage] instances, applying
 * [SurfaceTexture.getTransformMatrix].
 */
class CameraTexture(
    private val context: GpuContext = GpuContext.preview,
    /** For decoded films: pixel by pixel from the top left of the buffer. The usual matrix is a touch narrower than the picture, which blurs it. */
    private val exact: Boolean = false
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private var oesTexId: Int = 0
    private var fboId: Int = 0
    private var emptyVao: Int = 0
    private val stMatrix = FloatArray(16)

    /** Underlying Android [SurfaceTexture] to hand to Camera2's `Surface(surfaceTexture)`. */
    val surfaceTexture: SurfaceTexture

    /** Timestamp in nanoseconds of the most recently acquired camera frame. */
    val timestampNs: Long
        get() = surfaceTexture.timestamp

    init {
        oesTexId = context.runOnGlThread {
            val ids = IntArray(1)
            GLES31.glGenTextures(1, ids, 0)
            val tex = ids[0]
            if (tex == 0) throw GpuException("glGenTextures failed for CameraTexture OES")
            GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            GLES31.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES31.GL_TEXTURE_MIN_FILTER,
                GLES31.GL_LINEAR
            )
            GLES31.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES31.GL_TEXTURE_MAG_FILTER,
                GLES31.GL_LINEAR
            )
            GLES31.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES31.GL_TEXTURE_WRAP_S,
                GLES31.GL_CLAMP_TO_EDGE
            )
            GLES31.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES31.GL_TEXTURE_WRAP_T,
                GLES31.GL_CLAMP_TO_EDGE
            )
            GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            GlChecks.checkGl("CameraTexture.init")
            tex
        }
        surfaceTexture = SurfaceTexture(oesTexId)
    }

    /** Configures the default buffer size on [surfaceTexture] (call before attaching to Camera2). */
    fun setDefaultBufferSize(width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(width, height)
    }

    /** Registers a callback invoked whenever a new camera frame is available. */
    fun setOnFrameAvailableListener(
        listener: SurfaceTexture.OnFrameAvailableListener?,
        handler: Handler? = null
    ) {
        surfaceTexture.setOnFrameAvailableListener(listener, handler)
    }

    /** Copies the latest 4×4 column-major transform matrix into [out] (length >= 16). */
    fun getTransformMatrix(out: FloatArray) {
        require(out.size >= 16) { "Transform matrix output requires 16 floats" }
        System.arraycopy(stMatrix, 0, out, 0, 16)
    }

    /** Takes the next frame in the order they came; `false` when none is waiting. On the GL thread. */
    fun latch(): Boolean {
        val before = surfaceTexture.timestamp
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)
        return surfaceTexture.timestamp != before
    }

    /**
     * Latches the next frame via [SurfaceTexture.updateTexImage], applies
     * [SurfaceTexture.getTransformMatrix], and renders it into an [Fmt.RGBA16F] (`linear = false`,
     * `row 0 = top`, `alpha = 1.0`) [GpuImage].
     *
     * @param width Target width in pixels.
     * @param height Target height in pixels.
     * @param latch `false` draws the frame that the last [latch] took.
     * @param out Optional pre-allocated [Fmt.RGBA16F] destination; if `null`, a pooled image is
     * allocated and returned.
     */
    fun acquireImage(width: Int, height: Int, out: GpuImage? = null, latch: Boolean = true): GpuImage {
        check(!closed.get()) { "CameraTexture has been closed" }
        require(width > 0 && height > 0) { "Invalid CameraTexture output size: ${width}x${height}" }
        if (out != null) {
            require(out.format == Fmt.RGBA16F && out.width == width && out.height == height) {
                "Provided output GpuImage must be ${width}x${height} RGBA16F, got $out"
            }
        }

        return context.runOnGlThread { gpu ->
            if (latch) latch()

            val target = out ?: gpu.image(width, height, Fmt.RGBA16F, linear = false)
            if (context.supportsFloatColorBuffer) {
                renderOesToTexture(target.tex, width, height)
            } else {
                // Guaranteed core ES 3.1 fallback when EXT_color_buffer_float is absent
                gpu.image(width, height, Fmt.RGBA8, linear = false).use { staging ->
                    renderOesToTexture(staging.tex, width, height)
                    gpu.dispatch(
                        shader = "gpu_rgba8_to_rgba16f.comp",
                        out = listOf(target),
                        inputs = listOf(staging)
                    ) {
                        bool("uUnpremultiply", false)
                    }
                    gpu.barrier()
                }
            }
            context.markImageWritten(target)
            gpu.barrier()
            target
        }
    }

    private fun renderOesToTexture(destTex: Int, width: Int, height: Int) {
        if (fboId == 0) {
            val ids = IntArray(1)
            GLES31.glGenFramebuffers(1, ids, 0)
            fboId = ids[0]
        }
        val program = context.programCache.getGraphics(
            if (exact) "${PROGRAM_NAME}_exact" else PROGRAM_NAME,
            VERTEX_SHADER,
            if (exact) FRAGMENT_SHADER.replace("texture(uOesTex, vTexCoord)", "texelFetch(uOesTex, ivec2(gl_FragCoord.xy), 0)") else FRAGMENT_SHADER
        )

        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fboId)
        GLES31.glFramebufferTexture2D(
            GLES31.GL_FRAMEBUFFER,
            GLES31.GL_COLOR_ATTACHMENT0,
            GLES31.GL_TEXTURE_2D,
            destTex,
            0
        )
        val status = GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER)
        if (status != GLES31.GL_FRAMEBUFFER_COMPLETE) {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            throw GpuException("CameraTexture FBO incomplete: 0x${status.toString(16)}")
        }

        GLES31.glViewport(0, 0, width, height)
        GLES31.glDisable(GLES31.GL_DEPTH_TEST)
        GLES31.glDisable(GLES31.GL_BLEND)

        GLES31.glUseProgram(program)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uOesTex"), 0)
        GLES31.glUniformMatrix4fv(GLES31.glGetUniformLocation(program, "uStMatrix"), 1, false, stMatrix, 0)

        if (emptyVao == 0) {
            val ids = IntArray(1)
            GLES30.glGenVertexArrays(1, ids, 0)
            emptyVao = ids[0]
        }
        GLES30.glBindVertexArray(emptyVao)
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES31.glFramebufferTexture2D(
            GLES31.GL_FRAMEBUFFER,
            GLES31.GL_COLOR_ATTACHMENT0,
            GLES31.GL_TEXTURE_2D,
            0,
            0
        )
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
        GlChecks.checkGl("CameraTexture.renderOesToTexture(${width}x${height})")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        surfaceTexture.release()
        context.runOnGlThread {
            if (emptyVao != 0) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(emptyVao), 0)
                emptyVao = 0
            }
            if (fboId != 0) {
                GLES31.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                fboId = 0
            }
            if (oesTexId != 0) {
                GLES31.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
        }
    }

    private companion object {
        const val PROGRAM_NAME = "__auri_camera_oes_to_rgba"

        // Coordinate proof for row 0 = top:
        // In an FBO, NDC y = -1 renders into FBO texel y = 0 (which is TOP of GpuImage).
        // SurfaceTexture.getTransformMatrix expects OpenGL bottom-left UV where v_gl = 1 is TOP
        // and v_gl = 0 is BOTTOM. Therefore NDC y = -1 pairs with v_gl = 1.0, and NDC y = +1 pairs
        // with v_gl = 0.0!
        const val VERTEX_SHADER = """#version 310 es
precision highp float;
precision highp int;

uniform mat4 uStMatrix;
out vec2 vTexCoord;

void main() {
    vec2 pos;
    vec2 glUv;
    if (gl_VertexID == 0) {
        pos  = vec2(-1.0, -1.0); // FBO y=0 (GpuImage TOP-LEFT)
        glUv = vec2( 0.0,  1.0); // SurfaceTexture TOP-LEFT
    } else if (gl_VertexID == 1) {
        pos  = vec2( 1.0, -1.0); // FBO y=0 (GpuImage TOP-RIGHT)
        glUv = vec2( 1.0,  1.0); // SurfaceTexture TOP-RIGHT
    } else if (gl_VertexID == 2) {
        pos  = vec2(-1.0,  1.0); // FBO y=H (GpuImage BOTTOM-LEFT)
        glUv = vec2( 0.0,  0.0); // SurfaceTexture BOTTOM-LEFT
    } else {
        pos  = vec2( 1.0,  1.0); // FBO y=H (GpuImage BOTTOM-RIGHT)
        glUv = vec2( 1.0,  0.0); // SurfaceTexture BOTTOM-RIGHT
    }
    vec4 transformed = uStMatrix * vec4(glUv, 0.0, 1.0);
    vTexCoord = transformed.xy;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"""

        const val FRAGMENT_SHADER = """#version 310 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

uniform highp samplerExternalOES uOesTex;
in vec2 vTexCoord;
out vec4 fragColor;

void main() {
    vec4 c = texture(uOesTex, vTexCoord);
    fragColor = vec4(c.rgb, 1.0);
}
"""
    }
}
