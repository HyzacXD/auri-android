package com.auri.camera.camera

import android.graphics.Color
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import com.auri.camera.model.RenderParams
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/** A long exposure needs every frame of the camera, also those that arrive while an earlier one is still being added. */
@RunWith(AndroidJUnit4::class)
class LiveFramesInstrumentedTest {
    @Test
    fun noFrameIsLostWhenOneTakesLonger() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        GpuContext.init(context)
        val live = LiveView(context) { LiveLook(RenderParams(), 100f) }
        val seen = Collections.synchronizedList(ArrayList<Int>())
        try {
            val surface = live.open(Size(64, 48), 0)
            live.paused = true
            live.onFrame = { gpu, frame, _ ->
                val n = frame.use { Math.round(gpu.downloadFloats(it)[0] * 255 / 4) }
                seen += n
                Thread.sleep(if (seen.size % 8 == 0) 90 else 15)
            }
            for (n in 1..60) {
                post(surface, n)
                Thread.sleep(33)
            }
            Thread.sleep(600)
            Log.i("AuriLongExp", "[TEST] frames: ${seen.distinct().size} of 60 arrived, ${seen.size} calls, missing ${(1..60) - seen.toSet()}")
            assertEquals("each once and in order", (1..60).toList(), seen.toList())
        } finally {
            live.onFrame = null
            live.release()
        }
    }

    private fun post(surface: Surface, n: Int) {
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(Color.rgb(n * 4, n * 4, n * 4))
        surface.unlockCanvasAndPost(canvas)
    }
}
