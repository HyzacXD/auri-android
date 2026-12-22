package com.auri.camera.engine

import android.content.Context
import android.content.res.AssetManager
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Verbatim port of `LeicaParamsShadingEngine` from `LeicaReferenceAndTone.swift` (lines 1-395).
 *
 * Parses the binary `leica_filter_param_{m9_snapshot,m10r_snapshot,m3}.bin` archives (using the
 * root `leica_filter_param_m9_snapshot.bin`, never the `legend18` or `preview` variants), blends
 * the lux/CCT-indexed 17^3 3D LUTs and 8-float optical shading parameters, and dispatches
 * `leica_m9_pixel_shading.comp`.
 */
class LeicaParamsShadingEngine private constructor(
    private val m9Archive: ParamArchive?,
    private val m10rArchive: ParamArchive?,
    private val m3Archive: ParamArchive?
) {
    enum class ParamProfile {
        M9,
        M10R,
        M3
    }

    internal data class Bin(
        val lo: Int,
        val hi: Int,
        val index: Int,
        val sub: List<Bin>
    )

    internal class ParamArchive(
        val raw: ByteArray,
        val scenes: Map<String, List<Bin>>,
        val zooms: FloatArray,
        val shadingTrees: List<List<Bin>>,
        val lutOff: Int,
        val lutCount: Int,
        val shadeOff: Int
    ) {
        companion object {
            const val LUT_DIM = 17
            const val LUT_BYTES = LUT_DIM * LUT_DIM * LUT_DIM * 3

            fun parse(raw: ByteArray): ParamArchive? {
                if (raw.size <= 4096) return null

                fun u16(offset: Int): Int {
                    if (offset + 2 > raw.size) return 0
                    return (raw[offset].toInt() and 0xFF) or
                        ((raw[offset + 1].toInt() and 0xFF) shl 8)
                }

                fun f32(offset: Int): Float {
                    if (offset + 4 > raw.size) return 1.0f
                    val bits = (raw[offset].toInt() and 0xFF) or
                        ((raw[offset + 1].toInt() and 0xFF) shl 8) or
                        ((raw[offset + 2].toInt() and 0xFF) shl 16) or
                        ((raw[offset + 3].toInt() and 0xFF) shl 24)
                    return Float.fromBits(bits)
                }

                fun readTree(startOffset: Int): List<Bin> {
                    var pos = startOffset
                    val n = u16(pos); pos += 2
                    val bins = ArrayList<Bin>(n)
                    for (i in 0 until n) {
                        val lo = u16(pos)
                        val hi = u16(pos + 2)
                        val subN = u16(pos + 4)
                        pos += 6
                        val subs = ArrayList<Bin>(subN)
                        for (j in 0 until subN) {
                            val slo = u16(pos)
                            val shi = u16(pos + 2)
                            val idx = u16(pos + 4)
                            pos += 6
                            subs.add(Bin(slo, shi, idx, emptyList()))
                        }
                        bins.add(Bin(lo, hi, -1, subs))
                    }
                    return bins
                }

                var p = 0
                val scCnt = u16(p); p += 2
                val scSizes = IntArray(scCnt) {
                    val v = u16(p); p += 2; v
                }
                val scOff = u16(p); p += 2
                val lutOff = u16(p); p += 2
                val lutDim = u16(p); p += 2
                if (lutDim != LUT_DIM) return null
                val zmCnt = u16(p); p += 2
                val zmSizes = IntArray(zmCnt) {
                    val v = u16(p); p += 2; v
                }

                var cur = scOff
                val scenes = LinkedHashMap<String, List<Bin>>(scCnt)
                var maxLutIdx = -1
                for (sz in scSizes) {
                    if (cur + 64 > raw.size) break
                    var zeroPos = cur + 64
                    for (k in cur until cur + 64) {
                        if (raw[k].toInt() == 0) {
                            zeroPos = k
                            break
                        }
                    }
                    val name = String(raw, cur, zeroPos - cur, Charsets.UTF_8).trim()
                        .ifEmpty { "common" }
                    val tree = readTree(cur + 64)
                    for (b in tree) {
                        for (s in b.sub) {
                            if (s.index > maxLutIdx) maxLutIdx = s.index
                        }
                    }
                    scenes[name] = tree
                    cur += sz
                }

                val zoomList = ArrayList<Float>(zmCnt)
                val shadingTrees = ArrayList<List<Bin>>(zmCnt)
                for (sz in zmSizes) {
                    if (cur + 4 > raw.size) break
                    val zv = f32(cur)
                    val tree = readTree(cur + 4)
                    zoomList.add(zv)
                    shadingTrees.add(tree)
                    cur += sz
                }

                val lutCount = maxLutIdx + 1
                val shadeOff = lutOff + lutCount * LUT_BYTES
                if (shadeOff > raw.size) return null

                return ParamArchive(
                    raw = raw,
                    scenes = scenes,
                    zooms = zoomList.toFloatArray(),
                    shadingTrees = shadingTrees,
                    lutOff = lutOff,
                    lutCount = lutCount,
                    shadeOff = shadeOff
                )
            }
        }
    }

    /** Creates an instance loading archives directly from an Android [AssetManager]. */
    constructor(assets: AssetManager) : this(
        m9Archive = loadAssetArchive(assets, ASSET_M9_SNAPSHOT),
        m10rArchive = loadAssetArchive(assets, ASSET_M10R_SNAPSHOT),
        m3Archive = loadAssetArchive(assets, ASSET_M3)
    )

    /** Creates an instance from raw archive bytes (ideal for JVM unit tests). */
    constructor(
        m9Bytes: ByteArray? = null,
        m10rBytes: ByteArray? = null,
        m3Bytes: ByteArray? = null
    ) : this(
        m9Archive = m9Bytes?.let { ParamArchive.parse(it) },
        m10rArchive = m10rBytes?.let { ParamArchive.parse(it) },
        m3Archive = m3Bytes?.let { ParamArchive.parse(it) }
    )

    fun hasProfile(profile: ParamProfile): Boolean = archiveFor(profile) != null

    /**
     * Computes the blended 17^3 RGBA float32 cube (`17^3 * 4` floats, R-fastest, G-middle,
     * B-slowest, matching `Gpu.lut3d(17, ...)` and Core Image `CIColorCube`).
     */
    fun blendedCubeFloats(
        profile: ParamProfile,
        scene: String,
        lux: Int,
        cct: Int
    ): FloatArray? {
        val archive = archiveFor(profile) ?: return null
        return blendedCube(archive, scene, lux, cct)
    }

    /**
     * Computes the exact interpolated 8-float optical shading parameters for `(profile, zoom, lux, cct)`.
     */
    fun blendedShadingParams(
        profile: ParamProfile,
        zoom: Float,
        lux: Int,
        cct: Int
    ): FloatArray {
        val archive = archiveFor(profile) ?: return DEFAULT_SHADING_PARAMS.copyOf()
        return blendedShading(archive, zoom, lux, cct)
    }

    /**
     * Applies exact adaptive `.bin` 17^3 LUT and/or `m9::leicaPixel` 8-float sigmoid optical shading
     * on the active [Gpu] context. Leaves [input] untouched and returns a newly acquired [GpuImage].
     */
    fun applyAdaptiveLookupAndShading(
        gpu: Gpu,
        input: GpuImage,
        useM3: Boolean,
        metrics: LeicaSceneMetrics,
        zoomRatio: Float,
        sceneName: String = "common",
        applyShading: Boolean = true,
        lutStrength: Float = 0.65f,
        shadingStrength: Float = 0.85f,
        strip: StripRegion? = null
    ): GpuImage = applyAdaptiveLookupAndShading(
        gpu = gpu,
        input = input,
        profile = if (useM3) ParamProfile.M3 else ParamProfile.M9,
        metrics = metrics,
        zoomRatio = zoomRatio,
        sceneName = sceneName,
        applyShading = applyShading,
        lutStrength = lutStrength,
        shadingStrength = shadingStrength,
        strip = strip
    )

    /**
     * Applies exact adaptive `.bin` 17^3 LUT and/or `m9::leicaPixel` 8-float sigmoid optical shading
     * for [profile] (M9, M10-R, or M3). Leaves [input] untouched and returns a newly acquired [GpuImage].
     */
    fun applyAdaptiveLookupAndShading(
        gpu: Gpu,
        input: GpuImage,
        profile: ParamProfile,
        metrics: LeicaSceneMetrics,
        zoomRatio: Float,
        sceneName: String = "common",
        applyShading: Boolean = true,
        lutStrength: Float = 0.65f,
        shadingStrength: Float = 0.85f,
        strip: StripRegion? = null
    ): GpuImage {
        val archive = archiveFor(profile) ?: return CiOps.copy(gpu, input)
        val luxIdx = metrics.estimatedLux.roundToInt().coerceIn(0, 1000)
        val cctVal = metrics.estimatedCCT.roundToInt().coerceIn(2000, 10000)

        var working = input
        var ownsWorking = false
        try {
            if (lutStrength > 0.005f) {
                val cube = blendedCube(archive, sceneName, luxIdx, cctVal)
                if (cube != null) {
                    val buf = ByteBuffer.allocateDirect(cube.size * 4).order(ByteOrder.nativeOrder())
                    buf.asFloatBuffer().put(cube)
                    buf.rewind()
                    val graded = gpu.lut3d(ParamArchive.LUT_DIM, buf).use { lut ->
                        CiOps.colorCube(gpu, working, lut, strength = lutStrength.coerceIn(0.0f, 1.0f))
                    }
                    if (ownsWorking) working.close()
                    working = graded
                    ownsWorking = true
                }
            }

            if (applyShading && shadingStrength > 0.005f && working.width > 8 && working.height > 8) {
                val sh = blendedShading(archive, zoomRatio, luxIdx, cctVal)
                val shaded = applyPixelShading(gpu, working, sh, shadingStrength, strip)
                if (ownsWorking) working.close()
                working = shaded
                ownsWorking = true
            }

            return if (ownsWorking) {
                working
            } else {
                CiOps.copy(gpu, input)
            }
        } catch (t: Throwable) {
            if (ownsWorking) working.close()
            throw t
        }
    }

    /** Swift-signature convenience overload running on the active/stills [GpuContext]. */
    fun applyAdaptiveLookupAndShading(
        input: GpuImage,
        useM3: Boolean,
        metrics: LeicaSceneMetrics,
        zoomRatio: Float,
        sceneName: String = "common",
        applyShading: Boolean = true,
        lutStrength: Float = 0.65f,
        shadingStrength: Float = 0.85f
    ): GpuImage = activeGpuContext().run {
        applyAdaptiveLookupAndShading(
            gpu = this,
            input = input,
            useM3 = useM3,
            metrics = metrics,
            zoomRatio = zoomRatio,
            sceneName = sceneName,
            applyShading = applyShading,
            lutStrength = lutStrength,
            shadingStrength = shadingStrength
        )
    }

    /** Swift-signature convenience overload running on the active/stills [GpuContext]. */
    fun applyAdaptiveLookupAndShading(
        input: GpuImage,
        profile: ParamProfile,
        metrics: LeicaSceneMetrics,
        zoomRatio: Float,
        sceneName: String = "common",
        applyShading: Boolean = true,
        lutStrength: Float = 0.65f,
        shadingStrength: Float = 0.85f
    ): GpuImage = activeGpuContext().run {
        applyAdaptiveLookupAndShading(
            gpu = this,
            input = input,
            profile = profile,
            metrics = metrics,
            zoomRatio = zoomRatio,
            sceneName = sceneName,
            applyShading = applyShading,
            lutStrength = lutStrength,
            shadingStrength = shadingStrength
        )
    }

    /**
     * Directly dispatches `leica_m9_pixel_shading.comp` with explicit 8-float [params] and
     * [strength]. Leaves [input] untouched and returns a newly acquired [GpuImage].
     */
    fun applyPixelShading(
        gpu: Gpu,
        input: GpuImage,
        params: FloatArray,
        strength: Float,
        strip: StripRegion? = null
    ): GpuImage {
        require(params.size >= 8) { "Pixel shading requires 8 float params, got ${params.size}" }
        val region = strip ?: StripRegion.full(input)
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = false)
        try {
            gpu.dispatch(SHADER_M9_PIXEL_SHADING, listOf(out), listOf(input)) {
                vec4("uP03", params[0], params[1], params[2], params[3])
                vec4("uP47", params[4], params[5], params[6], params[7])
                float("uStrength", strength)
                vec2("uTileOrigin", region.tileOriginX.toFloat(), region.tileOriginY.toFloat())
                vec2("uFullSize", region.fullWidth.toFloat(), region.fullHeight.toFloat())
            }
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    internal fun archiveFor(profile: ParamProfile): ParamArchive? = when (profile) {
        ParamProfile.M9 -> m9Archive
        ParamProfile.M10R -> m10rArchive ?: m9Archive
        ParamProfile.M3 -> m3Archive
    }

    internal fun findPair(bins: List<Bin>, value: Int): Pair<Bin, Bin> {
        if (bins.isEmpty()) {
            val zero = Bin(0, 0, 0, emptyList())
            return zero to zero
        }
        for (i in bins.indices) {
            val b = bins[i]
            if (value <= b.hi) {
                if (value < b.lo && i > 0) {
                    return bins[i - 1] to b
                }
                return b to b
            }
        }
        val last = bins[bins.lastIndex]
        return last to last
    }

    internal fun fraction(value: Int, a: Bin, b: Bin): Float {
        val span = b.lo - a.hi
        if (span == 0) return 0.0f
        return max(0.0f, min(1.0f, (value - a.hi).toFloat() / span.toFloat()))
    }

    internal fun corners(tree: List<Bin>, lux: Int, cct: Int): List<Pair<Int, Float>> {
        val (l0, l1) = findPair(tree, lux)
        val (c00, c01) = findPair(l0.sub, cct)
        val (c10, c11) = findPair(l1.sub, cct)

        val fl = fraction(lux, l0, l1)
        val fc0 = fraction(cct, c00, c01)
        val fc1 = fraction(cct, c10, c11)

        val w00 = (1.0f - fl) * (1.0f - fc0)
        val w01 = (1.0f - fl) * fc0
        val w10 = fl * (1.0f - fc1)
        val w11 = fl * fc1

        val merged = LinkedHashMap<Int, Float>(4)
        fun add(idx: Int, w: Float) {
            if (w > 0.0001f) {
                merged[idx] = (merged[idx] ?: 0.0f) + w
            }
        }
        add(c00.index, w00)
        add(c01.index, w01)
        add(c10.index, w10)
        add(c11.index, w11)
        return merged.entries.map { it.key to it.value }
    }

    private fun blendedCube(archive: ParamArchive, scene: String, lux: Int, cct: Int): FloatArray? {
        val tree = archive.scenes[scene] ?: archive.scenes["common"] ?: return null
        val weights = corners(tree, lux, cct)
        if (weights.isEmpty()) return null

        val lutBytes = ParamArchive.LUT_BYTES
        val blended = FloatArray(lutBytes)
        val raw = archive.raw
        for ((idx, w) in weights) {
            val base = archive.lutOff + idx * lutBytes
            if (base < 0 || base + lutBytes > raw.size) continue
            for (k in 0 until lutBytes) {
                blended[k] += (raw[base + k].toInt() and 0xFF).toFloat() * w
            }
        }

        // Archive layout is already B-slowest, G-middle, R-fastest RGB: ((b*17 + g)*17 + r)*3 -> [r, g, b].
        val voxelCount = ParamArchive.LUT_DIM * ParamArchive.LUT_DIM * ParamArchive.LUT_DIM
        val rgba = FloatArray(voxelCount * 4)
        val inv255 = 1.0f / 255.0f
        for (i in 0 until voxelCount) {
            val s = i * 3
            val d = i * 4
            rgba[d] = (blended[s] * inv255).coerceIn(0.0f, 1.0f)
            rgba[d + 1] = (blended[s + 1] * inv255).coerceIn(0.0f, 1.0f)
            rgba[d + 2] = (blended[s + 2] * inv255).coerceIn(0.0f, 1.0f)
            rgba[d + 3] = 1.0f
        }
        return rgba
    }

    private fun blendedShading(archive: ParamArchive, zoom: Float, lux: Int, cct: Int): FloatArray {
        if (archive.zooms.isEmpty()) return DEFAULT_SHADING_PARAMS.copyOf()
        var bestIdx = 0
        for (i in archive.zooms.indices) {
            if (zoom >= archive.zooms[i]) bestIdx = i
        }
        val weights = corners(archive.shadingTrees[bestIdx], lux, cct)
        val out = FloatArray(8)
        val raw = archive.raw
        for ((idx, w) in weights) {
            val base = archive.shadeOff + idx * 32
            if (base < 0 || base + 32 > raw.size) continue
            for (k in 0 until 8) {
                val off = base + k * 4
                val bits = (raw[off].toInt() and 0xFF) or
                    ((raw[off + 1].toInt() and 0xFF) shl 8) or
                    ((raw[off + 2].toInt() and 0xFF) shl 16) or
                    ((raw[off + 3].toInt() and 0xFF) shl 24)
                out[k] += Float.fromBits(bits) * w
            }
        }
        if (out[3] < 0.1f) return DEFAULT_SHADING_PARAMS.copyOf()
        return out
    }

    private fun activeGpuContext(): GpuContext =
        if (Thread.currentThread().name == "Auri-GPU-preview") GpuContext.preview else GpuContext.stills

    companion object {
        const val ASSET_M9_SNAPSHOT = "leica_engine/leica_filter_param_m9_snapshot.bin"
        const val ASSET_M10R_SNAPSHOT = "leica_engine/leica_filter_param_m10r_snapshot.bin"
        const val ASSET_M3 = "leica_engine/leica_filter_param_m3.bin"
        const val SHADER_M9_PIXEL_SHADING = "leica_m9_pixel_shading.comp"

        val DEFAULT_SHADING_PARAMS: FloatArray =
            floatArrayOf(3.0f, 0.1f, 5.0f, 1.02f, 4.3f, 0.6f, 1.15f, 0.1f)

        private val lock = Any()

        @Volatile
        private var instance: LeicaParamsShadingEngine? = null

        fun init(context: Context) {
            if (instance != null) return
            synchronized(lock) {
                if (instance == null) {
                    instance = LeicaParamsShadingEngine(context.applicationContext.assets)
                }
            }
        }

        val isInitialized: Boolean get() = instance != null

        val shared: LeicaParamsShadingEngine
            get() = instance
                ?: error("LeicaParamsShadingEngine.init(context) must be called before accessing shared")

        internal fun resetForTest() {
            synchronized(lock) { instance = null }
        }

        private fun loadAssetArchive(assets: AssetManager, path: String): ParamArchive? {
            return try {
                val bytes = assets.open(path).use { it.readBytes() }
                ParamArchive.parse(bytes)
            } catch (_: IOException) {
                null
            }
        }
    }
}
