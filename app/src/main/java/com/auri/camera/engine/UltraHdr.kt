package com.auri.camera.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.Rect
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Ultra HDR: an ordinary JPEG with a gain map that tells HDR screens how much brighter each spot may shine.
 *
 * The map is worked out from the finished picture, never taken from the camera, so it fits every crop, rotation and look.
 * (On iOS the camera's own map showed up as a turned ghost over edited photos.) Shadows and midtones stay as they are; only
 * highlights shine, and less so the more of the picture they fill: a lamp glows, a white wall does not glare.
 */
object UltraHdr {
    /** Android can write and show such files since version 14. */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    internal const val CELL = 4
    private const val MAX_STOPS = 2.0f
    private const val MIN_STOPS = 0.3f

    /** Brightening in stops, one value per cell of the picture. */
    internal class Highlights(val width: Int, val height: Int, val stops: FloatArray, val maxStops: Float)

    /** [rows] fills a buffer with the ARGB pixels of the rows from y on. */
    internal fun highlights(width: Int, height: Int, rows: (buffer: IntArray, y: Int, count: Int) -> Unit): Highlights {
        val w = (width + CELL - 1) / CELL
        val h = (height + CELL - 1) / CELL
        val light = FloatArray(w * h)
        val buffer = IntArray(width * CELL)
        val sums = IntArray(w)
        val histogram = IntArray(256)
        for (cy in 0 until h) {
            val y = cy * CELL
            val count = min(CELL, height - y)
            rows(buffer, y, count)
            sums.fill(0)
            for (row in 0 until count) for (x in 0 until width) {
                val p = buffer[row * width + x]
                val r = p shr 16 and 255
                val g = p shr 8 and 255
                val b = p and 255
                // Halfway to the strongest channel, so that coloured lights count as lights too
                sums[x / CELL] += (54 * r + 183 * g + 19 * b shr 8) + max(r, max(g, b))
            }
            for (cx in 0 until w) {
                val v = sums[cx] / (2f * count * min(CELL, width - cx * CELL))
                light[cy * w + cx] = v / 255f
                histogram[v.roundToInt().coerceIn(0, 255)]++
            }
        }
        var white = 255
        var above = 0
        while (white > 0 && above + histogram[white] <= light.size / 500) above += histogram[white--]
        val top = white / 255f
        val bright = (max(0, white - 25)..255).sumOf { histogram[it] } / light.size.toFloat()
        val room = 1f - 0.65f * smooth(0.03f, 0.45f, bright)
        val stops = max(MIN_STOPS, MAX_STOPS * room * smooth(0.55f, 0.9f, top))
        val from = max(0.5f, top - 0.32f)
        val to = max(from + 0.1f, top)
        for (i in light.indices) light[i] = stops * smooth(from, to, light[i]).pow(1.5f)
        return Highlights(w, h, blur(light, w, h), stops)
    }

    private fun smooth(from: Float, to: Float, v: Float): Float {
        val t = ((v - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** 1-2-1 in both directions: hides the steps of the 8-bit picture. */
    private fun blur(a: FloatArray, w: Int, h: Int): FloatArray {
        val b = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            b[i] = (a[y * w + max(0, x - 1)] + 2 * a[i] + a[y * w + min(w - 1, x + 1)]) / 4
        }
        for (y in 0 until h) for (x in 0 until w) {
            a[y * w + x] = (b[max(0, y - 1) * w + x] + 2 * b[y * w + x] + b[min(h - 1, y + 1) * w + x]) / 4
        }
        return a
    }

    internal fun highlights(picture: Bitmap): Highlights = highlights(picture.width, picture.height) { buffer, y, count ->
        picture.getPixels(buffer, 0, picture.width, 0, y, picture.width, count)
    }

    /**
     * The map for a [width] x [height] picture that shows the photo of [lights] at [place]; a frame around it does not shine.
     * Sampled here and not drawn, because a canvas moves the map to whole cells, up to 2 pixels beside the lamps.
     */
    @RequiresApi(34)
    internal fun gainmap(lights: Highlights, width: Int, height: Int, place: Rect): Gainmap {
        val w = (width + CELL - 1) / CELL
        val h = (height + CELL - 1) / CELL
        // A gallery stretches the map over the whole picture
        val kx = width / w.toFloat()
        val ky = height / h.toFloat()
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val px = (x + 0.5f) * kx - place.left
            val py = (y + 0.5f) * ky - place.top
            val inside = px >= 0 && py >= 0 && px < place.width() && py < place.height()
            val v = if (inside) (lights.sample(px / CELL - 0.5f, py / CELL - 0.5f) / lights.maxStops * 255).roundToInt() else 0
            pixels[y * w + x] = Color.rgb(v, v, v)
        }
        val brightest = 2f.pow(lights.maxStops)
        return Gainmap(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)).apply {
            setRatioMin(1f, 1f, 1f)
            setRatioMax(brightest, brightest, brightest)
            setGamma(1f, 1f, 1f)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = brightest
        }
    }

    private fun Highlights.sample(x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, width - 1f)
        val cy = y.coerceIn(0f, height - 1f)
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = min(width - 1, x0 + 1)
        val y1 = min(height - 1, y0 + 1)
        val fx = cx - x0
        val fy = cy - y0
        val top = stops[y0 * width + x0] * (1 - fx) + stops[y0 * width + x1] * fx
        val bottom = stops[y1 * width + x0] * (1 - fx) + stops[y1 * width + x1] * fx
        return top * (1 - fy) + bottom * fy
    }
}
