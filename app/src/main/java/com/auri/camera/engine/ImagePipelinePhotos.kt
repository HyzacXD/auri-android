package com.auri.camera.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import androidx.exifinterface.media.ExifInterface
import com.auri.camera.model.ExifMetadata
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Decoding, EXIF reading and double exposure from `ImagePipeline.swift`. */
object ImagePipelinePhotos {

    fun extractExif(data: ByteArray): ExifMetadata = try {
        ExifMetadata.fromExifInterface(ExifInterface(data.inputStream()))
    } catch (_: IOException) {
        ExifMetadata()
    }

    /** Decodes upright in sRGB, never larger than [maxEdge] on the long side. `null` if [data] is not an image. */
    fun decodeUpright(data: ByteArray, maxEdge: Int = Int.MAX_VALUE): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val w = info.size.width
            val h = info.size.height
            if (max(w, h) > maxEdge) {
                val k = maxEdge.toDouble() / max(w, h)
                decoder.setTargetSize(
                    max(1, ImagePipeline.roundHalfUp(w * k)), max(1, ImagePipeline.roundHalfUp(h * k))
                )
            }
        }
    } catch (_: IOException) {
        null
    }

    /** Adds two upright exposures in gamma-2.2 light with gain 1.3; both fill a common canvas. */
    fun blendDoubleExposure(first: Bitmap, second: Bitmap): Bitmap {
        val w1 = first.width.toDouble()
        val h1 = first.height.toDouble()
        val w2 = second.width.toDouble()
        val h2 = second.height.toDouble()
        val scale = min(1.0, min(max(w2, h2) / max(w1, h1), min(w2, h2) / min(w1, h1)))
        val w = max(1, ImagePipeline.roundHalfUp(w1 * scale))
        val h = max(1, ImagePipeline.roundHalfUp(h1 * scale))
        val out = aspectFill(first, w, h)
        val other = aspectFill(second, w, h)
        val rowA = IntArray(w)
        val rowB = IntArray(w)
        for (y in 0 until h) {
            out.getPixels(rowA, 0, w, 0, y, w, 1)
            other.getPixels(rowB, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val a = rowA[x]
                val b = rowB[x]
                rowA[x] = OPAQUE or
                    (blended(a shr 16 and 255, b shr 16 and 255) shl 16) or
                    (blended(a shr 8 and 255, b shr 8 and 255) shl 8) or
                    blended(a and 255, b and 255)
            }
            out.setPixels(rowA, 0, w, 0, y, w, 1)
        }
        other.recycle()
        return out
    }

    private fun aspectFill(src: Bitmap, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val k = max(w.toFloat() / src.width, h.toFloat() / src.height)
        val dw = src.width * k
        val dh = src.height * k
        val x = (w - dw) * 0.5f
        val y = (h - dh) * 0.5f
        Canvas(out).drawBitmap(src, null, RectF(x, y, x + dw, y + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private const val OPAQUE = 0xFF shl 24

    /** Result for every pair of 8-bit values, because a power per pixel is far slower. */
    private val blendTable: ByteArray by lazy {
        val linear = FloatArray(256) { (it / 255f).pow(2.2f) }
        ByteArray(256 * 256) { i ->
            val lin = (linear[i shr 8] + linear[i and 255]) * 0.5f * 1.3f
            (lin.coerceIn(0f, 1f).pow(1f / 2.2f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
    }

    internal fun blended(a: Int, b: Int): Int = blendTable[(a shl 8) or b].toInt() and 255
}
