package com.auri.camera.ui.intro

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Draws the [LensFrame]s it is shown. */
internal class LensView(context: Context) : GLSurfaceView(context) {
    private val renderer = LensRenderer(Typeface.Builder(context.assets, FONT).setFontVariationSettings("'wght' 300").build(),
        Typeface.Builder(context.assets, FONT).setFontVariationSettings("'wght' 500").build(),
        Typeface.Builder(context.assets, NAME_FONT).setFontVariationSettings("'wght' 700").build())

    /** Counts drawn pictures. */
    val drawn get() = renderer.drawn

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun show(frame: LensFrame) {
        renderer.frame = frame
        requestRender()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Finer than this nobody sees, but every phone has to compute it
        val k = min(1f, MAX_WIDTH.toFloat() / max(1, min(w, h)))
        if (k < 1) holder.setFixedSize((w * k).toInt(), (h * k).toInt())
    }

    companion object {
        const val FONT = "fonts/outfit.ttf"
        const val NAME_FONT = "fonts/comfortaa.ttf"
        private const val MAX_WIDTH = 1080
    }
}

private class LensRenderer(private val light: Typeface, private val medium: Typeface, private val round: Typeface) : GLSurfaceView.Renderer {
    @Volatile
    var frame = LensFrame(0f, 0f, -1f, 0f, 0f)
    @Volatile
    var drawn = 0L
        private set

    private class Program(vertex: String, fragment: String) {
        val id = glCreateProgram()
        private val places = HashMap<String, Int>()

        init {
            for ((type, source) in listOf(GL_VERTEX_SHADER to vertex, GL_FRAGMENT_SHADER to fragment)) {
                val s = glCreateShader(type)
                glShaderSource(s, source)
                glCompileShader(s)
                val ok = IntArray(1)
                glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) Log.e(TAG, "shader: ${glGetShaderInfoLog(s)}")
                glAttachShader(id, s)
                glDeleteShader(s)
            }
            glLinkProgram(id)
        }

