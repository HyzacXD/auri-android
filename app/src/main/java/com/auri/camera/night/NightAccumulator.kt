package com.auri.camera.night

import android.content.Context
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Merges a night burst in linear light (`LunaNightAccumulator`). The first frame is the anchor; pass the sharpest one
 * first ([FrameAligner.sharpness]). Frames are developed RAW (`linear`) or sRGB pictures.
 *
 * GPU memory: the anchor (8 B/px) stays until [finish] or [close]; a frame adds itself and one strip.
 * Mapped files: 16 B/px, plus 12 B/px while the network runs.
 */
class NightAccumulator(private val context: Context, width: Int, height: Int, iso: Float = 1600f) : AutoCloseable {
    val width: Int
    val height: Int
    private val iso = max(100f, iso)
    private var red: MappedPlane
    private var green: MappedPlane
    private var blue: MappedPlane
    private val weight: MappedPlane

    private var anchorImage: GpuImage? = null
    private var anchor: AlignFrame? = null
    private var anchorEv = 0f
    private var anchorMean = 64f
    private var anchorLuma = ByteArray(0)
    private var anchorGuide = FloatArray(0)
    private val threshold = FloatArray(256)
    private var bestSharpness = 0f

    var frameCount = 0
        private set
    var rejectedCount = 0
        private set
    /** Whether [finish] cleaned the stack with the network; otherwise the classic denoiser did all the work. */
    var usedNeuralDenoise = false
        private set

    init {
        var w = max(64, width)
        var h = max(64, height)
        val planes = mapped(w * h, 4)
        if (planes != null) {
            red = planes[0]
            green = planes[1]
            blue = planes[2]
            weight = planes[3]
        } else {
            // Storage is full: a smaller photo that fits in memory
            if (w * h > MAX_IN_MEMORY) {
                val k = sqrt(MAX_IN_MEMORY.toDouble() / (w.toDouble() * h))
                w = max(64, (w * k / 2).toInt() * 2)
                h = max(64, (h * k / 2).toInt() * 2)
            }
            red = MappedPlane.inMemory(w * h)
            green = MappedPlane.inMemory(w * h)
            blue = MappedPlane.inMemory(w * h)
            weight = MappedPlane.inMemory(w * h)
        }
        this.width = w
        this.height = h
    }

    private fun mapped(count: Int, planes: Int): List<MappedPlane>? {
        val made = ArrayList<MappedPlane>()
        repeat(planes) { made.add(MappedPlane.create(context.cacheDir, count) ?: return null) }
        return made
    }

    /** Adds [frame], which stays the caller's. `false` when it was refused as blurred, misaligned or too many. */
    fun addFrame(gpu: Gpu, frame: GpuImage, isTripod: Boolean): Boolean {
        if (frameCount >= MAX_FRAMES || frame.width <= 64 || frame.height <= 64) return false
        val first = anchor
        if (first == null) {
            val copy = CiOps.copy(gpu, frame)
            anchorImage = copy
            anchorEv = FrameAligner.proxyEv(gpu, copy)
            anchor = AlignFrame(copy, anchorEv)
            start(gpu, copy)
            return true
        }
        val added = sameSize(gpu, frame, first).use { moving ->
            val toMoving = if (isTripod) SRMatrix.IDENTITY else FrameAligner.solve(
                // One brightening for the whole burst, so that brightness differences stay visible
                gpu, first, AlignFrame(moving, anchorEv), iso, maxCornerShiftFraction = 0.085, maxAcceptedMad = 18f
            )?.anchorToMoving
            toMoving != null && merge(gpu, moving, toMoving * toAnchor(first))
        }
        if (!added) rejectedCount++
        return added
    }

    private fun toAnchor(anchor: AlignFrame) = FrameAligner.fit(anchor.width, anchor.height, width, height)

    /** A copy at the anchor's size; alignment compares equal sizes only. */
    private fun sameSize(gpu: Gpu, image: GpuImage, anchor: AlignFrame): GpuImage =
        if (image.width == anchor.width && image.height == anchor.height) CiOps.copy(gpu, image)
        else CiOps.lanczosScale(gpu, image, outputWidth = anchor.width, outputHeight = anchor.height)

