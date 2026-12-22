package com.auri.camera.aperture

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Styles, f-stop optics, mask baking and the ruler (`ApertureModel.swift`). No Android types: tested on the JVM.

/** Half away from zero, as Swift's `rounded()`. */
internal fun roundAway(v: Double): Double = if (v < 0) -floor(-v + 0.5) else floor(v + 0.5)

data class ApertureSpec(
    val shape: Shape,
    /** 0 = straight blades, 1 = perfect circle (stopped-down value; wide open always tends to 1). */
    val roundness: Double = 0.0,
    /** Concave blade edges (Contax "ninja star"). */
    val pinch: Double = 0.0,
    /** Over-corrected spherical aberration: hollow centre, bright rim. */
    val soap: Double = 0.0,
    /** Intrinsic barrel clipping on top of the user's amount. */
    val catEye: Double = 0.0,
    /** Horizontal squeeze of the aperture (above 1 = tall ovals). */
    val squeeze: Double = 1.0,
    /** Number of visible sunstar rays (even blades N -> N, odd blades N -> 2N). */
    val rays: Int,
    val rayGain: Double
) {
    sealed interface Shape {
        data class Blades(val count: Int) : Shape
        data class Star(val points: Int, val inner: Double) : Shape
        data object Heart : Shape
        data object Astroid : Shape
    }

    val isBladed: Boolean get() = shape is Shape.Blades
}

val ApertureStyle.spec: ApertureSpec
    get() = when (this) {
        ApertureStyle.ROUND -> ApertureSpec(ApertureSpec.Shape.Blades(11), roundness = 0.92, rays = 22, rayGain = 0.25)
        ApertureStyle.HEX6 -> ApertureSpec(ApertureSpec.Shape.Blades(6), roundness = 0.15, rays = 6, rayGain = 1.0)
        ApertureStyle.HEPT7 -> ApertureSpec(ApertureSpec.Shape.Blades(7), roundness = 0.35, rays = 14, rayGain = 0.8)
        ApertureStyle.OCT8 -> ApertureSpec(ApertureSpec.Shape.Blades(8), roundness = 0.20, rays = 8, rayGain = 1.0)
        ApertureStyle.NONA9 -> ApertureSpec(ApertureSpec.Shape.Blades(9), roundness = 0.55, rays = 18, rayGain = 0.6)
        ApertureStyle.PENTA5 -> ApertureSpec(ApertureSpec.Shape.Blades(5), roundness = 0.0, rays = 10, rayGain = 0.8)
        ApertureStyle.STAR8 -> ApertureSpec(ApertureSpec.Shape.Star(8, 0.56), rays = 8, rayGain = 1.1)
        ApertureStyle.CROSS4 -> ApertureSpec(ApertureSpec.Shape.Star(4, 0.30), rays = 4, rayGain = 1.4)
        ApertureStyle.SNOW6 -> ApertureSpec(ApertureSpec.Shape.Star(6, 0.46), rays = 6, rayGain = 1.1)
        ApertureStyle.HEART -> ApertureSpec(ApertureSpec.Shape.Heart, rays = 4, rayGain = 0.4)
        ApertureStyle.SPARKLE -> ApertureSpec(ApertureSpec.Shape.Astroid, rays = 4, rayGain = 1.2)
        ApertureStyle.NINJA -> ApertureSpec(ApertureSpec.Shape.Blades(6), roundness = 0.0, pinch = 0.22, rays = 6, rayGain = 1.0)
        ApertureStyle.SOAP_BUBBLE -> ApertureSpec(ApertureSpec.Shape.Blades(15), roundness = 1.0, soap = 0.85, rays = 0, rayGain = 0.0)
        ApertureStyle.SWIRLY -> ApertureSpec(ApertureSpec.Shape.Blades(13), roundness = 1.0, catEye = 0.95, rays = 0, rayGain = 0.0)
        ApertureStyle.ANAMORPHIC -> ApertureSpec(ApertureSpec.Shape.Blades(11), roundness = 1.0, squeeze = 1.75, rays = 2, rayGain = 1.8)
    }

