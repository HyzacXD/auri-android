package com.auri.camera.gpu

import android.opengl.GLES30
import android.opengl.GLES31

/**
 * DSL receiver passed to [Gpu.dispatch] for setting GLSL uniforms cleanly with cached locations.
 *
 * Unknown or compiler-eliminated uniform names are silently ignored (standard GLSL behavior).
 */
class Uniforms internal constructor(
    private val program: CompiledProgram
) {
    private fun loc(name: String): Int = program.uniformLocation(name)

    fun int(name: String, v: Int) {
        val l = loc(name); if (l >= 0) GLES31.glUniform1i(l, v)
    }

    fun uint(name: String, v: Int) {
        val l = loc(name); if (l >= 0) GLES30.glUniform1ui(l, v)
    }

    fun bool(name: String, v: Boolean) {
        val l = loc(name); if (l >= 0) GLES31.glUniform1i(l, if (v) 1 else 0)
    }

    fun float(name: String, v: Float) {
        val l = loc(name); if (l >= 0) GLES31.glUniform1f(l, v)
    }

    fun ivec2(name: String, x: Int, y: Int) {
        val l = loc(name); if (l >= 0) GLES31.glUniform2i(l, x, y)
    }

    fun ivec3(name: String, x: Int, y: Int, z: Int) {
        val l = loc(name); if (l >= 0) GLES31.glUniform3i(l, x, y, z)
    }

    fun ivec4(name: String, x: Int, y: Int, z: Int, w: Int) {
        val l = loc(name); if (l >= 0) GLES31.glUniform4i(l, x, y, z, w)
    }

    fun vec2(name: String, x: Float, y: Float) {
        val l = loc(name); if (l >= 0) GLES31.glUniform2f(l, x, y)
    }

    fun vec3(name: String, x: Float, y: Float, z: Float) {
        val l = loc(name); if (l >= 0) GLES31.glUniform3f(l, x, y, z)
    }

    fun vec4(name: String, x: Float, y: Float, z: Float, w: Float) {
        val l = loc(name); if (l >= 0) GLES31.glUniform4f(l, x, y, z, w)
    }

    fun vec4(name: String, v: FloatArray) {
        require(v.size >= 4) { "vec4 uniform '$name' requires 4 floats, got ${v.size}" }
        val l = loc(name); if (l >= 0) GLES31.glUniform4f(l, v[0], v[1], v[2], v[3])
    }

    fun floatArray(name: String, values: FloatArray) {
        val l = loc(name); if (l >= 0) GLES31.glUniform1fv(l, values.size, values, 0)
    }

    fun vec4Array(name: String, values: FloatArray) {
        require(values.size % 4 == 0) { "vec4Array uniform '$name' length must be a multiple of 4" }
        val l = loc(name); if (l >= 0) GLES31.glUniform4fv(l, values.size / 4, values, 0)
    }

    fun intArray(name: String, values: IntArray) {
        val l = loc(name); if (l >= 0) GLES31.glUniform1iv(l, values.size, values, 0)
    }

    /** Uploads a column-major 3×3 matrix (9 floats). */
    fun mat3(name: String, values: FloatArray, transpose: Boolean = false) {
        require(values.size >= 9) { "mat3 uniform '$name' requires 9 floats, got ${values.size}" }
        val l = loc(name); if (l >= 0) GLES31.glUniformMatrix3fv(l, 1, transpose, values, 0)
    }

    /** Uploads a column-major 4×4 matrix (16 floats). */
    fun mat4(name: String, values: FloatArray, transpose: Boolean = false) {
        require(values.size >= 16) { "mat4 uniform '$name' requires 16 floats, got ${values.size}" }
        val l = loc(name); if (l >= 0) GLES31.glUniformMatrix4fv(l, 1, transpose, values, 0)
    }

    operator fun set(name: String, v: Int) = int(name, v)
    operator fun set(name: String, v: Float) = float(name, v)
    operator fun set(name: String, v: Boolean) = bool(name, v)
}

/**
 * Compiled OpenGL ES 3.1 compute program with cached workgroup dimensions and uniform locations.
 */
internal class CompiledProgram(
    val program: Int,
    val name: String,
    val localSizeX: Int,
    val localSizeY: Int,
    val localSizeZ: Int
) {
    private val locations = HashMap<String, Int>()

    fun uniformLocation(uniformName: String): Int =
        locations.getOrPut(uniformName) {
            val loc = GLES31.glGetUniformLocation(program, uniformName)
            if (loc >= 0 || uniformName.endsWith("[0]")) {
                loc
            } else {
                GLES31.glGetUniformLocation(program, "$uniformName[0]")
            }
        }
}

/**
 * Per-context GLSL compute and graphics program cache with line-numbered compile diagnostics.
 */