    /** Rows of [source] seen through [map] as linear RGB, alpha 0 where there is no picture. */
    private fun strip(gpu: Gpu, source: GpuImage, map: SRMatrix, y0: Int, count: Int, w: Int = width, h: Int = height): FloatArray {
        val scale = FrameAligner.fit(width, height, w, h)
        val out = gpu.image(w, count, linear = true)
        return out.use {
            gpu.dispatch("night_strip.comp", listOf(out), listOf(source)) {
                mat3("uMap", (map * scale).toFloats(), transpose = true)
                int("uOutY0", y0)
                bool("uDecode", !source.linear)
            }
            gpu.barrier()
            gpu.downloadFloats(out)
        }
    }

    private class Probe(val sharpness: Float, val mean: Float)

    /** Sharpness of the middle and mean brightness on 256x256, before any full-size work. */
    private fun probe(gpu: Gpu, source: GpuImage, map: SRMatrix): Probe {
        val n = 256
        val px = strip(gpu, source, map, 0, n, n, n)
        val luma = FloatArray(n * n)
        var sum = 0.0
        var valid = 0
        for (i in luma.indices) {
            if (px[i * 4 + 3] < 0.96f) {
                luma[i] = Float.NaN
                continue
            }
            luma[i] = perceptual(px, i * 4)
            sum += luma[i]
            valid++
        }
        // Differences of 2x1 means suppress noise
        var gradient = 0f
        var count = 0
        for (y in 38 until 216 step 2) for (x in 38 until 216 step 2) {
            val a = luma[y * n + x] + luma[y * n + x + 1]
            val g = abs(a - luma[y * n + x + 2] - luma[y * n + x + 3]) + abs(a - luma[(y + 2) * n + x] - luma[(y + 2) * n + x + 1])
            if (g.isNaN()) continue
            gradient += g
            count++
        }
        return Probe(if (count > 0) gradient / count else 1f, (sum / max(1, valid)).toFloat())
    }

