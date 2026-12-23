package com.auri.camera.raw

import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * GPU HDR+ multi-frame Bayer burst merger:
 * 1. Sharpness-based reference frame selection over the central 60% of the 2x2-averaged Bayer plane.
 * 2. 4-level Gaussian pyramid tile alignment (`L3 -> L2 -> L1 -> L0`) with noise-profile-relative
 *    cost normalization (accurate in dark scenes while pinning flat noise-only tiles to zero/parent).
 * 3. Sub-pixel last-level Lucas-Kanade / Gauss-Newton refinement across all 4 Bayer planes with
 *    Catmull-Rom interpolation and SNR-relative conditioning.
 * 4. Robust pairwise Bayer merge weighted by `SENSOR_NOISE_PROFILE`, equalizing constant or
 *    underexposed bursts via raw sensor exposure product (excluding post-RAW digital boost).
 *
 * Keeps peak GPU memory low by keeping only the reference + one alternate frame resident at a time
 * and trimming unused format caches immediately after merging.
 */
object RawHdrMerger {

    const val TILE_STEP_QUAD = 16 // 16x16 quad tile = 32x32 full-res Bayer pixels

    data class MergeResult(
        /** Full-resolution (`activeW x activeH`) merged linear Bayer image (`Fmt.R32F`, `linear = true`). */
        val bayerR32f: GpuImage,
        val referenceFrameIndex: Int,
        val mergedFrames: Int,
        val alignmentStats: List<FrameAlignmentStats>,
        val unpackMs: Double,
        val alignMs: Double,
        val mergeMs: Double
    ) : AutoCloseable {
        override fun close() = bayerR32f.close()
    }

    /**
     * Unpacks a single frame (or horizontal active-row slice) into packed 4-plane Bayer
     * (`quadW x quadH RGBA32F`) and optionally exposure-equalized L0 (`quadW x quadH RGBA16F`).
     */
    internal fun unpackToPlanes(
        gpu: Gpu,
        frame: RawFrame,
        sliceActiveRowStart: Int = 0,
        sliceActiveRows: Int = frame.activeHeight,
        evScale: Float = 1.0f,
        emitLuma: Boolean = true
    ): Pair<GpuImage, GpuImage> {
        require((sliceActiveRowStart and 1) == 0) { "sliceActiveRowStart must be even for Bayer parity" }
        val activeW = frame.activeWidth
        val activeH = sliceActiveRows and 1.inv()
        val quadW = activeW / 2
        val quadH = activeH / 2
        require(quadW >= 1 && quadH >= 1) { "Active region too small: ${activeW}x${activeH}" }

        val fullStartRow = frame.activeArray.top + sliceActiveRowStart
        val rawSlice = frame.sliceRowsForGpu(fullStartRow, activeH)
        val rawSsbo = gpu.buffer(rawSlice.remaining(), rawSlice)

        val linTable = frame.meta.linearizationTable
        val linSsbo = makeFloatSsbo(gpu, linTable)

        val dH = frame.meta.blackLevelDeltaH
        val dV = frame.meta.blackLevelDeltaV
        val deltaCombined = if ((dH != null && dH.isNotEmpty()) || (dV != null && dV.isNotEmpty())) {
            val hLen = dH?.size ?: 0
            val vLen = dV?.size ?: 0
            FloatArray(hLen + vLen).also { arr ->
                if (dH != null) System.arraycopy(dH, 0, arr, 0, hLen)
                if (dV != null) System.arraycopy(dV, 0, arr, hLen, vLen)
            }
        } else {
            null
        }
        val deltaSsbo = makeFloatSsbo(gpu, deltaCombined)

        val planes = gpu.image(quadW, quadH, Fmt.RGBA32F, linear = true)
        val lumaL0 = if (emitLuma) {
            gpu.image(quadW, quadH, Fmt.RGBA16F, linear = true)
        } else {
            gpu.image(1, 1, Fmt.RGBA16F, linear = true)
        }
        try {
            val bl = shiftedBlackLevel(frame.meta.blackLevel, frame.activeArray.left, frame.activeArray.top)
            gpu.dispatch(
                shader = "raw_unpack_planes.comp",
                out = listOf(planes, lumaL0),
                inputs = listOf(rawSsbo, linSsbo, deltaSsbo)
            ) {
                ivec2("uQuadSize", quadW, quadH)
                ivec2("uActiveOrigin", frame.activeArray.left, 0)
                int("uRowStride", frame.rowStride)
                int("uFormat", frame.format.code)
                int("uBigEndian", if (frame.bigEndian) 1 else 0)
                vec4("uBlack", bl[0], bl[1], bl[2], bl[3])
                float("uWhite", frame.meta.whiteLevel)
                int("uLinTableSize", linTable?.size ?: 0)
                int("uDeltaHSize", dH?.size ?: 0)
                int("uDeltaVSize", dV?.size ?: 0)
                int("uDeltaVOffset", sliceActiveRowStart)
                float("uEvScale", evScale)
                int("uEmitLuma", if (emitLuma) 1 else 0)
            }
            gpu.barrier()
            return planes to lumaL0
        } catch (t: Throwable) {
            planes.close()
            lumaL0.close()
            throw t
        } finally {
            rawSsbo.close()
            linSsbo.close()
            deltaSsbo.close()
        }
    }

