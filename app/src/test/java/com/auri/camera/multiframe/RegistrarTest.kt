package com.auri.camera.multiframe

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

class RegistrarTest {
    private val w = 768
    private val h = 576

    /** Continuous scene from many soft blobs and edges, so pictures can be taken at any sub-pixel position. */
    private class Scene(seed: Long) {
        private val r = Random(seed)
        private val n = 420
        private val cx = DoubleArray(n) { r.nextDouble() * 1000 - 116 }
        private val cy = DoubleArray(n) { r.nextDouble() * 800 - 112 }
        private val size = DoubleArray(n) { 4 + r.nextDouble().pow(2) * 60 }
        private val level = DoubleArray(n) { 0.04 + r.nextDouble() * 0.6 }
        private val square = BooleanArray(n) { r.nextBoolean() }
        private val grid = HashMap<Int, IntArray>()

        private fun near(x: Double, y: Double): IntArray {
            val gx = floor(x / 32).toInt()
            val gy = floor(y / 32).toInt()
            return grid.getOrPut(gx * 4096 + gy) {
                (0 until n).filter {
                    cx[it] + size[it] + 2 > gx * 32 && cx[it] - size[it] - 2 < gx * 32 + 32 &&
                        cy[it] + size[it] + 2 > gy * 32 && cy[it] - size[it] - 2 < gy * 32 + 32
                }.toIntArray()
            }
        }

