package com.auri.camera.aperture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Rectangle in fractions of the picture, origin top-left. */
data class UnitRect(val x: Double, val y: Double, val width: Double, val height: Double)

/** Disparity map, neural or measured. [values] hold inverse depth: larger = nearer, row 0 = top. */
class ApertureDepthMap(val width: Int, val height: Int, val values: FloatArray) {
    init {
        require(width > 0 && height > 0 && values.size == width * height) { "${width}x$height with ${values.size} values" }
    }

    override fun equals(other: Any?) =
        this === other || other is ApertureDepthMap && width == other.width && height == other.height && values.contentEquals(other.values)

    override fun hashCode() = (31 * width + height) * 31 + values.contentHashCode()

    /** Robust far and near bounds (2nd and 98th percentile). */
    fun robustRange(): Pair<Float, Float> {
        val s = FloatArray(values.size / 7 + 1)
        var n = 0
        for (i in values.indices step 7) if (values[i].isFinite()) s[n++] = values[i]
        if (n <= 8) return 0f to 1f
        s.sort(0, n)
        return s[((n - 1) * 0.02f).toInt()] to s[((n - 1) * 0.98f).toInt()]
    }

    /**
     * 0 = far, 1 = near. Scenes with almost no relief (a flat wall) keep a small range, so they stay sharp
     * instead of having model noise stretched into fake depth.
     */
    fun normalized(): ApertureDepthMap {
        val (far, near) = robustRange()
        val span = max(near - far, 0.22f * max(near, 0.001f))
        return ApertureDepthMap(width, height, FloatArray(values.size) {
            val v = (values[it] - far) / span
            if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        })
    }

    /** Value at quantile [q] inside a normalized rectangle. */
    fun quantile(q: Double, x: Double, y: Double, w: Double, h: Double): Float {
        val x0 = (x * width).toInt().coerceIn(0, width - 1)
        val y0 = (y * height).toInt().coerceIn(0, height - 1)
        val x1 = ((x + w) * width).toInt().coerceIn(x0, width - 1)
        val y1 = ((y + h) * height).toInt().coerceIn(y0, height - 1)
        val s = ArrayList<Float>()
        for (j in y0..y1 step max(1, (y1 - y0) / 48)) {
            for (i in x0..x1 step max(1, (x1 - x0) / 48)) s.add(values[j * width + i])
        }
        s.sort()
        return s[((s.size - 1) * q.coerceIn(0.0, 1.0)).toInt()]
    }

    /** Disparity of the focal plane: tapped point, else largest face, else the nearer part of the centre. */
    fun focusDisparity(tap: Pair<Double, Double>?, face: UnitRect?): Float = when {
        tap != null -> quantile(0.5, tap.first - 0.02, tap.second - 0.02, 0.04, 0.04)
        face != null -> quantile(0.5, face.x + face.width * 0.25, face.y + face.height * 0.25, face.width * 0.5, face.height * 0.5)
        else -> quantile(0.70, 0.32, 0.34, 0.36, 0.36)
    }

    /** Upright photo to portrait-locked viewfinder. */
    fun rotatedToViewfinder(orientation: Int) = rotated(viewfinderTurns(orientation))

    fun rotated(quarterTurnsCW: Int): ApertureDepthMap {
        val turns = Math.floorMod(quarterTurnsCW, 4)
        if (turns == 0) return this
        val w = if (turns == 2) width else height
        val h = if (turns == 2) height else width
        val out = FloatArray(values.size)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + x] = when (turns) {
                1 -> values[(height - 1 - x) * width + y]
                3 -> values[x * width + width - 1 - y]
                else -> values[(height - 1 - y) * width + width - 1 - x]
            }
        }
        return ApertureDepthMap(w, h, out)
    }

    /** Same centred crop the photo gets: first the digital zoom (depth keeps the full field), then the photo's shape. */
    fun centerCropped(aspect: Double, zoom: Double = 1.0): ApertureDepthMap {
        val z = if (zoom.isFinite() && zoom > 1.01) zoom else 1.0
        val w = width / z
        val h = height / z
        val own = w / h
        val keepAspect = !(aspect > 0) || abs(own - aspect) / own <= 0.01
        if (z <= 1 && keepAspect) return this
        val cw = min(width, max(1, Math.round(if (keepAspect || own <= aspect) w else h * aspect).toInt()))
        val ch = min(height, max(1, Math.round(if (keepAspect || own > aspect) h else w / aspect).toInt()))
        val x0 = (width - cw) / 2
        val y0 = (height - ch) / 2
        val out = FloatArray(cw * ch)
        for (y in 0 until ch) values.copyInto(out, y * cw, (y0 + y) * width + x0, (y0 + y) * width + x0 + cw)
        return ApertureDepthMap(cw, ch, out)
    }

    companion object {
        /** Clockwise quarter turns from the upright photo to the portrait-locked viewfinder. */
        fun viewfinderTurns(orientation: Int): Int = intArrayOf(0, 1, 3, 2)[orientation.coerceIn(0, 3)]

        /** Clockwise quarter turns that make a photo with this EXIF orientation upright. */
        fun quarterTurns(exif: Int): Int = when (exif) {
            6, 5 -> 1
            3, 4 -> 2
            8, 7 -> 3
            else -> 0
        }

        /** One Camera2 `DEPTH16` image, in the sensor's own orientation: disparity in 1/m, NaN where nothing was measured. */
        fun fromDepth16(samples: java.nio.ShortBuffer, width: Int, height: Int, rowStrideSamples: Int): ApertureDepthMap? {
            if (width <= 8 || height <= 8 || rowStrideSamples < width) return null
            if (samples.limit() < (height - 1) * rowStrideSamples + width) return null
            return ApertureDepthMap(width, height, FloatArray(width * height) {
                val v = samples.get(it / width * rowStrideSamples + it % width).toInt() and 0xffff
                val mm = v and 0x1fff
                // 0 = certain, 1 = certainly wrong, 2..7 = 1/7 to 6/7
                val confidence = v ushr 13
                if (mm == 0 || confidence in 1..3) Float.NaN else 1000f / mm
            })
        }
    }
}
