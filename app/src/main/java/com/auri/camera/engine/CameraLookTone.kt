package com.auri.camera.engine

import android.content.Context
import android.content.res.AssetManager
import com.auri.camera.BuildConfig
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Port of `CameraLookToneEngine` (`LeicaReferenceAndTone.swift` lines 788-1363):
 * `ToneCatalog`, `ToneTable` CLU1 tetrahedral interpolation, `ToneMath.toned` / `ToneMath.intensify`,
 * `ToneMath.film`, and `NightHighlights.shoulder`.
 */
class CameraLookToneEngine private constructor(
    private val catalog: Map<String, ToneParams>,
    private val cluLoader: (Int) -> ByteArray?
) {
    @Serializable
    data class ToneParams(
        val strength: Float,
        val grain: Float,
        val shadows: Float,
        val midtones: Float,
        val highlights: Float,
        val grainSize: Float,
        val roughness: Float,
        val colorVariation: Float,
        val vignette: Float,
        val midpoint: Float,
        val clarity: Float,
        val luma: List<Float>,
        val rgb: List<Float>
    )

    class CLU1Table(
        val dimension: Int,
        val minDomain: FloatArray,
        val maxDomain: FloatArray,
        val rgbaFloats: FloatArray // n^3 * 4 floats, B-major: ((b * n + g) * n + r) * 4
    ) {
        init {
            require(dimension >= 2)
            require(minDomain.size == 3 && maxDomain.size == 3)
            require(rgbaFloats.size == dimension * dimension * dimension * 4)
        }
    }

    private class CachedGpuLut(
        val table: CLU1Table,
        val cluBuffer: GpuBuffer,
        val lumaBuffer: GpuBuffer,
        val rgbBuffer: GpuBuffer
    ) {
        fun close() {
            cluBuffer.close()
            lumaBuffer.close()
            rgbBuffer.close()
        }
    }

    private val cluLock = Any()
    private val cluTableCache = HashMap<String, CLU1Table>()
    private val cluGpuCache = HashMap<String, CachedGpuLut>()

    init {
        if (BuildConfig.DEBUG) {
            runCLU1GoldenSelfTest()
        }
    }

    fun params(filterKey: String): ToneParams? = catalog[filterKey]

    fun loadCLU1Table(filterKey: String): CLU1Table? {
        val idx = cluKeyOrder.indexOf(filterKey)
        if (idx < 0) return null
        synchronized(cluLock) {
            cluTableCache[filterKey]?.let { return it }
        }
        val raw = cluLoader(idx) ?: return null
        val table = parseCLU1Table(raw) ?: return null
        val evictedGpu = ArrayList<CachedGpuLut>()
        synchronized(cluLock) {
            if (cluTableCache.size > 12) {
                cluTableCache.clear()
                evictedGpu.addAll(cluGpuCache.values)
                cluGpuCache.clear()
            }
            cluTableCache[filterKey] = table
        }
        for (e in evictedGpu) e.close()
        return table
    }

    fun loadCLU1Cube(filterKey: String): CubePayload? {
        val table = loadCLU1Table(filterKey) ?: return null
        return CubePayload(table.dimension, table.rgbaFloats.copyOf())
    }

    /**
     * Applies single-pass CameraLook pipeline (`ToneTable` tetrahedral CLU1 + domain min/max ->
     * RGB/Luma curves -> `ToneMath.intensify(params.strength)` -> `ToneMath.film` clarity /
     * vignette / 3-band grain) with user-strength blend.
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     * Pass [fullWidth], [fullHeight], [offsetX], [offsetY] when rendering >16 MP horizontal strips.
     */
    fun applyCameraLookTone(
        gpu: Gpu,
        input: GpuImage,
        filterKey: String,
        strength: Double,
        isPreview: Boolean,
        useBundledCLU1: Boolean = true,
        fullWidth: Int = input.width,
        fullHeight: Int = input.height,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): GpuImage {
        val p = catalog[filterKey]
        if (p == null || strength <= 0.005 || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }

        val lutEntry: CachedGpuLut?
        var tempLumaBuf: GpuBuffer? = null
        var tempRgbBuf: GpuBuffer? = null
        var tempDummyCluBuf: GpuBuffer? = null

        try {
            if (useBundledCLU1) {
                var cached = synchronized(cluLock) { cluGpuCache[filterKey] }
                if (cached != null && (cached.cluBuffer.isClosed || cached.lumaBuffer.isClosed || cached.rgbBuffer.isClosed)) {
                    cached = null
                }
                if (cached == null) {
                    val table = loadCLU1Table(filterKey)
                    if (table != null) {
                        val cluBuf = uploadFloatBuffer(gpu, table.rgbaFloats)
                        val lumaBuf = uploadFloatBuffer(gpu, buildCurve256(p.luma))
                        val rgbBuf = uploadFloatBuffer(gpu, buildCurve256(p.rgb))
                        val entry = CachedGpuLut(table, cluBuf, lumaBuf, rgbBuf)
                        val old = synchronized(cluLock) { cluGpuCache.put(filterKey, entry) }
                        old?.close()
                        cached = entry
                    }
                }
                lutEntry = cached
            } else {
                lutEntry = null
            }

            val lumaBuf: GpuBuffer
            val rgbBuf: GpuBuffer
            val cluBuf: GpuBuffer
            if (lutEntry != null) {
                lumaBuf = lutEntry.lumaBuffer
                rgbBuf = lutEntry.rgbBuffer
                cluBuf = lutEntry.cluBuffer
            } else {
                tempLumaBuf = uploadFloatBuffer(gpu, buildCurve256(p.luma))
                tempRgbBuf = uploadFloatBuffer(gpu, buildCurve256(p.rgb))
                tempDummyCluBuf = uploadFloatBuffer(gpu, floatArrayOf(0f, 0f, 0f, 1f))
                lumaBuf = tempLumaBuf
                rgbBuf = tempRgbBuf
                cluBuf = tempDummyCluBuf
            }

            val minD = lutEntry?.table?.minDomain ?: DEFAULT_MIN_DOMAIN
            val maxD = lutEntry?.table?.maxDomain ?: DEFAULT_MAX_DOMAIN
            val invSpanR = 1.0f / max(1e-5f, maxD[0] - minD[0])
            val invSpanG = 1.0f / max(1e-5f, maxD[1] - minD[1])
            val invSpanB = 1.0f / max(1e-5f, maxD[2] - minD[2])

            val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
            try {
                gpu.dispatch(
                    shader = SHADER_TONE_FILM,
                    out = listOf(out),
                    inputs = listOf(input, lumaBuf, rgbBuf, cluBuf)
                ) {
                    float("uClarity", p.clarity)
                    float("uVignette", p.vignette)
                    float("uMidpoint", p.midpoint)
                    float("uGrain", if (isPreview) p.grain * 0.35f else p.grain)
                    float("uShadows", p.shadows)
                    float("uMidtones", p.midtones)
                    float("uHighlights", p.highlights)
                    float("uGrainSize", max(0.5f, p.grainSize))
                    float("uRoughness", p.roughness)
                    float("uColorVariation", p.colorVariation)
                    float("uParamStrength", p.strength.coerceIn(1.0f, 1.8f))
                    float("uUserStrength", strength.toFloat().coerceIn(0.0f, 1.0f))
                    vec3("uMinDomain", minD[0], minD[1], minD[2])
                    vec3("uInvSpan", invSpanR, invSpanG, invSpanB)
                    uint("uLutDim", lutEntry?.table?.dimension ?: 0)
                    uint("uUseLut", if (lutEntry != null) 1 else 0)
                    uint("uSeed", fnv1a32(filterKey))
                    int("uFullWidth", fullWidth)
                    int("uFullHeight", fullHeight)
                    int("uOffsetX", offsetX)
                    int("uOffsetY", offsetY)
                }
                gpu.barrier()
                return out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        } finally {
            tempLumaBuf?.close()
            tempRgbBuf?.close()
            tempDummyCluBuf?.close()
        }
    }

    /**
     * Exact `NightHighlights.shoulder` (classes19.dex): triggers when dark night scene
     * (`p50 < 0.30 && estimatedLux < 60.0`) or when [force] is true, rolling speculars above 0.72
     * via `0.72 + 0.28 * u / (1 + 0.32 * u)`.
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyNightHighlightsShoulder(
        gpu: Gpu,
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        force: Boolean = false
    ): GpuImage = applyNightHighlightsShoulder(
        gpu = gpu,
        input = input,
        p50 = metrics.p50,
        estimatedLux = metrics.estimatedLux,
        force = force
    )

    fun applyNightHighlightsShoulder(
        gpu: Gpu,
        input: GpuImage,
        p50: Float,
        estimatedLux: Float,
        force: Boolean = false
    ): GpuImage {
        if ((!force && !(p50 < 0.30f && estimatedLux < 60.0f)) || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }
        val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
        try {
            gpu.dispatch(SHADER_NIGHT_SHOULDER, listOf(out), listOf(input))
            gpu.barrier()
            return out
        } catch (t: Throwable) {
            out.close()
            throw t
        }
    }

    /** Releases cached GPU SSBO buffers for CLU1 tables and curves. */
    fun releaseGpuCache() {
        val toClose = ArrayList<CachedGpuLut>()
        synchronized(cluLock) {
            toClose.addAll(cluGpuCache.values)
            cluGpuCache.clear()
        }
        for (entry in toClose) entry.close()
    }

    private fun uploadFloatBuffer(gpu: Gpu, values: FloatArray): GpuBuffer {
        val buf = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
        buf.asFloatBuffer().put(values)
        buf.rewind()
        return gpu.buffer(values.size * 4, buf)
    }

    companion object {
        const val SHADER_TONE_FILM = "cameralook_tone_film.comp"
        const val SHADER_NIGHT_SHOULDER = "cameralook_night_shoulder.comp"

        private val DEFAULT_MIN_DOMAIN = floatArrayOf(0f, 0f, 0f)
        private val DEFAULT_MAX_DOMAIN = floatArrayOf(1f, 1f, 1f)
        private val json = Json { ignoreUnknownKeys = true }

        /** Exact `ToneCatalog.names()` index order (`0..22 -> tone-0.lut .. tone-22.lut`). */
        val cluKeyOrder: List<String> = listOf(
            "cl_ricoh_gr3", "cl_sigma_bf", "cl_fuji_cc2", "cl_pearl", "cl_pocket",
            "cl_fuji_nn", "cl_fuji_nc", "cl_ricoh_pos", "cl_ricoh_neg", "cl_allround_400",
            "cl_hassel_blue", "cl_kodak_5207", "cl_fuji_cc", "cl_800t_cool", "cl_fuji_c200",
            "cl_canon_g7x2", "cl_kodak_5219", "cl_classic_u", "cl_canon_g12", "cl_kodak_64",
            "cl_portra_160", "cl_hassel_blue2", "cl_lumix_s9"
        )

        @Volatile
        private var instance: CameraLookToneEngine? = null

        fun getInstance(context: Context): CameraLookToneEngine {
            return instance ?: synchronized(this) {
                instance ?: fromAssets(context.applicationContext.assets).also { instance = it }
            }
        }

        fun fromAssets(assets: AssetManager): CameraLookToneEngine {
            val catalogJson = try {
                assets.open("leica_engine/cameralook_tone_params.json").bufferedReader().use { it.readText() }
            } catch (_: IOException) {
                null
            }
            val parsed = if (catalogJson != null) parseCatalogJson(catalogJson) else emptyMap()
            return CameraLookToneEngine(parsed) { idx ->
                try {
                    assets.open("leica_engine/cameralook/tone-$idx.lut").use { it.readBytes() }
                } catch (_: IOException) {
                    null
                }
            }
        }

        fun fromRawData(
            catalogJson: String,
            cluLoader: (Int) -> ByteArray?
        ): CameraLookToneEngine = CameraLookToneEngine(parseCatalogJson(catalogJson), cluLoader)

        fun parseCatalogJson(rawJson: String): Map<String, ToneParams> =
            json.decodeFromString(rawJson)

        /**
         * Deterministic FNV-1a 32-bit hash for reproducible film grain seed across launches (H-F4).
         */
        fun fnv1a32(s: String): Int {
            var h = 0x811C9DC5.toInt() // 2166136261u
            for (b in s.toByteArray(Charsets.UTF_8)) {
                h = h xor (b.toInt() and 0xFF)
                h *= 16777619
            }
            return h
        }

        /**
         * Builds a 256-entry normalized curve LUT from control points `[x0, y0, x1, y1, ...]` (0..255).
         */
        fun buildCurve256(pts: List<Float>): FloatArray {
            if (pts.size < 4 || pts.size % 2 != 0) {
                return FloatArray(256) { it / 255.0f }
            }
            val n = pts.size / 2
            val lut = FloatArray(256)
            for (i in 0 until 256) {
                val x = i.toFloat()
                if (x <= pts[0]) {
                    lut[i] = pts[1] / 255.0f
                } else if (x >= pts[(n - 1) * 2]) {
                    lut[i] = pts[(n - 1) * 2 + 1] / 255.0f
                } else {
                    var seg = 0
                    while (seg < n - 2 && x > pts[(seg + 1) * 2]) seg++
                    val x0 = pts[seg * 2]
                    val y0 = pts[seg * 2 + 1]
                    val x1 = pts[(seg + 1) * 2]
                    val y1 = pts[(seg + 1) * 2 + 1]
                    val t = ((x - x0) / max(1e-4f, x1 - x0)).coerceIn(0.0f, 1.0f)
                    lut[i] = (y0 + (y1 - y0) * t) / 255.0f
                }
            }
            return lut
        }

        /**
         * Exact parser for leica.apk `CLU1` binary LUT format (`ToneTable.<init>` in classes19.dex):
         * BE u32 magic `0x434C5531`, BE u32 `n` (32 or 33), BE f32 `min[3]`, BE f32 `max[3]`,
         * then `n^3 * 3` BE f32 entries in B-major (`((b * n + g) * n + r) * 3`) order.
         */
        fun parseCLU1Table(
            raw: ByteArray,
            verifyCornerPolarity: Boolean = BuildConfig.DEBUG
        ): CLU1Table? {
            if (raw.size < 32) return null

            fun u32BE(off: Int): Int =
                ((raw[off].toInt() and 0xFF) shl 24) or
                    ((raw[off + 1].toInt() and 0xFF) shl 16) or
                    ((raw[off + 2].toInt() and 0xFF) shl 8) or
                    (raw[off + 3].toInt() and 0xFF)

            fun f32BE(off: Int): Float = Float.fromBits(u32BE(off))

            if (u32BE(0) != 0x434C5531) return null // "CLU1"
            val n = u32BE(4)
            if (n < 2 || n > 65) return null
            val entries = n * n * n
            if (raw.size < 32 + entries * 12) return null

            val minR = f32BE(8)
            val minG = f32BE(12)
            val minB = f32BE(16)
            val maxR = f32BE(20)
            val maxG = f32BE(24)
            val maxB = f32BE(28)

            val validR = minR.isFinite() && maxR.isFinite() && maxR > minR
            val validG = minG.isFinite() && maxG.isFinite() && maxG > minG
            val validB = minB.isFinite() && maxB.isFinite() && maxB > minB

            val safeMin = floatArrayOf(
                if (validR) minR else 0.0f,
                if (validG) minG else 0.0f,
                if (validB) minB else 0.0f
            )
            val safeMax = floatArrayOf(
                if (validR) maxR else 1.0f,
                if (validG) maxG else 1.0f,
                if (validB) maxB else 1.0f
            )

            val rgba = FloatArray(entries * 4)
            var src = 32
            var dst = 0
            for (i in 0 until entries) {
                val rv = f32BE(src)
                val gv = f32BE(src + 4)
                val bv = f32BE(src + 8)
                rgba[dst] = if (rv.isFinite()) rv.coerceIn(0.0f, 1.0f) else 0.0f
                rgba[dst + 1] = if (gv.isFinite()) gv.coerceIn(0.0f, 1.0f) else 0.0f
                rgba[dst + 2] = if (bv.isFinite()) bv.coerceIn(0.0f, 1.0f) else 0.0f
                rgba[dst + 3] = 1.0f
                src += 12
                dst += 4
            }

            if (verifyCornerPolarity) {
                // Runtime B-major [R, G, B] corner-axis polarity self-check (H-F1)
                val rIdx = (n - 1) * 4
                val gIdx = (n - 1) * n * 4
                val bIdx = (n - 1) * n * n * 4
                check(rgba[rIdx] >= rgba[rIdx + 1] && rgba[rIdx] >= rgba[rIdx + 2]) {
                    "CLU1 R-corner polarity mismatch"
                }
                check(rgba[gIdx + 1] >= rgba[gIdx] && rgba[gIdx + 1] >= rgba[gIdx + 2]) {
                    "CLU1 G-corner polarity mismatch"
                }
                check(rgba[bIdx + 2] >= rgba[bIdx] && rgba[bIdx + 2] >= rgba[bIdx + 1]) {
                    "CLU1 B-corner polarity mismatch"
                }
            }

            return CLU1Table(n, safeMin, safeMax, rgba)
        }

        fun parseCLU1(raw: ByteArray): CubePayload? {
            val table = parseCLU1Table(raw) ?: return null
            return CubePayload(table.dimension, table.rgbaFloats)
        }

        /**
         * Exact CPU reference of 6-tetrahedron CLU1 interpolation (`ToneTable.map`).
         */
        fun sampleCLU1Tetrahedral(
            table: CLU1Table,
            r: Float,
            g: Float,
            b: Float,
            outRgb: FloatArray = FloatArray(3)
        ): FloatArray {
            val n = table.dimension
            val minD = table.minDomain
            val maxD = table.maxDomain
            val nr = ((r - minD[0]) / max(1e-5f, maxD[0] - minD[0])).coerceIn(0.0f, 1.0f) * (n - 1)
            val ng = ((g - minD[1]) / max(1e-5f, maxD[1] - minD[1])).coerceIn(0.0f, 1.0f) * (n - 1)
            val nb = ((b - minD[2]) / max(1e-5f, maxD[2] - minD[2])).coerceIn(0.0f, 1.0f) * (n - 1)

            val r0 = min(n - 2, nr.toInt())
            val g0 = min(n - 2, ng.toInt())
            val b0 = min(n - 2, nb.toInt())
            val fr = nr - r0
            val fg = ng - g0
            val fb = nb - b0

            val strideG = n * 4
            val strideB = n * n * 4
            val base = r0 * 4 + g0 * strideG + b0 * strideB
            val i111 = base + 4 + strideG + strideB

            val i1: Int
            val i2: Int
            val w1: Float
            val w2: Float
            val w3: Float
            if (fr >= fg) {
                if (fg >= fb) {
                    i1 = base + 4; i2 = base + 4 + strideG
                    w1 = fr; w2 = fg; w3 = fb
                } else if (fr >= fb) {
                    i1 = base + 4; i2 = base + 4 + strideB
                    w1 = fr; w2 = fb; w3 = fg
                } else {
                    i1 = base + strideB; i2 = base + 4 + strideB
                    w1 = fb; w2 = fr; w3 = fg
                }
            } else {
                if (fr >= fb) {
                    i1 = base + strideG; i2 = base + 4 + strideG
                    w1 = fg; w2 = fr; w3 = fb
                } else if (fg >= fb) {
                    i1 = base + strideG; i2 = base + strideG + strideB
                    w1 = fg; w2 = fb; w3 = fr
                } else {
                    i1 = base + strideB; i2 = base + strideG + strideB
                    w1 = fb; w2 = fg; w3 = fr
                }
            }

            val lut = table.rgbaFloats
            val w0 = 1.0f - w1
            val w12 = w1 - w2
            val w23 = w2 - w3
            for (ch in 0 until 3) {
                val v = w0 * lut[base + ch] + w12 * lut[i1 + ch] + w23 * lut[i2 + ch] + w3 * lut[i111 + ch]
                outRgb[ch] = v.coerceIn(0.0f, 1.0f)
            }
            return outRgb
        }

        /**
         * Exact `ToneMath.intensify`: soft-headroom asymptotic boost without hard clipping.
         */
        fun toneIntensify(orig: Float, curved: Float, strength: Float): Float {
            val s = strength.coerceIn(1.0f, 1.8f) - 1.0f
            val d = s * (curved - orig)
            val room = if (d >= 0.0f) 1.0f - curved else curved
            var out = curved
            if (room > 1e-6f) {
                out += (d * room) / (room + abs(d))
            }
            return out.coerceIn(0.0f, 1.0f)
        }

        /**
         * Golden self-test verifying `parseCLU1Table` B-major layout and 6-tetrahedron
         * interpolation (H-F1), ported verbatim from `CameraLookToneEngine.runCLU1GoldenSelfTest`.
         */
        fun runCLU1GoldenSelfTest() {
            // Analytical 2x2x2 B-major CLU1 binary: out = (0.2+0.7r, 0.1+0.8g, 0.05+0.9b)
            val buf = ByteBuffer.allocate(32 + 8 * 12).order(ByteOrder.BIG_ENDIAN)
            buf.putInt(0x434C5531) // "CLU1"
            buf.putInt(2)
            buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(0f)
            buf.putFloat(1f); buf.putFloat(1f); buf.putFloat(1f)
            for (b in 0 until 2) {
                for (g in 0 until 2) {
                    for (r in 0 until 2) {
                        buf.putFloat(0.2f + 0.7f * r)
                        buf.putFloat(0.1f + 0.8f * g)
                        buf.putFloat(0.05f + 0.9f * b)
                    }
                }
            }
            val table = parseCLU1Table(buf.array(), verifyCornerPolarity = true)
                ?: error("CLU1 self-test failed to parse synthetic 2x2x2 CLU1")

            val probeR = 0.25f
            val probeG = 0.60f
            val probeB = 0.80f
            val out = sampleCLU1Tetrahedral(table, probeR, probeG, probeB)
            val expR = 0.2f + 0.7f * probeR
            val expG = 0.1f + 0.8f * probeG
            val expB = 0.05f + 0.9f * probeB
            check(
                abs(out[0] - expR) < 1e-5f &&
                    abs(out[1] - expG) < 1e-5f &&
                    abs(out[2] - expB) < 1e-5f
            ) {
                "CLU1 tetrahedral golden mismatch: got (${out[0]}, ${out[1]}, ${out[2]}) " +
                    "expected ($expR, $expG, $expB)"
            }
        }
    }
}
