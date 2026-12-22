package com.auri.camera.engine

import android.content.Context
import android.content.res.AssetManager
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.Lut3D
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Port of `SceneColorTransferAndReferenceEngine` (`LeicaReferenceAndTone.swift` lines 396-642).
 *
 * Loads `leica_engine/scene-transfer.bin` (`LCT1` + optional `LCR1`) and
 * `leica_engine/leica-color-v3.rgb` (`5 * 33^3 * 3`), extracts the 11-element feature vector on a
 * 32x32 frame sample, finds the nearest-2 records with inverse-squared weighting, and builds an
 * adaptive 33^3 3D LUT on the CPU with zero per-voxel boxing and reusable scratch buffers.
 */
class SceneColorTransferAndReferenceEngine private constructor(
    private val modes: IntArray,
    private val model: Array<FloatArray>,
    val region: FloatArray?,
    private val refLuts: ByteArray?
) {
    private class ScratchBuffers {
        val samplePixels = IntArray(SAMPLE_W * SAMPLE_H)
        val origSample = ByteArray(SAMPLE_W * SAMPLE_H * 4)
        val refSample = ByteArray(SAMPLE_W * SAMPLE_H * 4)
        val ys = FloatArray(SAMPLE_W * SAMPLE_H)
        val rDiff = FloatArray(SAMPLE_W * SAMPLE_H)
        val bDiff = FloatArray(SAMPLE_W * SAMPLE_H)
        val origFeats = FloatArray(11)
        val refFeats = FloatArray(11)
        val record = FloatArray(47)
        val qx = FloatArray(7)
        val qy = FloatArray(7)
        val curve = FloatArray(256)
        val cubeFloats = FloatArray(LUT_DIM * LUT_DIM * LUT_DIM * 4)
        val uploadBuf: ByteBuffer =
            ByteBuffer.allocateDirect(LUT_DIM * LUT_DIM * LUT_DIM * 16).order(ByteOrder.nativeOrder())
    }

    private val scratchLocal = ThreadLocal.withInitial { ScratchBuffers() }

    private val cacheLock = Any()
    private var cachedMode: Int = -1
    private var cachedLut: Lut3D? = null
    private var lastBuildNanos: Long = 0L

    val isLoaded: Boolean get() = refLuts != null && model.isNotEmpty()
    val modelCount: Int get() = model.size

    /**
     * Exact `M9ReferenceTone.profile(iso, expNs, cct)` from classes11.dex / iOS.
     */
    fun selectProfile(metrics: LeicaSceneMetrics): Int =
        selectProfile(metrics.estimatedCCT, metrics.isDaylight)

    fun selectProfile(estimatedCCT: Float, isDaylight: Boolean): Int {
        val cct = estimatedCCT.roundToInt()
        if (cct in 2000 until 3400) return 3
        if (cct in 3400 until 4800) return 2
        if (isDaylight) return 0
        return 1
    }

    /**
     * Exact `SceneColorTransfer.features(samples)` 11-element feature vector.
     */
    fun extractFeatures(rgba: ByteArray): FloatArray {
        val out = FloatArray(11)
        val scratch = scratchLocal.get()!!
        extractFeaturesInto(rgba, rgba.size / 4, scratch, out)
        return out
    }

    private fun extractFeaturesInto(
        rgba: ByteArray,
        n: Int,
        scratch: ScratchBuffers,
        feats: FloatArray
    ) {
        Arrays.fill(feats, 0.0f)
        if (n <= 0) return

        val ys = if (n <= scratch.ys.size) scratch.ys else FloatArray(n)
        val rDiff = if (n <= scratch.rDiff.size) scratch.rDiff else FloatArray(n)
        val bDiff = if (n <= scratch.bDiff.size) scratch.bDiff else FloatArray(n)
        var diffCount = 0

        for (i in 0 until n) {
            val p = i * 4
            val r = (rgba[p].toInt() and 0xFF) * INV_255
            val g = (rgba[p + 1].toInt() and 0xFF) * INV_255
            val b = (rgba[p + 2].toInt() and 0xFF) * INV_255
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            ys[i] = y

            // Inline rgbToHsv (zero allocation)
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val d = mx - mn
            val s = if (mx > 1e-6f) d / mx else 0.0f
            var h = 0.0f
            if (d > 1e-6f) {
                h = when (mx) {
                    r -> 60.0f * (((g - b) / d) % 6.0f)
                    g -> 60.0f * (((b - r) / d) + 2.0f)
                    else -> 60.0f * (((r - g) / d) + 4.0f)
                }
                if (h < 0.0f) h += 360.0f
            }

            if (s >= 0.25f) feats[9] += 1.0f
            if (s < 0.25f && y > 0.08f && y < 0.85f) {
                rDiff[diffCount] = r - y
                bDiff[diffCount] = b - y
                diffCount++
            }
            if (h >= 10.0f && h <= 75.0f && s > 0.20f) feats[7] += 1.0f
            if (h >= 180.0f && h <= 265.0f && s > 0.20f) feats[8] += 1.0f
            if (y < 0.12549f) feats[10] += 1.0f
        }

        Arrays.sort(ys, 0, n)
        for (qIdx in 0 until 5) {
            val pos = ((n - 1).toFloat() * QUANTILES[qIdx]).toInt().coerceIn(0, n - 1)
            feats[qIdx] = ys[pos]
        }
        if (diffCount > 20) {
            Arrays.sort(rDiff, 0, diffCount)
            Arrays.sort(bDiff, 0, diffCount)
            feats[5] = rDiff[diffCount / 2]
            feats[6] = bDiff[diffCount / 2]
        }
        val invN = 1.0f / n.toFloat()
        for (k in 7 until 11) feats[k] *= invN
    }

    /**
     * Pure-CPU adaptive 33^3 LUT builder matching iOS `applyAdaptiveReferenceTone` math verbatim.
     *
     * [origSampleRgba] must hold `32 * 32 * 4` sRGB RGBA8 bytes. Returns a freshly copied
     * [CubePayload] suitable for tests or caching.
     */
    fun buildAdaptiveCube(origSampleRgba: ByteArray, styleMode: Int): CubePayload? {
        if (refLuts == null || model.isEmpty()) return null
        require(origSampleRgba.size >= SAMPLE_W * SAMPLE_H * 4) {
            "origSampleRgba requires at least ${SAMPLE_W * SAMPLE_H * 4} bytes"
        }
        val scratch = scratchLocal.get()!!
        val clampedMode = styleMode.coerceIn(0, 4)
        buildAdaptiveCubeIntoScratch(origSampleRgba, clampedMode, scratch)
        return CubePayload(LUT_DIM, scratch.cubeFloats.copyOf())
    }

    /**
     * Exact `M9ReferenceTone.renderAdaptive`: builds an adaptive 33^3 RGB LUT by blending
     * `leica-color-v3.rgb` with `scene-transfer.bin` `Plan`, then applies it via `CiOps.colorCube`.
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     * Pass [forcedProfile] in `0..4` to render exact Leica Color V3 modes (`lv3_1..lv3_5`).
     * When [input] is a strip, pass a sample of the whole picture as [statsSource].
     */
    fun applyAdaptiveReferenceTone(
        gpu: Gpu,
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        strength: Double = 0.60,
        isPreview: Boolean = false,
        forcedProfile: Int? = null,
        statsSource: GpuImage = input
    ): GpuImage {
        if (strength <= 0.005 || refLuts == null || model.isEmpty() || input.width <= 4 || input.height <= 4) {
            return CiOps.copy(gpu, input)
        }
        val styleMode = forcedProfile?.coerceIn(0, 4) ?: selectProfile(metrics)

        if (isPreview) {
            val now = System.nanoTime()
            val cached: Lut3D? = synchronized(cacheLock) {
                if (cachedMode == styleMode && (now - lastBuildNanos) < PREVIEW_CACHE_TTL_NS) {
                    cachedLut
                } else {
                    null
                }
            }
            if (cached != null && !cached.isClosed) {
                return CiOps.colorCube(gpu, input, cached, strength.toFloat())
            }
        }

        val scratch = scratchLocal.get()!!
        sampleInputTo32x32Rgba(gpu, statsSource, scratch)
        buildAdaptiveCubeIntoScratch(scratch.origSample, styleMode, scratch)

        // Upload reusing direct ByteBuffer (zero per-call direct buffer allocation)
        val uploadBuf = scratch.uploadBuf
        uploadBuf.clear()
        uploadBuf.asFloatBuffer().put(scratch.cubeFloats)
        uploadBuf.rewind()
        val lut = gpu.lut3d(LUT_DIM, uploadBuf)

        return if (isPreview) {
            val oldLut: Lut3D?
            synchronized(cacheLock) {
                oldLut = cachedLut
                cachedMode = styleMode
                cachedLut = lut
                lastBuildNanos = System.nanoTime()
            }
            oldLut?.close()
            CiOps.colorCube(gpu, input, lut, strength.toFloat())
        } else {
            lut.use { CiOps.colorCube(gpu, input, it, strength.toFloat()) }
        }
    }

    /** Releases any cached preview 3D LUT texture. */
    fun releaseGpuCache() {
        val old = synchronized(cacheLock) {
            val l = cachedLut
            cachedLut = null
            cachedMode = -1
            lastBuildNanos = 0L
            l
        }
        old?.close()
    }

    private fun sampleInputTo32x32Rgba(gpu: Gpu, input: GpuImage, scratch: ScratchBuffers) {
        probeBilinearToRgbaBytes(
            gpu = gpu,
            input = input,
            dstW = SAMPLE_W,
            dstH = SAMPLE_H,
            dstRgba = scratch.origSample,
            pixelScratch = scratch.samplePixels
        )
    }

    private fun buildAdaptiveCubeIntoScratch(
        origSample: ByteArray,
        styleMode: Int,
        scratch: ScratchBuffers
    ) {
        val rawRef = refLuts!!
        val modeBaseOff = styleMode * REF_MODE_STRIDE
        val refSample = scratch.refSample
        val samplePixels = SAMPLE_W * SAMPLE_H

        // Build reference-graded sample for Plan.<init> (origFeats vs refFeats)
        for (i in 0 until samplePixels) {
            val p = i * 4
            val ri = min(32, (((origSample[p].toInt() and 0xFF) * INV_255) * 32.0f).roundToInt())
            val gi = min(32, (((origSample[p + 1].toInt() and 0xFF) * INV_255) * 32.0f).roundToInt())
            val bi = min(32, (((origSample[p + 2].toInt() and 0xFF) * INV_255) * 32.0f).roundToInt())
            val off = modeBaseOff + ((ri * 33 + gi) * 33 + bi) * 3
            refSample[p] = rawRef[off]
            refSample[p + 1] = rawRef[off + 1]
            refSample[p + 2] = rawRef[off + 2]
            refSample[p + 3] = origSample[p + 3]
        }

        val origFeats = scratch.origFeats
        val refFeats = scratch.refFeats
        extractFeaturesInto(origSample, samplePixels, scratch, origFeats)
        extractFeaturesInto(refSample, samplePixels, scratch, refFeats)

        // Exact SceneColorTransfer$Plan nearest-2 record search & inverse-squared weighting
        var bestIdx = 0
        var secondIdx = 0
        var bestDist = Float.MAX_VALUE
        var secondDist = Float.MAX_VALUE
        val numModels = model.size
        for (i in 0 until numModels) {
            val rec = model[i]
            var d = 0.0f
            for (k in 0 until 11) {
                val scale = if (k < 5) 0.20f else if (k < 7) 0.04f else 0.25f
                val diff = (origFeats[k] - rec[k]) / scale
                d += diff * diff
            }
            d /= 11.0f
            if (modes[i] != styleMode && styleMode != 4) d += 0.40f
            if (d < bestDist) {
                secondDist = bestDist
                secondIdx = bestIdx
                bestDist = d
                bestIdx = i
            } else if (d < secondDist) {
                secondDist = d
                secondIdx = i
            }
        }

        val confidence = if (bestDist < Float.MAX_VALUE) exp(-3.0f * bestDist) else 0.0f
        val w1 = 1.0f / ((bestDist + 0.04f) * (bestDist + 0.04f))
        val w2 = if (secondDist < Float.MAX_VALUE) {
            1.0f / ((secondDist + 0.04f) * (secondDist + 0.04f))
        } else {
            0.0f
        }
        val wSum = max(1e-12f, w1 + w2)
        val bestRec = model[bestIdx]
        val secondRec = model[secondIdx]
        val record = scratch.record
        for (k in 0 until 47) {
            record[k] = (bestRec[k] * w1 + secondRec[k] * w2) / wSum
        }

        // Exact quantile tone curve[256] construction
        val qx = scratch.qx
        val qy = scratch.qy
        qx[0] = 0.0f
        qx[6] = 1.0f
        qy[0] = 0.0f
        qy[6] = 1.0f
        for (k in 0 until 5) {
            qx[k + 1] = max(qx[k] + 0.001f, refFeats[k])
            val target = min(1.0f, origFeats[k] * record[11 + k])
            val v = refFeats[k] +
                (target - refFeats[k]) * confidence +
                (origFeats[k] - refFeats[k]) * (1.0f - confidence) * 0.65f
            qy[k + 1] = max(qy[k], min(1.0f, v))
        }
        val curve = scratch.curve
        for (i in 0 until 256) {
            val x = i * INV_255
            var seg = 0
            while (seg < 5 && x > qx[seg + 1]) seg++
            val t = ((x - qx[seg]) / max(1e-5f, qx[seg + 1] - qx[seg])).coerceIn(0.0f, 1.0f)
            curve[i] = qy[seg] + (qy[seg + 1] - qy[seg]) * t
        }

        val whiteEvidence = LeicaSceneMetrics.smoothstep(0.96f, 0.99f, origFeats[4])
        val isWarmProfile = (styleMode == 2 || styleMode == 3)
        val effectiveWhiteEvidence = if (isWarmProfile) 0.0f else whiteEvidence
        val hiStart = origFeats[3]
        val hiEnd = max(origFeats[4], hiStart + 0.05f)
        val conf60 = confidence * 0.60f
        val rec44 = record[44]
        val rec45 = record[45]
        val confRec46 = confidence * record[46]

        // Build 33^3 adaptive cube (B-major RGBA float32) with zero allocations inside the loop
        val cubeFloats = scratch.cubeFloats
        var dst = 0
        for (bi in 0 until LUT_DIM) {
            val ob = bi * INV_32
            for (gi in 0 until LUT_DIM) {
                val og = gi * INV_32
                for (ri in 0 until LUT_DIM) {
                    val or_ = ri * INV_32
                    val refOff = modeBaseOff + ((ri * 33 + gi) * 33 + bi) * 3
                    val rr = (rawRef[refOff].toInt() and 0xFF) * INV_255
                    val rg = (rawRef[refOff + 1].toInt() and 0xFF) * INV_255
                    val rb = (rawRef[refOff + 2].toInt() and 0xFF) * INV_255

                    val oy = 0.2126f * or_ + 0.7152f * og + 0.0722f * ob
                    val ry = 0.2126f * rr + 0.7152f * rg + 0.0722f * rb

                    // Original saturation (inline)
                    val oMx = max(or_, max(og, ob))
                    val oMn = min(or_, min(og, ob))
                    val os = if (oMx > 1e-6f) (oMx - oMn) / oMx else 0.0f

                    // Reference hue & saturation (inline)
                    val rMx = max(rr, max(rg, rb))
                    val rMn = min(rr, min(rg, rb))
                    val rD = rMx - rMn
                    val rs = if (rMx > 1e-6f) rD / rMx else 0.0f
                    var rh = 0.0f
                    if (rD > 1e-6f) {
                        rh = when (rMx) {
                            rr -> 60.0f * (((rg - rb) / rD) % 6.0f)
                            rg -> 60.0f * (((rb - rr) / rD) + 2.0f)
                            else -> 60.0f * (((rr - rg) / rD) + 4.0f)
                        }
                        if (rh < 0.0f) rh += 360.0f
                    }

                    // Apply Plan.curve to reference luma
                    val yPos = ry * 255.0f
                    val yIdx = yPos.toInt().coerceIn(0, 254)
                    var targetY = curve[yIdx] + (curve[yIdx + 1] - curve[yIdx]) * (yPos - yIdx.toFloat())

                    // White highlight preservation
                    val whiteKeep = effectiveWhiteEvidence *
                        LeicaSceneMetrics.smoothstep(0.60f, 0.85f, oy) *
                        (1.0f - LeicaSceneMetrics.smoothstep(0.08f, 0.22f, os))
                    targetY += whiteKeep * (max(targetY, oy) - targetY)

                    // Hue-sector parameter lookup (compute sector once for ch 0, 1, 2)
                    var idx0 = 6
                    var idx1 = 0
                    var c0 = -60.0f
                    var c1 = 0.0f
                    var found = false
                    for (k in 0 until 6) {
                        if (rh >= CENTERS[k] && rh < CENTERS[k + 1]) {
                            idx0 = k
                            idx1 = k + 1
                            c0 = CENTERS[k]
                            c1 = CENTERS[k + 1]
                            found = true
                            break
                        }
                    }
                    if (!found) {
                        if (rh >= CENTERS[6]) {
                            idx0 = 6
                            idx1 = 0
                            c0 = CENTERS[6]
                            c1 = 360.0f
                        } else {
                            idx0 = 6
                            idx1 = 0
                            c0 = CENTERS[6] - 360.0f
                            c1 = CENTERS[0]
                        }
                    }
                    val frac = ((rh - c0) / max(1e-5f, c1 - c0)).coerceIn(0.0f, 1.0f)
                    val invFrac = 1.0f - frac
                    val b0 = 16 + idx0 * 4
                    val b1 = 16 + idx1 * 4
                    val wt = record[b0 + 3] * invFrac + record[b1 + 3] * frac
                    val scaleW = conf60 * wt

                    val pHue = scaleW * (record[b0] * invFrac + record[b1] * frac)
                    val pSat = 1.0f + scaleW * ((record[b0 + 1] * invFrac + record[b1 + 1] * frac) - 1.0f)
                    val pLum = 1.0f + scaleW * ((record[b0 + 2] * invFrac + record[b1 + 2] * frac) - 1.0f)

                    val dHue = pHue * LeicaSceneMetrics.smoothstep(0.08f, 0.25f, rs)
                    var newH = (rh + dHue + 360.0f) % 360.0f
                    if (newH < 0.0f) newH += 360.0f
                    val newS = min(1.0f, rs * pSat)
                    val lMul = 1.0f + (pLum - 1.0f) * LeicaSceneMetrics.smoothstep(0.08f, 0.30f, rs)
                    targetY = (targetY * lMul).coerceIn(0.0f, 1.0f)

                    // Highlight shoulder guard
                    if (isWarmProfile) {
                        val hGuard = LeicaSceneMetrics.smoothstep(hiStart, hiEnd, oy) *
                            (1.0f - LeicaSceneMetrics.smoothstep(0.35f, 0.65f, os))
                        targetY -= max(0.0f, targetY - oy) * hGuard
                    }

                    // Inline hsvUnitToRgb(newH, newS)
                    val h6 = newH / 60.0f
                    val x = newS * (1.0f - abs((h6 % 2.0f) - 1.0f))
                    val m = 1.0f - newS
                    val ur: Float
                    val ug: Float
                    val ub: Float
                    when (h6.toInt() % 6) {
                        0 -> { ur = newS + m; ug = x + m; ub = m }
                        1 -> { ur = x + m; ug = newS + m; ub = m }
                        2 -> { ur = m; ug = newS + m; ub = x + m }
                        3 -> { ur = m; ug = x + m; ub = newS + m }
                        4 -> { ur = x + m; ug = m; ub = newS + m }
                        else -> { ur = newS + m; ug = m; ub = x + m }
                    }

                    val uy = max(1e-5f, 0.2126f * ur + 0.7152f * ug + 0.0722f * ub)
                    val sc = targetY / uy
                    var dr = ur * sc - targetY
                    var dg = ug * sc - targetY
                    var db = ub * sc - targetY

                    // Neutral color balance transfer from record[44..46]
                    val neuW = (1.0f - LeicaSceneMetrics.smoothstep(0.10f, 0.30f, os)) *
                        (1.0f - LeicaSceneMetrics.smoothstep(hiStart, hiEnd, oy)) *
                        confRec46
                    val tr = rec44 * targetY
                    val tb = rec45 * targetY
                    val tg = -(0.2126f * tr + 0.0722f * tb) / 0.7152f
                    dr += (tr - dr) * neuW
                    dg += (tg - dg) * neuW
                    db += (tb - db) * neuW

                    // Clamp gamut preserving luma (zero allocation)
                    var gScale = 1.0f
                    if (dr > 0.0f) gScale = min(gScale, (1.0f - targetY) / dr)
                    else if (dr < 0.0f) gScale = min(gScale, -targetY / dr)
                    if (dg > 0.0f) gScale = min(gScale, (1.0f - targetY) / dg)
                    else if (dg < 0.0f) gScale = min(gScale, -targetY / dg)
                    if (db > 0.0f) gScale = min(gScale, (1.0f - targetY) / db)
                    else if (db < 0.0f) gScale = min(gScale, -targetY / db)

                    cubeFloats[dst] = (targetY + dr * gScale).coerceIn(0.0f, 1.0f)
                    cubeFloats[dst + 1] = (targetY + dg * gScale).coerceIn(0.0f, 1.0f)
                    cubeFloats[dst + 2] = (targetY + db * gScale).coerceIn(0.0f, 1.0f)
                    cubeFloats[dst + 3] = 1.0f
                    dst += 4
                }
            }
        }
    }

    companion object {
        private const val SAMPLE_W = 32
        private const val SAMPLE_H = 32
        private const val LUT_DIM = 33
        private const val REF_MODE_STRIDE = 33 * 33 * 33 * 3
        private const val EXPECTED_REF_BYTES = 5 * REF_MODE_STRIDE
        private const val PREVIEW_CACHE_TTL_NS = 500_000_000L
        private const val INV_255 = 1.0f / 255.0f
        private const val INV_32 = 1.0f / 32.0f

        private val QUANTILES = floatArrayOf(0.05f, 0.25f, 0.50f, 0.75f, 0.95f)
        private val CENTERS = floatArrayOf(0.0f, 32.0f, 60.0f, 115.0f, 180.0f, 225.0f, 300.0f)

        @Volatile
        private var instance: SceneColorTransferAndReferenceEngine? = null

        fun getInstance(context: Context): SceneColorTransferAndReferenceEngine {
            return instance ?: synchronized(this) {
                instance ?: fromAssets(context.applicationContext.assets).also { instance = it }
            }
        }

        fun fromAssets(assets: AssetManager): SceneColorTransferAndReferenceEngine {
            val transferBytes = try {
                assets.open("leica_engine/scene-transfer.bin").use { it.readBytes() }
            } catch (_: IOException) {
                null
            }
            val refBytes = try {
                assets.open("leica_engine/leica-color-v3.rgb").use { it.readBytes() }
            } catch (_: IOException) {
                null
            }
            return fromRawBytes(transferBytes, refBytes)
        }

        fun fromRawBytes(
            sceneTransferBytes: ByteArray?,
            refColorV3Bytes: ByteArray?
        ): SceneColorTransferAndReferenceEngine {
            var loadedModes = IntArray(0)
            var loadedModel = emptyArray<FloatArray>()
            var loadedRegion: FloatArray? = null

            if (sceneTransferBytes != null && sceneTransferBytes.size >= 8) {
                var pos = 0
                fun readI32BE(): Int {
                    if (pos + 4 > sceneTransferBytes.size) return 0
                    val v = ((sceneTransferBytes[pos].toInt() and 0xFF) shl 24) or
                        ((sceneTransferBytes[pos + 1].toInt() and 0xFF) shl 16) or
                        ((sceneTransferBytes[pos + 2].toInt() and 0xFF) shl 8) or
                        (sceneTransferBytes[pos + 3].toInt() and 0xFF)
                    pos += 4
                    return v
                }

                fun readF32BE(): Float = Float.fromBits(readI32BE())

                val magic = readI32BE()
                if (magic == 0x4C435431) { // "LCT1"
                    val count = readI32BE()
                    if (count in 1..100) {
                        loadedModes = IntArray(count)
                        loadedModel = Array(count) { FloatArray(47) }
                        for (i in 0 until count) {
                            loadedModes[i] = readI32BE()
                            val rec = loadedModel[i]
                            for (j in 0 until 47) rec[j] = readF32BE()
                        }
                        if (pos + 4 <= sceneTransferBytes.size) {
                            val rMagic = readI32BE()
                            if (rMagic == 0x4C435231) { // "LCR1"
                                val reg = FloatArray(23)
                                for (j in 0 until 23) reg[j] = readF32BE()
                                loadedRegion = reg
                            }
                        }
                    }
                }
            }

            val validRef = if (refColorV3Bytes != null && refColorV3Bytes.size == EXPECTED_REF_BYTES) {
                refColorV3Bytes
            } else {
                null
            }

            return SceneColorTransferAndReferenceEngine(
                modes = loadedModes,
                model = loadedModel,
                region = loadedRegion,
                refLuts = validRef
            )
        }
    }
}