/** Values derived from the virtual aperture ring. */
data class ApertureOptics(
    /** Largest blur radius as a fraction of the photo's long edge. */
    val blurFraction: Double,
    val roundness: Double,
    val catEye: Double,
    val rayStrength: Double
) {
    companion object {
        private fun smooth(a: Double, b: Double, x: Double): Double {
            val t = ((x - a) / (b - a)).coerceIn(0.0, 1.0)
            return t * t * (3 - 2 * t)
        }

        /**
         * Size of the blur layer: half the photo, capped at 2048 px. The cap keeps foreground blur inside the reach of
         * `ap_dilate` and large photos inside the memory limit; sharp areas always come from the full-size original.
         */
        fun bokehBuffer(width: Int, height: Int): Pair<Int, Int> {
            val scale = min(0.5, 2048.0 / max(max(width, height), 1))
            return max(32, roundAway(width * scale).toInt()) to max(32, roundAway(height * scale).toInt())
        }

        fun resolve(p: ApertureParams): ApertureOptics {
            val spec = p.style.spec
            val n = p.fStop.coerceIn(1.2, 16.0)
            val l = log2(n)
            // Circle of confusion is proportional to 1/N; f/16 is the "everything sharp" end of the ring
            val blur = 0.027 * max(0.0, 1.4 / n - 1.4 / 16)
            // Blades hide behind the barrel wide open and emerge by about f/4
            val closed = if (p.creative) 1.0 else smooth(log2(1.4), log2(4.0), l)
            val round = spec.roundness + (1 - spec.roundness) * (1 - closed)
            val vign = 1 - smooth(log2(1.4), log2(8.0), l)
            val cat = min(1.2, p.catEye * vign + spec.catEye * (0.35 + 0.65 * vign))
            val physicalRays = smooth(log2(2.4), log2(16.0), l)
            val rays = (if (p.creative) max(0.55, physicalRays) else physicalRays) * p.starburst * spec.rayGain
            return ApertureOptics(blur, round, cat, rays)
        }
    }
}

/** Ruler scale: evenly spaced stops, continuous in between. */
object ApertureRulerScale {
    val maxPosition: Double = (ApertureParams.stops.size - 1).toDouble()

    /** Rounded to what the label shows, so equal labels always render equally. */
    fun fStop(position: Double): Double {
        val stops = ApertureParams.stops
        val p = position.coerceIn(0.0, maxPosition)
        val i = min(stops.size - 2, p.toInt())
        val f = stops[i] * (stops[i + 1] / stops[i]).pow(p - i)
        return if (f >= 9.95) roundAway(f) else roundAway(f * 10) / 10
    }

    fun position(fStop: Double): Double {
        val stops = ApertureParams.stops
        val f = fStop.coerceIn(stops.first(), stops.last())
        val i = min(stops.size - 2, max(0, stops.indexOfLast { it <= f }))
        return i + ln(f / stops[i]) / ln(stops[i + 1] / stops[i])
    }

    /** Clamped position for a raw scroll offset. Scrolling rounds to whole pixels, so "on a stop" needs a little slack. */
    fun scrolledPosition(raw: Double): Double {
        val p = raw.coerceIn(0.0, maxPosition)
        return if (abs(p - roundAway(p)) < 0.015) roundAway(p) else p
    }

    /** True when moving from [a] to [b] passes or lands on a stop; leaving one does not count. */
    fun crossesStop(a: Double, b: Double): Boolean = if (b > a) floor(b) > floor(a) else ceil(b) < ceil(a)

    /** Where the ruler comes to rest: on the stop when close to one, otherwise where it was left. */
    fun settled(position: Double): Double {
        val p = position.coerceIn(0.0, maxPosition)
        return if (abs(p - roundAway(p)) < 0.2) roundAway(p) else p
    }

    fun label(f: Double): String = String.format(Locale.US, if (f >= 10) "%.0f" else "%.1f", f)
}

object ApertureMask {
    const val SIZE = 128

