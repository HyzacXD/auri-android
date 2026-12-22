package com.auri.camera.night

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer
import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Cases of `scripts/night_denoise/main.swift`; the bundled weights are checked on the device. */
class NightDenoiseCoreTest {
    private val w = 700  // not a multiple of the tile, spans several tiles
    private val h = 530
    private val a = 0.004f
    private val b = 2e-5f
    private val weight = FloatArray(w * h) { if (it % w < w / 2) 8f else 1f }

    /** Gradient with shot and read noise; the left half merged from 8 frames, the right half from one. */
    private val planes = Random(42).let { rng ->
        List(3) {
            FloatArray(w * h) {
                val base = 0.05f + 0.9f * (it / w) / h
                max(0f, base + rng.nextGaussian().toFloat() * sqrt((a * base + b) / weight[it])) * weight[it]
            }
        }
    }
    private val source = NightDenoiseCore.Source(
        FloatBuffer.wrap(planes[0]), FloatBuffer.wrap(planes[1]), FloatBuffer.wrap(planes[2]), FloatBuffer.wrap(weight), w, h
    )
    private val model = NightDenoiseCore.estimateNoise(source)!!
    private val identity = NightDenoiseCore.Inference { x, n -> x.copyOf(12 * n * n) }

    private fun run(amount: Float, inference: NightDenoiseCore.Inference) = run(amount, listOf(inference)) {}

    private fun run(
        amount: Float, inferences: List<NightDenoiseCore.Inference>, onFailure: (NightDenoiseCore.Inference) -> Unit
    ): List<FloatArray>? {
        val out = List(3) { FloatArray(w * h) { -1f } }
        val dst = NightDenoiseCore.Destination(FloatBuffer.wrap(out[0]), FloatBuffer.wrap(out[1]), FloatBuffer.wrap(out[2]))
        return if (NightDenoiseCore.denoise(source, dst, model, amount, inferences, onFailure)) out else null
    }

    private fun worstChange(out: List<FloatArray>): Float {
        var worst = 0f
        for (c in 0..2) for (i in weight.indices) worst = max(worst, abs(out[c][i] - planes[c][i] / weight[i]))
        return worst
    }

    @Test
    fun identityNetworkReturnsTheNormalisedPhoto() = assertTrue(worstChange(run(1f, identity)!!) < 1e-5f)

    @Test
    fun noiseEstimateIsNearTheTruth() {
        for (y in listOf(0.1f, 0.5f, 0.9f)) {
            val truth = sqrt((a * y + b) * model.gain * model.gain) / 2  // the stabilised domain halves deviations
            assertEquals("luma $y", 1f, sqrt(model.a * y * model.gain + model.b) / truth, 0.2f)
        }
        assertEquals(2f, model.sigma(0.5f, 1f) / model.sigma(0.5f, 4f), 1e-3f)
    }

    @Test
    fun badNetworkOutputIsRefused() {
        assertEquals(null, run(1f) { _, _ -> null })
        assertEquals(null, run(1f) { _, n -> FloatArray(12 * n * n) { Float.NaN } })
        assertEquals(null, run(1f) { _, n -> FloatArray(12 * n * n) })
    }

    @Test
    fun theNextNetworkTakesOverInTheMiddleOfAPhoto() {
        for (broken in listOf<(FloatArray, Int) -> FloatArray?>(
            { _, _ -> null }, { _, n -> FloatArray(12 * n * n) { Float.NaN } }, { _, n -> FloatArray(12 * n * n) }
        )) {
            var tiles = 0
            var saved = 0
            var failures = 0
            val first = NightDenoiseCore.Inference { x, n -> if (++tiles < 3) identity.run(x, n) else broken(x, n) }
            val out = run(1f, listOf(first, NightDenoiseCore.Inference { x, n -> saved++; identity.run(x, n) })) { failures++ }
            assertTrue(worstChange(out!!) < 1e-5f)
            // 2 x 2 tiles: two good ones, then the failed one is repeated
            assertEquals(listOf(3, 2, 1), listOf(tiles, saved, failures))
        }
    }

    @Test
    fun amountZeroLeavesThePhotoAlone() =
        assertTrue(worstChange(run(0f) { x, n -> FloatArray(12 * n * n) { x[it] * 0.99f } }!!) < 1e-5f)

    @Test
    fun noiseMapIsStrongerWhereFewerFramesMerged() {
        var ratio = 0f
        run(1f) { x, n ->
            if (ratio == 0f) ratio = x[12 * n * n + n / 2 * n + 240] / x[12 * n * n + n / 2 * n + 60]
            identity.run(x, n)
        }
        assertEquals(sqrt(8f), ratio, 0.15f)
    }

    @Test
    fun tinyPhotosHaveNoEstimate() {
        val e = FloatBuffer.allocate(32 * 32)
        assertFalse(NightDenoiseCore.estimateNoise(NightDenoiseCore.Source(e, e, e, e, 32, 32)) != null)
    }
}
