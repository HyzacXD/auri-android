package com.auri.camera.night

import android.content.Context
import android.util.Log
import com.auri.camera.detail.LocalTone
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuException
import com.auri.camera.gpu.GpuImage
import com.auri.camera.multiframe.AlignFrame
import com.auri.camera.multiframe.FrameAligner
import com.auri.camera.multiframe.MappedImage
import com.auri.camera.multiframe.SRMatrix
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Merges a night burst in linear light. The first frame is the anchor; pass the sharpest one first
 * ([FrameAligner.steadySharpness]). Frames are developed RAW (`linear`) or sRGB pictures.
 *
 * iOS (`LunaNightAccumulator`) moves each frame as a whole and drops it when it does not fit. In the dark that check took
 * noise for a bad fit and dropped them all, so here [NightTiles] decides for every tile and spot.
 *
 * GPU memory: the anchor (13 B/px) stays until [finish] or [close]; a frame adds itself, 6 B/px and one strip.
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
    private var tiles: NightTiles? = null

    var frameCount = 0
        private set
    var rejectedCount = 0
        private set
    /** Frames that the average pixel is made of: a frame counts by how much of it was really used. */
    var effectiveFrames = 0f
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

    /** Adds [frame], which stays the caller's. `false` when it was refused: blurred, another scene, or too many. */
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
            // One brightening for the whole burst, so that brightness differences stay visible
            val start = if (isTripod) SRMatrix.IDENTITY else FrameAligner.guess(gpu, first, AlignFrame(moving, anchorEv), maxCornerShiftFraction = 0.085)
            merge(gpu, moving, start * toAnchor(first))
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

    private fun start(gpu: Gpu, image: GpuImage) {
        val map = toAnchor(checkNotNull(anchor))
        tiles = NightTiles(gpu, image, map, width, height)
        for (y0 in 0 until height step STRIP) {
            val rows = min(STRIP, height - y0)
            val px = strip(gpu, image, map, y0, rows)
            parallelRows(rows) { y ->
                for (i in y * width until (y + 1) * width) {
                    val d = y0 * width + i
                    red.floats.put(d, px[i * 4])
                    green.floats.put(d, px[i * 4 + 1])
                    blue.floats.put(d, px[i * 4 + 2])
                    weight.floats.put(d, 1f)
                }
            }
        }
        frameCount = 1
        effectiveFrames = 1f
    }

    private fun merge(gpu: Gpu, image: GpuImage, map: SRMatrix): Boolean = checkNotNull(tiles).match(image, map).use { match ->
        Log.d("AuriNight", "frame ${frameCount + 1}: quality %.2f, coverage %.2f, exposure %.2f".format(match.quality, match.coverage, match.gain))
        if (!match.isUseful) return false
        // A blurred frame still helps on flat walls, but should not soften the detail of the others
        val frameWeight = match.quality * match.quality
        for (y0 in 0 until height step STRIP) {
            val rows = min(STRIP, height - y0)
            val px = gpu.image(width, rows, linear = true).use {
                gpu.dispatch("night_merge.comp", listOf(it), listOf(image, match.flow, match.trust, match.gains)) {
                    mat3("uMap", map.toFloats(), transpose = true)
                    int("uOutY0", y0)
                    bool("uDecode", !image.linear)
                    float("uGain", match.gain)
                    int("uSrcY0", 0)
                    int("uSrcHeight", image.height)
                }
                gpu.barrier()
                gpu.downloadFloats(it)
            }
            parallelRows(rows) { y ->
                for (i in y * width until (y + 1) * width) {
                    val w = px[i * 4 + 3] * frameWeight
                    if (w <= 0) continue
                    val d = y0 * width + i
                    red.floats.run { put(d, get(d) + px[i * 4] * frameWeight) }
                    green.floats.run { put(d, get(d) + px[i * 4 + 1] * frameWeight) }
                    blue.floats.run { put(d, get(d) + px[i * 4 + 2] * frameWeight) }
                    weight.floats.run { put(d, get(d) + w) }
                }
            }
        }
        frameCount++
        effectiveFrames += match.coverage * frameWeight
        true
    }

    /**
     * Takes areas brighter than 0.72 from a shorter exposure, so that lamps and signs keep their detail. [gain]: how many
     * times more light the stack got; used if both are linear ([NightLights]). A finished picture of unknown brightness is
     * blended in as on iOS.
     */
    fun mergeHighlightAnchor(gpu: Gpu, highlight: GpuImage, isTripod: Boolean, gain: Float = 1f) {
        val first = anchor ?: return
        val lights = if (first.image.linear && highlight.linear && gain > 1.05f) NightLights(gain) else null
        if (highlight.width <= 64 || highlight.height <= 64) return
        sameSize(gpu, highlight, first).use { moving ->
            val toMoving = if (isTripod) SRMatrix.IDENTITY else if (lights != null) {
                // Too noisy for a strict check, and not needed: [NightLights] only fills in what is bright in both
                FrameAligner.guess(gpu, first, AlignFrame(moving, log2(gain) + anchorEv), maxCornerShiftFraction = 0.085)
            } else {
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
                        if (lights != null) {
                            val rgb = lights.mix(red.floats[d] / w, green.floats[d] / w, blue.floats[d] / w, px[i * 4], px[i * 4 + 1], px[i * 4 + 2]) ?: continue
                            red.floats.put(d, rgb[0] * w)
                            green.floats.put(d, rgb[1] * w)
                            blue.floats.put(d, rgb[2] * w)
                            continue
                        }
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
                    IroDenoiser.Profile(iso, frameCount, strength = 1.05f, castCorrectionOnly = usedNeuralDenoise, colourCleanup = usedNeuralDenoise)
                ).also { clear(gpu, it) }
            }
        } finally {
            close()
        }
    }

    /** Texture that the long lift of the shadows made pale gets clearer again; brightness stays, and so does the deepest dark. */
    private fun clear(gpu: Gpu, photo: MappedImage) = try {
        LocalTone.apply(gpu, photo) { LocalTone.Look(detail = 0.8f, shadowDetail = 1f, noise = 0.06f) { it } }
    } catch (e: GpuException) {
        Log.w("NightAccumulator", "local contrast skipped", e)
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
        tiles?.close()
        tiles = null
    }

    override fun close() {
        releaseAnchor()
        listOf(red, green, blue, weight).forEach { it.close() }
    }

    internal companion object {
        const val MAX_FRAMES = 24
        private const val MAX_IN_MEMORY = 3_000_000
        private const val STRIP = 256
        /** Below these a frame shows something else than the anchor, or nothing at all. */
    }
}
