package com.auri.camera.raw

import com.auri.camera.gpu.Point2F
import com.auri.camera.gpu.ToneCurveSpline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Independent pure-Kotlin CPU reference implementation of the RAW pipeline stages for:
 * 1. Pure-JVM unit testing of Bayer unpacking, all 4 CFA layouts, correction, edge-directed
 *    demosaic, highlight recovery, color matrices, HDR+ alignment/merge, and style controls.
 * 2. Cross-checking GPU GLSL compute shaders against an independent Kotlin implementation.
 *
 * Operates on small test images only (never called on full-resolution camera frames in production).
 */
internal object RawReferenceCpu {

    /**
     * Unpacks [frame] active area into normalized signed linear Bayer `FloatArray(activeW * activeH)`.
     */
    fun unpackNormalizedBayer(frame: RawFrame): FloatArray {
        val w = frame.activeWidth
        val h = frame.activeHeight
        val out = FloatArray(w * h)
        val bl = RawHdrMerger.shiftedBlackLevel(frame.meta.blackLevel, frame.activeArray.left, frame.activeArray.top)
        val lin = frame.meta.linearizationTable
        val dH = frame.meta.blackLevelDeltaH
        val dV = frame.meta.blackLevelDeltaV
        val white = frame.meta.whiteLevel
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dn = frame.readRawDn(frame.activeArray.left + x, frame.activeArray.top + y)
                val v = if (lin != null && lin.isNotEmpty()) {
                    lin[dn.coerceIn(0, lin.lastIndex)]
                } else {
                    dn.toFloat()
                }
                val pos = ((y and 1) shl 1) or (x and 1)
                var black = bl[pos]
                if (dH != null && dH.isNotEmpty()) black += dH[x.coerceIn(0, dH.lastIndex)]
                if (dV != null && dV.isNotEmpty()) black += dV[y.coerceIn(0, dV.lastIndex)]
                out[y * w + x] = (v - black) / max(1f, white - black)
            }
        }
        return out
    }

    /** Stage 1: Hot/dead pixel repair, LSC `(R, G_even, G_odd, B)`, WB gains (signed values preserved). */
    fun correctBayer(
        bayer: FloatArray,
        w: Int,
        h: Int,
        cfa: CfaPattern,
        meta: RawMeta,
        color: RawColorScience.ResolvedColor,
        mergedCount: Int = 1,
        despeckle: Float = 0f,
        enableHotPixel: Boolean = true
    ): FloatArray {
        val out = FloatArray(w * h)
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null
        val np = meta.effectiveNoiseProfile()
        val invSqrtN = 1f / sqrt(max(1, mergedCount).toFloat())
        val explicitBad = HashSet<Long>()
        meta.hotPixels?.let { hp ->
            var i = 0
            while (i + 1 < hp.size) {
                explicitBad.add((hp[i].toLong() shl 32) or (hp[i + 1].toLong() and 0xFFFFFFFFL))
                i += 2
            }
        }

        fun fetch(x: Int, y: Int): Float = bayer[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]

        val nb = FloatArray(8)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val pos = cfa.cfaPos(x, y)
                val ch = cfa.rggbChannelAt(pos)
                val isGreen = (ch == 1 || ch == 2)
                var c = fetch(x, y)

                if (enableHotPixel || explicitBad.isNotEmpty()) {
                    if (isGreen) {
                        nb[0] = fetch(x - 1, y - 1); nb[1] = fetch(x + 1, y - 1)
                        nb[2] = fetch(x - 1, y + 1); nb[3] = fetch(x + 1, y + 1)
                        nb[4] = fetch(x - 2, y);     nb[5] = fetch(x + 2, y)
                        nb[6] = fetch(x, y - 2);     nb[7] = fetch(x, y + 2)
                    } else {
                        nb[0] = fetch(x - 2, y - 2); nb[1] = fetch(x, y - 2); nb[2] = fetch(x + 2, y - 2)
                        nb[3] = fetch(x - 2, y);                               nb[4] = fetch(x + 2, y)
                        nb[5] = fetch(x - 2, y + 2); nb[6] = fetch(x, y + 2); nb[7] = fetch(x + 2, y + 2)
                    }
                    nb.sort()
                    val mn = nb[0]
                    val mx = nb[7]
                    val med = 0.5f * (nb[3] + nb[4])
                    val isExp = explicitBad.contains((x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL))
                    val sCoef = np[pos * 2]
                    val oCoef = np[pos * 2 + 1]
                    val sig = sqrt(max(sCoef * max(med, 0f) + oCoef, 1e-8f)) * invSqrtN
                    val scale = 1f - 0.5f * despeckle.coerceIn(0f, 1f)
                    val thresh = max(0.06f, max(0.30f * max(mx, 0f), 6.5f * sig)) * scale
                    if (isExp || (enableHotPixel && (c > mx + thresh || (mn > 0.08f && c < mn - thresh)))) {
                        c = med
                    }
                }

                // Preserve signed linear values (negative read noise stays unbiased for nightRaw & pre-tone NR)
                var gain = color.wbGainsRggb[ch]
                if (lsc != null) {
                    val u = (x + 0.5f) / w.toFloat()
                    val v = (y + 0.5f) / h.toFloat()
                    gain *= lsc.sample(ch, u, v)
                }
                out[y * w + x] = c * gain
            }
        }
        return out
    }

    /** Stage 2: Edge-directed gradient-corrected demosaic (mirrors `raw_demosaic.comp`). */
    fun demosaic(bayer: FloatArray, w: Int, h: Int, cfa: CfaPattern): FloatArray {
        fun mirror(v: Int, n: Int): Int {
            var x = v
            if (x < 0) x = -x
            if (x >= n) x = 2 * (n - 1) - x
            return x.coerceIn(0, n - 1)
        }
        fun raw(x: Int, y: Int): Float = bayer[mirror(y, h) * w + mirror(x, w)]

        val gPlane = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val site = cfa.bayerSite(x, y)
                if (site == 1 || site == 2) {
                    gPlane[y * w + x] = raw(x, y)
                } else {
                    val c0 = raw(x, y)
                    val l1 = raw(x - 1, y); val r1 = raw(x + 1, y)
                    val u1 = raw(x, y - 1); val d1 = raw(x, y + 1)
                    val l2 = raw(x - 2, y); val r2 = raw(x + 2, y)
                    val u2 = raw(x, y - 2); val d2 = raw(x, y + 2)
                    val gE = r1 + 0.5f * (c0 - r2)
                    val gW = l1 + 0.5f * (c0 - l2)
                    val gN = u1 + 0.5f * (c0 - u2)
                    val gS = d1 + 0.5f * (c0 - d2)
                    val dE = abs(c0 - r2) + 0.5f * min(abs(r1 - raw(x + 2, y - 1)), abs(r1 - raw(x + 2, y + 1)))
                    val dW = abs(c0 - l2) + 0.5f * min(abs(l1 - raw(x - 2, y - 1)), abs(l1 - raw(x - 2, y + 1)))
                    val dN = abs(c0 - u2) + 0.5f * min(abs(u1 - raw(x - 1, y - 2)), abs(u1 - raw(x + 1, y - 2)))
                    val dS = abs(c0 - d2) + 0.5f * min(abs(d1 - raw(x - 1, y + 2)), abs(d1 - raw(x + 1, y + 2)))
                    val wE = 1f / (dE * dE * dE + 1e-7f)
                    val wW = 1f / (dW * dW * dW + 1e-7f)
                    val wN = 1f / (dN * dN * dN + 1e-7f)
                    val wS = 1f / (dS * dS * dS + 1e-7f)
                    gPlane[y * w + x] = (wE * gE + wW * gW + wN * gN + wS * gS) / (wE + wW + wN + wS)
                }
            }
        }

        fun gp(x: Int, y: Int): Float = gPlane[mirror(y, h) * w + mirror(x, w)]

        val rgb = FloatArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val site = cfa.bayerSite(x, y)
                val g = gPlane[y * w + x]
                var r = g
                var b = g
                when (site) {
                    1 -> {
                        r = g + 0.5f * ((raw(x - 1, y) - gp(x - 1, y)) + (raw(x + 1, y) - gp(x + 1, y)))
                        b = g + 0.5f * ((raw(x, y - 1) - gp(x, y - 1)) + (raw(x, y + 1) - gp(x, y + 1)))
                    }
                    2 -> {
                        b = g + 0.5f * ((raw(x - 1, y) - gp(x - 1, y)) + (raw(x + 1, y) - gp(x + 1, y)))
                        r = g + 0.5f * ((raw(x, y - 1) - gp(x, y - 1)) + (raw(x, y + 1) - gp(x, y + 1)))
                    }
                    else -> {
                        val sNW = raw(x - 1, y - 1); val sNE = raw(x + 1, y - 1)
                        val sSW = raw(x - 1, y + 1); val sSE = raw(x + 1, y + 1)
                        val gNW = gp(x - 1, y - 1);  val gNE = gp(x + 1, y - 1)
                        val gSW = gp(x - 1, y + 1);  val gSE = gp(x + 1, y + 1)
                        val dNWSE = abs(sNW - sSE) + abs(gNW - gSE)
                        val dNESW = abs(sNE - sSW) + abs(gNE - gSW)
                        val cdNWSE = 0.5f * ((sNW - gNW) + (sSE - gSE))
                        val cdNESW = 0.5f * ((sNE - gNE) + (sSW - gSW))
                        val w1 = 1f / (dNWSE * dNWSE + 1e-7f)
                        val w2 = 1f / (dNESW * dNESW + 1e-7f)
                        val opp = g + (w1 * cdNWSE + w2 * cdNESW) / (w1 + w2)
                        if (site == 0) {
                            r = raw(x, y); b = opp
                        } else {
                            b = raw(x, y); r = opp
                        }
                    }
                }
                val idx = (y * w + x) * 4
                rgb[idx + 0] = r
                rgb[idx + 1] = g
                rgb[idx + 2] = b
                rgb[idx + 3] = 1f
            }
        }
        return rgb
    }

    /**
     * Stage 1b + 3: Globally C1-continuous highlight recovery + CCM * postMergeGain
     * (mirrors `raw_color_highlight.comp`). Preserves signed linear values; gamut mapping and
     * non-negative clamping run at the tone/OETF stage in [denoiseAndGlobalTone].
     */
    fun colorAndHighlight(
        camRgb: FloatArray,
        w: Int,
        h: Int,
        meta: RawMeta,
        color: RawColorScience.ResolvedColor,
        @Suppress("UNUSED_PARAMETER") gamutMap: Boolean = false,
        highlightRecover: Boolean = true,
        exposureGain: Float = 1.0f
    ): FloatArray {
        val out = FloatArray(w * h * 4)
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null
        val wb = color.wbGainsRggb
        val wbG = 0.5f * (wb[1] + wb[2])
        val ccm = color.cameraWbToLinearSrgbRowMajor
        val postMergeGain = RawExposureMath.totalPostMergeLinearGain(
            meta.baselineExposure, meta.postRawSensitivityBoost, exposureGain
        )

        fun smoothstep(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = (y * w + x) * 4
                var r = camRgb[idx + 0]
                var g = camRgb[idx + 1]
                var b = camRgb[idx + 2]

                if (highlightRecover) {
                    var clipR = wb[0]; var clipG = wbG; var clipB = wb[3]
                    if (lsc != null) {
                        val u = (x + 0.5f) / w.toFloat()
                        val v = (y + 0.5f) / h.toFloat()
                        clipR *= lsc.sample(0, u, v)
                        clipG *= 0.5f * (lsc.sample(1, u, v) + lsc.sample(2, u, v))
                        clipB *= lsc.sample(3, u, v)
                    }
                    val wR = smoothstep(clipR * 0.76f, clipR, r)
                    val wG = smoothstep(clipG * 0.76f, clipG, g)
                    val wB = smoothstep(clipB * 0.76f, clipB, b)
                    val vMax = max(r, max(g, b))
                    r += (vMax - r) * wR
                    g += (vMax - g) * wG
                    b += (vMax - b) * wB
                }

                out[idx + 0] = (ccm[0] * r + ccm[1] * g + ccm[2] * b) * postMergeGain
                out[idx + 1] = (ccm[3] * r + ccm[4] * g + ccm[5] * b) * postMergeGain
                out[idx + 2] = (ccm[6] * r + ccm[7] * g + ccm[8] * b) * postMergeGain
                out[idx + 3] = 1f
            }
        }
        return out
    }

    /**
     * Pure-Kotlin reference of Stage 5a (propagated-noise multi-scale a-trous chroma NR + moire +
     * optional luma NR) + Stage 5b (gamut map + clamp + global tone + sRGB) + Process Zero curve
     * for independent GPU-vs-CPU verification.
     */
    fun denoiseAndGlobalTone(
        linRgb: FloatArray,
        w: Int,
        h: Int,
        meta: RawMeta,
        styleParams: RawStyleParams,
        mergedCount: Int = 1,
        color: RawColorScience.ResolvedColor = RawColorScience.resolveColor(meta),
        exposureGain: Float = 1.0f
    ): FloatArray {
        val np = meta.effectiveNoiseProfile()
        val postMergeGain = RawExposureMath.totalPostMergeLinearGain(
            meta.baselineExposure, meta.postRawSensitivityBoost, exposureGain
        )
        val propNoise = RawColorScience.propagateNoiseToYCoCg(np, meta.cfa, color, postMergeGain)
        val lsc = if (!meta.lensShadingApplied) meta.lensShading else null
        val invSqrtN = 1f / sqrt(max(1, mergedCount).toFloat())

        val doDn = styleParams.moireReductionAmount > 1e-5f ||
            styleParams.colorNoiseReductionAmount > 1e-5f ||
            styleParams.luminanceNoiseReductionAmount > 1e-5f

        var denoised = linRgb.copyOf()
        if (doDn) {
            val cNr = styleParams.colorNoiseReductionAmount
            val steps: IntArray
            val mixes: FloatArray
            when {
                cNr >= 0.30f -> {
                    steps = intArrayOf(1, 2, 4)
                    val m = min(1.0f, 0.82f + 0.30f * cNr)
                    mixes = floatArrayOf(m, m, m * 0.92f)
                }
                cNr > 1e-5f -> {
                    steps = intArrayOf(1, 2)
                    val m = (0.35f + 2.2f * cNr).coerceIn(0.45f, 0.85f)
                    mixes = floatArrayOf(m, m * 0.85f)
                }
                else -> {
                    steps = intArrayOf(1)
                    mixes = floatArrayOf(0f)
                }
            }

            fun smoothstep(e0: Float, e1: Float, x: Float): Float {
                val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
                return t * t * (3f - 2f * t)
            }
            fun toYcc(buf: FloatArray, idx: Int): FloatArray {
                val r = buf[idx]; val g = buf[idx + 1]; val b = buf[idx + 2]
                val co = 0.5f * (r - b)
                val tmp = b + co
                val cg = 0.5f * (g - tmp)
                return floatArrayOf(tmp + cg, co, cg)
            }
            val w1d = floatArrayOf(0.0625f, 0.25f, 0.375f, 0.25f, 0.0625f)
            val coArr = FloatArray(9)
            val cgArr = FloatArray(9)

            for (pass in steps.indices) {
                val src = denoised
                val dst = FloatArray(w * h * 4)
                val stepPx = steps[pass]
                val passMix = mixes[pass]
                val passMoire = if (pass == 0) styleParams.moireReductionAmount else 0f
                val passLumaNr = if (pass == 0) styleParams.luminanceNoiseReductionAmount else 0f

                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val idx = (y * w + x) * 4
                        val cYcc = toYcc(src, idx)
                        val yC = cYcc[0]; val coC = cYcc[1]; val cgC = cYcc[2]

                        var yGuideSum = 0f; var yGuideW = 0f
                        var yAvg3 = 0f; var coAvg3 = 0f; var cgAvg3 = 0f
                        var kIdx = 0
                        for (dy in -1..1) {
                            val ny = (y + dy).coerceIn(0, h - 1)
                            for (dx in -1..1) {
                                val nx = (x + dx).coerceIn(0, w - 1)
                                val nycc = toYcc(src, (ny * w + nx) * 4)
                                val gw = if (dx == 0 && dy == 0) 4f else if (dx == 0 || dy == 0) 2f else 1f
                                yGuideSum += nycc[0] * gw; yGuideW += gw
                                yAvg3 += nycc[0]; coAvg3 += nycc[1]; cgAvg3 += nycc[2]
                                coArr[kIdx] = nycc[1]; cgArr[kIdx] = nycc[2]
                                kIdx++
                            }
                        }
                        val yGuide = yGuideSum / yGuideW
                        coArr.sort(); cgArr.sort()
                        val coGuide = coArr[4]; val cgGuide = cgArr[4]
                        yAvg3 /= 9f; coAvg3 /= 9f; cgAvg3 /= 9f

                        val lscMul = if (lsc != null) {
                            val u = (x + 0.5f) / w.toFloat()
                            val v = (y + 0.5f) / h.toFloat()
                            0.25f * (lsc.sample(0, u, v) + lsc.sample(1, u, v) + lsc.sample(2, u, v) + lsc.sample(3, u, v))
                        } else 1f

                        val yPos = max(yGuide, 0f)
                        val sigY = sqrt(max(propNoise.sY * lscMul * yPos + propNoise.oY * lscMul * lscMul, 1e-10f)) * invSqrtN
                        val sigCo = sqrt(max(propNoise.sCo * lscMul * yPos + propNoise.oCo * lscMul * lscMul, 1e-10f)) * invSqrtN
                        val sigCg = sqrt(max(propNoise.sCg * lscMul * yPos + propNoise.oCg * lscMul * lscMul, 1e-10f)) * invSqrtN

                        var moireGate = 0f
                        if (passMoire > 1e-5f) {
                            val hfL = abs(yC - yAvg3) / max(abs(yAvg3), 0.05f)
                            val hfC = sqrt((coC - coAvg3) * (coC - coAvg3) + (cgC - cgAvg3) * (cgC - cgAvg3)) / max(abs(yAvg3), 0.05f)
                            moireGate = passMoire * smoothstep(0.03f, 0.16f, hfL) * smoothstep(0.02f, 0.12f, hfC)
                        }

                        val sigYGuide = max(1e-4f, 2.6f * sigY + 0.025f * yPos)
                        val inv2Y2 = 1f / (2f * sigYGuide * sigYGuide)
                        val cScale = 1.8f + 4.5f * cNr
                        val sigCoR = max(1e-4f, cScale * sigCo)
                        val sigCgR = max(1e-4f, cScale * sigCg)
                        val inv2Co2 = 1f / (2f * sigCoR * sigCoR)
                        val inv2Cg2 = 1f / (2f * sigCgR * sigCgR)
                        val sigL = max(1e-4f, (1.4f + 3.2f * passLumaNr) * sigY)
                        val inv2L2 = 1f / (2f * sigL * sigL)

                        var cSumO = 0f; var cSumG = 0f; var cW = 0f
                        var mSumO = 0f; var mSumG = 0f; var mW = 0f
                        var lSum = 0f; var lW = 0f

                        for (dy in -2..2) {
                            val ny = (y + dy * stepPx).coerceIn(0, h - 1)
                            val wy = w1d[dy + 2]
                            for (dx in -2..2) {
                                val nx = (x + dx * stepPx).coerceIn(0, w - 1)
                                val wSp = wy * w1d[dx + 2]
                                val nycc = toYcc(src, (ny * w + nx) * 4)
                                if (cNr > 1e-5f) {
                                    val dY = nycc[0] - yGuide
                                    val dCo = nycc[1] - coGuide
                                    val dCg = nycc[2] - cgGuide
                                    val wC = wSp * exp((-(dY * dY) * inv2Y2 - (dCo * dCo) * inv2Co2 - (dCg * dCg) * inv2Cg2).toDouble()).toFloat()
                                    cSumO += nycc[1] * wC; cSumG += nycc[2] * wC; cW += wC
                                }
                                if (moireGate > 1e-5f) {
                                    mSumO += nycc[1] * wSp; mSumG += nycc[2] * wSp; mW += wSp
                                }
                                if (passLumaNr > 1e-5f) {
                                    val dYl = nycc[0] - yC
                                    val wL = wSp * exp((-(dYl * dYl) * inv2L2).toDouble()).toFloat()
                                    lSum += nycc[0] * wL; lW += wL
                                }
                            }
                        }

                        var oCo = coC; var oCg = cgC
                        if (cNr > 1e-5f && cW > 1e-6f) {
                            val cm = passMix.coerceIn(0f, 1f)
                            oCo += (cSumO / cW - oCo) * cm
                            oCg += (cSumG / cW - oCg) * cm
                        }
                        if (moireGate > 1e-5f && mW > 1e-6f) {
                            val gm = moireGate.coerceIn(0f, 0.9f)
                            oCo += (mSumO / mW - oCo) * gm
                            oCg += (mSumG / mW - oCg) * gm
                        }
                        var oY = yC
                        if (passLumaNr > 1e-5f && lW > 1e-6f) {
                            val lMix = (passLumaNr * 2.2f).coerceIn(0f, 0.85f)
                            oY += (lSum / lW - oY) * lMix
                        }
                        val tmp = oY - oCg
                        dst[idx + 0] = tmp + oCo
                        dst[idx + 1] = oY + oCg
                        dst[idx + 2] = tmp - oCo
                        dst[idx + 3] = 1f
                    }
                }
                denoised = dst
            }
        }

        if (styleParams.outputLinear) {
            return denoised
        }

        val noiseFloor = sqrt(max(propNoise.oY, 1e-7f)) * invSqrtN
        val out = FloatArray(w * h * 4)
        val doTone = styleParams.boostAmount > 1e-5f || styleParams.boostShadowAmount > 1e-5f || styleParams.extendedDynamicRangeAmount > 1e-5f
        val pzSpline = if (styleParams.postToneOp == RawPostToneOp.PROCESS_ZERO_CURVE) {
            ToneCurveSpline.solve(
                Point2F(0f, 0f), Point2F(0.25f, 0.245f), Point2F(0.50f, 0.51f),
                Point2F(0.78f, 0.79f), Point2F(1f, 0.99f)
            )
        } else {
            null
        }

        for (i in 0 until w * h) {
            val idx = i * 4
            var lr = denoised[idx]
            var lg = denoised[idx + 1]
            var lb = denoised[idx + 2]

            if (styleParams.gamutMappingEnabled) {
                val minC = min(lr, min(lg, lb))
                if (minC < 0f) {
                    val yG = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                    if (yG <= 0f) {
                        lr = max(lr, 0f); lg = max(lg, 0f); lb = max(lb, 0f)
                    } else {
                        val t = (yG / (yG - minC)).coerceIn(0f, 1f)
                        lr = yG + (lr - yG) * t
                        lg = yG + (lg - yG) * t
                        lb = yG + (lb - yG) * t
                    }
                }
            }

            var r = max(lr, 0f)
            var g = max(lg, 0f)
            var b = max(lb, 0f)

            if (doTone) {
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                if (y > 1e-6f) {
                    var ym = y
                    if (styleParams.boostShadowAmount > 1e-5f) {
                        val pivot = (0.18 * 2.0.pow(styleParams.shadowBias.coerceIn(-1f, 1f) * 1.5)).toFloat()
                        val wSh = (1.0 / (1.0 + ym / max(pivot, 1e-4f))).pow(1.35).toFloat()
                        val nf = min(noiseFloor, 0.015f)
                        val fLo = max(0.0005f, 0.5f * nf)
                        val fHi = max(0.006f, 3.0f * nf)
                        val t = ((ym - fLo) / (fHi - fLo)).coerceIn(0f, 1f)
                        val anchor = t * t * (3f - 2f * t)
                        ym *= 2.0.pow((styleParams.boostShadowAmount * 1.35f * wSh * anchor).toDouble()).toFloat()
                    }
                    val eb = styleParams.boostAmount.coerceIn(0f, 1f)
                    val edr = max(0f, styleParams.extendedDynamicRangeAmount)
                    if (eb > 1e-5f || edr > 1e-5f) {
                        val knee = 0.68f
                        val headroom = 1f + 1.5f * edr
                        val yRoll = if (ym > knee) {
                            val over = ym - knee
                            val ceilSpan = (1f + 0.12f * edr) - knee
                            knee + ceilSpan * (over / (over + (1f - knee) * headroom))
                        } else ym
                        val yBoosted = max(yRoll, 0f).toDouble().pow(1.0 - 0.14 * eb).toFloat()
                        val blend = max(eb, edr.coerceIn(0f, 1f))
                        ym = ym + (yBoosted - ym) * blend
                    }
                    val sc = ym / y
                    r *= sc; g *= sc; b *= sc
                    val mx = max(r, max(g, b))
                    if (mx > 0.96f && (eb > 1e-5f || edr > 1e-5f)) {
                        val t = ((mx - 0.96f) / 0.45f).coerceIn(0f, 1f)
                        val desat = t * t * (3f - 2f * t) * 0.45f
                        val yn = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        r += (yn - r) * desat; g += (yn - g) * desat; b += (yn - b) * desat
                    }
                }
            }

            var sr = RawColorScience.linearToSrgb(r)
            var sg = RawColorScience.linearToSrgb(g)
            var sb = RawColorScience.linearToSrgb(b)
            if (pzSpline != null) {
                sr = ToneCurveSpline.evaluate(pzSpline, sr)
                sg = ToneCurveSpline.evaluate(pzSpline, sg)
                sb = ToneCurveSpline.evaluate(pzSpline, sb)
            }
            out[idx + 0] = sr
            out[idx + 1] = sg
            out[idx + 2] = sb
            out[idx + 3] = 1f
        }
        return out
    }

    /**
     * Pure-Kotlin reference HDR+ 4-level alignment + sub-pixel LK + robust pairwise Bayer merge
     * (mirrors `RawHdrMerger` shaders for JVM verification of noise reduction, motion rejection &
     * sub-pixel shift recovery).
     */
    data class CpuMergeResult(
        val mergedBayer: FloatArray,
        val referenceIndex: Int,
        val alignmentStats: List<FrameAlignmentStats>
    )

    fun mergeBurstCpu(frames: List<RawFrame>, preferredRefIndex: Int = -1): CpuMergeResult {
        val w = frames[0].activeWidth
        val h = frames[0].activeHeight
        val qw = w / 2
        val qh = h / 2

        val unpacked = frames.map { unpackToQuadPlanes(it) }
        val refIdx = if (preferredRefIndex in frames.indices) {
            preferredRefIndex
        } else {
            var bestI = 0; var bestS = -1.0
            for (i in unpacked.indices) {
                val s = sharpnessCpu(unpacked[i], qw, qh)
                if (s > bestS) { bestS = s; bestI = i }
            }
            bestI
        }

        val refPlanes = unpacked[refIdx]
        if (frames.size == 1) {
            return CpuMergeResult(quadPlanesToBayer(refPlanes, w, h), 0, emptyList())
        }

        val refExp = frames[refIdx].meta.exposureProduct()
        val np = RawHdrMerger.shiftedNoiseProfile(
            frames[refIdx].meta.effectiveNoiseProfile(),
            frames[refIdx].activeArray.left,
            frames[refIdx].activeArray.top
        )
        val refPyr = buildPyrCpu(quadToLuma(refPlanes, qw, qh, 1f), qw, qh)

        val tileQ = RawHdrMerger.TILE_STEP_QUAD
        val gridW = max(1, (qw + tileQ - 1) / tileQ)
        val gridH = max(1, (qh + tileQ - 1) / tileQ)

        val accSum = refPlanes.copyOf()
        val accW = FloatArray(qw * qh) { 1f }
        val stats = ArrayList<FrameAlignmentStats>()

        for (z in frames.indices) {
            if (z == refIdx) continue
            val altPlanes = unpacked[z]
            val altExp = frames[z].meta.exposureProduct()
            val evScale = if (altExp > 1e-12 && refExp > 1e-12) (refExp / altExp).toFloat().coerceIn(0.125f, 8f) else 1f
            val altPyr = buildPyrCpu(quadToLuma(altPlanes, qw, qh, evScale), qw, qh)

            // 4-level coarse-to-fine alignment with noise-relative cost normalization
            val meanS = 0.25f * (np[0] + np[2] + np[4] + np[6])
            val meanO = 0.25f * (np[1] + np[3] + np[5] + np[7])
            fun smoothstepF(e0: Float, e1: Float, x: Float): Float {
                val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
                return t * t * (3f - 2f * t)
            }
            var flow = FloatArray(gridW * gridH * 2)
            val patchRads = intArrayOf(6, 6, 4, 4)
            val searchRads = intArrayOf(2, 2, 2, 4)
            var prevW = refPyr[3].w
            for (lvl in 3 downTo 0) {
                val rL = refPyr[lvl]
                val aL = altPyr[lvl]
                val nextFlow = FloatArray(gridW * gridH * 2)
                val levelScale = rL.w.toFloat() / qw.toFloat()
                val prevScale = rL.w.toFloat() / prevW.toFloat()
                val hasPrev = (lvl < 3)
                val useL1 = (lvl == 0)
                val rad = patchRads[lvl]
                val srad = searchRads[lvl]

                fun cost(cx: Int, cy: Int, ox: Int, oy: Int): Float {
                    var err = 0f; var cnt = 0
                    for (dy in -rad until rad) {
                        val ry = cy + dy; val ay = ry + oy
                        if (ry !in 0 until rL.h || ay !in 0 until rL.h) continue
                        for (dx in -rad until rad) {
                            val rx = cx + dx; val ax = rx + ox
                            if (rx !in 0 until rL.w || ax !in 0 until rL.w) continue
                            val d = rL.data[ry * rL.w + rx] - aL.data[ay * rL.w + ax]
                            err += if (useL1) abs(d) else d * d
                            cnt++
                        }
                    }
                    return if (cnt < 4) 1e20f else err / cnt
                }

                for (ty in 0 until gridH) {
                    for (tx in 0 until gridW) {
                        val cx = floor((tx + 0.5f) * tileQ * levelScale + 0.5f).toInt().coerceIn(0, rL.w - 1)
                        val cy = floor((ty + 0.5f) * tileQ * levelScale + 0.5f).toInt().coerceIn(0, rL.h - 1)
                        var rSum = 0f; var rSum2 = 0f; var rCnt = 0
                        for (dy in -rad until rad) {
                            val ry = cy + dy
                            if (ry !in 0 until rL.h) continue
                            for (dx in -rad until rad) {
                                val rx = cx + dx
                                if (rx !in 0 until rL.w) continue
                                val vr = rL.data[ry * rL.w + rx]
                                rSum += vr; rSum2 += vr * vr; rCnt++
                            }
                        }
                        val muTile = if (rCnt > 0) rSum / rCnt else 0f
                        val tileVar = if (rCnt > 0) max(0f, rSum2 / rCnt - muTile * muTile) else 0f
                        val varLvl = max((meanS * max(muTile, 0f) + meanO) * 0.25f * levelScale * levelScale, 1e-12f)
                        val noiseCostScale = if (useL1) max(1.128379f * sqrt(varLvl), 1e-7f) else max(2f * varLvl, 1e-12f)
                        val invNoiseCost = 1f / noiseCostScale
                        val snr = tileVar / varLvl
                        val regWeight = 1.0f + (0.0015f - 1.0f) * smoothstepF(1.2f, 2.8f, snr)

                        var bx = 0; var by = 0
                        if (hasPrev) {
                            val nbs = arrayOf(
                                tx to ty,
                                (tx - 1).coerceAtLeast(0) to ty,
                                (tx + 1).coerceAtMost(gridW - 1) to ty,
                                tx to (ty - 1).coerceAtLeast(0),
                                tx to (ty + 1).coerceAtMost(gridH - 1)
                            )
                            var bestH = 1e30f
                            for (k in nbs.indices) {
                                val (nx, ny) = nbs[k]
                                val fi = (ny * gridW + nx) * 2
                                val ox = (flow[fi] * prevScale).roundToInt()
                                val oy = (flow[fi + 1] * prevScale).roundToInt()
                                var c = cost(cx, cy, ox, oy) * invNoiseCost
                                if (k > 0) c += 0.008f
                                if (c < bestH) { bestH = c; bx = ox; by = oy }
                            }
                        }
                        var bestOx = bx; var bestOy = by; var bestC = 1e30f
                        for (sy in -srad..srad) for (sx in -srad..srad) {
                            val ox = bx + sx; val oy = by + sy
                            val d2 = (sx * sx + sy * sy).toFloat()
                            val c = cost(cx, cy, ox, oy) * invNoiseCost + regWeight * d2
                            if (c < bestC) { bestC = c; bestOx = ox; bestOy = oy }
                        }
                        val gi = (ty * gridW + tx) * 2
                        nextFlow[gi] = bestOx.toFloat()
                        nextFlow[gi + 1] = bestOy.toFloat()
                    }
                }
                flow = nextFlow
                prevW = rL.w
            }

            // Sub-pixel LK refinement on 4 Bayer planes (noise-relative SNR conditioning)
            val subFlow = FloatArray(gridW * gridH * 2)
            val dxs = ArrayList<Float>(gridW * gridH)
            val dys = ArrayList<Float>(gridW * gridH)
            var sumDx = 0.0; var sumDy = 0.0
            for (ty in 0 until gridH) {
                for (tx in 0 until gridW) {
                    val gi = (ty * gridW + tx) * 2
                    val ux0 = flow[gi]; val uy0 = flow[gi + 1]
                    var ux = ux0; var uy = uy0
                    val x0 = max(2, tx * tileQ); val y0 = max(2, ty * tileQ)
                    val x1 = min(qw - 3, (tx + 1) * tileQ); val y1 = min(qh - 3, (ty + 1) * tileQ)
                    if (x1 > x0 && y1 > y0) {
                        var h00 = 0.0; var h01 = 0.0; var h11 = 0.0
                        var muSum = 0.0; var nPix = 0
                        for (y in y0 until y1) for (x in x0 until x1) {
                            var pMu = 0.0
                            for (c in 0 until 4) {
                                pMu += refPlanes[(y * qw + x) * 4 + c]
                                val ix = 0.5 * (refPlanes[(y * qw + x + 1) * 4 + c] - refPlanes[(y * qw + x - 1) * 4 + c])
                                val iy = 0.5 * (refPlanes[((y + 1) * qw + x) * 4 + c] - refPlanes[((y - 1) * qw + x) * 4 + c])
                                h00 += ix * ix; h01 += ix * iy; h11 += iy * iy
                            }
                            muSum += 0.25 * pMu; nPix++
                        }
                        val muTile = if (nPix > 0) muSum / nPix else 0.0
                        val varPlane = max(meanS * max(muTile, 0.0) + meanO, 1e-12)
                        val noiseTrace = 4.0 * nPix * varPlane
                        val trace = h00 + h11
                        val reg = 0.005 * trace + 0.05 * noiseTrace
                        val a00 = h00 + reg; val a11 = h11 + reg
                        val det = a00 * a11 - h01 * h01
                        if (trace > 1.6 * noiseTrace && det > 1e-4 * a00 * a11) {
                            val invDet = 1.0 / det
                            val tmpA = FloatArray(4)
                            for (iter in 0 until 5) {
                                var b0 = 0.0; var b1 = 0.0; var cnt = 0
                                for (y in y0 until y1) for (x in x0 until x1) {
                                    val ax = x + ux; val ay = y + uy
                                    if (ax < 1f || ay < 1f || ax > qw - 2 || ay > qh - 2) continue
                                    sampleCatmullRom4(altPlanes, qw, qh, ax, ay, tmpA)
                                    for (c in 0 until 4) {
                                        val rv = refPlanes[(y * qw + x) * 4 + c]
                                        val av = tmpA[c] * evScale
                                        val ix = 0.5 * (refPlanes[(y * qw + x + 1) * 4 + c] - refPlanes[(y * qw + x - 1) * 4 + c])
                                        val iy = 0.5 * (refPlanes[((y + 1) * qw + x) * 4 + c] - refPlanes[((y - 1) * qw + x) * 4 + c])
                                        val err = rv - av
                                        b0 += err * ix; b1 += err * iy
                                    }
                                    cnt++
                                }
                                if (cnt < 8) break
                                val dux = ((a11 * b0 - h01 * b1) * invDet).toFloat().coerceIn(-0.5f, 0.5f)
                                val duy = ((-h01 * b0 + a00 * b1) * invDet).toFloat().coerceIn(-0.5f, 0.5f)
                                ux = (ux + dux).coerceIn(ux0 - 1.25f, ux0 + 1.25f)
                                uy = (uy + duy).coerceIn(uy0 - 1.25f, uy0 + 1.25f)
                                if (dux * dux + duy * duy < 1e-7f) break
                            }
                        }
                    }
                    subFlow[gi] = ux; subFlow[gi + 1] = uy
                    dxs.add(ux * 2f); dys.add(uy * 2f)
                    sumDx += ux * 2.0; sumDy += uy * 2.0
                }
            }
            dxs.sort(); dys.sort()
            stats.add(
                FrameAlignmentStats(
                    frameIndex = z,
                    meanDxFullPx = (sumDx / max(1, dxs.size)).toFloat(),
                    meanDyFullPx = (sumDy / max(1, dys.size)).toFloat(),
                    medianDxFullPx = dxs[dxs.size / 2],
                    medianDyFullPx = dys[dys.size / 2]
                )
            )

            // Robust pairwise merge
            val diff = FloatArray(qw * qh * 4)
            val valid = BooleanArray(qw * qh)
            val tmpA = FloatArray(4)
            for (y in 0 until qh) {
                for (x in 0 until qw) {
                    val (fx, fy) = sampleFlowCpu(subFlow, gridW, gridH, x, y, tileQ)
                    val ax = x + fx; val ay = y + fy
                    val inB = ax >= 0f && ay >= 0f && ax <= qw - 1 && ay <= qh - 1
                    val qi = (y * qw + x) * 4
                    if (inB) {
                        sampleCatmullRom4(altPlanes, qw, qh, ax, ay, tmpA)
                        var altClip = false
                        var refLow = false
                        for (c in 0 until 4) {
                            if (tmpA[c] > 0.99f) altClip = true
                            if (refPlanes[qi + c] < 0.95f) refLow = true
                        }
                        if (!(altClip && refLow)) {
                            valid[y * qw + x] = true
                            for (c in 0 until 4) diff[qi + c] = tmpA[c] * evScale - refPlanes[qi + c]
                        }
                    }
                }
            }

            for (y in 0 until qh) {
                for (x in 0 until qw) {
                    val qIdx = y * qw + x
                    if (!valid[qIdx]) continue
                    val qi = qIdx * 4
                    val sumD = FloatArray(4); val sumD2 = FloatArray(4); var vCnt = 0f
                    for (dy in -1..1) {
                        val ny = (y + dy).coerceIn(0, qh - 1)
                        for (dx in -1..1) {
                            val nx = (x + dx).coerceIn(0, qw - 1)
                            val ni = ny * qw + nx
                            if (valid[ni]) {
                                vCnt += 1f
                                for (c in 0 until 4) {
                                    val d = diff[ni * 4 + c]
                                    sumD[c] += d; sumD2[c] += d * d
                                }
                            }
                        }
                    }
                    val invCnt = 1f / max(vCnt, 1f)
                    var m2Patch = 0f; var m2Local = 0f; var d2Pix = 0f
                    var avgVR = 0f; var avgVA = 0f
                    for (c in 0 until 4) {
                        val sp = max(refPlanes[qi + c], 0f)
                        val vr = max(np[c * 2] * sp + np[c * 2 + 1], 1e-8f)
                        val va = max((np[c * 2] * (sp / max(evScale, 0.05f)) + np[c * 2 + 1]) * evScale * evScale, 1e-8f)
                        val vd = vr + va
                        val md = sumD[c] * invCnt
                        val md2 = sumD2[c] * invCnt
                        val dc = diff[qi + c]
                        m2Patch += (md * md) / (vd * invCnt)
                        m2Local += md2 / vd
                        d2Pix += (dc * dc) / vd
                        avgVR += vr; avgVA += va
                    }
                    m2Patch *= 0.25f; m2Local *= 0.25f; d2Pix *= 0.25f
                    val exP = max(0f, m2Patch - 2.6f)
                    val exL = max(0f, m2Local - 1.85f)
                    val exX = max(0f, d2Pix - 6.5f)
                    var rz = exp((-(0.55f * exP + 1.40f * exL + 0.30f * exX)).toDouble()).toFloat()
                    if (rz < 0.05f) rz = 0f
                    val snrW = (avgVR / max(avgVA, 1e-8f)).coerceIn(0.1f, 4f)
                    val wgt = rz * snrW
                    if (wgt > 0f) {
                        for (c in 0 until 4) accSum[qi + c] += (refPlanes[qi + c] + diff[qi + c]) * wgt
                        accW[qIdx] += wgt
                    }
                }
            }
        }

        for (i in 0 until qw * qh) {
            val invW = 1f / max(accW[i], 1e-6f)
            for (c in 0 until 4) accSum[i * 4 + c] *= invW
        }
        return CpuMergeResult(quadPlanesToBayer(accSum, w, h), refIdx, stats)
    }

    private fun unpackToQuadPlanes(frame: RawFrame): FloatArray {
        val b = unpackNormalizedBayer(frame)
        val w = frame.activeWidth; val h = frame.activeHeight
        val qw = w / 2; val qh = h / 2
        val out = FloatArray(qw * qh * 4)
        for (qy in 0 until qh) for (qx in 0 until qw) {
            val o = (qy * qw + qx) * 4
            out[o + 0] = b[(qy * 2) * w + (qx * 2)]
            out[o + 1] = b[(qy * 2) * w + (qx * 2 + 1)]
            out[o + 2] = b[(qy * 2 + 1) * w + (qx * 2)]
            out[o + 3] = b[(qy * 2 + 1) * w + (qx * 2 + 1)]
        }
        return out
    }

    private fun quadPlanesToBayer(planes: FloatArray, w: Int, h: Int): FloatArray {
        val qw = w / 2
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val pos = ((y and 1) shl 1) or (x and 1)
            out[y * w + x] = planes[((y shr 1) * qw + (x shr 1)) * 4 + pos]
        }
        return out
    }

    private fun quadToLuma(planes: FloatArray, qw: Int, qh: Int, evScale: Float): FloatArray =
        FloatArray(qw * qh) { i ->
            0.25f * (planes[i * 4] + planes[i * 4 + 1] + planes[i * 4 + 2] + planes[i * 4 + 3]) * evScale
        }

    private fun sharpnessCpu(planes: FloatArray, qw: Int, qh: Int): Double {
        val l = quadToLuma(planes, qw, qh, 1f)
        val x0 = max(1, (qw * 2) / 10); val x1 = min(qw - 1, (qw * 8) / 10)
        val y0 = max(1, (qh * 2) / 10); val y1 = min(qh - 1, (qh * 8) / 10)
        var g2 = 0.0; var sum = 0.0; var cnt = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val gx = l[y * qw + x + 1] - l[y * qw + x - 1]
            val gy = l[(y + 1) * qw + x] - l[(y - 1) * qw + x]
            g2 += gx * gx + gy * gy
            sum += max(0f, l[y * qw + x])
            cnt++
        }
        if (cnt == 0) return 0.0
        val mean = sum / cnt
        return (g2 / cnt) / (mean * mean + 1e-4)
    }

    private data class PyrLvl(val w: Int, val h: Int, val data: FloatArray)

    private fun buildPyrCpu(l0: FloatArray, qw: Int, qh: Int): List<PyrLvl> {
        val list = ArrayList<PyrLvl>(4)
        list.add(PyrLvl(qw, qh, l0))
        var cur = list[0]
        for (lvl in 1..3) {
            val nw = max(4, (cur.w + 1) / 2)
            val nh = max(4, (cur.h + 1) / 2)
            val dst = FloatArray(nw * nh)
            for (y in 0 until nh) for (x in 0 until nw) {
                val x0 = (x * 2).coerceIn(0, cur.w - 1); val x1 = (x * 2 + 1).coerceIn(0, cur.w - 1)
                val y0 = (y * 2).coerceIn(0, cur.h - 1); val y1 = (y * 2 + 1).coerceIn(0, cur.h - 1)
                dst[y * nw + x] = 0.25f * (
                    cur.data[y0 * cur.w + x0] + cur.data[y0 * cur.w + x1] +
                        cur.data[y1 * cur.w + x0] + cur.data[y1 * cur.w + x1]
                    )
            }
            cur = PyrLvl(nw, nh, dst)
            list.add(cur)
        }
        return list
    }

    private fun sampleCatmullRom4(planes: FloatArray, w: Int, h: Int, x: Float, y: Float, out: FloatArray) {
        val fx = floor(x); val fy = floor(y)
        val tx = x - fx; val ty = y - fy
        val ix = fx.toInt(); val iy = fy.toInt()
        if (abs(tx) < 1e-3f && abs(ty) < 1e-3f) {
            val cx = ix.coerceIn(0, w - 1); val cy = iy.coerceIn(0, h - 1)
            val off = (cy * w + cx) * 4
            for (c in 0 until 4) out[c] = planes[off + c]
            return
        }
        val wx = crWeights(tx); val wy = crWeights(ty)
        for (c in 0 until 4) out[c] = 0f
        for (j in -1..2) {
            val py = (iy + j).coerceIn(0, h - 1)
            val wj = wy[j + 1]
            for (i in -1..2) {
                val px = (ix + i).coerceIn(0, w - 1)
                val wxy = wx[i + 1] * wj
                val off = (py * w + px) * 4
                for (c in 0 until 4) out[c] += planes[off + c] * wxy
            }
        }
    }

    private fun crWeights(t: Float): FloatArray {
        val t2 = t * t; val t3 = t2 * t
        return floatArrayOf(
            0.5f * (-t + 2f * t2 - t3),
            0.5f * (2f - 5f * t2 + 3f * t3),
            0.5f * (t + 4f * t2 - 3f * t3),
            0.5f * (-t2 + t3)
        )
    }

    private fun sampleFlowCpu(flow: FloatArray, gw: Int, gh: Int, x: Int, y: Int, tileQ: Int): Pair<Float, Float> {
        val gcx = (x + 0.5f) / tileQ - 0.5f
        val gcy = (y + 0.5f) / tileQ - 0.5f
        val gx0 = floor(gcx).toInt().coerceIn(0, gw - 1)
        val gy0 = floor(gcy).toInt().coerceIn(0, gh - 1)
        val gx1 = (gx0 + 1).coerceIn(0, gw - 1)
        val gy1 = (gy0 + 1).coerceIn(0, gh - 1)
        val tx = (gcx - floor(gcx)).coerceIn(0f, 1f)
        val ty = (gcy - floor(gcy)).coerceIn(0f, 1f)
        val i00 = (gy0 * gw + gx0) * 2; val i10 = (gy0 * gw + gx1) * 2
        val i01 = (gy1 * gw + gx0) * 2; val i11 = (gy1 * gw + gx1) * 2
        val f00x = flow[i00]; val f00y = flow[i00 + 1]
        val f10x = flow[i10]; val f10y = flow[i10 + 1]
        val f01x = flow[i01]; val f01y = flow[i01 + 1]
        val f11x = flow[i11]; val f11y = flow[i11 + 1]
        val jump = max(
            sqrt((f10x - f00x) * (f10x - f00x) + (f10y - f00y) * (f10y - f00y)),
            max(
                sqrt((f01x - f00x) * (f01x - f00x) + (f01y - f00y) * (f01y - f00y)),
                sqrt((f11x - f00x) * (f11x - f00x) + (f11y - f00y) * (f11y - f00y))
            )
        )
        if (jump > 2.5f) {
            val nx = floor(gcx + 0.5f).toInt().coerceIn(0, gw - 1)
            val ny = floor(gcy + 0.5f).toInt().coerceIn(0, gh - 1)
            val ni = (ny * gw + nx) * 2
            return flow[ni] to flow[ni + 1]
        }
        val topX = f00x + (f10x - f00x) * tx; val botX = f01x + (f11x - f01x) * tx
        val topY = f00y + (f10y - f00y) * tx; val botY = f01y + (f11y - f01y) * tx
        return (topX + (botX - topX) * ty) to (topY + (botY - topY) * ty)
    }

    /** Packs normalized `[0, 1]` Bayer pixels into a [RawFrame] (supports RAW16, RAW10, RAW12 with optional row padding!). */
    fun packSyntheticFrame(
        w: Int,
        h: Int,
        cfa: CfaPattern,
        format: RawFormat,
        meta: RawMeta,
        extraRowPaddingBytes: Int = 0,
        activeArray: RawRect = RawRect(0, 0, w, h),
        pixelFn: (x: Int, y: Int, chRggb: Int, cfaPos: Int) -> Float
    ): RawFrame {
        val minStride = format.minRowBytes(w)
        val stride = minStride + extraRowPaddingBytes
        val bufBytes = (stride * h + 3) and 3.inv()
        val buf = ByteBuffer.allocateDirect(bufBytes).order(ByteOrder.LITTLE_ENDIAN)
        val white = meta.whiteLevel
        val bl = meta.blackLevel
        val maxDn = when (format) {
            RawFormat.RAW16 -> min(65535, white.roundToInt())
            RawFormat.RAW10 -> min(1023, white.roundToInt())
            RawFormat.RAW12 -> min(4095, white.roundToInt())
        }

        val dnRow = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val pos = cfa.cfaPos(x, y)
                val ch = cfa.rggbChannelAt(pos)
                val lin = pixelFn(x, y, ch, pos)
                val dn = (bl[pos] + lin * (white - bl[pos])).roundToInt().coerceIn(0, maxDn)
                dnRow[x] = dn
            }
            val rowStart = y * stride
            when (format) {
                RawFormat.RAW16 -> {
                    for (x in 0 until w) {
                        buf.putShort(rowStart + x * 2, dnRow[x].toShort())
                    }
                }
                RawFormat.RAW10 -> {
                    var x = 0
                    var p = rowStart
                    while (x < w) {
                        val p0 = dnRow[x]
                        val p1 = if (x + 1 < w) dnRow[x + 1] else 0
                        val p2 = if (x + 2 < w) dnRow[x + 2] else 0
                        val p3 = if (x + 3 < w) dnRow[x + 3] else 0
                        buf.put(p + 0, ((p0 ushr 2) and 0xFF).toByte())
                        buf.put(p + 1, ((p1 ushr 2) and 0xFF).toByte())
                        buf.put(p + 2, ((p2 ushr 2) and 0xFF).toByte())
                        buf.put(p + 3, ((p3 ushr 2) and 0xFF).toByte())
                        val lsb = (p0 and 3) or ((p1 and 3) shl 2) or ((p2 and 3) shl 4) or ((p3 and 3) shl 6)
                        buf.put(p + 4, lsb.toByte())
                        x += 4; p += 5
                    }
                }
                RawFormat.RAW12 -> {
                    var x = 0
                    var p = rowStart
                    while (x < w) {
                        val p0 = dnRow[x]
                        val p1 = if (x + 1 < w) dnRow[x + 1] else 0
                        buf.put(p + 0, ((p0 ushr 4) and 0xFF).toByte())
                        buf.put(p + 1, ((p1 ushr 4) and 0xFF).toByte())
                        val lsb = (p0 and 0xF) or ((p1 and 0xF) shl 4)
                        buf.put(p + 2, lsb.toByte())
                        x += 2; p += 3
                    }
                }
            }
            // Write deterministic non-zero canary bytes into row padding to catch stride bugs
            for (pad in minStride until stride) {
                buf.put(rowStart + pad, 0xA5.toByte())
            }
        }
        buf.rewind()
        return RawFrame(w, h, stride, format, buf, cfa, activeArray, meta)
    }
}