    /**
     * Selects the sharpest reference frame index from [frames] over the central 60% ROI.
     */
    fun selectSharpestReference(gpu: Gpu, frames: List<RawFrame>): Int {
        require(frames.isNotEmpty()) { "Burst must contain at least one frame" }
        if (frames.size == 1) return 0
        var bestIdx = 0
        var bestScore = -1.0
        for (i in frames.indices) {
            val score = sharpness(gpu, frames[i])
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        gpu.trimPool(0L)
        return bestIdx
    }

    /** Gradient energy over the central 60% ROI, relative to the brightness. */
    internal fun sharpness(gpu: Gpu, frame: RawFrame): Double {
        val h = frame.activeHeight
        val roiTop = ((h * 2) / 10) and 1.inv()
        val roiH = max(2, ((h * 6) / 10) and 1.inv())
        val (planes, lumaL0) = unpackToPlanes(gpu, frame, sliceActiveRowStart = roiTop, sliceActiveRows = roiH, evScale = 1.0f, emitLuma = true)
        planes.close()
        return lumaL0.use { computeSharpness(gpu, it, useFullHeight = true) }
    }

    /** Whole-image tile flows, one per frame (`null` for the reference). Strips share them so every strip sees the same motion. */
    class BurstFlows(
        val referenceFrameIndex: Int,
        val flows: List<GpuImage?>,
        val alignmentStats: List<FrameAlignmentStats>,
        val unpackMs: Double,
        val alignMs: Double
    ) : AutoCloseable {
        override fun close() {
            for (f in flows) if (f != null && !f.isClosed) f.close()
        }
    }

    /**
     * Aligns every frame of a burst to [refIdx] over the whole active area without merging.
     * Peak GPU memory is about 14 bytes per full-resolution pixel (two RGBA32F quad planes, two luma pyramids).
     */
    fun alignBurst(gpu: Gpu, frames: List<RawFrame>, refIdx: Int, collectAlignmentStats: Boolean = false): BurstFlows {
        require(refIdx in frames.indices) { "Reference index $refIdx outside burst of ${frames.size}" }
        val activeH = frames[refIdx].activeHeight and 1.inv()
        val quadW = frames[refIdx].activeWidth / 2
        val quadH = activeH / 2
        val gridW = max(1, (quadW + TILE_STEP_QUAD - 1) / TILE_STEP_QUAD)
        val gridH = max(1, (quadH + TILE_STEP_QUAD - 1) / TILE_STEP_QUAD)
        val refFrame = frames[refIdx]
        val refExp = refFrame.meta.exposureProduct()
        val np = refFrame.meta.effectiveNoiseProfile()
        val meanNoiseS = 0.25f * (np[0] + np[2] + np[4] + np[6])
        val meanNoiseO = 0.25f * (np[1] + np[3] + np[5] + np[7])
        var unpackNs = 0L
        var alignNs = 0L
        val flows = arrayOfNulls<GpuImage>(frames.size)
        val stats = ArrayList<FrameAlignmentStats>(frames.size)
        val held = ArrayList<GpuImage>()
        var done = false
        try {
            var t = System.nanoTime()
            val (refPlanes, refL0) = unpackToPlanes(gpu, refFrame, 0, activeH, evScale = 1.0f, emitLuma = true)
            held += refPlanes; held += refL0
            unpackNs += System.nanoTime() - t
            val refPyr = buildPyramid(gpu, refL0)
            held += refPyr.drop(1)
            for (z in frames.indices) {
                if (z == refIdx) continue
                val evScale = exposureScale(refExp, frames[z].meta.exposureProduct())
                t = System.nanoTime()
                val (altPlanes, altL0) = unpackToPlanes(gpu, frames[z], 0, activeH, evScale = evScale, emitLuma = true)
                unpackNs += System.nanoTime() - t
                t = System.nanoTime()
                altPlanes.use {
                    altL0.use {
                        val altPyr = buildPyramid(gpu, altL0)
                        try {
                            flows[z] = align4LevelAndSubpix(
                                gpu, refPyr, altPyr, refPlanes, altPlanes, gridW, gridH, quadW, quadH,
                                evScale, meanNoiseS, meanNoiseO
                            )
                        } finally {
                            for (lvl in 1 until altPyr.size) altPyr[lvl].close()
                        }
                    }
                }
                if (collectAlignmentStats) stats.add(measureAlignmentStats(gpu, flows[z]!!, z))
                alignNs += System.nanoTime() - t
            }
            done = true
            return BurstFlows(refIdx, flows.toList(), stats, unpackNs / 1e6, alignNs / 1e6)
        } finally {
            for (img in held) if (!img.isClosed) img.close()
            if (!done) for (f in flows) f?.close()
            gpu.trimPool(0L)
        }
    }

    internal fun exposureScale(refExp: Double, altExp: Double): Float =
        if (altExp > 1e-12 && refExp > 1e-12) (refExp / altExp).toFloat().coerceIn(0.125f, 8.0f) else 1.0f

    /**
     * Merges a burst of [RawFrame]s in the linear Bayer domain for a given active-row slice.
     * With [flows] from [alignBurst] the slice uses the whole-image motion; [sliceActiveRowStart] must then be even.
     */
    fun mergeBurst(
        gpu: Gpu,
        frames: List<RawFrame>,
        preferredRefIndex: Int = -1,
        sliceActiveRowStart: Int = 0,
        sliceActiveRows: Int = frames.first().activeHeight,
        collectAlignmentStats: Boolean = false,
        flows: BurstFlows? = null
    ): MergeResult {
        require(frames.isNotEmpty()) { "Burst must contain at least one frame" }
        val activeW = frames[0].activeWidth
        val activeH = sliceActiveRows and 1.inv()
        val quadW = activeW / 2
        val quadH = activeH / 2
        for (i in 1 until frames.size) {
            require(frames[i].activeWidth == activeW && frames[i].activeHeight == frames[0].activeHeight) {
                "All burst frames must have identical active dimensions"
            }
        }

        var unpackNs = 0L
        var alignNs = 0L
        var mergeNs = 0L

        // Single-frame fast path (no L0 luma allocation, trim quad planes immediately after normalize)
        if (frames.size == 1) {
            val t0 = System.nanoTime()
            val (planes, dummyLuma) = unpackToPlanes(gpu, frames[0], sliceActiveRowStart, activeH, evScale = 1.0f, emitLuma = false)
            dummyLuma.close()
            val bayer = try {
                normalizePlanesToBayer(gpu, planes, null, activeW, activeH)
            } finally {
                planes.close()
                gpu.trimPool(0L)
            }
            unpackNs += System.nanoTime() - t0
            return MergeResult(
                bayerR32f = bayer,
                referenceFrameIndex = 0,
                mergedFrames = 1,
                alignmentStats = emptyList(),
                unpackMs = unpackNs / 1e6,
                alignMs = 0.0,
                mergeMs = 0.0
            )
        }

        // Step 1: Select sharpest reference frame (keeping winning refPlanes + refL0 resident)
        var refIdx = flows?.referenceFrameIndex ?: preferredRefIndex.takeIf { it in frames.indices } ?: -1
        var refPlanes: GpuImage? = null
        var refL0: GpuImage? = null

        try {
            if (refIdx < 0) {
                var bestScore = -1.0
                for (i in frames.indices) {
                    val t0 = System.nanoTime()
                    val (p, l0) = unpackToPlanes(gpu, frames[i], sliceActiveRowStart, activeH, evScale = 1.0f, emitLuma = true)
                    unpackNs += System.nanoTime() - t0

                    val tA = System.nanoTime()
                    val score = computeSharpness(gpu, l0, useFullHeight = false)
                    alignNs += System.nanoTime() - tA

                    if (score > bestScore) {
                        bestScore = score
                        refIdx = i
                        refPlanes?.close()
                        refL0?.close()
                        refPlanes = p
                        refL0 = l0
                    } else {
                        p.close()
                        l0.close()
                    }
                }
            } else {
                val t0 = System.nanoTime()
                val (p, l0) = unpackToPlanes(gpu, frames[refIdx], sliceActiveRowStart, activeH, evScale = 1.0f, emitLuma = flows == null)
                unpackNs += System.nanoTime() - t0
                refPlanes = p
                refL0 = l0
            }

            val rPlanes = refPlanes!!
            val rL0 = refL0!!
            val refMeta = frames[refIdx].meta
            // Raw sensor exposure product (excludes post-RAW digital boost!)
            val refExp = refMeta.exposureProduct()
            val noiseProf = shiftedNoiseProfile(refMeta.effectiveNoiseProfile(), frames[refIdx].activeArray.left, frames[refIdx].activeArray.top)
            val meanNoiseS = 0.25f * (noiseProf[0] + noiseProf[2] + noiseProf[4] + noiseProf[6])
            val meanNoiseO = 0.25f * (noiseProf[1] + noiseProf[3] + noiseProf[5] + noiseProf[7])

            // Step 2: Build 4-level Gaussian pyramid for reference (L0, L1, L2, L3)
            val tPyr = System.nanoTime()
            val refPyr = if (flows == null) buildPyramid(gpu, rL0) else listOf(rL0)
            alignNs += System.nanoTime() - tPyr

            val gridW = max(1, (quadW + TILE_STEP_QUAD - 1) / TILE_STEP_QUAD)
            val gridH = max(1, (quadH + TILE_STEP_QUAD - 1) / TILE_STEP_QUAD)

            var accSumIn = gpu.image(quadW, quadH, Fmt.RGBA32F, linear = true)
            var accSumOut = gpu.image(quadW, quadH, Fmt.RGBA32F, linear = true)
            var accWIn = gpu.image(quadW, quadH, Fmt.R32F, linear = true)
            var accWOut = gpu.image(quadW, quadH, Fmt.R32F, linear = true)
            val stats = ArrayList<FrameAlignmentStats>(frames.size - 1)

            try {
                var firstAlt = true
                for (z in frames.indices) {
                    if (z == refIdx) continue
                    val altFrame = frames[z]
                    val altExp = altFrame.meta.exposureProduct()
                    val evScale = exposureScale(refExp, altExp)

                    val tU = System.nanoTime()
                    val (altPlanes, altL0) = unpackToPlanes(gpu, altFrame, sliceActiveRowStart, activeH, evScale = evScale, emitLuma = flows == null)
                    unpackNs += System.nanoTime() - tU

                    try {
                        val tA = System.nanoTime()
                        val altPyr = if (flows == null) buildPyramid(gpu, altL0) else emptyList()
                        val flowSubpix = flows?.flows?.get(z) ?: try {
                            align4LevelAndSubpix(
                                gpu = gpu,
                                refPyr = refPyr,
                                altPyr = altPyr,
                                refPlanes = rPlanes,
                                altPlanes = altPlanes,
                                gridW = gridW,
                                gridH = gridH,
                                quadW = quadW,
                                quadH = quadH,
                                evScale = evScale,
                                meanNoiseS = meanNoiseS,
                                meanNoiseO = meanNoiseO
                            )
                        } finally {
                            for (lvl in 1 until altPyr.size) altPyr[lvl].close()
                        }
                        altL0.close()
                        alignNs += System.nanoTime() - tA

                        try {
                            if (collectAlignmentStats) {
                                stats.add(measureAlignmentStats(gpu, flowSubpix, z))
                            }

                            val tM = System.nanoTime()
                            gpu.dispatch(
                                shader = "raw_merge_pair.comp",
                                out = listOf(accSumOut, accWOut),
                                inputs = listOf(rPlanes, altPlanes, flowSubpix, accSumIn, accWIn)
                            ) {
                                ivec2("uQuadSize", quadW, quadH)
                                ivec2("uGridSize", flowSubpix.width, flowSubpix.height)
                                int("uFlowRowOffsetQ", if (flows != null) sliceActiveRowStart / 2 else 0)
                                int("uTileStepQ", TILE_STEP_QUAD)
                                vec4("uNoiseS", noiseProf[0], noiseProf[2], noiseProf[4], noiseProf[6])
                                vec4("uNoiseO", noiseProf[1], noiseProf[3], noiseProf[5], noiseProf[7])
                                float("uEvScale", evScale)
                                int("uInitFromRef", if (firstAlt) 1 else 0)
                            }
                            gpu.barrier()
                            mergeNs += System.nanoTime() - tM

                            val tmpS = accSumIn; accSumIn = accSumOut; accSumOut = tmpS
                            val tmpW = accWIn; accWIn = accWOut; accWOut = tmpW
                            firstAlt = false
                        } finally {
                            if (flows == null) flowSubpix.close()
                        }
                    } finally {
                        altPlanes.close()
                        if (!altL0.isClosed) altL0.close()
                    }
                }

                // Release everything not needed for final normalize BEFORE allocating full-res R32F Bayer!
                accSumOut.close()
                accWOut.close()
                for (lvl in 1 until refPyr.size) refPyr[lvl].close()
                rPlanes.close(); refPlanes = null
                rL0.close(); refL0 = null
                gpu.trimPool(0L)

                val tNorm = System.nanoTime()
                val bayer = normalizePlanesToBayer(gpu, accSumIn, accWIn, activeW, activeH)
                mergeNs += System.nanoTime() - tNorm

                return MergeResult(
                    bayerR32f = bayer,
                    referenceFrameIndex = refIdx,
                    mergedFrames = frames.size,
                    alignmentStats = stats,
                    unpackMs = unpackNs / 1e6,
                    alignMs = alignNs / 1e6,
                    mergeMs = mergeNs / 1e6
                )
            } finally {
                if (!accSumIn.isClosed) accSumIn.close()
                if (!accSumOut.isClosed) accSumOut.close()
                if (!accWIn.isClosed) accWIn.close()
                if (!accWOut.isClosed) accWOut.close()
                for (lvl in 1 until refPyr.size) {
                    if (!refPyr[lvl].isClosed) refPyr[lvl].close()
                }
            }
        } finally {
            refPlanes?.let { if (!it.isClosed) it.close() }
            refL0?.let { if (!it.isClosed) it.close() }
            gpu.trimPool(0L)
        }
    }

    internal fun normalizePlanesToBayer(
        gpu: Gpu,
        planesOrSum: GpuImage,
        weight: GpuImage?,
        fullW: Int,
        fullH: Int
    ): GpuImage {
        val out = gpu.image(fullW, fullH, Fmt.R32F, linear = true)
        try {
            val weightInput = weight ?: planesOrSum
            gpu.dispatch(
                shader = "raw_merge_normalize.comp",
                out = listOf(out),
                inputs = listOf(planesOrSum, weightInput)
            ) {
                ivec2("uFullSize", fullW, fullH)
                int("uHasWeight", if (weight != null) 1 else 0)
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    private fun computeSharpness(gpu: Gpu, lumaL0: GpuImage, useFullHeight: Boolean): Double {
        val w = lumaL0.width
        val h = lumaL0.height
        val x0 = max(1, (w * 2) / 10)
        val x1 = min(w - 1, (w * 8) / 10).coerceAtLeast(x0 + 1)
        val y0 = if (useFullHeight) 1 else max(1, (h * 2) / 10)
        val y1 = (if (useFullHeight) h - 1 else min(h - 1, (h * 8) / 10)).coerceAtLeast(y0 + 1)
        val rw = max(1, x1 - x0)
        val rh = max(1, y1 - y0)
        val gx = (rw + 15) / 16
        val gy = (rh + 15) / 16

        gpu.image(gx, gy, Fmt.RGBA32F, linear = true).use { reduced ->
            gpu.dispatch(
                shader = "raw_sharpness.comp",
                out = listOf(reduced),
                inputs = listOf(lumaL0),
                groupsX = gx,
                groupsY = gy
            ) {
                ivec2("uSize", w, h)
                ivec4("uRoi", x0, y0, x1, y1)
            }
            gpu.barrier()
            val data = gpu.downloadFloats(reduced)
            var gradSum = 0.0
            var meanSum = 0.0
            var cntSum = 0.0
            for (i in 0 until gx * gy) {
                gradSum += data[i * 4 + 0].toDouble()
                meanSum += data[i * 4 + 1].toDouble()
                cntSum += data[i * 4 + 2].toDouble()
            }
            if (cntSum <= 0.0) return 0.0
            val mean = meanSum / cntSum
            return (gradSum / cntSum) / (mean * mean + 1e-4)
        }
    }

    private fun buildPyramid(gpu: Gpu, l0: GpuImage): List<GpuImage> {
        val levels = ArrayList<GpuImage>(4)
        levels.add(l0)
        var cur = l0
        try {
            for (lvl in 1..3) {
                val nw = max(4, (cur.width + 1) / 2)
                val nh = max(4, (cur.height + 1) / 2)
                val next = gpu.image(nw, nh, Fmt.RGBA16F, linear = true)
                gpu.dispatch(
                    shader = "raw_pyramid_down.comp",
                    out = listOf(next),
                    inputs = listOf(cur)
                ) {
                    ivec2("uSrcSize", cur.width, cur.height)
                    ivec2("uDstSize", nw, nh)
                }
                gpu.barrier()
                levels.add(next)
                cur = next
            }
            return levels
        } catch (t: Throwable) {
            for (i in 1 until levels.size) levels[i].close()
            throw t
        }
    }

    private fun align4LevelAndSubpix(
        gpu: Gpu,
        refPyr: List<GpuImage>,
        altPyr: List<GpuImage>,
        refPlanes: GpuImage,
        altPlanes: GpuImage,
        gridW: Int,
        gridH: Int,
        quadW: Int,
        quadH: Int,
        evScale: Float,
        meanNoiseS: Float,
        meanNoiseO: Float
    ): GpuImage {
        var prevFlow: GpuImage? = null
        var prevLevelW = refPyr[3].width
        try {
            val patchRads = intArrayOf(6, 6, 4, 4)
            val searchRads = intArrayOf(2, 2, 2, 4)
            for (lvl in 3 downTo 0) {
                val rLvl = refPyr[lvl]
                val aLvl = altPyr[lvl]
                val curFlow = gpu.image(gridW, gridH, Fmt.RGBA32F, linear = true)
                val prevInput = prevFlow ?: rLvl
                val levelScale = rLvl.width.toFloat() / quadW.toFloat()
                val prevToCurScale = if (prevFlow != null) rLvl.width.toFloat() / prevLevelW.toFloat() else 1.0f

                gpu.dispatch(
                    shader = "raw_align_tile.comp",
                    out = listOf(curFlow),
                    inputs = listOf(rLvl, aLvl, prevInput)
                ) {
                    ivec2("uGridSize", gridW, gridH)
                    ivec2("uLevelSize", rLvl.width, rLvl.height)
                    int("uTileStepQ", TILE_STEP_QUAD)
                    int("uPatchRad", patchRads[lvl])
                    int("uSearchRad", searchRads[lvl])
                    int("uStepPx", if (lvl == 0 && quadW > 512) 2 else 1)
                    int("uHasPrev", if (prevFlow != null) 1 else 0)
                    int("uUseL1", if (lvl == 0) 1 else 0)
                    float("uLevelScale", levelScale)
                    float("uPrevToCurScale", prevToCurScale)
                    float("uNoiseS", meanNoiseS)
                    float("uNoiseO", meanNoiseO)
                }
                gpu.barrier()
                prevFlow?.close()
                prevFlow = curFlow
                prevLevelW = rLvl.width
            }

            return refineTiles(gpu, refPlanes, altPlanes, prevFlow!!, evScale, meanNoiseS, meanNoiseO)
        } finally {
            prevFlow?.close()
        }
    }

    /**
     * Sub-pixel shift of every tile, at most 1.25 quads from [start]: `(x, y, error, 1 if the tile has detail)` in quads.
     */
    internal fun refineTiles(
        gpu: Gpu, refPlanes: GpuImage, altPlanes: GpuImage, start: GpuImage, evScale: Float, meanNoiseS: Float, meanNoiseO: Float
    ): GpuImage {
        val flow = gpu.image(start.width, start.height, Fmt.RGBA32F, linear = true)
        try {
            gpu.dispatch(
                shader = "raw_align_subpix.comp",
                out = listOf(flow),
                inputs = listOf(refPlanes, altPlanes, start)
            ) {
                ivec2("uGridSize", start.width, start.height)
                ivec2("uQuadSize", refPlanes.width, refPlanes.height)
                int("uTileStepQ", TILE_STEP_QUAD)
                float("uEvScale", evScale)
                float("uNoiseS", meanNoiseS)
                float("uNoiseO", meanNoiseO)
            }
            gpu.barrier()
            return flow
        } catch (t: Throwable) {
            flow.close()
            throw t
        }
    }

    private fun measureAlignmentStats(gpu: Gpu, flow: GpuImage, frameIndex: Int): FrameAlignmentStats {
        val floats = gpu.downloadFloats(flow)
        val count = flow.width * flow.height
        val dxs = ArrayList<Float>(count)
        val dys = ArrayList<Float>(count)
        var sumX = 0.0
        var sumY = 0.0
        var validCnt = 0
        for (i in 0 until count) {
            val conf = floats[i * 4 + 3]
            if (conf > 0.5f) {
                val dx = floats[i * 4 + 0] * 2.0f
                val dy = floats[i * 4 + 1] * 2.0f
                dxs.add(dx); dys.add(dy)
                sumX += dx; sumY += dy
                validCnt++
            }
        }
        if (validCnt == 0) {
            for (i in 0 until count) {
                val dx = floats[i * 4 + 0] * 2.0f
                val dy = floats[i * 4 + 1] * 2.0f
                dxs.add(dx); dys.add(dy)
                sumX += dx; sumY += dy
            }
            validCnt = max(1, count)
        }
        dxs.sort(); dys.sort()
        return FrameAlignmentStats(
            frameIndex = frameIndex,
            meanDxFullPx = (sumX / validCnt).toFloat(),
            meanDyFullPx = (sumY / validCnt).toFloat(),
            medianDxFullPx = dxs[dxs.size / 2],
            medianDyFullPx = dys[dys.size / 2]
        )
    }

    internal fun shiftedBlackLevel(bl: FloatArray, activeLeft: Int, activeTop: Int): FloatArray {
        val sx = activeLeft and 1
        val sy = activeTop and 1
        if (sx == 0 && sy == 0) return bl.copyOf(4)
        return FloatArray(4) { pos ->
            val x = (pos and 1) xor sx
            val y = (pos shr 1) xor sy
            bl[(y shl 1) or x]
        }
    }

    internal fun shiftedNoiseProfile(np: FloatArray, activeLeft: Int, activeTop: Int): FloatArray {
        val sx = activeLeft and 1
        val sy = activeTop and 1
        if (sx == 0 && sy == 0) return np.copyOf(8)
        return FloatArray(8) { idx ->
            val pos = idx / 2
            val x = (pos and 1) xor sx
            val y = (pos shr 1) xor sy
            val srcPos = (y shl 1) or x
            np[srcPos * 2 + (idx and 1)]
        }
    }

    private fun makeFloatSsbo(gpu: Gpu, values: FloatArray?): GpuBuffer {
        val count = if (values != null && values.isNotEmpty()) values.size else 1
        val buf = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
        if (values != null && values.isNotEmpty()) {
            buf.asFloatBuffer().put(values)
        } else {
            buf.putFloat(0f)
        }
        buf.rewind()
        return gpu.buffer(count * 4, buf)
    }
}
