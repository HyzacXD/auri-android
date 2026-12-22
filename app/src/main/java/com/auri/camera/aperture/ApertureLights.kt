package com.auri.camera.aperture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A bright pixel is not a light. White shirts, plates, signs and snow reach the same values, so each bright blob
 * is judged as a whole: small, compact, dark on every side, and glowing into its surroundings the way lamps do.
 */
data class ApertureLight(
    /** Fractions of the picture, origin top-left. */
    val x: Double,
    val y: Double,
    /** Fraction of the long edge. */
    val radius: Double,
    val strength: Double
)

class ApertureLightMap(
    val width: Int,
    val height: Int,
    /** 0..255 confidence per cell; zero everywhere except on accepted lights. */
    val mask: ByteArray = ByteArray(width * height),
    val lights: List<ApertureLight> = emptyList()
) {
    /** This map with every cell at least [keep] times its old value, so stars fade instead of popping. */
    fun fadedFrom(old: ApertureLightMap?, keep: Float = 0.7f): ApertureLightMap {
        if (old == null || old.mask.size != mask.size) return this
        return ApertureLightMap(width, height, ByteArray(mask.size) {
            max(mask[it].toInt() and 255, ((old.mask[it].toInt() and 255) * keep).toInt()).toByte()
        }, lights)
    }

    val isVisible: Boolean get() = mask.any { (it.toInt() and 255) > 3 }

    companion object {
        const val LONG_EDGE = 640
        private const val MAX_LIGHTS = 48

        private fun ramp(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3 - 2 * t)
        }

        /** Exposure value at ISO 100: about 15 full sun, 8 bright interior, below 5 night. */
        fun ev100(iso: Float, exposureSec: Double, aperture: Double = 1.8): Float {
            if (!(iso > 0) || !(exposureSec > 0)) return 0f
            return (log2(aperture * aperture / exposureSec) - log2(iso.toDouble() / 100)).toFloat()
        }

        /**
         * Share of hard luma steps between neighbouring cells in the ring around a small blob. A lamp's halo fades
         * smoothly (near 0) even with other lamps close by; lines of text measured 0.11 to 0.24.
         */
        private fun clutter(probe: FloatArray, w: Int, h: Int, cx: Float, cy: Float, r: Float): Float {
            val inner = max(r * 1.5f, r + 1.5f)
            val outer = max(r * 4.5f, r + 6)
            var steps = 0
            var pairs = 0
            for (y in max(0, (cy - outer).toInt())..min(h - 2, max(0, (cy + outer).toInt()))) {
                for (x in max(0, (cx - outer).toInt())..min(w - 2, max(0, (cx + outer).toInt()))) {
                    val dx = x - cx
                    val dy = y - cy
                    val d2 = dx * dx + dy * dy
                    if (d2 < inner * inner || d2 > outer * outer) continue
                    val c = probe[(y * w + x) * 4 + 3]
                    if (abs(probe[(y * w + x + 1) * 4 + 3] - c) >= 0.26f) steps++
                    if (abs(probe[((y + 1) * w + x) * 4 + 3] - c) >= 0.26f) steps++
                    pairs += 2
                }
            }
            return if (pairs > 0) steps.toFloat() / pairs else 0f
        }

        /**
         * [probe]: 4 floats per cell = gamma RGB of the cell's brightest sample, then the cell's mean luma.
         * [previousLights]: lights of the last viewfinder frame. Near one of them the entry bar is lower, so a lamp
         * that hovers around the threshold does not flicker; its position always comes from the current frame.
         */
        fun detect(
            probe: FloatArray, width: Int, height: Int, ev100: Float? = null, previousLights: List<ApertureLight> = emptyList()
        ): ApertureLightMap {
            val w = width
            val h = height
            if (w <= 32 || h <= 32 || probe.size < w * h * 4) return ApertureLightMap(w, h)
            val long = max(w, h).toFloat()

            // Scene key: lamps only dominate when the rest of the picture is not itself bright
            val hist = IntArray(64)
            var samples = 0
            for (i in 3 until w * h * 4 step 20) {
                hist[(probe[i] * 63).toInt().coerceIn(0, 63)]++
                samples++
            }
            var acc = 0
            var median = 1f
            for (b in hist.indices) {
                acc += hist[b]
                if (acc * 2 >= samples) {
                    median = b / 63f
                    break
                }
            }
            // In daylight a small white spot is a reflection or an object, whatever it looks like
            val darkScene = (1 - ramp(0.30f, 0.46f, median)) * (1 - ramp(8f, 10f, ev100 ?: 0f))
            if (darkScene <= 0.02f) return ApertureLightMap(w, h)

            fun hot(c: Int): Boolean {
                val r = probe[c * 4]
                val g = probe[c * 4 + 1]
                val b = probe[c * 4 + 2]
                return max(r, max(g, b)) > 0.955f && 0.2126f * r + 0.7152f * g + 0.0722f * b > 0.74f
            }

            class Found(val cells: IntArray, val light: ApertureLight)

            val seen = BooleanArray(w * h)
            val stack = IntArray(w * h)
            val found = ArrayList<Found>()
            val specks = ArrayList<Pair<Float, Float>>()
            val maxDiameter = 0.030f * long

            for (start in 0 until w * h) {
                if (seen[start] || !hot(start)) continue
                val cells = ArrayList<Int>()
                var x0 = w
                var x1 = 0
                var y0 = h
                var y1 = 0
                var top = 0
                stack[top++] = start
                seen[start] = true
                while (top > 0) {
                    val c = stack[--top]
                    cells.add(c)
                    val x = c % w
                    val y = c / w
                    x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
                    for (ny in max(0, y - 1)..min(h - 1, y + 1)) for (nx in max(0, x - 1)..min(w - 1, x + 1)) {
                        val n = ny * w + nx
                        if (!seen[n] && hot(n)) {
                            seen[n] = true
                            stack[top++] = n
                        }
                    }
                }
                if (cells.size <= 3) specks.add((x0 + x1) / 2f to (y0 + y1) / 2f)
                // Small and compact
                val bw = (x1 - x0 + 1).toFloat()
                val bh = (y1 - y0 + 1).toFloat()
                val size = max(bw, bh)
                if (size > maxDiameter) continue
                if (size / min(bw, bh) > 2f && size > 3) continue
                if (cells.size / (bw * bh) < 0.50f) continue

                // Dark on every side, with light spilling from the near ring to the far ring
                val cx = (x0 + x1) / 2f
                val cy = (y0 + y1) / 2f
                val r = size / 2
                fun ring(radius: Float): List<Float> = (0 until 24).mapNotNull { k ->
                    val a = k * PI.toFloat() / 12
                    val x = roundAway((cx + cos(a) * radius).toDouble()).toInt()
                    val y = roundAway((cy + sin(a) * radius).toDouble()).toInt()
                    if (x < 0 || y < 0 || x >= w || y >= h) null else probe[(y * w + x) * 4 + 3]
                }.sorted()
                val near = ring(r + 3)
                val far = ring(r * 1.6f + 0.014f * long)
                val outer = ring(r * 2 + 0.028f * long)
                if (near.size < 10 || far.size < 10 || outer.size < 10) continue
                val farHigh = far[far.size * 9 / 10]
                val nx = ((cx + 0.5f) / w).toDouble()
                val ny = ((cy + 0.5f) / h).toDouble()
                val known = previousLights.any { (it.x - nx) * (it.x - nx) + (it.y - ny) * (it.y - ny) < 0.06 * 0.06 }
                val contrast = if (known) 1 - ramp(0.42f, 0.64f, farHigh) else 1 - ramp(0.36f, 0.56f, farHigh)
                val glow = near[near.size / 2] - outer[outer.size / 2]
                val glowing = if (known) ramp(0.015f, 0.09f, glow) else ramp(0.03f, 0.12f, glow)
                val s = darkScene * contrast * glowing
                if (s <= (if (known) 0.04f else 0.08f)) continue
                // Letters and icons on a dark screen: tiny white marks with more hard-edged marks all around them
                if (size <= 6 && clutter(probe, w, h, cx, cy, r) > 0.08f) continue
                found.add(Found(cells.toIntArray(), ApertureLight(nx, ny, (r / long).toDouble(), s.toDouble())))
            }

            // Dense clouds of tiny specks are leaves, glitter or fabric, not lamps
            val reach = 0.05f * long
            found.removeAll { f ->
                val x = f.light.x.toFloat() * w
                val y = f.light.y.toFloat() * h
                f.cells.size <= 3 && specks.count { abs(it.first - x) < reach && abs(it.second - y) < reach } > 7
            }
            found.sortByDescending { it.light.strength * (it.light.radius + 0.002) }
            val kept = found.take(MAX_LIGHTS)
            val mask = ByteArray(w * h)
            for (f in kept) {
                val v = (f.light.strength * 255).coerceIn(0.0, 255.0).toInt()
                for (c in f.cells) {
                    val x = c % w
                    val y = c / w
                    // One cell of margin so bilinear sampling keeps the whole core
                    for (ny in max(0, y - 1)..min(h - 1, y + 1)) for (nx in max(0, x - 1)..min(w - 1, x + 1)) {
                        val n = ny * w + nx
                        mask[n] = max(mask[n].toInt() and 255, v).toByte()
                    }
                }
            }
            return ApertureLightMap(w, h, mask, kept.map { it.light })
        }
    }
}
