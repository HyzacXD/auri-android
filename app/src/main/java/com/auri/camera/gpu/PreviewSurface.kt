package com.auri.camera.gpu

import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import android.view.Surface

/** How the viewfinder acts out a capture mode for a moment when it begins. The order is known to the shader. */
enum class ModeIntro(val seconds: Float) { SHARPEN(0.7f), TRAILS(1f), LIFT(0.7f), FOCUS(1.4f) }

/**
 * On-screen EGL window presentation target for displaying a [GpuImage] onto an Android [Surface]
 * (e.g., a `SurfaceView` or `TextureView` viewfinder).
 *
 * Respects the Auri pixel contract (`row 0 = top` in [GpuImage] maps to the top edge of [Surface]).
 */
class PreviewSurface(
    private val context: GpuContext = GpuContext.preview
) : AutoCloseable {

    enum class FitMode {
        /** Fits the entire image inside the surface with black letterbox/pillarbox bars. */
        FIT_CENTER,
        /** Fills the surface while preserving aspect ratio (center-cropping overflow). */
        CENTER_CROP,
        /** Stretches the image to fill the exact surface bounds. */
        FILL
    }

    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var attachedSurface: Surface? = null
    private var emptyVao: Int = 0

    /** True if a valid [Surface] is currently attached. */
    val isAttached: Boolean
        get() = windowSurface != EGL14.EGL_NO_SURFACE

    /**
     * Attaches an Android [Surface] as the presentation target, replacing any previously attached
     * surface. Safe to call from any thread.
     */
    fun attach(surface: Surface) {
        context.runOnGlThread {
            detachLocked()
            val attribs = intArrayOf(EGL14.EGL_NONE)
            val eglSurf = EGL14.eglCreateWindowSurface(
                context.eglDisplay,
                context.eglConfig,
                surface,
                attribs,
                0
            )
            if (eglSurf == null || eglSurf == EGL14.EGL_NO_SURFACE) {
                GlChecks.checkEgl("PreviewSurface.attach")
                throw GpuException("eglCreateWindowSurface returned EGL_NO_SURFACE")
            }
            windowSurface = eglSurf
            attachedSurface = surface
        }
    }

    /**
     * Detaches the current [Surface] and destroys its `EGLSurface`. Safe to call multiple times.
     */
    fun detach() {
        context.runOnGlThread {
            detachLocked()
        }
    }

    /**
     * Presents [image] onto the attached [Surface] and swaps buffers.
     * No-op if no [Surface] is currently attached.
     *
     * @param image Top-left origin (`row 0 = top`) [GpuImage] to display.
     * @param fitMode Aspect fitting policy when image and surface aspect ratios differ.
     * @param rotationDegrees Optional clockwise rotation in 90° increments (`0, 90, 180, 270`).
     * @param mirrorX Mirrors horizontally (e.g., front-facing camera preview).
     * @param intro Lets the picture act out a capture mode, [introSeconds] after it began.
     */
    fun present(
        image: GpuImage,
        fitMode: FitMode = FitMode.FIT_CENTER,
        rotationDegrees: Int = 0,
        mirrorX: Boolean = false,
        intro: ModeIntro? = null,
        introSeconds: Float = 0f
    ) {
        check(!image.isClosed) { "Cannot present closed GpuImage" }
        context.runOnGlThread { gpu ->
            val winSurf = windowSurface
            if (winSurf == EGL14.EGL_NO_SURFACE) return@runOnGlThread

            context.syncForeignImageForRead(image)
            gpu.barrier()

            val size = IntArray(2)
            EGL14.eglQuerySurface(context.eglDisplay, winSurf, EGL14.EGL_WIDTH, size, 0)
            EGL14.eglQuerySurface(context.eglDisplay, winSurf, EGL14.EGL_HEIGHT, size, 1)
            val surfW = size[0]
            val surfH = size[1]
            if (surfW <= 0 || surfH <= 0) return@runOnGlThread

            if (!EGL14.eglMakeCurrent(context.eglDisplay, winSurf, winSurf, context.eglContext)) {
                GlChecks.checkEgl("PreviewSurface.present(makeCurrent)")
                return@runOnGlThread
            }
            try {
                val program = context.programCache.getGraphics(
                    PROGRAM_NAME,
                    VERTEX_SHADER,
                    FRAGMENT_SHADER
                )

                val turns = ((rotationDegrees % 360) + 360) % 360
                val swapped = turns == 90 || turns == 270
                val imgW = if (swapped) image.height.toFloat() else image.width.toFloat()
                val imgH = if (swapped) image.width.toFloat() else image.height.toFloat()
                val imgAspect = imgW / imgH.coerceAtLeast(1f)
                val surfAspect = surfW.toFloat() / surfH.toFloat().coerceAtLeast(1f)

                var scaleX = 1f
                var scaleY = 1f
                when (fitMode) {
                    FitMode.FIT_CENTER -> {
                        if (imgAspect > surfAspect) {
                            scaleY = surfAspect / imgAspect
                        } else {
                            scaleX = imgAspect / surfAspect
                        }
                    }
                    FitMode.CENTER_CROP -> {
                        if (imgAspect > surfAspect) {
                            scaleX = imgAspect / surfAspect
                        } else {
                            scaleY = surfAspect / imgAspect
                        }
                    }
                    FitMode.FILL -> Unit
                }

                GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
                GLES31.glViewport(0, 0, surfW, surfH)
                GLES31.glDisable(GLES31.GL_DEPTH_TEST)
                GLES31.glDisable(GLES31.GL_BLEND)
                GLES31.glClearColor(0f, 0f, 0f, 1f)
                GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT)

                GLES31.glUseProgram(program)
                GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, image.tex)
                GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uTex"), 0)
                GLES31.glUniform2f(GLES31.glGetUniformLocation(program, "uQuadScale"), scaleX, scaleY)
                GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uRotQuarterTurns"), turns / 90)
                GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uMirrorX"), if (mirrorX) 1 else 0)
                GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uIntro"), if (intro == null) 0 else intro.ordinal + 1)
                GLES31.glUniform1f(GLES31.glGetUniformLocation(program, "uTime"), introSeconds)
                GLES31.glUniform1f(GLES31.glGetUniformLocation(program, "uAspect"), imgW / imgH.coerceAtLeast(1f))

                if (emptyVao == 0) {
                    val ids = IntArray(1)
                    GLES30.glGenVertexArrays(1, ids, 0)
                    emptyVao = ids[0]
                }
                GLES30.glBindVertexArray(emptyVao)
                GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
                GlChecks.checkGl("PreviewSurface.present")

                if (!EGL14.eglSwapBuffers(context.eglDisplay, winSurf)) {
                    GlChecks.checkEgl("PreviewSurface.present(swapBuffers)")
                }
            } finally {
                context.makeDefaultSurfaceCurrent()
            }
        }
    }

    private fun detachLocked() {
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            context.makeDefaultSurfaceCurrent()
            EGL14.eglDestroySurface(context.eglDisplay, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
            attachedSurface = null
        }
    }

    override fun close() {
        context.runOnGlThread {
            detachLocked()
            if (emptyVao != 0) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(emptyVao), 0)
                emptyVao = 0
            }
        }
    }

    private companion object {
        const val PROGRAM_NAME = "__auri_preview_present"

        // Fullscreen quad via gl_VertexID:
        // NDC (-1,+1) is screen TOP-LEFT -> UV (0, 0) is GpuImage row 0 = TOP!
        // NDC (+1,-1) is screen BOTTOM-RIGHT -> UV (1, 1) is GpuImage row H-1 = BOTTOM!
        const val VERTEX_SHADER = """#version 310 es
precision highp float;
precision highp int;

uniform vec2 uQuadScale;
uniform int uRotQuarterTurns;
uniform int uMirrorX;

out vec2 vUv;

void main() {
    vec2 pos;
    vec2 uv;
    if (gl_VertexID == 0) {
        pos = vec2(-1.0,  1.0);
        uv  = vec2( 0.0,  0.0);
    } else if (gl_VertexID == 1) {
        pos = vec2( 1.0,  1.0);
        uv  = vec2( 1.0,  0.0);
    } else if (gl_VertexID == 2) {
        pos = vec2(-1.0, -1.0);
        uv  = vec2( 0.0,  1.0);
    } else {
        pos = vec2( 1.0, -1.0);
        uv  = vec2( 1.0,  1.0);
    }

    if (uMirrorX != 0) {
        uv.x = 1.0 - uv.x;
    }

    vec2 ruv = uv;
    if (uRotQuarterTurns == 1) {
        ruv = vec2(uv.y, 1.0 - uv.x);
    } else if (uRotQuarterTurns == 2) {
        ruv = vec2(1.0 - uv.x, 1.0 - uv.y);
    } else if (uRotQuarterTurns == 3) {
        ruv = vec2(1.0 - uv.y, uv.x);
    }

    vUv = ruv;
    gl_Position = vec4(pos * uQuadScale, 0.0, 1.0);
}
"""

        const val FRAGMENT_SHADER = """#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uTex;
uniform int uIntro;
uniform float uTime;
uniform float uAspect;
in vec2 vUv;
out vec4 fragColor;

vec3 at(vec2 uv) { return clamp(texture(uTex, uv).rgb, 0.0, 1.0); }

// HQ: from coarse to fine in five steps
vec3 sharpen() {
    int s = int(uTime / 0.14);
    if (s > 4) return at(vUv);
    vec2 n = vec2(14.0, 14.0 / uAspect) * exp2(float(s));
    vec2 cell = floor(vUv * n);
    vec3 sum = vec3(0.0);
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) sum += at((cell + (vec2(x, y) + 0.5) / 4.0) / n);
    return sum / 16.0;
}

// Long exposure: the lights of the scene itself draw trails away from the middle
vec3 trails() {
    vec3 c = at(vUv);
    float grow = smoothstep(0.0, 0.55, uTime);
    float strength = 1.0 - smoothstep(0.6, 1.0, uTime);
    if (strength <= 0.0) return c;
    vec2 middle = vec2(0.5, 0.55);
    vec3 trail = vec3(0.0);
    for (int i = 1; i <= 28; i++) {
        float t = float(i) / 28.0;
        vec3 p = at(mix(vUv, middle, 0.45 * t * grow));
        trail = max(trail, p * smoothstep(0.72, 0.95, max(p.r, max(p.g, p.b))) * (1.0 - 0.75 * t));
    }
    return mix(c, max(c, trail), strength);
}

// Night: the dark lifts and takes the grain with it
vec3 lift() {
    float dark = 1.0 - smoothstep(0.1, 0.7, uTime);
    float grain = fract(sin(dot(floor(gl_FragCoord.xy / 2.0) + floor(uTime * 24.0) * 7.0, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
    vec3 c = at(vUv);
    return clamp(mix(c, c * vec3(0.09, 0.10, 0.16) + grain * 0.10, dark), 0.0, 1.0);
}

// After the opening: out of the dark and out of focus, lamps as discs
vec3 focus() {
    float left = 1.0 - clamp(uTime / 1.4, 0.0, 1.0);
    float r = 0.05 * left * left * (3.0 - 2.0 * left);
    vec3 c = at(vUv);
    if (r > 0.0004) {
        float turn = 6.2831853 * fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        vec4 sum = vec4(0.0);
        for (int i = 0; i < 48; i++) {
            float a = turn + float(i) * 2.3999632;
            vec3 p = at(clamp(vUv + vec2(cos(a), sin(a) * uAspect) * r * sqrt((float(i) + 0.5) / 48.0), 0.0, 1.0));
            sum += vec4(p, 1.0) * (1.0 + 5.0 * pow(max(p.r, max(p.g, p.b)), 6.0));
        }
        c = sum.rgb / sum.a;
    }
    return c * smoothstep(0.0, 0.45, uTime);
}

void main() {
    vec3 c = uIntro == 4 ? focus() : uIntro == 1 ? sharpen() : uIntro == 2 ? trails() : uIntro == 3 ? lift() : at(vUv);
    fragColor = vec4(c, 1.0);
}
"""
    }
}
