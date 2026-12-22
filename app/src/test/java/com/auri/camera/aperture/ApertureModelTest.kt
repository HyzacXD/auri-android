package com.auri.camera.aperture

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ShortBuffer
import java.util.SplittableRandom
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/** Every check of `scripts/aperture/main.swift`. */
class ApertureModelTest {
    private fun rays(s: ApertureStyle) = ApertureMask.rayDirections(s.spec, 0.0).size

    @Test
    fun rayCounts() {
        assertEquals(listOf(6, 8), listOf(ApertureStyle.HEX6, ApertureStyle.OCT8).map(::rays))
        assertEquals(listOf(10, 14, 18), listOf(ApertureStyle.PENTA5, ApertureStyle.HEPT7, ApertureStyle.NONA9).map(::rays))
        assertEquals(listOf(8, 4, 6), listOf(ApertureStyle.STAR8, ApertureStyle.CROSS4, ApertureStyle.SNOW6).map(::rays))
        for (s in ApertureStyle.entries.filter { it.spec.rays > 0 }) {
            val d = ApertureMask.rayDirections(s.spec, 0.3)
            assertTrue("$s balanced", abs(d.sumOf { it.first }) < 1e-9 && abs(d.sumOf { it.second }) < 1e-9)
        }
        val hex = ApertureStyle.HEX6.spec
        val ray = ApertureMask.rayDirections(hex, 0.0)[0]
        assertEquals(0.0, ApertureMask.transmission(ray.first * 0.9, ray.second * 0.9, hex, 0.0, 0.0), 0.0)
        assertEquals(1.0, ApertureMask.transmission(0.0, -0.9, hex, 0.0, 0.0), 0.0)
    }

    @Test
    fun optics() {
        val blur = ApertureParams.stops.map { ApertureOptics.resolve(ApertureParams(fStop = it)).blurFraction }
        assertTrue(blur.zipWithNext().all { it.second < it.first } && blur.last() == 0.0)
        val hex = ApertureParams(style = ApertureStyle.HEX6)
        ApertureOptics.resolve(hex.copy(fStop = 1.4)).let { assertTrue(it.roundness == 1.0 && it.rayStrength == 0.0) }
        ApertureOptics.resolve(hex.copy(fStop = 16.0)).let { assertTrue(it.roundness < 0.2 && it.rayStrength > 0.4) }
        ApertureOptics.resolve(hex.copy(fStop = 1.4, creative = true)).let { assertTrue(it.roundness < 0.2 && it.rayStrength > 0.2) }
    }

    @Test
    fun masks() {
        for (s in ApertureStyle.entries) {
            val mean = ApertureMask.meanOverDisc(ApertureMask.bake(s.spec, s.spec.roundness, 0.0))
            assertTrue("$s transmits $mean", mean > 0.15 && mean <= 1.01)
        }
        val n = ApertureMask.SIZE
        val heart = ApertureMask.bake(ApertureStyle.HEART.spec, 0.0, 0.0)
        for (j in 0 until n) for (i in 0 until n) assertEquals(heart[j * n + i], heart[j * n + n - 1 - i])
        fun row(j: Int) = (0 until n).sumOf { heart[j * n + it].toInt() and 255 }
        assertTrue(row(n / 4) > row(n * 7 / 8) * 3)
    }

    @Test
    fun tapAndDepthRotateTogether() {
        val up = ApertureDepthMap(4, 3, FloatArray(12) { it.toFloat() })
        for (o in 0..3) {
            val vf = up.rotatedToViewfinder(o)
            for (y in 0 until vf.height) for (x in 0 until vf.width) {
                val f = ApertureParams(orientation = o, focusX = (x + 0.5) / vf.width, focusY = (y + 0.5) / vf.height).uprightFocus!!
                assertEquals(up.values[(f.second * 3).toInt() * 4 + (f.first * 4).toInt()], vf.values[y * vf.width + x])
            }
            assertEquals(up, vf.rotated(-ApertureDepthMap.viewfinderTurns(o)))
        }
    }

