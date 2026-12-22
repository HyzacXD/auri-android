package com.auri.camera.gpu

import android.opengl.EGL14
import android.opengl.GLES30
import android.opengl.GLES31

/**
 * OpenGL ES & EGL error checks and readable shader error formatting.
 */
object GlChecks {

    private val lineNumberRegex = Regex("""(?:\bERROR:\s*\d+:(\d+)|(?:^|\s)\d+:(\d+):|\bline\s+(\d+))""", RegexOption.IGNORE_CASE)

    /**
     * Checks `glGetError()` when [GpuConfig.debugChecks] is enabled and throws [GpuException]
     * with human-readable error names if any GL error occurred.
     */
    fun checkGl(op: String, force: Boolean = false) {
        if (!force && !GpuConfig.debugChecks) return
        var err = GLES31.glGetError()
        if (err == GLES31.GL_NO_ERROR) return
        val errors = mutableListOf<String>()
        var guard = 0
        while (err != GLES31.GL_NO_ERROR && guard++ < 16) {
            errors.add("${glErrorName(err)} (0x${err.toString(16)})")
            err = GLES31.glGetError()
        }
        throw GpuException("OpenGL error after $op: ${errors.joinToString(", ")}")
    }

    /**
     * Checks `eglGetError()` and throws [GpuException] if it is not `EGL_SUCCESS`.
     */
    fun checkEgl(op: String) {
        val err = EGL14.eglGetError()
        if (err != EGL14.EGL_SUCCESS) {
            throw GpuException("EGL error during $op: ${eglErrorName(err)} (0x${err.toString(16)})")
        }
    }

    fun glErrorName(code: Int): String = when (code) {
        GLES31.GL_NO_ERROR -> "GL_NO_ERROR"
        GLES31.GL_INVALID_ENUM -> "GL_INVALID_ENUM"
        GLES31.GL_INVALID_VALUE -> "GL_INVALID_VALUE"
        GLES31.GL_INVALID_OPERATION -> "GL_INVALID_OPERATION"
        GLES31.GL_OUT_OF_MEMORY -> "GL_OUT_OF_MEMORY"
        GLES30.GL_INVALID_FRAMEBUFFER_OPERATION -> "GL_INVALID_FRAMEBUFFER_OPERATION"
        else -> "GL_ERROR_$code"
    }

    fun eglErrorName(code: Int): String = when (code) {
        EGL14.EGL_SUCCESS -> "EGL_SUCCESS"
        EGL14.EGL_NOT_INITIALIZED -> "EGL_NOT_INITIALIZED"
        EGL14.EGL_BAD_ACCESS -> "EGL_BAD_ACCESS"
        EGL14.EGL_BAD_ALLOC -> "EGL_BAD_ALLOC"
        EGL14.EGL_BAD_ATTRIBUTE -> "EGL_BAD_ATTRIBUTE"
        EGL14.EGL_BAD_CONFIG -> "EGL_BAD_CONFIG"
        EGL14.EGL_BAD_CONTEXT -> "EGL_BAD_CONTEXT"
        EGL14.EGL_BAD_CURRENT_SURFACE -> "EGL_BAD_CURRENT_SURFACE"
        EGL14.EGL_BAD_DISPLAY -> "EGL_BAD_DISPLAY"
        EGL14.EGL_BAD_MATCH -> "EGL_BAD_MATCH"
        EGL14.EGL_BAD_NATIVE_PIXMAP -> "EGL_BAD_NATIVE_PIXMAP"
        EGL14.EGL_BAD_NATIVE_WINDOW -> "EGL_BAD_NATIVE_WINDOW"
        EGL14.EGL_BAD_PARAMETER -> "EGL_BAD_PARAMETER"
        EGL14.EGL_BAD_SURFACE -> "EGL_BAD_SURFACE"
        EGL14.EGL_CONTEXT_LOST -> "EGL_CONTEXT_LOST"
        else -> "EGL_ERROR_$code"
    }

    /**
     * Extracts 1-based line numbers referenced in typical Adreno, Mali, ANGLE, and Mesa/SwiftShader
     * GLSL compiler error logs.
     */
    fun extractErrorLines(infoLog: String): Set<Int> {
        val result = mutableSetOf<Int>()
        for (match in lineNumberRegex.findAll(infoLog)) {
            val raw = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: continue
            raw.toIntOrNull()?.let { if (it > 0) result.add(it) }
        }
        return result
    }

    /**
     * Produces a numbered listing of [source] with lines mentioned in [infoLog] flagged by `>>>`.
     */
    fun annotateShaderSource(source: String, infoLog: String): String {
        val errorLines = extractErrorLines(infoLog)
        val lines = source.lines()
        val sb = StringBuilder(source.length + lines.size * 10)
        lines.forEachIndexed { idx, line ->
            val lineNo = idx + 1
            val marker = if (lineNo in errorLines) ">>>" else "   "
            sb.append(marker)
            sb.append(String.format(java.util.Locale.US, "%4d: ", lineNo))
            sb.append(line)
            if (idx < lines.lastIndex) sb.append('\n')
        }
        return sb.toString()
    }
}