    /** Transmission at ([x0], [y0]) in aperture space: unit disc, y down, 0..1. */
    fun transmission(x0: Double, y0: Double, spec: ApertureSpec, roundness: Double, rotation: Double): Double {
        val c = cos(-rotation)
        val s = sin(-rotation)
        val x = (c * x0 - s * y0) * spec.squeeze
        val y = s * x0 + c * y0
        val r = sqrt(x * x + y * y)
        if (r > 1) return 0.0
        return when (val shape = spec.shape) {
            is ApertureSpec.Shape.Blades -> {
                // theta measured from "up" so a polygon sits symmetrically in the frame
                val edge = bladeEdge(atan2(x, -y), 2 * PI / shape.count, roundness, spec.pinch)
                if (r > edge) return 0.0
                if (spec.soap <= 0) return 1.0
                val rim = ((r / edge - 0.62) / 0.26).coerceIn(0.0, 1.0)
                1 + (0.16 + 0.84 * rim * rim * (3 - 2 * rim) - 1) * spec.soap
            }
            is ApertureSpec.Shape.Star -> if (r <= starEdge(atan2(x, -y), shape.points, shape.inner)) 1.0 else 0.0
            ApertureSpec.Shape.Heart -> if (insideHeart(x, y)) 1.0 else 0.0
            ApertureSpec.Shape.Astroid -> if (abs(x).pow(0.62) + abs(y).pow(0.62) <= 1) 1.0 else 0.0
        }
    }

    private fun foldedAngle(theta: Double, sector: Double) = theta - sector * roundAway(theta / sector)

    private fun bladeEdge(theta: Double, sector: Double, roundness: Double, pinch: Double): Double {
        // Vertex at theta = 0, flat edge centred half a sector away
        val fromEdge = sector / 2 - abs(foldedAngle(theta, sector))
        val poly = cos(sector / 2) / max(0.001, cos(fromEdge))
        val straight = poly * (1 - pinch * (1 - fromEdge / (sector / 2)))
        return straight + (1 - straight) * roundness.coerceIn(0.0, 1.0)
    }

    private fun starEdge(theta: Double, points: Int, inner: Double): Double {
        // Straight line between a tip (angle 0, radius 1) and a valley (angle h, radius inner)
        val h = PI / points
        val a = abs(foldedAngle(theta, 2 * h))
        return inner * sin(h) / (inner * sin(h - a) + sin(a))
    }

    private fun insideHeart(x: Double, y: Double): Boolean {
        // (X^2 + Y^2 - 1)^3 - X^2 Y^3 < 0, scaled so the outline touches the unit disc
        val u = x * 1.40
        val v = -y * 1.26 + 0.14
        val k = u * u + v * v - 1
        return k * k * k - u * u * v * v * v < 0
    }

    /** Antialiased [size] x [size] mask of unsigned bytes, row 0 = top. */
    fun bake(spec: ApertureSpec, roundness: Double, rotation: Double, size: Int = SIZE): ByteArray {
        val step = 2.0 / size
        return ByteArray(size * size) {
            var acc = 0.0
            for (b in 0..2) for (a in 0..2) {
                val x = -1 + (it % size + (a + 0.5) / 3) * step
                val y = -1 + (it / size + (b + 0.5) / 3) * step
                acc += transmission(x, y, spec, roundness, rotation)
            }
            roundAway(acc / 9 * 255).toInt().toByte()
        }
    }

    /** Mean transmission over the enclosing unit disc. */
    fun meanOverDisc(mask: ByteArray): Double {
        val total = mask.sumOf { (it.toInt() and 255).toDouble() } / 255
        return max(0.02, total / (mask.size * PI / 4))
    }

    /**
     * Unit directions (y down) of every sunstar ray. Rays leave perpendicular to the blade edges;
     * each edge diffracts both ways, so even counts overlap into N rays and odd counts make 2N.
     */
    fun rayDirections(spec: ApertureSpec, rotation: Double): List<Pair<Double, Double>> {
        if (spec.rays <= 0) return emptyList()
        val step = 2 * PI / spec.rays
        val phase = when {
            spec.rays == 2 -> PI / 2 // anamorphic: horizontal flare
            spec.shape is ApertureSpec.Shape.Blades -> PI / spec.shape.count
            else -> 0.0
        }
        return List(spec.rays) {
            val t = phase + it * step + rotation
            sin(t) to -cos(t)
        }
    }
}