    @Test
    fun ruler() {
        val rs = ApertureRulerScale
        ApertureParams.stops.forEachIndexed { i, f ->
            assertEquals(f, rs.fStop(i.toDouble()), 0.0)
            assertEquals(i.toDouble(), rs.position(f), 1e-9)
        }
        val sweep = (0..900).map { rs.fStop(it / 100.0) }
        assertTrue(sweep.zipWithNext().all { it.first <= it.second } && sweep.all { rs.fStop(rs.position(it)) == it })
        assertTrue(rs.fStop(-3.0) == 1.2 && rs.fStop(99.0) == 16.0)
        assertTrue(rs.crossesStop(2.9, 3.0) && rs.crossesStop(3.1, 3.0) && rs.crossesStop(2.9, 3.2) && rs.crossesStop(3.2, 2.9))
        assertTrue(!rs.crossesStop(3.0, 3.1) && !rs.crossesStop(3.0, 2.9) && !rs.crossesStop(3.2, 3.6) && !rs.crossesStop(3.0, 3.0))
        val rounded = rs.scrolledPosition(3 - 0.33 / 58)
        assertTrue(rs.crossesStop(2.9, rounded) && !rs.crossesStop(rounded, 3.1))
        assertTrue(rs.settled(3.15) == 3.0 && rs.settled(2.85) == 3.0 && rs.settled(3.5) == 3.5 && rs.settled(12.0) == 9.0)
        assertEquals("2.8 16", "${rs.label(2.8)} ${rs.label(16.0)}")
    }

    // --- lights

    private fun probe(
        bg: Float, ev: Float? = null, previous: List<ApertureLight> = emptyList(), paint: (Int, Int) -> FloatArray?
    ): ApertureLightMap {
        val v = FloatArray(640 * 480 * 4)
        val back = floatArrayOf(bg, bg, bg)
        for (y in 0 until 480) for (x in 0 until 640) {
            val c = paint(x, y) ?: back
            val i = (y * 640 + x) * 4
            c.copyInto(v, i)
            v[i + 3] = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        }
        return ApertureLightMap.detect(v, 640, 480, ev, previous)
    }

    private fun grey(g: Float) = floatArrayOf(g, g, g)
    private fun dist(x: Int, y: Int, cx: Int, cy: Int) = sqrt(((x - cx) * (x - cx) + (y - cy) * (y - cy)).toFloat())
    private fun lamp(x: Int, y: Int): FloatArray = dist(x, y, 300, 200).let { grey(if (it < 4) 1f else 0.08f + 0.55f * exp(-(it - 4) / 5)) }
    private fun box(x0: Int, x1: Int, y0: Int, y1: Int, c: FloatArray) = { x: Int, y: Int -> if (x in x0 until x1 && y in y0 until y1) c else null }

    @Test
    fun lampsAreLightsAndBrightThingsAreNot() {
        val one = probe(0.08f, paint = ::lamp).lights
        assertTrue(one.size == 1 && abs(one[0].x - 300.5 / 640) < 0.004)
        assertTrue("daylight", probe(0.08f, ev = 13f, paint = ::lamp).lights.isEmpty())
        assertTrue("sheet", probe(0.1f, paint = box(200, 400, 100, 300, grey(1f))).lights.isEmpty())
        assertTrue("edge", probe(0.1f, paint = box(200, 206, 100, 300, grey(1f))).lights.isEmpty())
        assertTrue("label", probe(0.1f, paint = box(200, 208, 100, 108, grey(1f))).lights.isEmpty())
        assertTrue("red", probe(0.1f, paint = box(200, 208, 100, 108, floatArrayOf(1f, 0.1f, 0.1f))).lights.isEmpty())
        assertTrue(ApertureLightMap.ev100(50f, 1.0 / 2000) > 12 && ApertureLightMap.ev100(1600f, 1.0 / 30) < 4)
    }

    @Test
    fun lightHysteresis() {
        fun faint(glow: Float) = { x: Int, y: Int -> dist(x, y, 300, 200).let { grey(if (it < 4) 1f else 0.10f + glow * exp(-(it - 4) / 6)) } }
        val seen = ApertureLight(302.0 / 640, 201.0 / 480, 0.006, 0.3)
        val elsewhere = ApertureLight(0.9, 0.9, 0.006, 0.3)
        val marginal = (0 until 70).map { 0.02f + it * 0.004f }.filter {
            probe(0.1f, paint = faint(it)).lights.isEmpty() && probe(0.1f, previous = listOf(seen), paint = faint(it)).lights.isNotEmpty()
        }
        assertTrue("${marginal.size} steps", marginal.size >= 2)
        assertTrue(marginal.all { probe(0.1f, previous = listOf(elsewhere), paint = faint(it)).lights.isEmpty() })
        assertTrue(probe(0.1f, previous = listOf(seen)) { _, _ -> null }.lights.isEmpty())
        val kept = probe(0.08f, previous = listOf(seen), paint = ::lamp).lights
        assertTrue(kept.size == 1 && abs(kept[0].x - 300.5 / 640) < 0.004)
    }

