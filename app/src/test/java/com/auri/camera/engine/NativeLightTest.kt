package com.auri.camera.engine

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Complete JVM port of `xpan-leica-ios/scripts/native_light/main.swift` covering all 8 scenes
 * and all 12 behavioural assertions on `NativeLightField` and `NativeLightField.applyPixelCpu`.
 */
class NativeLightTest {

    private class Pic(val w: Int, val h: Int, val rgb: ByteArray) {

        companion object {
            fun generate(w: Int, h: Int, f: (Double, Double) -> Triple<Double, Double, Double>): Pic {
                val rgb = ByteArray(w * h * 3)
                var dst = 0
                for (y in 0 until h) {
                    val ny = (y + 0.5) / h.toDouble()
                    for (x in 0 until w) {
                        val nx = (x + 0.5) / w.toDouble()
                        val (r, g, b) = f(nx, ny)
                        rgb[dst++] = linearToSrgbByte(r)
                        rgb[dst++] = linearToSrgbByte(g)
                        rgb[dst++] = linearToSrgbByte(b)
                    }
                }
                return Pic(w, h, rgb)
            }

            private fun linearToSrgbByte(v: Double): Byte {
                val g = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055
                return (g * 255.0).roundToInt().coerceIn(0, 255).toByte()
            }
        }

        /** Area average down to the grid, like the filtered downscale on the phone. */
        fun field(): NativeLightField {
            val (gw, gh) = NativeLightField.gridSize(w.toDouble(), h.toDouble())
            val out = ByteArray(gw * gh * 4)
            var dst = 0
            for (y in 0 until gh) {
                val y0 = y * h / gh
                val y1 = max(y0 + 1, (y + 1) * h / gh)
                for (x in 0 until gw) {
                    val x0 = x * w / gw
                    val x1 = max(x0 + 1, (x + 1) * w / gw)
                    val area = (x1 - x0) * (y1 - y0)
                    for (c in 0 until 3) {
                        var s = 0
                        for (j in y0 until y1) {
                            for (i in x0 until x1) {
                                s += rgb[(j * w + i) * 3 + c].toInt() and 0xFF
                            }
                        }
                        out[dst++] = (s / area).toByte()
                    }
                    out[dst++] = 255.toByte()
                }
            }
            return NativeLightField.fromRgba(out, gw, gh)!!
        }

        fun applyNativeLight(): Pic {
            val f = field()
            val out = ByteArray(w * h * 3)
            val tmp = FloatArray(3)
            var idx = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val r = (rgb[idx].toInt() and 0xFF) / 255.0f
                    val g = (rgb[idx + 1].toInt() and 0xFF) / 255.0f
                    val b = (rgb[idx + 2].toInt() and 0xFF) / 255.0f
                    NativeLightField.applyPixelCpu(r, g, b, x, y, w, h, f, tmp)
                    for (c in 0 until 3) {
                        assertTrue("out of range ${tmp[c]}", tmp[c] in -1e-4f..1.0005f)
                        out[idx + c] = (tmp[c] * 255.0f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    }
                    idx += 3
                }
            }
            return Pic(w, h, out)
        }

        fun lin(x: Double, y: Double, c: Int): Double {
            val px = (x * w).toInt().coerceIn(0, w - 1)
            val py = (y * h).toInt().coerceIn(0, h - 1)
            return NativeLightField.linear((rgb[(py * w + px) * 3 + c].toInt() and 0xFF) / 255.0f).toDouble()
        }

        fun luma(x: Double, y: Double): Double =
            0.2126 * lin(x, y, 0) + 0.7152 * lin(x, y, 1) + 0.0722 * lin(x, y, 2)