    private fun start(gpu: Gpu, image: GpuImage) {
        val map = toAnchor(checkNotNull(anchor))
        val probe = probe(gpu, image, map)
        bestSharpness = max(probe.sharpness, 1e-4f)
        anchorMean = max(probe.mean, 1f)
        anchorLuma = ByteArray(width * height)
        anchorGuide = FloatArray(guideWidth * ((height + 3) / 4))
        for (y0 in 0 until height step STRIP) {
            val rows = min(STRIP, height - y0)
            val px = strip(gpu, image, map, y0, rows)
            val luma = FloatArray(width * rows)
            parallelRows(rows) { y ->
                for (x in 0 until width) {
                    val i = y * width + x
                    val d = y0 * width + i
                    red.floats.put(d, px[i * 4])
                    green.floats.put(d, px[i * 4 + 1])
                    blue.floats.put(d, px[i * 4 + 2])
                    weight.floats.put(d, 1f)
                    luma[i] = perceptual(px, i * 4)
                    anchorLuma[d] = (luma[i] + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
            blockMeans(luma, rows).copyInto(anchorGuide, y0 / 4 * guideWidth)
        }
        val sigma = noiseSigma(anchorLuma, width, height)
        for (v in 0 until 256) threshold[v] = max(18f, 5.2f * sigma * sqrt(1 + v / 40f))
        frameCount = 1
    }

    private val guideWidth get() = (width + 3) / 4

    /** Means of 4x4 pixels; [rows] starts on a multiple of 4. */
    private fun blockMeans(luma: FloatArray, rows: Int): FloatArray {
        val gw = guideWidth
        val out = FloatArray(gw * ((rows + 3) / 4))
        parallelRows((rows + 3) / 4) { by ->
            for (bx in 0 until gw) {
                var sum = 0f
                var count = 0
                for (y in by * 4 until min(rows, by * 4 + 4)) for (x in bx * 4 until min(width, bx * 4 + 4)) {
                    sum += luma[y * width + x]
                    count++
                }
                out[by * gw + bx] = sum / count
            }
        }
        return out
    }

    private fun merge(gpu: Gpu, image: GpuImage, map: SRMatrix): Boolean {
        val probe = probe(gpu, image, map)
        bestSharpness = max(bestSharpness, probe.sharpness)
        val quality = min(1f, probe.sharpness / bestSharpness)
        if (frameCount > 1 && quality < 0.68f) return false
        val frameWeight = quality.pow(4)

        // Linear exposure against the anchor; the means are square roots of light
        var exposure = (anchorMean / max(probe.mean, 1f)).coerceIn(0.5f, 2f).pow(2).coerceIn(0.72f, 1.38f)
        if (abs(exposure - 1) < 0.025f) exposure = 1f
        val gw = guideWidth
        for (y0 in 0 until height step STRIP) {
            val rows = min(STRIP, height - y0)
            val px = strip(gpu, image, map, y0, rows)
            val luma = FloatArray(width * rows)
            val gain = bandGain(px, luma, y0, rows, exposure)
            val lumaGain = sqrt(gain)
            if (lumaGain != 1f) parallelRows(rows) { y -> for (i in y * width until (y + 1) * width) luma[i] *= lumaGain }
            val guide = blockMeans(luma, rows)
            parallelRows(rows) { y ->
                val row = y / 4 * gw
                for (x in 0 until width) {
                    val i = y * width + x
                    if (px[i * 4 + 3] < 0.96f) continue
                    val d = y0 * width + i
                    val base = anchorLuma[d].toInt() and 255
                    val block = abs(guide[row + x / 4] - anchorGuide[y0 / 4 * gw + row + x / 4])
                    // Fourth power: noise passes nearly whole, movement hardly at all
                    val e = max(abs(luma[i] - base), block * 1.35f) / threshold[base]
                    val w = frameWeight / (1 + e * e * e * e)
                    val k = w * gain
                    red.floats.run { put(d, get(d) + px[i * 4] * k) }
                    green.floats.run { put(d, get(d) + px[i * 4 + 1] * k) }
                    blue.floats.run { put(d, get(d) + px[i * 4 + 2] * k) }
                    weight.floats.run { put(d, get(d) + w) }
                }
            }
        }
        frameCount++
        return true
    }

    /** Fills [luma]; the exposure of this band, measured on still pixels, evens out flicker of mains-powered lamps. */
    private fun bandGain(px: FloatArray, luma: FloatArray, y0: Int, rows: Int, exposure: Float): Float {
        val lumaGain = sqrt(exposure)
        val sums = Array(rows) { DoubleArray(3) }
        parallelRows(rows) { y ->
            val s = sums[y]
            for (i in y * width until (y + 1) * width) {
                if (px[i * 4 + 3] < 0.96f) continue
                val v = perceptual(px, i * 4)
                luma[i] = v
                val base = (anchorLuma[y0 * width + i].toInt() and 255).toFloat()
                if (base > 10 && base < 240 && abs(v * lumaGain - base) < 28) {
                    s[0] += base.toDouble()
                    s[1] += v.toDouble()
                    s[2] += 1.0
                }
            }
        }
        val current = sums.sumOf { it[1] }
        if (sums.sumOf { it[2] } < width * 16.0 || current <= 1) return exposure
        val ratio = (sums.sumOf { it[0] } / current).toFloat()
        val gain = (ratio * ratio).coerceIn(max(0.72f, exposure * 0.85f), min(1.38f, exposure * 1.18f))
        return if (abs(gain - 1) < 0.025f) 1f else gain
    }

    /** Blends a shorter sRGB exposure into areas brighter than 0.72, so that lamps and signs keep their detail. */
    fun mergeHighlightAnchor(gpu: Gpu, highlight: GpuImage, isTripod: Boolean) {
        val first = anchor ?: return
        if (highlight.width <= 64 || highlight.height <= 64) return
        sameSize(gpu, highlight, first).use { moving ->
            val toMoving = if (isTripod) SRMatrix.IDENTITY else {
                // The anchor is compared in its brightened form, so the same brightening is added here
                val ev = (FrameAligner.exposureMatchEv(gpu, first.image, moving) + anchorEv).coerceIn(-2.5f, 4f)
                val rollOff = first.image.linear || anchorEv > 0.5f || ev > 0.5f
                // Better no highlight detail than doubled street lights
                FrameAligner.solve(
                    gpu, first, AlignFrame(moving, ev, rollOff), iso, maxCornerShiftFraction = 0.085, maxAcceptedMad = 20f, minInliers = 0.65f
                )?.anchorToMoving ?: return
            }
            val map = toMoving * toAnchor(first)
            for (y0 in 0 until height step STRIP) {
                val rows = min(STRIP, height - y0)
                val px = strip(gpu, moving, map, y0, rows)
                parallelRows(rows) { y ->
                    for (x in 0 until width) {
                        val i = y * width + x
                        if (px[i * 4 + 3] < 0.96f) continue
                        val d = y0 * width + i
                        val w = weight.floats[d]
                        val light = (0.2126f * red.floats[d] + 0.7152f * green.floats[d] + 0.0722f * blue.floats[d]) / max(w, 1e-5f)
                        if (light <= 0.72f) continue
                        val extra = w * min(0.70f, (light - 0.72f) / 0.28f) * 1.25f
                        red.floats.put(d, red.floats[d] + px[i * 4] * extra)
                        green.floats.put(d, green.floats[d] + px[i * 4 + 1] * extra)
                        blue.floats.put(d, blue.floats[d] + px[i * 4 + 2] * extra)
                        weight.floats.put(d, w + extra)
                    }
                }
            }
        }
    }

    /**
     * The finished photo in sRGB, or `null` without frames. [neuralDenoise] is the amount of AI denoise, 0..1, applied
     * first, while the stack is still linear. The accumulator is closed afterwards.
     */
    fun finish(gpu: Gpu, neuralDenoise: Float = 0f): MappedImage? {
        if (frameCount == 0) return null
        releaseAnchor()
        try {
            usedNeuralDenoise = neuralDenoise > 0.01f && denoise(gpu, neuralDenoise)
            if (!usedNeuralDenoise) normalize()
            weight.close()
            return MappedImage.create(context.cacheDir, width, height).use { mapped ->
                NightToneMapper.render(red.floats, green.floats, blue.floats, width, height, mapped.slice(0, height))
                close()
                IroDenoiser.denoise(
                    gpu, mapped, context.cacheDir,
                    // After the network only the colour cast of dark corners is left to correct
                    IroDenoiser.Profile(iso, frameCount, strength = 1.05f, castCorrectionOnly = usedNeuralDenoise)
                )
            }
        } finally {
            close()
        }
    }

    private fun denoise(gpu: Gpu, amount: Float): Boolean {
        val n = width * height
        val out = mapped(n, 3) ?: if (n <= MAX_IN_MEMORY) List(3) { MappedPlane.inMemory(n) } else return false
        val source = NightDenoiseCore.Source(red.floats, green.floats, blue.floats, weight.floats, width, height)
        val target = NightDenoiseCore.Destination(out[0].floats, out[1].floats, out[2].floats)
        if (!NightNeuralDenoiser.getInstance(context).denoise(gpu, source, target, amount)) return false
        listOf(red, green, blue).forEach { it.close() }
        red = out[0]
        green = out[1]
        blue = out[2]
        return true
    }

    private fun normalize() = parallelRows(height) { y ->
        for (i in y * width until (y + 1) * width) {
            val k = 1 / max(weight.floats[i], 1e-5f)
            red.floats.put(i, red.floats[i] * k)
            green.floats.put(i, green.floats[i] * k)
            blue.floats.put(i, blue.floats[i] * k)
        }
    }

    private fun releaseAnchor() {
        anchor = null
        anchorImage?.close()
        anchorImage = null
        anchorLuma = ByteArray(0)
        anchorGuide = FloatArray(0)
    }

    override fun close() {
        releaseAnchor()
        listOf(red, green, blue, weight).forEach { it.close() }
    }

    internal companion object {
        const val MAX_FRAMES = 24
        private const val MAX_IN_MEMORY = 3_000_000
        /** A multiple of 4, so that 4x4 blocks never straddle strips. */
        private const val STRIP = 256

        private fun perceptual(px: FloatArray, p: Int): Float =
            sqrt((0.2126f * px[p] + 0.7152f * px[p + 1] + 0.0722f * px[p + 2]).coerceIn(0f, 1f)) * 255

        /** Noise after Immerkær, strong edges left out. */
        fun noiseSigma(luma: ByteArray, w: Int, h: Int): Float {
            fun at(i: Int) = luma[i].toInt() and 255
            var sum = 0.0
            var count = 0
            for (y in 1 until h - 1 step 3) for (x in 1 until w - 1 step 3) {
                val i = y * w + x
                val v = abs(
                    at(i - w - 1) - 2 * at(i - w) + at(i - w + 1) - 2 * at(i - 1) + 4 * at(i) - 2 * at(i + 1) +
                        at(i + w - 1) - 2 * at(i + w) + at(i + w + 1)
                )
                if (v < 90) {
                    sum += v
                    count++
                }
            }
            if (count == 0) return 3.5f
            return (sqrt(PI / 2) * sum / (6.0 * count)).toFloat().coerceIn(2f, 10f)
        }
    }
}
