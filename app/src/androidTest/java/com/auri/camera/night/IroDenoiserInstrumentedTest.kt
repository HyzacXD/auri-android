package com.auri.camera.night

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.gpu.GpuContext
import com.auri.camera.multiframe.MappedImage
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.withSign

/** The GPU passes against a plain transcription of the Metal kernels, which runs on the whole picture without strips. */
@RunWith(AndroidJUnit4::class)
class IroDenoiserInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val w = 72
    private val h = 1100  // more than one strip

    @Before
    fun setUp() = GpuContext.init(context)

    private fun picture(): IntArray {
        val r = Random(5)
        return IntArray(w * h) {
            val x = it % w
            val y = it / w
            val v = when {
                y < 200 -> 0.06f + 0.05f * x / w                                  // dark, green cast
                y < 500 -> if ((x / 9 + y / 9) % 2 == 0) 0.25f else 0.55f         // edges
                y < 800 -> 0.02f + 0.9f * (y - 500) / 300                         // ramp
                y in 1000..1050 -> 0.97f
                else -> 0.05f
            }
            val n = { r.nextGaussian().toFloat() * 0.03f }
            var c = floatArrayOf(v + n(), v + 0.02f + n(), v + n())
            if (y in 1060..1070) c = floatArrayOf(0.1f, 0.8f, 0.2f)               // neon
            if (r.nextInt(400) == 0) c = floatArrayOf(0.9f, 0.9f, 0.85f)          // stars and hot pixels
            fun q(f: Float) = (f.coerceIn(0f, 1f) * 255 + .5f).toInt()
            (255 shl 24) or (q(c[0]) shl 16) or (q(c[1]) shl 8) or q(c[2])
        }
    }

    // MARK: - Reference

    private class Px(val y: Float, val co: Float, val cg: Float, val p: Float)

    private fun ss(a: Float, b: Float, x: Float): Float = ((x - a) / (b - a)).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun corner(x: Int, y: Int): Float {
        val dx = ((x + .5f) / w - .5f) * 2
        val dy = ((y + .5f) / h - .5f) * 2
        return ss(.2f, .92f, ((dx * dx + dy * dy) * .5f).coerceIn(0f, 1f))
    }

    private fun Array<Px>.at(x: Int, y: Int) = this[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
    private fun map(f: (Int, Int) -> Px) = Array(w * h) { f(it % w, it / w) }

    private fun reference(argb: IntArray, p: IroDenoiser.Profile, probe: IroDenoiser.Probe): FloatArray {
        val isoNorm = ((p.iso - 100) / 2400).coerceIn(0f, 1f)
        val stack = 1 / sqrt(p.frameCount.toFloat())
        val prior = if (p.isLongExposure) (.014f + .030f * isoNorm) * max(.42f, min(1f, stack * 2.2f))
        else (.012f + .036f * isoNorm) * max(.38f, min(1f, stack * 1.9f))
        val m = max(.004f, min(.085f, probe.sigma))
        val eff = max(m * .85f, m * .6f + prior * .4f) * p.strength
        val excess = max(0f, probe.biasCg)
        val bCg = max(-.045f, min(.095f, probe.biasCg * .92f))
        val bCo = max(-.045f, min(.045f, probe.biasCo * .72f))
        val damp = min(.88f, (.45f + .35f * isoNorm + excess * 4) * min(1.2f, p.strength))
        val ceiling = if (p.isLongExposure) .30f else .34f

        val raw = Array(w * h) {
            val r = (argb[it] shr 16 and 255) / 255f
            val g = (argb[it] shr 8 and 255) / 255f
            val b = (argb[it] and 255) / 255f
            val co = .5f * (r - b)
            val t = b + co
            val cg = .5f * (g - t)
            Px(t + cg, co, cg, 0f)
        }
        var a = map { x, y ->
            val c = raw.at(x, y)
            var co = c.co
            var cg = c.cg
            val low = 1 - ss(.09f, .22f, hypot(co, cg))
            val cast = corner(x, y) * (1 - ss(.02f, ceiling, c.y)) * low
            cg -= bCg * cast
            co -= bCo * cast
            if (cg > 0) cg *= 1 - .85f * (corner(x, y) * (1 - ss(.01f, ceiling * .72f, c.y)) * damp * low).coerceIn(0f, 1f)
            var protect = 0f
            if (p.preserveStars && c.y > .1f) {
                val ring = (raw.at(x - 2, y).y + raw.at(x + 2, y).y + raw.at(x, y - 2).y + raw.at(x, y + 2).y) * .25f
                if (ring < .22f && c.y - ring > .08f) protect = ss(.08f, .20f, c.y - ring)
            }
            Px(c.y, co, cg, protect)
        }
        if (!p.castCorrectionOnly) {
            val s = a
            val hv = max(.016f, min(.095f, eff * 1.45f))
            val impulse = max(.035f, min(.14f, eff * 2.4f))
            fun u(x: Int, y: Int) = sqrt(max(s.at(x, y).y, 0f) + .012f)
            a = map { x, y ->
                val c = s.at(x, y)
                val h2 = hv * hv * (1 + 1.3f * corner(x, y)) * (1 + .95f * (1 - ss(.03f, .34f, c.y)))
                var sum = 0f
                var ws = 0f
                var top = 0f
                for (dy in -3..3) for (dx in -3..3) if (dx != 0 || dy != 0) {
                    var d2 = 0f
                    for (py in -1..1) for (px in -1..1) d2 += (u(x + px, y + py) - u(x + dx + px, y + dy + py)).let { it * it }
                    val wt = exp(-(d2 / max(9 * h2, 1e-6f) + (dx * dx + dy * dy) * .025f))
                    top = max(top, wt)
                    sum += u(x + dx, y + dy) * wt
                    ws += wt
                }
                val own = max(top, .14f)
                val cu = (sum + u(x, y) * own) / max(ws + own, 1e-5f)
                val n = listOf(s.at(x - 1, y), s.at(x + 1, y), s.at(x, y - 1), s.at(x, y + 1))
                val mo = n.sumOf { it.co.toDouble() }.toFloat() / 4
                val mg = n.sumOf { it.cg.toDouble() }.toFloat() / 4
                val iw = ss(impulse, impulse * 2.2f, hypot(c.co - mo, c.cg - mg)) * (1 - c.p) * .85f
                Px(mix(max(0f, cu * cu - .012f), c.y, c.p), mix(c.co, mo, iw), mix(c.cg, mg, iw), c.p)
            }
            val k = floatArrayOf(.0625f, .25f, .375f, .25f, .0625f)
            for (q in listOf(floatArrayOf(1f, .78f, 2.35f, 1.55f, .15f), floatArrayOf(2f, .62f, 3.10f, 1.85f, .35f), floatArrayOf(4f, .44f, 3.90f, 2.15f, .65f))) {
                val i = a
                val step = q[0].toInt()
                val sl = max(.006f, min(.065f, eff * q[1]))
                val sc = max(.025f, min(.24f, eff * q[2]))
                val sg = max(.018f, min(.11f, eff * q[3]))
                a = map { x, y ->
                    val c = i.at(x, y)
                    val cr = corner(x, y)
                    val sh = 1 - ss(.02f, .35f, c.y)
                    val gy = sl * (1 + 1.45f * .75f * cr) * (1 + 1.25f * .65f * sh)
                    val gg = sg * (1 + .65f * cr) * (1 + .5f * sh)
                    val gc = sc * (1 + 1.45f * cr) * (1 + 1.25f * sh)
                    var sy = 0.0
                    var sy2 = 0.0
                    var wy = 0.0
                    var so = 0f
                    var sq = 0f
                    var wc = 0f
                    for (ky in -2..2) for (kx in -2..2) {
                        val n = i.at(x + kx * step, y + ky * step)
                        val sp = k[ky + 2] * k[kx + 2]
                        val d2 = (n.y - c.y) * (n.y - c.y)
                        val wl = sp * exp(-d2 / max(2 * (gy * 2.2f) * (gy * 2.2f), 1e-6f))
                        sy += n.y * wl
                        sy2 += n.y.toDouble() * n.y * wl
                        wy += wl
                        val dc = (n.co - c.co) * (n.co - c.co) + (n.cg - c.cg) * (n.cg - c.cg)
                        val wn = sp * exp(-d2 / max(2 * gg * gg, 1e-6f) - dc / max(2 * gc * gc, 1e-6f))
                        so += n.co * wn
                        sq += n.cg * wn
                        wc += wn
                    }
                    val mu = sy / wy
                    val signal = sqrt(max(0.0, max(0.0, sy2 / wy - mu * mu) - gy * gy))
                    val t = min(gy * 2.4, gy * gy / max(signal, 1e-4))
                    val d = c.y - mu
                    val oy = mix((mu + max(0.0, abs(d) - t).withSign(d)).toFloat(), c.y, c.p)
                    var og = sq / wc
                    val extra = q[4] * damp
                    if (extra > .01f && og > 0) og *= 1 - (cr * (1 - ss(.01f, .18f, oy)) * extra).coerceIn(0f, .7f)
                    Px(oy.coerceIn(0f, 1f), so / wc, og, c.p)
                }
            }
        }
        val detail = if (p.castCorrectionOnly) 0f else if (p.preserveStars) .14f else .24f
        val gate = max(.012f, min(.06f, eff * 1.35f))
        val out = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val c = a.at(x, y)
            var l = c.y
            if (detail > .005f && l > .05f) {
                val hp = l - (a.at(x - 1, y).y + a.at(x + 1, y).y + a.at(x, y - 1).y + a.at(x, y + 1).y) * .25f
                l = (l + hp * detail * ss(gate, gate * 3.2f, abs(hp)) * ss(.05f, .24f, l) * (1 - ss(.86f, .98f, l))).coerceIn(0f, 1f)
            }
            val ceil = (if (p.isLongExposure) .085f else .105f) + min(.14f, .055f + excess * 1.4f) * corner(x, y)
            val keep = max(ss(.008f, max(.03f, ceil), l), ss(.11f, .24f, hypot(c.co, c.cg)))
            val t = l - c.cg * keep
            out[(y * w + x) * 3] = (t + c.co * keep).coerceIn(0f, 1f)
            out[(y * w + x) * 3 + 1] = (l + c.cg * keep).coerceIn(0f, 1f)
            out[(y * w + x) * 3 + 2] = (t - c.co * keep).coerceIn(0f, 1f)
        }
        return out
    }

    private fun compare(name: String, profile: IroDenoiser.Profile) {
        val argb = picture()
        val input = MappedImage.from(context.cacheDir, Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888))
        val probe = IroDenoiser.probe(input.slice(0, h), w, h)
        val before = GpuContext.stills.run { poolInUseBytes }
        val got = GpuContext.stills.run { IroDenoiser.denoise(this, input, context.cacheDir, profile) }.toBitmap()
        assertTrue("images left open", GpuContext.stills.run { poolInUseBytes } <= before)
        val want = reference(argb, profile, probe)
        val px = IntArray(w * h).also { got.getPixels(it, 0, w, 0, 0, w, h) }
        var worst = 0f
        var at = 0
        for (i in px.indices) for (c in 0..2) {
            val d = abs((px[i] shr (16 - 8 * c) and 255) - want[i * 3 + c] * 255)
            if (d > worst) {
                worst = d
                at = i
            }
        }
        assertTrue("$name: $worst/255 at ${at % w},${at / w}", worst <= 2f)
    }

    @Test
    fun nightMatchesTheReference() = compare("night", IroDenoiser.Profile(1600f, 6, strength = 1.05f))

    @Test
    fun longExposureWithStarsMatchesTheReference() =
        compare("stars", IroDenoiser.Profile(800f, 30, isLongExposure = true, preserveStars = true, strength = 1.1f))

    @Test
    fun castCorrectionAloneMatchesTheReference() =
        compare("cast", IroDenoiser.Profile(3200f, 6, strength = 1.05f, castCorrectionOnly = true))

    @Test
    fun colourCleanupTakesBlotchesAndLeavesGrainAndRealColours() {
        val w = 240
        val h = 1300  // more than one strip
        val r = java.util.Random(4)
        val cells = Array(2) { FloatArray((w / 6 + 1) * (h / 6 + 1)) { r.nextGaussian().toFloat() * 9 } }
        val truth = IntArray(w * h)
        val argb = IntArray(w * h) {
            val x = it % w
            val y = it / w
            // A red sign on a grey wall; blotches of 6 px, one brightness noise for all colours
            val sign = x in 150..210 && y % 300 in 100..200
            val base = if (sign) intArrayOf(180, 50, 50) else intArrayOf(110, 110, 110)
            truth[it] = base[0] - base[2]
            val cell = y / 6 * (w / 6 + 1) + x / 6
            val grain = r.nextGaussian().toFloat() * 6
            fun c(v: Float) = v.toInt().coerceIn(0, 255)
            -0x1000000 or (c(base[0] + grain + cells[0][cell]) shl 16) or (c(base[1] + grain) shl 8) or c(base[2] + grain + cells[1][cell])
        }
        val input = MappedImage.from(context.cacheDir, Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888))
        val profile = IroDenoiser.Profile(1600f, 6, castCorrectionOnly = true, colourCleanup = true)
        val got = GpuContext.stills.run { IroDenoiser.denoise(this, input, context.cacheDir, profile) }.toBitmap()
        val px = IntArray(w * h).also { got.getPixels(it, 0, w, 0, 0, w, h) }
        fun difference(p: Int) = (p shr 16 and 255) - (p and 255)
        fun luma(p: Int) = 0.25f * (p shr 16 and 255) + 0.5f * (p shr 8 and 255) + 0.25f * (p and 255)
        fun error(p: IntArray, rows: IntRange, columns: IntRange): Float {
            var sum = 0.0
            for (y in rows) for (x in columns) sum += (difference(p[y * w + x]) - truth[y * w + x]).toDouble().let { it * it }
            return sqrt(sum / (rows.count() * columns.count())).toFloat()
        }
        for (rows in listOf(10..90, 1000..1050, 1210..1290)) {
            val before = error(argb, rows, 10..140)
            val after = error(px, rows, 10..140)
            assertTrue("$rows: colour $before -> $after", after < before * 0.35f)
        }
        val inSign = 420..480
        val red = inSign.flatMap { y -> (165..195).map { difference(px[y * w + it]) } }.average()
        assertTrue("sign $red of 130", red > 118)
        val change = px.indices.sumOf { abs(luma(px[it]) - luma(argb[it])).toDouble() } / px.size
        assertTrue("brightness $change", change < 1.0)
    }
}
