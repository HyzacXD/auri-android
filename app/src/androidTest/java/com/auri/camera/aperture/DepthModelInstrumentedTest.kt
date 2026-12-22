package com.auri.camera.aperture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.GpuContext
import com.auri.camera.ml.InferenceEngines
import com.auri.camera.ml.ModelResolver
import com.auri.camera.ml.OrtInferenceEngine
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.RenderParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class DepthModelInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = ApertureDepthEstimator.INPUT_WIDTH
    private val h = ApertureDepthEstimator.INPUT_HEIGHT

    /** A road to the horizon with a box standing on it. */
    private fun road(): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h / 2f, Color.rgb(90, 140, 210), Color.rgb(200, 215, 230), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h / 2f, p)
        p.shader = LinearGradient(0f, h / 2f, 0f, h.toFloat(), Color.rgb(140, 140, 135), Color.rgb(70, 68, 66), Shader.TileMode.CLAMP)
        c.drawRect(0f, h / 2f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = Color.WHITE
        for (i in -6..6) c.drawLine(w / 2f, h / 2f, w / 2f + i * 140f, h.toFloat(), p)
        for (i in 1..8) c.drawLine(0f, h / 2f + h / 2f / i, w.toFloat(), h / 2f + h / 2f / i, p)
        p.color = Color.rgb(170, 60, 40)
        c.drawRect(200f, 190f, 300f, 350f, p)
        p.color = Color.rgb(110, 35, 25)
        c.drawRect(300f, 200f, 325f, 335f, p)
        return b
    }

    private fun pixels(b: Bitmap) = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }

    @Test
    fun shippedModelSeesDepth() {
        InferenceEngines.init(context)
        val model = OnnxDepthModel()
        var t = System.nanoTime()
        model.warmUp()
        val load = (System.nanoTime() - t) / 1e6
        t = System.nanoTime()
        val d = model.predict(pixels(road()), w, h)
        Log.i(TAG, "[TEST] load %.0f ms, estimate %.0f ms".format(load, (System.nanoTime() - t) / 1e6))
        assertEquals(w to h, d.width to d.height)
        assertTrue(d.values.all { it.isFinite() })
        val n = d.normalized()
        fun at(x: Double, y: Double) = n.quantile(.5, x - .02, y - .02, .04, .04)
        val near = at(.1, .95)
        val far = at(.1, .55)
        val sky = at(.1, .1)
        val box = at(.48, .7)
        val behind = at(.75, .58)
        assertTrue("near $near far $far sky $sky box $box behind $behind", near > far + .3f && far >= sky && box > behind + .1f)
        // The copy on disk is complete and nothing half-written is left
        val dir = File(context.noBackupFilesDir, "models")
        val names = dir.walk().filter { it.isFile }.map { it.name }.toList()
        assertTrue("$names", names.containsAll(listOf("model_fp16.onnx", "model_fp16.onnx_data")) && names.none { it.endsWith(".part") })
        InferenceEngines.shared.unload(InferenceEngines.MODEL_DEPTH_ANYTHING)
    }

    /** Runs only where the other model files (and photos to look at) were pushed by hand; none of them is shipped. */
    @Test
    fun comparedWithFullPrecision() {
        val dir = File("/data/local/tmp/auri-depth")
        assumeTrue(File(dir, "model.onnx").canRead())
        val engine = OrtInferenceEngine(object : ModelResolver {
            override fun isAvailable(modelName: String) = true
            override fun loadBytes(modelName: String): ByteArray? = null
            override fun modelFile(modelName: String) = File(dir, modelName)
        })
        val photos = dir.listFiles { f -> f.name.endsWith(".jpg") }.orEmpty().sorted()
            .map { pixels(Bitmap.createScaledBitmap(BitmapFactory.decodeFile(it.path), w, h, true)) }
        val inputs = listOf(pixels(road())) + photos
        fun all(name: String): List<ApertureDepthMap> {
            val m = OnnxDepthModel(name) { engine }
            m.warmUp()
            m.predict(inputs[0], w, h)
            val t = System.nanoTime()
            val out = inputs.map { m.predict(it, w, h) }
            Log.i(TAG, "[TEST] $name %.0f ms per estimate".format((System.nanoTime() - t) / 1e6 / inputs.size))
            engine.unload(name)
            return out
        }
        val exact = all("model.onnx")
        // The quantized file uses 8-bit MatMulNBits, which ONNX Runtime 1.20 refuses on the CPU
        for (name in listOf("model_fp16.onnx")) {
            val worst = all(name).zip(exact).maxOf { (a, b) ->
                a.values.indices.sumOf { abs(a.values[it] - b.values[it]).toDouble() } / b.values.sumOf { it.toDouble() }
            }
            Log.i(TAG, "[TEST] $name mean relative error %.3f %%".format(worst * 100))
            if (name == "model_fp16.onnx") assertTrue("$worst", worst < .02)
        }
        engine.close()
    }

    /** Renders pushed photos to look at. */
    @Test
    fun photosToLookAt() {
        val dir = File("/data/local/tmp/auri-depth")
        val photos = dir.listFiles { f -> f.name.endsWith(".jpg") }.orEmpty().sorted()
        assumeTrue(photos.isNotEmpty())
        val pipeline = ImagePipeline.getInstance(context)
        val out = File(context.getExternalFilesDir(null), "aperture").apply { mkdirs() }
        for (f in photos) {
            val src = BitmapFactory.decodeFile(f.path)
            for ((name, a) in listOf(
                "f12" to ApertureParams(enabled = true, fStop = 1.2),
                "star" to ApertureParams(enabled = true, fStop = 1.4, style = ApertureStyle.HEX6, creative = true, starburst = 1.0)
            )) {
                val t = System.nanoTime()
                val b = GpuContext.stills.run { pipeline.renderFull(this, src, RenderParams(aperture = a), ExifMetadata(iso = 1600, exposureTime = 1.0 / 30)) }
                Log.i(TAG, "[TEST] ${f.name} $name %.0f ms, ${ApertureEngine.shared.diagnostics}".format((System.nanoTime() - t) / 1e6))
                File(out, "${f.nameWithoutExtension}_$name.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
        }
    }

    private companion object {
        const val TAG = "AuriAperture"
    }
}
