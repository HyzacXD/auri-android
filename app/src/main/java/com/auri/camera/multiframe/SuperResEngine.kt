package com.auri.camera.multiframe

import com.auri.camera.gpu.CiOps
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuBuffer
import com.auri.camera.gpu.GpuImage
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 2x sub-pixel shift-and-add for Ultra Pixel bursts (`SubPixelSuperResEngine.swift`).
 *
 * Hand shake places every frame at a slightly different sub-pixel position. Instead of enlarging frames and averaging
 * them, each output pixel gathers the native pixels that really fell next to it. Works in strips; at most about 300
 * rows of any frame are on the GPU. Peak at 4096 px width: about 130 MB.
 */
internal object SuperResEngine {
    /** Rows the 5x5 tensor, the 5x5 patch and the cubic fallback read beyond the strip. */
    private const val ANCHOR_HALO = 3

    fun merge2x(
        gpu: Gpu, anchor: BurstFrame, frames: List<BurstMerger.AlignedFrame>, iso: Float, cacheDir: File,
        stripRows: Int = BurstMerger.STRIP_ROWS
    ): MergedPhoto {
        val w = anchor.width
        val h = anchor.height
        val outW = w * 2
        val outH = h * 2
        // The same tolerance for high ISO as the resampling merge, capped so moving subjects never blend at night
        val isoBoost = sqrt(max(100f, iso) / 100f).coerceIn(1f, 1.5f)
        val patchThreshold = 11f * isoBoost
        val noise = 0.0004f * isoBoost * isoBoost

        StripWriter(cacheDir, outW, outH).use { writer ->
            gpu.buffer(outW * stripRows * 16).use { acc ->
                gpu.buffer(outW * stripRows * 4).use { own ->
                    for (y0 in 0 until outH step stripRows) {
                        val rows = min(stripRows, outH - y0)
                        val part = strip(gpu, anchor, frames, y0, rows, patchThreshold, noise, acc, own)
                        writer.append(part.use { gpu.download(it) })
                    }
                }
            }
            return writer.finish(frames.size + 1, sharpness = 0.22f, radius = 1.3f)
        }
    }

    private fun strip(
        gpu: Gpu, anchor: BurstFrame, frames: List<BurstMerger.AlignedFrame>, y0: Int, rows: Int,
        patchThreshold: Float, noise: Float, acc: GpuBuffer, own: GpuBuffer
    ): GpuImage {
        val w = anchor.width
        val h = anchor.height
        val ar = SuperResGeometry.anchorRows(y0, y0 + rows, h)
        val texY0 = max(0, ar.first - ANCHOR_HALO)
        val texRows = min(h, ar.last + 1 + ANCHOR_HALO) - texY0

        fun splat(linear: GpuImage, movY0: Int, conf: GpuImage, tensor: GpuImage, frame: BurstMerger.AlignedFrame?) {
            gpu.dispatch(
                "sr_splat_gather_2x.comp", emptyList(), listOf(linear, conf, tensor, acc, own),
                (w * 2 + 15) / 16, (rows + 15) / 16
            ) {
                mat3("uMap", (frame?.anchorToMoving ?: SRMatrix.IDENTITY).toFloats(), transpose = true)
                ivec2("uSize", w * 2, rows)
                int("uOutY0", y0)
                int("uAnchorY0", ar.first)
                int("uMovY0", movY0)
                float("uGain", frame?.gain ?: 1f)
                float("uSharp", frame?.sharpness ?: 1f)
                float("uNoise", noise)
                bool("uIsAnchor", frame == null)
            }
            gpu.barrier()
        }

        return anchor.rows(gpu, texY0, texRows).use { gamma ->
            CiOps.srgbToLinear(gpu, gamma).use { linear ->
                gpu.image(w, ar.count()).use { tensor ->
                    gpu.dispatch("sr_tensor_strip.comp", listOf(tensor), listOf(gamma)) {
                        int("uAnchorY0", ar.first)
                        int("uAnchorTexY0", texY0)
                        int("uAnchorHeight", h)
                    }
                    gpu.barrier()
                    // The anchor defines the edge directions and the unit of coverage
                    splat(linear, texY0, tensor, tensor, null)
                    for (f in frames) {
                        val mr = SuperResGeometry.movingRows(f.anchorToMoving, ar, w, f.frame.height) ?: continue
                        f.frame.rows(gpu, mr.first, mr.count()).use { mov ->
                            gpu.image(w, ar.count()).use { conf ->
                                gpu.dispatch("sr_robustness_strip.comp", listOf(conf), listOf(gamma, mov)) {
                                    mat3("uMap", f.anchorToMoving.toFloats(), transpose = true)
                                    int("uAnchorY0", ar.first)
                                    int("uAnchorTexY0", texY0)
                                    int("uAnchorHeight", h)
                                    int("uMovY0", mr.first)
                                    int("uMovHeight", f.frame.height)
                                    float("uGain", f.gain)
                                    float("uPatchThr", patchThreshold)
                                }
                                gpu.barrier()
                                CiOps.srgbToLinear(gpu, mov).use { splat(it, mr.first, conf, tensor, f) }
                            }
                        }
                    }
                }
                val out = gpu.image(w * 2, rows)
                gpu.dispatch("sr_finalize_strip.comp", listOf(out), listOf(linear, acc, own)) {
                    int("uOutY0", y0)
                    int("uAnchorTexY0", texY0)
                    int("uAnchorHeight", h)
                }
                gpu.barrier()
                out
            }
        }
    }
}
