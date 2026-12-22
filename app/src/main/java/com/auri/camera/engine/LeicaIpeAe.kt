package com.auri.camera.engine

import android.content.Context
import android.content.res.AssetManager
import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuImage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Port of `LeicaIpeAeEngine` (`LeicaReferenceAndTone.swift` lines 2111-2325):
 * Metadata-routed Qualcomm IPE (`gamma152_ipe_v2` 257-entry tone curve + `cc15_ipe_v2` 3x3
 * color correction matrix) and `ae_m9.json` stylization exposure scale from `ipe_ae_compact.json`.
 */
class LeicaIpeAeEngine private constructor(
    private val tables: CompactIpeAe?
) {
    @Serializable
    data class IpeTableEntry(
        val path: List<List<Float>>,
        val data: List<Float>
    )

    @Serializable
    data class IpeProfileSet(
        val gamma152: List<IpeTableEntry>,
        val cc15: List<IpeTableEntry>,
        val tmc202: List<IpeTableEntry> = emptyList()
    )

    @Serializable
    data class AeStylization(
        @SerialName("lux_nodes") val luxNodes: List<Float>,
        @SerialName("target_scale") val targetScale: List<Float>
    )

    @Serializable
    data class CompactIpeAe(
        val m9: IpeProfileSet,
        val tele: IpeProfileSet,
        @SerialName("ae_stylization") val aeStylization: AeStylization
    )

    val isLoaded: Boolean get() = tables != null

    /**
     * Queries `ae_m9.json` `style_base_target_scale` interpolated along `lux_nodes`.
     */
    fun aeStylizationScale(lux: Float): Float {
        val ae = tables?.aeStylization ?: return 0.85f
        val nodes = ae.luxNodes
        val vals = ae.targetScale
        if (nodes.isEmpty() || nodes.size != vals.size) return 0.85f
        if (lux <= nodes[0]) return vals[0]
        if (lux >= nodes[nodes.lastIndex]) return vals[vals.lastIndex]
        for (i in 0 until nodes.lastIndex) {
            if (lux <= nodes[i + 1]) {
                val t = (lux - nodes[i]) / max(1e-4f, nodes[i + 1] - nodes[i])
                return vals[i] + (vals[i + 1] - vals[i]) * t
            }
        }
        return vals[vals.lastIndex]
    }

    /**
     * Selects the best matching Qualcomm IPE table entry for `(lux, cct, dr)`.
     */
    fun selectBestEntry(
        entries: List<IpeTableEntry>,
        lux: Float,
        cct: Float,
        dr: Float
    ): IpeTableEntry? {
        if (entries.isEmpty()) return null
        var best = entries[0]
        var bestErr = Float.MAX_VALUE
        for (entry in entries) {
            var err = 0.0f
            for (cond in entry.path) {
                if (cond.size < 3) continue
                val lo = cond[1]
                val hi = cond[2]
                // Qualcomm IPE trigger heuristic: CCT in [2000..10000], lux in [0..1000], DR/gain in [0..64]
                val v = when {
                    hi >= 2000.0f -> cct
                    hi >= 120.0f -> lux
                    else -> dr
                }
                if (v < lo) err += (lo - v) / max(1.0f, hi)
                else if (v > hi) err += (v - hi) / max(1.0f, hi)
            }
            if (err < bestErr) {
                bestErr = err
                best = entry
            }
        }
        return best
    }

    /**
     * Resolved IPE shader parameters for `(metrics, zoomRatio)` (exposed for tests and inspection).
     */
    data class ResolvedIpeParams(
        val gamma257: FloatArray,
        val row0: FloatArray,
        val row1: FloatArray,
        val row2: FloatArray,
        val aeEvMul: Float
    )

    fun resolveParams(metrics: LeicaSceneMetrics, zoomRatio: Float): ResolvedIpeParams? {
        val tbl = tables ?: return null
        val set = if (zoomRatio >= 2.5f) tbl.tele else tbl.m9
        val gEntry = selectBestEntry(set.gamma152, metrics.estimatedLux, metrics.estimatedCCT, metrics.dynamicRange)
            ?: return null
        val ccEntry = selectBestEntry(set.cc15, metrics.estimatedLux, metrics.estimatedCCT, metrics.dynamicRange)
            ?: return null
        if (gEntry.data.size < 257 || ccEntry.data.size < 9) return null

        val gMax = max(255.0f, gEntry.data.lastOrNull() ?: 1023.0f)
        val gamma257 = FloatArray(257) { i -> (gEntry.data[i] / gMax).coerceIn(0.0f, 1.0f) }

        val m = ccEntry.data
        val rSum = max(0.5f, m[0] + m[1] + m[2])
        val gSum = max(0.5f, m[3] + m[4] + m[5])
        val bSum = max(0.5f, m[6] + m[7] + m[8])

        val aeScale = aeStylizationScale(metrics.estimatedLux)
        val aeEvMul = 1.0f - (1.0f - aeScale) * 0.14f

        return ResolvedIpeParams(
            gamma257 = gamma257,
            row0 = floatArrayOf(m[0] / rSum, m[1] / rSum, m[2] / rSum),
            row1 = floatArrayOf(m[3] / gSum, m[4] / gSum, m[5] / gSum),
            row2 = floatArrayOf(m[6] / bSum, m[7] / bSum, m[8] / bSum),
            aeEvMul = aeEvMul
        )
    }

    /**
     * Applies metadata-routed `gamma152` 257-entry tone curve, row-normalized `cc15` 3x3 matrix,
     * and `ae_m9` target scaling.
     *
     * Leaves [input] untouched and returns a newly owned [GpuImage].
     */
    fun applyIpeColorAndGamma(
        gpu: Gpu,
        input: GpuImage,
        metrics: LeicaSceneMetrics,
        zoomRatio: Float,
        strength: Float = 0.35f
    ): GpuImage {
        if (strength <= 0.005f || input.width <= 8 || input.height <= 8) {
            return CiOps.copy(gpu, input)
        }
        val resolved = resolveParams(metrics, zoomRatio) ?: return CiOps.copy(gpu, input)

        val gammaBufData = ByteBuffer.allocateDirect(257 * 4).order(ByteOrder.nativeOrder())
        gammaBufData.asFloatBuffer().put(resolved.gamma257)
        gammaBufData.rewind()

        return gpu.buffer(257 * 4, gammaBufData).use { gBuf ->
            val out = gpu.image(input.width, input.height, Fmt.RGBA16F, linear = input.linear)
            try {
                gpu.dispatch(SHADER_IPE_GAMMA_CC, listOf(out), listOf(input, gBuf)) {
                    vec3("uMatRow0", resolved.row0[0], resolved.row0[1], resolved.row0[2])
                    vec3("uMatRow1", resolved.row1[0], resolved.row1[1], resolved.row1[2])
                    vec3("uMatRow2", resolved.row2[0], resolved.row2[1], resolved.row2[2])
                    float("uAeScale", resolved.aeEvMul)
                    float("uStrength", strength.coerceIn(0.0f, 1.0f))
                }
                gpu.barrier()
                out
            } catch (t: Throwable) {
                out.close()
                throw t
            }
        }
    }

    companion object {
        const val SHADER_IPE_GAMMA_CC = "ipe_gamma_cc.comp"

        private val json = Json { ignoreUnknownKeys = true }

        @Volatile
        private var instance: LeicaIpeAeEngine? = null

        fun getInstance(context: Context): LeicaIpeAeEngine {
            return instance ?: synchronized(this) {
                instance ?: fromAssets(context.applicationContext.assets).also { instance = it }
            }
        }

        fun fromAssets(assets: AssetManager): LeicaIpeAeEngine {
            val raw = try {
                assets.open("leica_engine/ipe_ae_compact.json").bufferedReader().use { it.readText() }
            } catch (_: IOException) {
                null
            }
            return fromJson(raw)
        }

        fun fromJson(rawJson: String?): LeicaIpeAeEngine {
            val parsed = if (rawJson != null) {
                try {
                    json.decodeFromString<CompactIpeAe>(rawJson)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            return LeicaIpeAeEngine(parsed)
        }
    }
}
