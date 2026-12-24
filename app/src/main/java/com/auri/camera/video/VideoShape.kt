package com.auri.camera.video

import com.auri.camera.model.CaptureBody

/** Long side by short side of a film. Those squarer than 16:9 use more of the sensor's height where the lens is fast enough. */
enum class VideoShape(val label: String, val title: String, val ratio: Double) {
    WIDE("16:9", "16:9 · Widescreen", 16.0 / 9),
    SENSOR("4:3", "4:3 · Full Sensor", 4.0 / 3),
    SCOPE("2.39", "2.39:1 · Cinema", 2.39),
    XPAN("65:24", "65:24 · XPAN", 65.0 / 24),
    CLASSIC("3:2", "3:2 · Classic", 3.0 / 2),
    SQUARE("1:1", "1:1 · Square", 1.0),
    POST("4:5", "4:5 · Portrait Post", 5.0 / 4);

    val wantsSensor get() = ratio < 1.7
    /** The photo format whose viewfinder has the same outline, if any. */
    val body: CaptureBody? get() = when (this) {
        WIDE -> CaptureBody.RATIO_169
        SENSOR -> CaptureBody.PHOTO_43
        XPAN -> CaptureBody.XPAN
        CLASSIC -> CaptureBody.RATIO_32
        SQUARE -> CaptureBody.RATIO_11
        else -> null
    }
}

/** Long and short side in pixels. */
data class Pixels(val long: Int, val short: Int) {
    companion object {
        /**
         * The 4:3 picture for films about as wide as [s], out of [sizes] with the shortest time between two frames in ns (0 = not told).
         * One that reaches 30 a second comes before one nearer in width: a vivo X300 Pro gives 4096x3072 at 30, but 4032x3024 at 20.
         */
        fun whole(sizes: Map<Pixels, Long>, s: VideoSize): Pixels? = sizes.keys
            .filter { it.long in (if (s == VideoSize.UHD) 3200..4160 else 1440..2100) && kotlin.math.abs(it.long * 3.0 / it.short / 4 - 1) < 0.01 && it.long % 2 == 0 && it.short % 2 == 0 }
            .minWithOrNull(compareBy({ sizes.getValue(it) > 1.02e9 / 30 }, { kotlin.math.abs(it.long - s.long) }))
    }
}

/** The middle of the camera's picture that becomes the film, and the film's own size. */
data class VideoCut(val stream: Pixels, val part: Pixels, val film: Pixels) {
    val keepLong get() = part.long.toFloat() / stream.long
    val keepShort get() = part.short.toFloat() / stream.short

    companion object {
        /** A 4:3 picture as wide as 4K or 1080p has a third more pixels than many encoders take; then the whole view gets fewer. */
        private const val PIXELS_4K = 3840.0 * 2160
        private const val PIXELS_HD = 1920.0 * 1080

        /** The part keeps the camera's pixels one to one, unless [encodes] refuses films of that size. */
        fun of(stream: Pixels, shape: VideoShape, encodes: (Pixels) -> Boolean): VideoCut {
            val (l, s) = stream
            val wide = l.toDouble() / s
            fun part(step: Int) = if (shape.ratio >= wide) Pixels(down(l.toDouble(), step), near(l / shape.ratio, step).coerceAtMost(down(s.toDouble(), step)))
            else Pixels(near(s * shape.ratio, step).coerceAtMost(down(l.toDouble(), step)), down(s.toDouble(), step))
            val even = part(2)
            val pixels = even.long.toDouble() * even.short
            val k = kotlin.math.sqrt((if (pixels > 2 * PIXELS_HD) PIXELS_4K else PIXELS_HD) / pixels).coerceAtMost(1.0)
            val small = Pixels(down(even.long * k, 16), down(even.short * k, 16))
            return listOf(even to even, part(16).let { it to it }, even to small).firstOrNull { encodes(it.second) }?.let { VideoCut(stream, it.first, it.second) }
                ?: VideoCut(stream, even, even)
        }

        private fun down(x: Double, step: Int) = (x / step).toInt() * step
        private fun near(x: Double, step: Int) = kotlin.math.round(x / step).toInt() * step
    }
}
