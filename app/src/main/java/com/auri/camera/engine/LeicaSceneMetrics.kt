package com.auri.camera.engine

import com.auri.camera.gpu.GpuImage
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Full-image coordinate frame for horizontal strip/tile processing (>16 MP).
 *
 * When processing a whole image, `tileOriginX == 0`, `tileOriginY == 0`,
 * `fullWidth == image.width`, and `fullHeight == image.height`.
 */
data class StripRegion(
    val tileOriginX: Int = 0,
    val tileOriginY: Int = 0,
    val fullWidth: Int,
    val fullHeight: Int
) {
    init {
        require(fullWidth > 0 && fullHeight > 0) {
            "StripRegion full dimensions must be positive, got ${fullWidth}x${fullHeight}"
        }
    }

    companion object {
        fun full(image: GpuImage): StripRegion =
            StripRegion(0, 0, image.width, image.height)
    }
}

/**
 * Scene statistics and verbatim FilmTone / LeicaDaylight scalar formulas from `LeicaApkEngine.swift`
 * (ported from `leica.apk` `classes11.dex` and `classes13.dex`).
 */
data class LeicaSceneMetrics(
    val p10: Float = 0.08f,
    val p50: Float = 0.45f,
    val p998: Float = 0.96f,
    val estimatedCCT: Float = 5200.0f,
    val estimatedLux: Float = 400.0f,
    val wbGainR: Float = 1.0f,
    val wbGainG: Float = 1.0f,
    val wbGainB: Float = 1.0f,
    val isDaylight: Boolean = true,
    val isIndoor: Boolean = false,
    val iso: Float = 100.0f,
    val exposureSec: Double = 1.0 / 120.0,
    val dynamicRange: Float = 30.0f
) {
    /** Exact LeicaDaylight.finish HDR gainmap ratioMax (`classes13.dex`). */
    val hdrGainmapRatioMax: Float
        get() = if (isIndoor) 1.0f else 1.06f

    companion object {
        private val INV_LN_2 = 1.0 / ln(2.0)

        fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            if (edge1 == edge0) return if (x >= edge1) 1.0f else 0.0f
            val t = max(0.0f, min(1.0f, (x - edge0) / (edge1 - edge0)))
            return t * t * (3.0f - 2.0f * t)
        }

        /** Exact `FilmTone.denoise(iso)` from `classes11.dex`. */
        fun filmDenoise(iso: Float): Float {
            if (!iso.isFinite() || iso <= 0.0f) return 0.0f
            return smoothstep(400.0f, 2400.0f, iso)
        }

        /** Exact `FilmTone.detailStrength(hist, iso)` from `classes11.dex`. */
        fun filmDetailStrength(p50: Float, iso: Float): Float {
            val sIso = if (iso.isFinite() && iso > 0.0f) smoothstep(400.0f, 1600.0f, iso) else 0.40f
            return (1.0f - sIso) * 0.12f * smoothstep(0.08f, 0.35f, p50)
        }

        /** Exact `FilmTone.gamma(hist, iso)` from `classes11.dex`. */
        fun filmGamma(p50: Float, iso: Float): Float {
            val darkF = 1.0f - smoothstep(0.18f, 0.55f, p50)
            val isoF = if (iso.isFinite() && iso > 0.0f) smoothstep(200.0f, 1600.0f, iso) else 0.0f
            return 1.08f + darkF * (0.14f - 0.07f * isoF)
        }

        /** Exact `FilmTone.whitePoint(hist)` from `classes11.dex`. */
        fun filmWhitePoint(p10: Float, p998: Float): Float {
            if (p998 >= 0.82f && p998 < 0.98f && (p998 - p10) >= 0.25f) {
                return max(0.90f, p998 + 0.015f)
            }
            return 1.0f
        }

        /**
         * Exact `LeicaDaylight.isDaylight(iso, expNs)` from `classes13.dex`:
         * `iso in 1..64 && expNs in 1..12_000_000` (12 ms).
         */
        fun daylightFlag(iso: Float, exposureSec: Double): Boolean {
            val expNs = (exposureSec * 1_000_000_000.0).roundToLong()
            return iso > 0.0f && iso <= 64.0f && expNs > 0L && expNs <= 12_000_000L
        }

        /**
         * Exact `LeicaDaylight.isIndoor(iso, expNs)` from `classes13.dex`:
         * `iso >= 160 || expNs >= 12_000_000`.
         */
        fun indoorFlag(iso: Float, exposureSec: Double): Boolean {
            val expNs = (exposureSec * 1_000_000_000.0).roundToLong()
            return iso >= 160.0f || expNs >= 12_000_000L
        }

        /**
         * Verbatim photographic EV100 formula matching `LunaAiEngine.ev100` in iOS.
         * Defined here so Lane 1 has no compile dependency on Lane 2's `LunaAiEngine`.
         */
        fun ev100(aperture: Double, exposureSec: Double, iso: Double): Double {
            val ap = max(1.0, aperture)
            val exp = max(1e-5, exposureSec)
            val isoClamped = max(25.0, iso)
            return ln((ap * ap) / exp) * INV_LN_2 - ln(isoClamped / 100.0) * INV_LN_2
        }

        /**
         * Clamps [v] to `[0, 1]` and rounds to 8-bit UNORM (`round(v * 255) / 255`),
         * matching iOS `CIContext.render(..., format: .RGBA8)` + `/ 255.0`.
         */
        fun quantize8Bit(v: Float): Float =
            floor(v.coerceIn(0.0f, 1.0f) * 255.0f + 0.5f) / 255.0f

        /**
         * Pure-CPU histogram + neutral CCT + exposure lux scene analyzer operating on packed RGBA
         * float samples (`pixelCount * 4` floats; clamped to `[0, 1]` and rounded to 8 bits to
         * match iOS `LeicaApkEngine.analyzeScene` RGBA8 readback).
         */
        fun analyzeRgbaFloats(
            rgba: FloatArray,
            pixelCount: Int,
            iso: Float,
            exposureSec: Double = 1.0 / 120.0,
            aperture: Double = 1.8
        ): LeicaSceneMetrics {
            if (pixelCount <= 0 || rgba.size < pixelCount * 4) return LeicaSceneMetrics()
            val hist = IntArray(256)
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            var neutralCnt = 0

            for (i in 0 until pixelCount) {
                val p = i * 4
                val r = quantize8Bit(rgba[p])
                val g = quantize8Bit(rgba[p + 1])
                val b = quantize8Bit(rgba[p + 2])
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val bin = (y * 255.0f).toInt().coerceIn(0, 255)
                hist[bin]++

                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if (y > 0.10f && y < 0.88f && (mx - mn) < 0.30f) {
                    sumR += r.toDouble()
                    sumG += g.toDouble()
                    sumB += b.toDouble()
                    neutralCnt++
                }
            }
            return finalizeSceneMetrics(hist, pixelCount, sumR, sumG, sumB, neutralCnt, iso, exposureSec, aperture)
        }

        /**
         * Pure-CPU variant operating on packed unsigned RGBA8 bytes (`pixelCount * 4` bytes),
         * matching iOS `ciContext.render(..., format: .RGBA8)` verbatim.
         */
        fun analyzeRgbaBytes(
            rgba: ByteArray,
            pixelCount: Int,
            iso: Float,
            exposureSec: Double = 1.0 / 120.0,
            aperture: Double = 1.8
        ): LeicaSceneMetrics {
            if (pixelCount <= 0 || rgba.size < pixelCount * 4) return LeicaSceneMetrics()
            val hist = IntArray(256)
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            var neutralCnt = 0
            for (i in 0 until pixelCount) {
                val p = i * 4
                val r = (rgba[p].toInt() and 0xFF).toFloat() / 255.0f
                val g = (rgba[p + 1].toInt() and 0xFF).toFloat() / 255.0f
                val b = (rgba[p + 2].toInt() and 0xFF).toFloat() / 255.0f
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val bin = (y * 255.0f).toInt().coerceIn(0, 255)
                hist[bin]++

                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if (y > 0.10f && y < 0.88f && (mx - mn) < 0.30f) {
                    sumR += r.toDouble()
                    sumG += g.toDouble()
                    sumB += b.toDouble()
                    neutralCnt++
                }
            }
            return finalizeSceneMetrics(hist, pixelCount, sumR, sumG, sumB, neutralCnt, iso, exposureSec, aperture)
        }

        private fun finalizeSceneMetrics(
            hist: IntArray,
            n: Int,
            sumR: Double,
            sumG: Double,
            sumB: Double,
            neutralCnt: Int,
            iso: Float,
            exposureSec: Double,
            aperture: Double
        ): LeicaSceneMetrics {
            fun pct(frac: Float): Float {
                val target = (n.toFloat() * frac).toInt()
                var acc = 0
                for (v in 0 until 256) {
                    acc += hist[v]
                    if (acc >= target) return v.toFloat() / 255.0f
                }
                return 1.0f
            }

            val p05 = max(0.005f, pct(0.05f))
            val p10 = pct(0.10f)
            val p50 = pct(0.50f)
            val p95 = pct(0.95f)
            val p998 = pct(0.998f)
            val dr = max(1.0f, min(300.0f, (p95 / p05) * 4.0f))

            var cct = 5200.0f
            var wbR = 1.0f
            var wbB = 1.0f
            if (neutralCnt >= 16 && sumR > 0.01 && sumB > 0.01 && sumG > 0.01) {
                val mr = (sumR / neutralCnt.toDouble()).toFloat()
                val mg = (sumG / neutralCnt.toDouble()).toFloat()
                val mb = (sumB / neutralCnt.toDouble()).toFloat()
                val rbRatio = mr / max(mb, 0.01f)
                cct = max(2400.0f, min(9000.0f, 5200.0f / max(0.50f, min(2.0f, rbRatio))))
                wbR = max(0.92f, min(1.08f, (mg / max(mr, 0.01f)).toDouble().pow(0.18).toFloat()))
                wbB = max(0.92f, min(1.08f, (mg / max(mb, 0.01f)).toDouble().pow(0.18).toFloat()))
            }

            val ev = ev100(aperture = aperture, exposureSec = exposureSec, iso = iso.toDouble())
            val estLux = max(1.0, min(100_000.0, 2.5 * 2.0.pow(ev))).toFloat()
            val isDay = daylightFlag(iso = iso, exposureSec = exposureSec)
            val isInd = indoorFlag(iso = iso, exposureSec = exposureSec)

            return LeicaSceneMetrics(
                p10 = p10,
                p50 = p50,
                p998 = p998,
                estimatedCCT = cct,
                estimatedLux = estLux,
                wbGainR = wbR,
                wbGainG = 1.0f,
                wbGainB = wbB,
                isDaylight = isDay,
                isIndoor = isInd,
                iso = iso,
                exposureSec = exposureSec,
                dynamicRange = dr
            )
        }
    }
}