        fun set(name: String, x: Float) = glUniform1f(at(name), x)
        fun set(name: String, x: Float, y: Float) = glUniform2f(at(name), x, y)
        private fun at(name: String) = places.getOrPut(name) { glGetUniformLocation(id, name) }
    }

    private lateinit var lamps: Program
    private lateinit var sky: Program
    private lateinit var lens: Program
    private lateinit var word: Program
    private var quad = 0
    private var lampArray = 0
    private var lampCount = 0
    private var numbers = 0
    private var name = 0
    private var width = 1
    private var height = 1

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        lamps = Program(LensShaders.LIGHT_VERTEX, LensShaders.LIGHT_FRAGMENT)
        sky = Program(LensShaders.QUAD_VERTEX, LensShaders.SKY_FRAGMENT)
        lens = Program(LensShaders.QUAD_VERTEX, LensShaders.LENS_FRAGMENT)
        word = Program(LensShaders.WORD_VERTEX, LensShaders.WORD_FRAGMENT)
        val arrays = IntArray(2)
        glGenVertexArrays(2, arrays, 0)
        quad = arrays[0]
        lampArray = arrays[1]
        val corners = buffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        for (a in arrays) {
            glBindVertexArray(a)
            glBindBuffer(GL_ARRAY_BUFFER, corners)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
        }
        val data = lampData()
        lampCount = data.size / 8
        glBindBuffer(GL_ARRAY_BUFFER, buffer(data))
        for (i in 1..2) {
            glEnableVertexAttribArray(i)
            glVertexAttribPointer(i, 4, GL_FLOAT, false, 32, (i - 1) * 16)
            glVertexAttribDivisor(i, 1)
        }
        glBindVertexArray(0)
        numbers = texture(engraving())
        name = texture(nameWithGlow())
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
    }

    override fun onDrawFrame(gl: GL10?) {
        val f = frame
        val w = width.toFloat()
        val h = height.toFloat()
        val go = max(f.open, 0f)
        val opening = 1.2f / LensScene.fStop(f.turn)
        val zoom = 1 + smoothstep(0f, 1.25f, go).pow(2.2f) * 7
        val focus = smoothstep(1.15f, 3f, go)
        val out = smoothstep(4.4f, LensScene.END, go)
        val letters = smoothstep(2.75f, LensScene.NAME, go) * (1 - smoothstep(4.35f, 4.8f, go))
        val dawn = smoothstep(0.15f, 1.7f, f.time)

        glViewport(0, 0, width, height)
        glDisable(GL_BLEND)
        glBindVertexArray(quad)
        glUseProgram(sky.id)
        sky.set("uRes", w, h)
        sky.set("uAper", opening * (1 - 0.6f * focus))
        sky.set("uFade", (1 - out) * dawn)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)

        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE)
        glUseProgram(lamps.id)
        lamps.set("uRes", w, h)
        lamps.set("uAper", max(opening, 0.02f) * (1 + 0.35f * smoothstep(0f, 1.2f, go)) + out * 0.9f)
        lamps.set("uFocus", focus * (1 - out))
        lamps.set("uTime", f.time)
        lamps.set("uWord", letters)
        lamps.set("uFade", (1 - out) * (0.35f + 0.65f * opening) * dawn)
        lamps.set("uTilt", -f.lightX, -f.lightY * 0.6f)
        glBindVertexArray(lampArray)
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, lampCount)

        glBindVertexArray(quad)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        glActiveTexture(GL_TEXTURE0)
        if (zoom < 7.9f) {
            glUseProgram(lens.id)
            glBindTexture(GL_TEXTURE_2D, numbers)
            lens.set("uRes", w, h)
            lens.set("uLight", f.lightX, f.lightY)
            lens.set("uA", 0.012f + 0.64f * opening + 0.3f * smoothstep(0f, 0.5f, go))
            lens.set("uRot", f.turn)
            lens.set("uZoom", 0.94f * zoom)
            lens.set("uGlow", 0.25f + opening)
            lens.set("uFade", dawn)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        if (letters > 0) {
            glUseProgram(word.id)
            glBindTexture(GL_TEXTURE_2D, name)
            word.set("uRes", w, h)
            word.set("uWord", letters)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        glBindVertexArray(0)
        drawn++
    }

    private fun buffer(data: FloatArray): Int {
        val id = IntArray(1)
        glGenBuffers(1, id, 0)
        glBindBuffer(GL_ARRAY_BUFFER, id[0])
        val bytes = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(data)
        glBufferData(GL_ARRAY_BUFFER, data.size * 4, bytes, GL_STATIC_DRAW)
        return id[0]
    }

    private fun texture(b: Bitmap): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(GL_TEXTURE_2D, id[0])
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, b, 0)
        b.recycle()
        glGenerateMipmap(GL_TEXTURE_2D)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        return id[0]
    }

    private fun paint(face: Typeface, size: Float, ink: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = face
        textSize = size
        color = ink
        textAlign = Paint.Align.CENTER
    }

    /** Centred by what is seen of it. */
    private fun Canvas.word(text: String, x: Float, y: Float, p: Paint) {
        val box = Rect().also { p.getTextBounds(text, 0, text.length, it) }
        drawText(text, x, y - box.exactCenterY(), p)
    }

    /** For the name: a little heavier than the font's boldest. */
    private fun namePaint(ink: Int) = paint(round, 270f, ink).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 16f
        strokeJoin = Paint.Join.ROUND
    }

    private fun nameWithGlow(): Bitmap {
        val b = Bitmap.createBitmap(W * 3 / 2, H * 3 / 2, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            scale(1.5f, 1.5f)
            word(NAME, W / 2f, H / 2f, namePaint(0xFFFFF1E2.toInt()).apply { setShadowLayer(26f, 0f, 0f, 0x90FF8A4A.toInt()) })
        }
        return b
    }

    /** Eight numbers each: place, chance, whether it belongs to the name; colour, chance. */
    private fun lampData(): FloatArray {
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        Canvas(b).word(NAME, W / 2f, H / 2f, namePaint(-1))
        val ink = IntArray(W * H).also { b.getPixels(it, 0, W, 0, 0, W, H) }
        b.recycle()
        val rnd = Random(7)
        val points = ArrayList<IntArray>()
        for (n in 0 until 26_000) {
            if (points.size == 330) break
            val x = rnd.nextInt(W)
            val y = rnd.nextInt(H)
            if (ink[y * W + x] ushr 24 < 200) continue
            if (points.all { (it[0] - x) * (it[0] - x) + (it[1] - y) * (it[1] - y) > 115 }) points += intArrayOf(x, y)
        }
        val out = ArrayList<Float>()
        fun add(x: Float, y: Float, own: Float, c: FloatArray) = out.addAll(listOf(x, y, rnd.nextFloat(), own, c[0], c[1], c[2], rnd.nextFloat()))
        for ((x, y) in points) add((x - W / 2f) / 480, -(y - H / 2f) / 480, 1f, COLORS[if (rnd.nextFloat() < 0.82f) rnd.nextInt(4) else 4 + rnd.nextInt(2)])
        repeat(90) {
            val y = if (rnd.nextFloat() < 0.34f) 0.35f + rnd.nextFloat() * 1.5f else -0.28f - rnd.nextFloat().pow(1.1f) * 1.7f
            add((rnd.nextFloat() * 2 - 1) * 1.15f, y, 0f, COLORS[rnd.nextInt(6)])
        }
        return out.toFloatArray()
    }

    /** The ring's scale, once around. */
    private fun engraving(): Bitmap {
        val b = Bitmap.createBitmap(4096, 170, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val step = LensScene.STEP / (2 * PI.toFloat()) * 4096
        val white = paint(medium, 82f, 0xFFEFE9DF.toInt())
        fun narrow(text: String, x: Float, p: Paint) {
            c.save()
            c.translate(x, 72f)
            c.scale(0.6f, 1f)
            c.word(text, 0f, 0f, p)
            c.restore()
        }
        LensScene.STOPS.forEachIndexed { i, f ->
            val x = 2048 + i * step
            val last = i == LensScene.STOPS.lastIndex
            narrow(if (f % 1 == 0f) "${f.toInt()}" else "$f", x, if (last) paint(medium, 82f, 0xFFFF8A3C.toInt()) else white)
            c.drawRect(x - 3, 132f, x + 3, 162f, white)
            if (!last) c.drawRect(x + step / 2 - 2, 142f, x + step / 2 + 2, 162f, Paint(white).apply { alpha = 140 })
        }
        narrow("AURI", 4096 * 0.96f, paint(light, 58f, 0x90EFE9DF.toInt()))
        return b
    }

    private companion object {
        const val TAG = "AuriIntro"
        const val NAME = "auri"
        const val W = 900
        const val H = 360
        val COLORS = arrayOf(
            floatArrayOf(1f, 0.56f, 0.22f), floatArrayOf(1f, 0.74f, 0.42f), floatArrayOf(1f, 0.36f, 0.16f), floatArrayOf(1f, 0.88f, 0.70f),
            floatArrayOf(0.55f, 0.72f, 1f), floatArrayOf(1f, 0.25f, 0.20f)
        )
    }
}
