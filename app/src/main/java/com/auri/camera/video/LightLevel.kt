package com.auri.camera.video

import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * How bright the camera's log or HLG picture is meant. Makers place middle grey differently in it, so the same scene is
 * compared with the usual picture from just before the switch, and the difference is taken out.
 */
internal object LightLevel {
    private const val WIDTH = 48
    private const val HEIGHT = 64
    private const val ACROSS = 6
    private const val DOWN = 8
    private const val ASPECT = 9.0 / 16
    /** Outside of these the usual picture is bent too far by its tone curve to compare. */
    private val MIDDLE = 0.03..0.5
    private const val LEAST_CELLS = 10
    /** In stops: with more the two do not show the same. */
    private const val MOST_SPREAD = 0.5
    /** A vivo X300 Pro needs 0.23: the limits only keep out nonsense. */
    private val SENSIBLE = 0.05..8.0
    /** In stops: two measurements one after the other that are closer mean that the exposure has settled. */
    private const val SAME = 0.15

    /** Whether [a] and [b], both from [factor], say the same. */
    fun agree(a: Double, b: Double) = abs(ln(a / b) / ln(2.0)) < SAME

    /** What the light of a camera and source has to be multiplied with, as measured on this phone. */
    class Known(context: android.content.Context) {
        private val prefs = context.getSharedPreferences("video_light", android.content.Context.MODE_PRIVATE)

        fun has(camera: String, source: LightSource) = prefs.contains("${camera}_$source")

        /** Another camera of the same phone is a better guess than none. */
        fun get(camera: String, source: LightSource): Float = prefs.getFloat("${camera}_$source", 0f).takeIf { it > 0 }
            ?: prefs.all.entries.filter { it.key.endsWith("_$source") }.mapNotNull { it.value as? Float }.sorted().let { it.getOrNull(it.size / 2) } ?: 1f

        fun put(camera: String, source: LightSource, factor: Float) = prefs.edit().putFloat("${camera}_$source", factor).apply()
    }

    fun small(gpu: Gpu, image: GpuImage): GpuImage = VideoRenderer.small(gpu, image, WIDTH, HEIGHT, 8)

    /** Mean light of a few parts of the middle 9:16 of a frame. [pixels]: a downloaded [small]; [aspect]: width by height of the frame. */
    fun cells(pixels: FloatArray, aspect: Double, light: (Double) -> Double): DoubleArray {
        val w = (WIDTH * (ASPECT / aspect).coerceAtMost(1.0)).coerceAtLeast(ACROSS.toDouble())
        val h = (HEIGHT * (aspect / ASPECT).coerceAtMost(1.0)).coerceAtLeast(DOWN.toDouble())
        val sum = DoubleArray(ACROSS * DOWN)
        val count = IntArray(ACROSS * DOWN)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val u = (x + 0.5 - (WIDTH - w) / 2) / w
            val v = (y + 0.5 - (HEIGHT - h) / 2) / h
            if (u < 0 || u >= 1 || v < 0 || v >= 1) continue
            val i = (y * WIDTH + x) * 4
            val c = (v * DOWN).toInt() * ACROSS + (u * ACROSS).toInt()
            sum[c] += 0.2126 * light(pixels[i].toDouble()) + 0.7152 * light(pixels[i + 1].toDouble()) + 0.0722 * light(pixels[i + 2].toDouble())
            count[c]++
        }
        return DoubleArray(sum.size) { sum[it] / count[it].coerceAtLeast(1) }
    }

    /** What [other] has to be multiplied with to be as bright as [usual]; `null` when they do not show the same scene. */
    fun factor(usual: DoubleArray, other: DoubleArray): Double? {
        val stops = usual.indices.filter { usual[it] in MIDDLE && other[it] > 1e-4 }.map { ln(usual[it] / other[it]) / ln(2.0) }.sorted()
        if (stops.size < LEAST_CELLS) return null
        val middle = stops[stops.size / 2]
        val spread = stops.map { abs(it - middle) }.sorted()[stops.size / 2]
        return if (spread > MOST_SPREAD) null else 2.0.pow(middle).takeIf { it in SENSIBLE }
    }

    /** Scene light of one signal value. */
    fun decode(source: LightSource?, y: Double): Double = when (source) {
        LightSource.HLG -> VideoCurve.HLG.decode(y)
        LightSource.CARRIER -> Carrier.decode(y)
        LightSource.APPROXIMATE, null -> VideoCurve.STANDARD.decode(y)
    }
}