    @Test
    fun textIsNotALight() {
        for ((pitch, glyph, line) in listOf(Triple(5, 4, 8), Triple(6, 4, 9), Triple(7, 5, 11), Triple(8, 6, 12))) {
            fun ink(x: Int, y: Int): Boolean {
                val u = x % pitch
                val v = y % line
                if (u >= glyph || v >= glyph + 1) return false
                val h = ((x / pitch).toLong() * 73856093L) xor ((y / line).toLong() * 19349663L)
                return h % 7 != 0L && (h shr (u / 2 + v / 2 * 2)) and 1L == 1L
            }
            for (soft in floatArrayOf(0f, 0.08f, 0.16f)) {
                val n = probe(0.08f) { x, y ->
                    if (x !in 180 until 460 || y !in 140 until 340) null
                    else if (ink(x, y)) grey(1f)
                    else grey(0.08f + soft * listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1).count { ink(x + it.first, y + it.second) })
                }.lights.size
                assertEquals("pitch $pitch blur $soft", 0, n)
            }
        }
    }

    @Test
    fun clustersOfLampsStay() {
        fun lamps(count: Int, fall: Float, at: (Int) -> Pair<Int, Int>) = probe(0.06f) { x, y ->
            grey((0 until count).maxOf { k ->
                val d = at(k).let { dist(x, y, it.first, it.second) }
                if (d < 2) 1f else max(0.06f, 0.06f + 0.55f * exp(-(d - 2) / fall))
            })
        }.lights.size
        assertEquals(8, lamps(8, 4f) { 120 + it * 34 to 200 + it % 2 * 6 })
        assertEquals(6, lamps(6, 3f) { 200 + it % 3 * 16 to 200 + it / 3 * 16 })
    }

    @Test
    fun oldStarsFade() {
        val old = ApertureLightMap(2, 1, byteArrayOf(200.toByte(), 10))
        val now = ApertureLightMap(2, 1, byteArrayOf(0, 100)).fadedFrom(old)
        assertEquals(listOf(140, 100), now.mask.map { it.toInt() and 255 })
        assertTrue(now.isVisible && !ApertureLightMap(2, 1, byteArrayOf(3, 0)).isVisible)
    }

    // --- fusion: subject at 1.2 m, wall at 4 m, sky out of range

    private fun scene(u: Double, v: Double): Float {
        val dx = u - 0.45
        val dy = v - 0.6
        return if (dx * dx / 0.03 + dy * dy / 0.12 < 1) 1 / 1.2f else if (v < 0.25) 0.02f else 0.25f
    }

    private fun map(w: Int, h: Int, f: (Double, Double) -> Float) =
        ApertureDepthMap(w, h, FloatArray(w * h) { f((it % w + 0.5) / w, (it / w + 0.5) / h) })

    private fun measured(r: SplittableRandom) = map(320, 240) { u, v ->
        val d = scene(u, v)
        if (d < 0.18f || r.nextDouble() < 0.1) Float.NaN else d * (0.97 + 0.06 * r.nextDouble()).toFloat()
    }

    private val neural = map(518, 392) { u, v -> scene(u, v) * 0.7f + 0.1f }

    private fun metres(m: ApertureDepthMap?, u: Double, v: Double) =
        m?.let { 1 / max(0.01f, it.quantile(0.5, u, v, 0.01, 0.01) * ApertureDepthFusion.DIOPTRES_PER_UNIT) } ?: -1f

    @Test
    fun fusionRecoversDistances() {
        val fused = ApertureDepthFusion.fuse(neural, measured(SplittableRandom(1)))
        assertEquals(1.2f, metres(fused, 0.45, 0.6), 0.06f)
        assertEquals(4f, metres(fused, 0.9, 0.7), 0.4f)
        assertTrue(metres(fused, 0.5, 0.1) > 12)
        for (seed in 0L until 200) {
            val l = measured(SplittableRandom(seed))
            assertEquals("upright $seed", 1.2f, metres(ApertureDepthFusion.fuse(neural, l), 0.45, 0.6), 0.06f)
            assertEquals("flipped $seed", 1.2f, metres(ApertureDepthFusion.fuse(neural, l.rotated(2)), 0.45, 0.6), 0.06f)
        }
    }

    @Test
    fun fusionRejectsNonsense() {
        val r = SplittableRandom(5)
        assertNull(ApertureDepthFusion.fuse(neural, map(320, 240) { _, _ -> (0.2 + 2.8 * r.nextDouble()).toFloat() }))
        assertNull(ApertureDepthFusion.fuse(neural, map(320, 240) { _, _ -> Float.NaN }))
        val plane = ApertureDepthFusion.fuse(map(518, 392) { u, _ -> 0.5f + u.toFloat() * 0.4f }, map(320, 240) { _, _ -> 0.5f })!!
        assertTrue(plane.values.max() - plane.values.min() < 0.02f)
    }

    @Test
    fun depthCrops() {
        val crop = map(40, 30) { u, _ -> u.toFloat() }.centerCropped(1.0)
        assertTrue(crop.width == 30 && crop.height == 30 && abs(crop.values[0] - 5.5f / 40) < 1e-5)
        val wide = map(400, 300) { u, _ -> u.toFloat() }
        val z2 = wide.centerCropped(4.0 / 3, 2.0)
        assertTrue(z2.width == 200 && z2.height == 150 && abs(z2.values[0] - 100.5f / 400) < 1e-5 && abs(z2.values[199] - 299.5f / 400) < 1e-5)
        val z15 = wide.centerCropped(1.0, 1.5)
        assertTrue(z15.width == 200 && z15.height == 200 && abs(z15.values[0] - 100.5f / 400) < 0.004)
        for (z in doubleArrayOf(1.0, 1.005, 0.5, Double.NaN)) assertEquals(wide, wide.centerCropped(4.0 / 3, z))
        val zoomed = map(518, 392) { u, v -> scene(0.25 + u / 2, 0.25 + v / 2) * 0.7f + 0.1f }
        val fused = ApertureDepthFusion.fuse(zoomed, measured(SplittableRandom(7)).centerCropped(4.0 / 3, 2.0))
        assertEquals(1.2f, metres(fused, 0.4, 0.7), 0.08f)
        assertEquals(4f, metres(fused, 0.92, 0.7), 0.5f)
    }

    @Test
    fun blurStaysInReach() {
        for ((w, h) in listOf(8064 to 6048, 6048 to 8064, 5712 to 4284, 4032 to 3024, 8192 to 6144, 1080 to 810, 8064 to 2977)) {
            val (bw, bh) = ApertureOptics.bokehBuffer(w, h)
            val reach = ApertureOptics.resolve(ApertureParams(fStop = 1.2)).blurFraction * max(bw, bh) * 0.75
            assertTrue("$w x $h: $bw x $bh reach $reach", max(bw, bh) <= 2048 && reach <= 64 && abs(bw.toDouble() / bh - w.toDouble() / h) < 0.01)
        }
        assertEquals(2016 to 1512, ApertureOptics.bokehBuffer(4032, 3024))
    }

    @Test
    fun smallPrint() {
        val tap = ApertureParams(focusX = 0.2, focusY = 0.3).mirroredFocus()
        assertTrue(tap.focusX == 0.8 && tap.focusY == 0.3 && ApertureParams().mirroredFocus().focusX == null)
        val wall = ApertureDepthMap(64, 64, FloatArray(4096) { 0.95f + 0.02f * (it % 64) / 64 }).normalized()
        assertTrue(wall.values.max() - wall.values.min() < 0.15f)
        assertTrue(ApertureDepthMap(8, 8, FloatArray(64).also { it[0] = Float.NaN }).normalized().values.all { it.isFinite() })
        val q = ApertureParams(style = ApertureStyle.HEART, focusX = 0.2)
        assertEquals(q, Json.decodeFromString<ApertureParams>(Json.encodeToString(q)))
    }

    @Test
    fun depth16() {
        val s = ShortArray(12 * 10) { 2000 }
        s[0] = 0
        s[1] = (1 shl 13 or 2000).toShort()
        s[2] = (7 shl 13 or 500).toShort()
        val m = ApertureDepthMap.fromDepth16(ShortBuffer.wrap(s), 10, 10, 12)!!
        assertTrue(m.values[0].isNaN() && m.values[1].isNaN())
        assertEquals(2f, m.values[2], 0f)
        assertEquals(0.5f, m.values[99], 0f)
        assertNull(ApertureDepthMap.fromDepth16(ShortBuffer.wrap(s), 12, 11, 12))
    }
}