        /** Linear light with edges about one pixel wide. */
        fun at(x: Double, y: Double): Double {
            var v = 0.18 + 0.1 * sin(x * 0.01) * cos(y * 0.013)
            for (i in near(x, y)) {
                val dx = x - cx[i]
                val dy = y - cy[i]
                val d = if (square[i]) maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) else hypot(dx, dy)
                val cover = (0.5 - (d - size[i]) / 1.4).coerceIn(0.0, 1.0)
                v += (level[i] - v) * cover * cover * (3 - 2 * cover)
            }
            return v
        }
    }

    private fun gamma(v: Double) = if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055

    /** Photo whose pixel q shows scene point `toScene(q)`; noise in encoded values, 8 bits, clipped like a JPEG. */
    private fun shoot(scene: Scene, toScene: SRMatrix, gain: Double = 1.0, noise: Double = 0.0, seed: Long = 1): GrayImage {
        val r = Random(seed)
        return GrayImage(w, h, FloatArray(w * h) {
            val x = (it % w).toDouble()
            val y = (it / w).toDouble()
            val v = gamma((scene.at(toScene.x(x, y), toScene.y(x, y)) * gain).coerceIn(0.0, 1.0)) + r.nextGaussian() * noise
            (Math.round(v.coerceIn(0.0, 1.0) * 255) / 255.0).toFloat()
        })
    }

    private fun move(dx: Double, dy: Double, degrees: Double = 0.0, zoom: Double = 1.0, px: Double = 0.0, py: Double = 0.0): SRMatrix {
        val c = cos(degrees * PI / 180) * zoom
        val s = sin(degrees * PI / 180) * zoom
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val toC = SRMatrix.translation(-cx, -cy)
        return SRMatrix.translation(cx + dx, cy + dy) * SRMatrix(doubleArrayOf(c, -s, 0.0, s, c, 0.0, px, py, 1.0)) * toC
    }

    private fun worst(found: SRMatrix, truth: SRMatrix): Double {
        var e = 0.0
        for (x in 0 until w step 64) for (y in 0 until h step 64) {
            val a = truth.x(x.toDouble(), y.toDouble())
            val b = truth.y(x.toDouble(), y.toDouble())
            if (a < 0 || b < 0 || a > w - 1 || b > h - 1) continue
            e = maxOf(e, hypot(found.x(x.toDouble(), y.toDouble()) - a, found.y(x.toDouble(), y.toDouble()) - b))
        }
        return e
    }

    private fun check(name: String, truth: SRMatrix, gain: Double = 1.0, noise: Double = 0.0, limit: Double = 0.15, seed: Long = 3) {
        val scene = Scene(seed)
        val ref = shoot(scene, SRMatrix.IDENTITY, noise = noise, seed = 11)
        val mov = shoot(scene, truth.inverse!!, gain, noise, seed = 12)
        val got = Registrar.register(ref, mov)
        assertNotNull("$name: not found", got)
        val e = worst(got!!.refToMoving, truth)
        println("%-28s error %.3f px, correlation %.2f".format(name, e, got.correlation))
        assertTrue("$name: $e px", e <= limit)
    }

    @Test fun nothingMoved() = check("still", SRMatrix.IDENTITY, limit = 0.02)
    @Test fun subPixelShift() = check("sub-pixel shift", move(0.37, -0.61))
    @Test fun handShake() = check("hand shake", move(7.3, -4.6, 0.35, 1.001, 1e-6, -2e-6))
    @Test fun fivePercentShift() = check("5 % shift", move(-38.4, 29.2))
    @Test fun threeDegrees() = check("3 degrees", move(6.0, 9.0, 3.0))
    @Test fun perspective() = check("perspective", move(4.0, -7.0, 0.8, 1.004, 1.5e-5, -1.2e-5))
    @Test fun oneStopBrighter() = check("+1 EV", move(5.2, 3.1, 0.5), gain = 2.0)
    @Test fun oneStopDarker() = check("-1 EV", move(-5.2, 8.7, -0.7), gain = 0.5)
    @Test fun noisy() = check("ISO 3200 noise", move(9.4, -6.3, 0.6), noise = 0.035)
    @Test fun everythingAtOnce() =
        check("shift, turn, -1 EV, noise", move(-30.2, 21.7, 2.4, 1.003, 6e-6, 8e-6), gain = 0.5, noise = 0.035)

    @Test
    fun manyScenes() {
        val r = Random(5)
        for (seed in 20L until 26L) check(
            "scene $seed", move(r.nextDouble() * 40 - 20, r.nextDouble() * 40 - 20, r.nextDouble() * 4 - 2), noise = 0.012, seed = seed
        )
    }

    /** A person walking through a fifth of the picture must not drag the background along. */
    @Test
    fun movingSubjectIsIgnored() {
        val scene = Scene(3)
        val other = Scene(99)
        val truth = move(6.4, -3.7, 0.4)
        val ref = shoot(scene, SRMatrix.IDENTITY)
        val mov = shoot(scene, truth.inverse!!)
        val patch = shoot(other, SRMatrix.IDENTITY)
        for (y in 120 until 460) for (x in 0 until 270) {
            ref.data[y * w + x + 200] = patch.data[y * w + x]
            mov.data[y * w + x + 224] = patch.data[y * w + x]
        }
        val e = worst(Registrar.register(ref, mov)!!.refToMoving, truth)
        assertTrue("$e px", e <= 0.15)
    }

    @Test
    fun translationModel() {
        val scene = Scene(4)
        val truth = move(11.3, -17.8)
        val got = Registrar.register(
            shoot(scene, SRMatrix.IDENTITY), shoot(scene, truth.inverse!!), Registrar.Model.TRANSLATION
        )!!.refToMoving
        assertTrue(worst(got, truth) <= 0.15)
        assertTrue("only shifts", got.m[0] == 1.0 && got.m[1] == 0.0 && got.m[6] == 0.0)
    }

    @Test
    fun hopelessPairsAreRefused() {
        val a = shoot(Scene(3), SRMatrix.IDENTITY)
        assertNull("other scene", Registrar.register(a, shoot(Scene(77), SRMatrix.IDENTITY)))
        assertNull("half a picture apart", Registrar.register(a, shoot(Scene(3), move(380.0, 0.0).inverse!!)))
        val r = Random(1)
        fun flat() = GrayImage(w, h, FloatArray(w * h) { 0.4f + r.nextGaussian().toFloat() * 0.02f })
        assertNull("only noise", Registrar.register(flat(), flat()))
        val stripes = GrayImage(w, h, FloatArray(w * h) { 0.5f + 0.3f * sin((it / w) * 0.2f + (it / w) * (it / w) * 0.0007f) })
        assertNull("sideways movement is invisible", Registrar.register(stripes, stripes))
    }
}
