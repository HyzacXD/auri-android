package com.auri.camera.video

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Log
import android.view.Surface
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuException
import com.auri.camera.gpu.GpuImage

/**
 * The way from the GPU into a video encoder. It draws the steady part of a frame straight into the encoder's picture, with
 * 8 or 10 bits a colour. An EGL context of its own on the thread of [context]: the one of the app is made for 8 bits, and
 * surfaces of another depth may be refused by it. All calls on that thread.
 */
internal class EncoderSurface(private val context: GpuContext, surface: Surface, tenBit: Boolean) : AutoCloseable {
    /** Whether 10 bits really arrive in the encoder. */
    val tenBit: Boolean
    private val display = context.eglDisplay
    private val config: EGLConfig
    private val egl: EGLContext
    private val window: EGLSurface
    private var program = 0
    private var vao = 0

    init {
        val ten = if (tenBit) choose(10, 2) else null
        this.tenBit = ten != null
        config = ten ?: choose(8, 8) ?: throw GpuException("No picture format for the encoder")
        val made = EGL14.eglCreateContext(display, config, context.eglContext, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (made == null || made == EGL14.EGL_NO_CONTEXT) throw GpuException("Encoder context: 0x${EGL14.eglGetError().toString(16)}")
        egl = made
        val target = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (target == null || target == EGL14.EGL_NO_SURFACE) {
            val error = EGL14.eglGetError()
            EGL14.eglDestroyContext(display, egl)
            throw GpuException("Encoder surface: 0x${error.toString(16)}")
        }
        window = target
    }

    private fun choose(bits: Int, alpha: Int): EGLConfig? {
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, alpha,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        if (!EGL14.eglChooseConfig(display, wanted, 0, found, 0, 1, count, 0) || count[0] == 0) {
            EGL14.eglGetError()
            return null
        }
        // Asking for 8 bits may give more
        val red = IntArray(1)
        EGL14.eglGetConfigAttrib(display, found[0], EGL14.EGL_RED_SIZE, red, 0)
        return found[0]?.takeIf { red[0] == bits || bits == 8 }
    }

    /**
     * Draws [frame] with the matrices of [Bands] in [bands] and sends it off as the picture of [timeNs]. [toUpright]: from a
     * place in the encoder's picture (0..1, from the top left) to one in the upright frame, column by column.
     */
    fun draw(frame: GpuImage, bands: GpuImage, shape: FrameShape, toUpright: FloatArray, timeNs: Long) {
        context.syncForeignImageForRead(frame)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        // A flush only sends the work off. Without waiting for its end the encoder films a picture whose blocks are partly those of
        // an earlier frame, or still black
        val drawn = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES31.glFlush()
        var filmed = 0L
        if (!EGL14.eglMakeCurrent(display, window, window, egl)) throw GpuException("Encoder is gone: 0x${EGL14.eglGetError().toString(16)}")
        try {
            waitFor(drawn)
            if (program == 0) {
                program = link()
                val ids = IntArray(1)
                GLES30.glGenVertexArrays(1, ids, 0)
                vao = ids[0]
            }
            val size = IntArray(2)
            EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
            EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1)
            GLES31.glViewport(0, 0, size[0], size[1])
            GLES31.glUseProgram(program)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, frame.tex)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, bands.tex)
            fun at(name: String) = GLES31.glGetUniformLocation(program, name)
            GLES31.glUniform1i(at("uSrc"), 0)
            GLES31.glUniform1i(at("uBands"), 1)
            GLES31.glUniform1i(at("uRowsAlongX"), if (shape.rowsAlongX) 1 else 0)
            GLES31.glUniform1i(at("uRowsReversed"), if (shape.rowsReversed) 1 else 0)
            GLES31.glUniformMatrix3fv(at("uToUpright"), 1, false, toUpright, 0)
            GLES31.glUniform2f(at("uSize"), size[0].toFloat(), size[1].toFloat())
            GLES31.glUniform1f(at("uStep"), if (tenBit) 1f / 1023 else 1f / 255)
            GLES31.glUniform1i(at("uFrame"), ((timeNs / 1_000_000) % 4096).toInt())
            GLES30.glBindVertexArray(vao)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)
            val error = GLES31.glGetError()
            if (error != 0) Log.w("AuriVideo", "encoder picture: GL error 0x${error.toString(16)}")
            filmed = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            EGLExt.eglPresentationTimeANDROID(display, window, timeNs)
            if (!EGL14.eglSwapBuffers(display, window)) throw GpuException("Encoder takes no picture: 0x${EGL14.eglGetError().toString(16)}")
        } finally {
            context.makeDefaultSurfaceCurrent()
            // The next frame may be drawn into the same memory, but only after this one was read
            waitFor(filmed)
        }
    }

    /** Has the GPU, not the processor, finish [sync] before anything that follows in the current context. */
    private fun waitFor(sync: Long) {
        if (sync == 0L) return
        GLES30.glWaitSync(sync, 0, GLES30.GL_TIMEOUT_IGNORED)
        GLES30.glDeleteSync(sync)
    }

    private fun link(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES31.glCreateShader(type)
            GLES31.glShaderSource(id, source)
            GLES31.glCompileShader(id)
            val ok = IntArray(1)
            GLES31.glGetShaderiv(id, GLES31.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw GpuException("Encoder shader: ${GLES31.glGetShaderInfoLog(id)}")
            return id
        }
        val p = GLES31.glCreateProgram()
        GLES31.glAttachShader(p, shader(GLES31.GL_VERTEX_SHADER, VERTEX))
        GLES31.glAttachShader(p, shader(GLES31.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES31.glLinkProgram(p)
        val ok = IntArray(1)
        GLES31.glGetProgramiv(p, GLES31.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw GpuException("Encoder program: ${GLES31.glGetProgramInfoLog(p)}")
        return p
    }

    override fun close() {
        // Programs die with their context: nothing else shares them
        if (program != 0 && EGL14.eglMakeCurrent(display, window, window, egl)) {
            GLES31.glDeleteProgram(program)
            GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        }
        context.makeDefaultSurfaceCurrent()
        EGL14.eglDestroySurface(display, window)
        EGL14.eglDestroyContext(display, egl)
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /**
         * The encoder gets its pictures as the sensor lies, the player turns them. [mirrored]: front camera frames arrive as
         * in a mirror, but a film shows others what they would see. [cut]: only this middle part is filmed.
         */
        fun toUpright(sensorOrientation: Int, mirrored: Boolean, cut: VideoCut? = null): FloatArray {
            // x = a u + b v + c, y = d u + e v + f
            val m = when (((sensorOrientation % 360) + 360) % 360) {
                90 -> floatArrayOf(0f, -1f, 1f, 1f, 0f, 0f)
                180 -> floatArrayOf(-1f, 0f, 1f, 0f, -1f, 1f)
                270 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 1f)
                else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
            }
            if (mirrored) {
                m[0] = -m[0]
                m[1] = -m[1]
                m[2] = 1 - m[2]
            }
            if (cut != null) {
                val (u, v) = cut.keepLong to cut.keepShort
                m[2] += (m[0] * (1 - u) + m[1] * (1 - v)) / 2
                m[5] += (m[3] * (1 - u) + m[4] * (1 - v)) / 2
                m[0] *= u
                m[3] *= u
                m[1] *= v
                m[4] *= v
            }
            return floatArrayOf(m[0], m[3], 0f, m[1], m[4], 0f, m[2], m[5], 1f)
        }

        private const val VERTEX = """#version 310 es
out vec2 vUv;
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    vUv = vec2(p.x + 1.0, 1.0 - p.y) * 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

        private const val FRAGMENT = """#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D uSrc;
uniform sampler2D uBands;
uniform bool uRowsAlongX;
uniform bool uRowsReversed;
uniform mat3 uToUpright;
uniform vec2 uSize;
uniform float uStep;
uniform int uFrame;
in vec2 vUv;
out vec4 fragColor;

mat3 band(int i) { return transpose(mat3(texelFetch(uBands, ivec2(0, i), 0).xyz, texelFetch(uBands, ivec2(1, i), 0).xyz, texelFetch(uBands, ivec2(2, i), 0).xyz)); }

// Catmull-Rom from five bilinear reads: the crop of the stabilisation must not cost sharpness
vec3 sharp(vec2 p, vec2 size) {
    vec2 c = floor(p - 0.5) + 0.5;
    vec2 f = p - c;
    if (all(lessThan(f, vec2(0.002)))) return texelFetch(uSrc, clamp(ivec2(c), ivec2(0), ivec2(size) - 1), 0).rgb;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w = w1 + w2;
    vec2 a = (c - 1.0) / size;
    vec2 b = (c + w2 / w) / size;
    vec2 d = (c + 2.0) / size;
    vec3 sum = texture(uSrc, b).rgb * w.x * w.y + texture(uSrc, vec2(b.x, a.y)).rgb * w.x * w0.y + texture(uSrc, vec2(a.x, b.y)).rgb * w0.x * w.y
        + texture(uSrc, vec2(d.x, b.y)).rgb * w3.x * w.y + texture(uSrc, vec2(b.x, d.y)).rgb * w.x * w3.y;
    return sum / (w.x * w.y + w.x * w0.y + w0.x * w.y + w3.x * w.y + w.x * w3.y);
}

void main() {
    vec2 uv = (uToUpright * vec3(vUv, 1.0)).xy;
    vec2 full = vec2(textureSize(uSrc, 0));
    float along = clamp(uRowsAlongX ? uv.x : uv.y, 0.0, 1.0);
    if (uRowsReversed) along = 1.0 - along;
    int last = textureSize(uBands, 0).y - 1;
    float at = along * float(last);
    int i = min(int(at), last - 1);
    float f = at - float(i);
    vec3 p = (band(i) * (1.0 - f) + band(i + 1) * f) * vec3(uv * full, 1.0);
    vec3 c = sharp(p.xy / p.z, full);
    // Half a step of noise instead of bands in skies and log pictures
    float n = fract(52.9829189 * fract(dot(gl_FragCoord.xy + float(uFrame % 64) * 5.588238, vec2(0.06711056, 0.00583715)))) - 0.5;
    fragColor = vec4(clamp(c + n * uStep, 0.0, 1.0), 1.0);
}
"""
    }
}