internal class ProgramCache(
    private val loadSource: (String) -> String
) {
    private val computePrograms = HashMap<String, CompiledProgram>()
    private val graphicsPrograms = HashMap<String, Int>()

    fun getCompute(name: String): CompiledProgram {
        computePrograms[name]?.let { return it }
        val source = loadSource(name)
        val compiled = compileComputeProgram(name, source)
        computePrograms[name] = compiled
        return compiled
    }

    fun getGraphics(name: String, vertexSource: String, fragmentSource: String): Int {
        graphicsPrograms[name]?.let { return it }
        val prog = compileGraphicsProgram(name, vertexSource, fragmentSource)
        graphicsPrograms[name] = prog
        return prog
    }

    fun invalidate(name: String) {
        computePrograms.remove(name)?.let { GLES31.glDeleteProgram(it.program) }
        graphicsPrograms.remove(name)?.let { GLES31.glDeleteProgram(it) }
    }

    fun clearOnGlThread() {
        for (p in computePrograms.values) {
            GLES31.glDeleteProgram(p.program)
        }
        computePrograms.clear()
        for (p in graphicsPrograms.values) {
            GLES31.glDeleteProgram(p)
        }
        graphicsPrograms.clear()
    }

    private fun compileShader(name: String, type: Int, source: String): Int {
        val shader = GLES31.glCreateShader(type)
        if (shader == 0) {
            throw GpuException("glCreateShader($type) returned 0 for '$name'")
        }
        GLES31.glShaderSource(shader, source)
        GLES31.glCompileShader(shader)
        val status = IntArray(1)
        GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, status, 0)
        if (status[0] == GLES31.GL_FALSE) {
            val log = GLES31.glGetShaderInfoLog(shader).trim()
            GLES31.glDeleteShader(shader)
            val annotated = GlChecks.annotateShaderSource(source, log)
            throw ShaderCompileException(name, log, annotated)
        }
        return shader
    }

    private fun compileComputeProgram(name: String, source: String): CompiledProgram {
        val shader = compileShader(name, GLES31.GL_COMPUTE_SHADER, source)
        val program = GLES31.glCreateProgram()
        if (program == 0) {
            GLES31.glDeleteShader(shader)
            throw GpuException("glCreateProgram returned 0 for '$name'")
        }
        GLES31.glAttachShader(program, shader)
        GLES31.glLinkProgram(program)
        GLES31.glDeleteShader(shader)

        val status = IntArray(1)
        GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, status, 0)
        if (status[0] == GLES31.GL_FALSE) {
            val log = GLES31.glGetProgramInfoLog(program).trim()
            GLES31.glDeleteProgram(program)
            val annotated = GlChecks.annotateShaderSource(source, log)
            throw ShaderCompileException(name, "Link error: $log", annotated)
        }

        val localSize = IntArray(3)
        GLES31.glGetProgramiv(program, GLES31.GL_COMPUTE_WORK_GROUP_SIZE, localSize, 0)
        GlChecks.checkGl("compileComputeProgram($name)")
        return CompiledProgram(
            program = program,
            name = name,
            localSizeX = localSize[0].coerceAtLeast(1),
            localSizeY = localSize[1].coerceAtLeast(1),
            localSizeZ = localSize[2].coerceAtLeast(1)
        )
    }

    private fun compileGraphicsProgram(name: String, vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader("$name.vert", GLES31.GL_VERTEX_SHADER, vertexSource)
        val fs = try {
            compileShader("$name.frag", GLES31.GL_FRAGMENT_SHADER, fragmentSource)
        } catch (t: Throwable) {
            GLES31.glDeleteShader(vs)
            throw t
        }
        val program = GLES31.glCreateProgram()
        if (program == 0) {
            GLES31.glDeleteShader(vs)
            GLES31.glDeleteShader(fs)
            throw GpuException("glCreateProgram returned 0 for '$name'")
        }
        GLES31.glAttachShader(program, vs)
        GLES31.glAttachShader(program, fs)
        GLES31.glLinkProgram(program)
        GLES31.glDeleteShader(vs)
        GLES31.glDeleteShader(fs)

        val status = IntArray(1)
        GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, status, 0)
        if (status[0] == GLES31.GL_FALSE) {
            val log = GLES31.glGetProgramInfoLog(program).trim()
            GLES31.glDeleteProgram(program)
            val combined = "// === VERTEX ===\n$vertexSource\n// === FRAGMENT ===\n$fragmentSource"
            throw ShaderCompileException(name, "Link error: $log", GlChecks.annotateShaderSource(combined, log))
        }
        GlChecks.checkGl("compileGraphicsProgram($name)")
        return program
    }
}