        fun mean(xLo: Double, xHi: Double, yLo: Double, yHi: Double): Double {
            var s = 0.0
            for (j in 0 until 20) {
                val yy = yLo + (yHi - yLo) * j / 20.0
                for (i in 0 until 20) {
                    val xx = xLo + (xHi - xLo) * i / 20.0
                    s += luma(xx, yy)
                }
            }
            return s / 400.0
        }
    }

    private fun grey(v: Double) = Triple(v, v, v)

    private fun hdr(x: Double, y: Double): Triple<Double, Double, Double> {
        if (x in 0.1..0.2 && y in 0.1..0.2) return Triple(0.75, 0.42, 0.30)
        if (x in 0.1..0.2 && y in 0.8..0.9) return Triple(0.16, 0.05, 0.03)
        val t = if ((x * 300.0).toInt() % 2 == 0) 1.08 else 0.92
        return if (y < 0.5) Triple(0.42 * t, 0.45 * t, 0.50 * t) else grey(0.11 * t)
    }

    @Test
    fun allNativeLightScriptScenesPass() {
        val scenes = mapOf(
            "hdr" to Pic.generate(1200, 900, ::hdr),
            "hdr_small" to Pic.generate(600, 450, ::hdr),
            "contrasty" to Pic.generate(600, 450) { _, y -> grey(if (y < 0.5) 0.80 else 0.008) },
            "grey" to Pic.generate(600, 450) { _, _ -> grey(0.18) },
            "snow" to Pic.generate(600, 450) { _, _ -> grey(0.80) },
            "night" to Pic.generate(600, 450) { x, y -> if (hypot(x - 0.5, y - 0.4) < 0.03) grey(1.0) else grey(0.012) },
            "ramp" to Pic.generate(1200, 300) { x, _ -> grey(x) },
            "ends" to Pic.generate(600, 450) { x, _ -> grey(if (x < 0.5) 0.0 else 1.0) }
        )
        val out = scenes.mapValues { (_, pic) -> pic.applyNativeLight() }

        val a = scenes["hdr"]!!
        val b = out["hdr"]!!

        fun range(p: Pic): Double = log2(p.mean(0.4, 0.9, 0.05, 0.3) / p.mean(0.4, 0.9, 0.7, 0.95))
        assertTrue(
            "squeezed light opens up: ${range(a)} -> ${range(b)}",
            range(b) > range(a) + 0.5 && range(b) < range(a) + 1.5
        )

        fun whole(p: Pic): Double = log2(sqrt(p.mean(0.3, 0.9, 0.05, 0.45) * p.mean(0.3, 0.9, 0.55, 0.95)))
        assertTrue(
            "overall exposure stays: ${whole(b) - whole(a)} EV",
            abs(whole(b) - whole(a)) < 0.25
        )

        // Edge: brightness right beside the border equals the brightness further away (no halo)
        var halo = 0.0
        for ((near, far) in listOf(0.485 to 0.35, 0.515 to 0.65)) {
            val n = b.mean(0.4, 0.9, near - 0.005, near + 0.005)
            val f = b.mean(0.4, 0.9, far - 0.005, far + 0.005)
            val n0 = a.mean(0.4, 0.9, near - 0.005, near + 0.005)
            val f0 = a.mean(0.4, 0.9, far - 0.005, far + 0.005)
            halo = max(halo, abs(log2(n / f) - log2(n0 / f0)))
        }
        assertTrue("no halo at edge: $halo stops", halo < 0.12)

        // Colour in light and shadow keeps hue and saturation
        for ((name, y) in listOf("light" to 0.15, "shadow" to 0.85)) {
            fun ratio(p: Pic, c: Int) = p.lin(0.15, y, c) / p.lin(0.15, y, 1)
            assertTrue(
                "colour in $name keeps R/G and B/G",
                abs(ratio(b, 0) / ratio(a, 0) - 1.0) < 0.06 && abs(ratio(b, 2) / ratio(a, 2) - 1.0) < 0.08
            )
        }

        // Fine texture is not exaggerated
        fun tex(p: Pic) = p.luma(0.5 + 0.5 / 300.0, 0.8) / p.luma(0.5 + 1.5 / 300.0, 0.8)
        assertTrue(
            "fine texture not exaggerated: ${log2(tex(b) / tex(a))}",
            abs(log2(tex(b) / tex(a))) < 0.08
        )

        // Viewfinder size and full size agree
        val s = out["hdr_small"]!!
        var diff = 0.0
        var y = 0.05
        while (y < 0.95) {
            if (abs(y - 0.5) > 0.02) {
                diff = max(diff, abs(log2(s.mean(0.4, 0.9, y, y + 0.02) / b.mean(0.4, 0.9, y, y + 0.02))))
            }
            y += 0.05
        }
        assertTrue("viewfinder size and full size agree: $diff stops", diff < 0.05)

        // Hard light is left mostly alone
        val c0 = scenes["contrasty"]!!
        val c1 = out["contrasty"]!!
        val grow = log2(c1.luma(0.5, 0.1) / c1.luma(0.5, 0.9)) - log2(c0.luma(0.5, 0.1) / c0.luma(0.5, 0.9))
        assertTrue("hard light left mostly alone: +$grow stops", grow >= 0.0 && grow < 1.0)

        // Plain grey wall stays grey
        assertTrue("grey stays grey", abs(log2(out["grey"]!!.luma(0.5, 0.5) / 0.18)) < 0.05)

        // Snow stays white
        assertTrue("snow stays white", abs(log2(out["snow"]!!.luma(0.5, 0.5) / 0.80)) < 0.1)

        // Night is not lifted, lamps still glow
        val n0 = scenes["night"]!!.luma(0.9, 0.9)
        val n1 = out["night"]!!.luma(0.9, 0.9)
        assertTrue(
            "night not lifted, lamps still glow",
            n1 <= n0 * 1.02 && n1 > n0 * 0.6 && out["night"]!!.luma(0.5, 0.4) > 0.97
        )

        // Gradient stays monotonic
        val r = out["ramp"]!!
        for (x in 1 until r.w) {
            val cur = r.rgb[(150 * r.w + x) * 3].toInt() and 0xFF
            val prev = r.rgb[(150 * r.w + x - 1) * 3].toInt() and 0xFF
            assertTrue("gradient stays monotonic at x=$x: $prev -> $cur", cur >= prev - 1)
        }

        // Black stays black, white stays white
        val ends = out["ends"]!!
        assertTrue("black stays black", ends.luma(0.2, 0.5) == 0.0)
        assertTrue("white stays white", ends.luma(0.8, 0.5) > 0.999)

        // Empty picture refused
        assertNull(NativeLightField.fromRgba(ByteArray(0), 0, 0))
    }
}
