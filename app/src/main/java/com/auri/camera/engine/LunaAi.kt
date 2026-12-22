package com.auri.camera.engine

import android.graphics.Bitmap
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Lut3D
import com.auri.camera.model.SceneTier
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * Scene statistics used by LUNA.4I adaptive neural 3D-LUT builder (`LunaAiEngine.swift` lines 1-20).
 */
data class LunaSceneStats(
    val p05: Float = 0.08f,
    val p50: Float = 0.45f,
    val p95: Float = 0.85f,
    val darkFrac: Float = 0.10f,
    val brightFrac: Float = 0.01f,
    val protectSkin: Float = 0.0f,
    val warmNorm: Float = 0.0f,
    val tintNorm: Float = 0.0f,
    val isoNorm: Float = 0.0f
)

/**
 * Port of `LunaAiEngine` (`LunaAiEngine.swift` lines 1-306):
 * EV100 scene tiering, 64x64 scene analyzer, and adaptive 17x17x17 6->24->16->3 residual MLP
 * 3D-LUT builder.
 */
class LunaAiEngine {

    private val tanhLut: FloatArray = FloatArray(513) { i ->
        val x = -6.0 + i.toDouble() * (12.0 / 512.0)
        tanh(x).toFloat()
    }

    private fun fastTanh(x: Float): Float {
        val idx = ((x + 6.0f) * (512.0f / 12.0f) + 0.5f).toInt().coerceIn(0, 512)
        return tanhLut[idx]
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }

    /**
     * Subsamples [bitmap] to at most 64x64 and analyzes scene statistics.
     */
    fun analyze(bitmap: Bitmap, iso: Float = 100.0f): LunaSceneStats {
        val sw = min(64, max(16, bitmap.width))
        val sh = min(64, max(16, bitmap.height))
        val scaled = if (bitmap.width == sw && bitmap.height == sh) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, sw, sh, false)
        }
        try {
            val pixels = IntArray(sw * sh)
            scaled.getPixels(pixels, 0, sw, 0, 0, sw, sh)
            val rgba = ByteArray(sw * sh * 4)
            var dst = 0
            for (i in 0 until sw * sh) {
                val argb = pixels[i]
                rgba[dst] = ((argb ushr 16) and 0xFF).toByte()
                rgba[dst + 1] = ((argb ushr 8) and 0xFF).toByte()
                rgba[dst + 2] = (argb and 0xFF).toByte()
                rgba[dst + 3] = ((argb ushr 24) and 0xFF).toByte()
                dst += 4
            }
            return analyzeRGBA(rgba, sw * sh, iso)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /**
     * Probes [input] on GPU to at most 64x64 via plain bilinear sampling (no prefilter) and
     * analyzes scene statistics without downloading a full-resolution bitmap onto the Java heap.
     */
    fun analyze(gpu: Gpu, input: GpuImage, iso: Float = 100.0f): LunaSceneStats {
        val sw = min(64, max(16, input.width))
        val sh = min(64, max(16, input.height))
        val rgba = probeBilinearToRgbaBytes(gpu, input, sw, sh)
        return analyzeRGBA(rgba, sw * sh, iso)
    }

    /**
     * Exact port of `LunaAiEngine.analyzeRGBA` (`LunaAiEngine.swift` lines 88-157).
     */
    fun analyzeRGBA(rgba: ByteArray, count: Int, iso: Float = 100.0f): LunaSceneStats {
        if (count <= 0 || rgba.size < count * 4) return LunaSceneStats()
        val hist = IntArray(256)
        var darkCnt = 0
        var brightCnt = 0
        var skinCnt = 0
        var midCnt = 0
        var sumWarm = 0.0f
        var sumTint = 0.0f

        for (i in 0 until count) {
            val p = i * 4
            val r = (rgba[p].toInt() and 0xFF).toFloat()
            val g = (rgba[p + 1].toInt() and 0xFF).toFloat()
            val b = (rgba[p + 2].toInt() and 0xFF).toFloat()
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            val yi = y.toInt().coerceIn(0, 255)
            hist[yi]++
            if (yi < 56) darkCnt++
            if (yi > 232) brightCnt++

            if (yi in 48..225) {
                val cb = b - y
                val cr = r - y
                if (cb >= -30.0f && cb <= -4.0f && cr >= 8.0f && cr <= 36.0f && r > g && g > b - 10.0f) {
                    skinCnt++
                }
            }
            if (yi in 28..224) {
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if (mx - mn < 85.0f) {
                    sumWarm += (r - b)
                    sumTint += (g - 0.5f * (r + b))
                    midCnt++
                }
            }
        }

        fun percentile(frac: Float): Float {
            val target = (count.toFloat() * frac).toInt()
            var acc = 0
            for (v in 0 until 256) {
                acc += hist[v]
                if (acc >= target) return v.toFloat() / 255.0f
            }
            return 1.0f
        }

        val warmNorm: Float
        val tintNorm: Float
        if (midCnt >= 16) {
            warmNorm = ((sumWarm / midCnt.toFloat()) / 58.0f).coerceIn(-0.65f, 0.85f)
            tintNorm = ((sumTint / midCnt.toFloat()) / 42.0f).coerceIn(-0.55f, 0.55f)
        } else {
            warmNorm = 0.0f
            tintNorm = 0.0f
        }

        val isoNorm = (ln(max(50.0f, iso) / 100.0f) / (ln(2.0f) * 6.0f)).coerceIn(0.0f, 1.0f)
        return LunaSceneStats(
            p05 = percentile(0.05f),
            p50 = percentile(0.50f),
            p95 = percentile(0.95f),
            darkFrac = darkCnt.toFloat() / count.toFloat(),
            brightFrac = brightCnt.toFloat() / count.toFloat(),
            protectSkin = if (skinCnt.toFloat() / count.toFloat() >= 0.09f) 1.0f else 0.0f,
            warmNorm = warmNorm,
            tintNorm = tintNorm,
            isoNorm = isoNorm
        )
    }

    /**
     * Evaluates all 4,913 grid points (`17^3`) through the 6->24->16->3 residual MLP with
     * adaptive exposure and highlight protection, producing a B-major RGBA Float32 [CubePayload].
     */
    fun buildAdaptiveCube(mode: Int, stats: LunaSceneStats): CubePayload? {
        if (mode != MODE_CINEMA && mode != MODE_VIBRANT && mode != MODE_REAL) return null

        val w1: FloatArray
        val b1: FloatArray
        val w2: FloatArray
        val b2: FloatArray
        val w3: FloatArray
        val b3: FloatArray
        val c0: Float
        val c1: Float
        val c2: Float

        when (mode) {
            MODE_CINEMA -> {
                w1 = LunaAiWeights.CIN_W1; b1 = LunaAiWeights.CIN_B1
                w2 = LunaAiWeights.CIN_W2; b2 = LunaAiWeights.CIN_B2
                w3 = LunaAiWeights.CIN_W3; b3 = LunaAiWeights.CIN_B3
                c0 = stats.warmNorm.coerceIn(-0.3f, 0.8f)
                c1 = stats.isoNorm
                c2 = stats.protectSkin
            }
            MODE_VIBRANT -> {
                w1 = LunaAiWeights.VIB_W1; b1 = LunaAiWeights.VIB_B1
                w2 = LunaAiWeights.VIB_W2; b2 = LunaAiWeights.VIB_B2
                w3 = LunaAiWeights.VIB_W3; b3 = LunaAiWeights.VIB_B3
                c0 = stats.warmNorm.coerceIn(-0.4f, 0.8f)
                c1 = stats.isoNorm
                c2 = stats.protectSkin
            }
            else -> {
                w1 = LunaAiWeights.REAL_W1; b1 = LunaAiWeights.REAL_B1
                w2 = LunaAiWeights.REAL_W2; b2 = LunaAiWeights.REAL_B2
                w3 = LunaAiWeights.REAL_W3; b3 = LunaAiWeights.REAL_B3
                c0 = stats.warmNorm
                c1 = stats.tintNorm
                c2 = stats.isoNorm
            }
        }

        val hiTrim = if (stats.p95 > 0.78f || stats.brightFrac > 0.015f) {
            (max(0.0f, stats.p95 - 0.78f) * 1.45f + max(0.0f, stats.brightFrac - 0.012f) * 1.65f)
                .coerceIn(0.0f, 0.42f)
        } else {
            0.0f
        }
        val overPull = if (stats.p50 > 0.56f) {
            ((stats.p50 - 0.56f) * 0.58f).coerceIn(0.0f, 0.18f)
        } else {
            0.0f
        }
        val darkLift = if (mode == MODE_CINEMA) {
            if (stats.p50 < 0.12f && stats.p95 < 0.42f) {
                ((0.12f - stats.p50) * 0.65f).coerceIn(0.0f, 0.07f) * (1.0f - 0.35f * stats.isoNorm)
            } else {
                0.0f
            }
        } else {
            if (stats.p50 < 0.24f && stats.p95 < 0.68f) {
                ((0.24f - stats.p50) * 0.62f).coerceIn(0.0f, 0.13f) *
                    (1.0f - 0.50f * smoothstep(0.55f, 0.70f, stats.p95)) *
                    (1.0f - 0.30f * stats.isoNorm)
            } else {
                0.0f
            }
        }

        // Precompute context-folded first-layer bias (size 24)
        val baseBias1 = FloatArray(24) { j ->
            b1[j] + c0 * w1[3 * 24 + j] + c1 * w1[4 * 24 + j] + c2 * w1[5 * 24 + j]
        }

        val dim = 17
        val n = dim * dim * dim // 4913
        val out = FloatArray(n * 4)
        val inv16 = 1.0f / 16.0f
        val h1 = FloatArray(24)
        val h2 = FloatArray(16)
        val b30 = b3[0]
        val b31 = b3[1]
        val b32 = b3[2]

        var d4 = 0
        for (bi in 0 until dim) {
            val b0 = bi * inv16
            for (gi in 0 until dim) {
                val g0 = gi * inv16
                for (ri in 0 until dim) {
                    val r0 = ri * inv16

                    // Stage 1: Adaptive exposure & highlight protection
                    val y0 = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
                    var yAdj = y0
                    if (darkLift > 0.002f && y0 > 0.004f) {
                        yAdj += darkLift * smoothstep(0.015f, 0.20f, y0) *
                            (1.0f - smoothstep(0.48f, 0.86f, y0)) *
                            (0.28f + 0.72f * (1.0f - y0))
                    }
                    if (overPull > 0.002f && y0 > 0.05f) {
                        yAdj *= (1.0f - overPull * smoothstep(0.06f, 0.55f, y0))
                    }
                    if (hiTrim > 0.002f && y0 > 0.62f) {
                        yAdj -= hiTrim * smoothstep(0.62f, 0.96f, y0) * (y0 - 0.58f)
                    }
                    yAdj = yAdj.coerceIn(0.0f, 1.0f)
                    val expScale = if (y0 > 0.002f) (yAdj / y0).coerceIn(0.68f, 1.48f) else 1.0f
                    var r = (r0 * expScale).coerceIn(0.0f, 1.0f)
                    var g = (g0 * expScale).coerceIn(0.0f, 1.0f)
                    var b = (b0 * expScale).coerceIn(0.0f, 1.0f)
                    if (hiTrim > 0.02f && y0 > 0.82f) {
                        val desat = 0.25f * hiTrim * smoothstep(0.82f, 0.98f, y0)
                        r += (yAdj - r) * desat
                        g += (yAdj - g) * desat
                        b += (yAdj - b) * desat
                    }

                    // Stage 2: Fused 3 -> 24 (ReLU) -> 16 (ReLU) -> 3 (residual + fastTanh * 0.25)
                    for (j in 0 until 24) {
                        val v = r * w1[j] + g * w1[24 + j] + b * w1[48 + j] + baseBias1[j]
                        h1[j] = if (v > 0.0f) v else 0.0f
                    }

                    for (m in 0 until 16) {
                        var sum = b2[m]
                        var idx = m
                        for (j in 0 until 24) {
                            val a = h1[j]
                            if (a != 0.0f) sum += a * w2[idx]
                            idx += 16
                        }
                        h2[m] = if (sum > 0.0f) sum else 0.0f
                    }

                    var z0 = b30
                    var z1 = b31
                    var z2 = b32
                    var w3Idx = 0
                    for (m in 0 until 16) {
                        val a = h2[m]
                        if (a != 0.0f) {
                            z0 += a * w3[w3Idx]
                            z1 += a * w3[w3Idx + 1]
                            z2 += a * w3[w3Idx + 2]
                        }
                        w3Idx += 3
                    }

                    out[d4] = (r + fastTanh(z0) * 0.25f).coerceIn(0.0f, 1.0f)
                    out[d4 + 1] = (g + fastTanh(z1) * 0.25f).coerceIn(0.0f, 1.0f)
                    out[d4 + 2] = (b + fastTanh(z2) * 0.25f).coerceIn(0.0f, 1.0f)
                    out[d4 + 3] = 1.0f
                    d4 += 4
                }
            }
        }

        return CubePayload(dim, out)
    }

    /** Convenience helper building and uploading the adaptive 17^3 cube directly to GPU. */
    fun buildAdaptiveLut3D(gpu: Gpu, mode: Int, stats: LunaSceneStats): Lut3D? =
        buildAdaptiveCube(mode, stats)?.uploadLut3D(gpu)

    companion object {
        const val MODE_NONE = 0
        const val MODE_CINEMA = 1
        const val MODE_VIBRANT = 2
        const val MODE_REAL = 3

        val shared: LunaAiEngine by lazy { LunaAiEngine() }

        /** Exact EV100 formula (`LunaAiEngine.ev100`). */
        fun ev100(aperture: Double, exposureSec: Double, iso: Double): Double {
            val ap = max(1.0, aperture)
            val exp = max(1e-5, exposureSec)
            val isoClamped = max(25.0, iso)
            return log2((ap * ap) / exp) - log2(isoClamped / 100.0)
        }

        /** Exact scene tiering (`LunaAiEngine.sceneTier`). */
        fun sceneTier(ev100: Double, iso: Double): SceneTier = when {
            ev100 >= 8.5 && iso <= 160.0 -> SceneTier.DAYLIGHT
            ev100 >= 5.5 && iso <= 380.0 -> SceneTier.INDOOR
            ev100 >= 2.5 && iso <= 1500.0 -> SceneTier.DIM
            else -> SceneTier.DARK
        }
    }
}
