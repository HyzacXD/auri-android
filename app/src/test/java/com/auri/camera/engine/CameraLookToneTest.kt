package com.auri.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * JVM verification of `CameraLookToneEngine`, including:
 * - Golden self-test (`runCLU1GoldenSelfTest`)
 * - Full port of `xpan-leica-ios/scripts/verify_clu1_luts.py` across all 23 `tone-*.lut` files,
 *   the 23 shipped `luts/cl_*.png` cubes, and `cameralook_tone_params.json`.
 */
class CameraLookToneTest {

    private fun assetsDir(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/assets from ${File(".").absolutePath}")
    }

    /**
     * Minimal pure-JVM PNG decoder (8-bit RGB/RGBA, filters 0..4) so JVM unit tests do not depend
     * on `javax.imageio` (which is excluded from Android unit test compile classpaths).
     */
    private fun decodePngRgb(pngBytes: ByteArray): Triple<Int, Int, ByteArray> {
        val bb = ByteBuffer.wrap(pngBytes).order(ByteOrder.BIG_ENDIAN)
        // Verify 8-byte PNG signature
        assertEquals(0x89504E47.toInt(), bb.int)
        assertEquals(0x0D0A1A0A, bb.int)

        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = 0
        val idat = ByteArrayOutputStream()

        while (bb.remaining() >= 12) {
            val len = bb.int
            val type = bb.int
            when (type) {
                0x49484452 -> { // IHDR
                    width = bb.int
                    height = bb.int
                    bitDepth = bb.get().toInt() and 0xFF
                    colorType = bb.get().toInt() and 0xFF
                    bb.position(bb.position() + len - 10)
                }
                0x49444154 -> { // IDAT
                    val chunk = ByteArray(len)
                    bb.get(chunk)
                    idat.write(chunk)
                }
                0x49454E44 -> { // IEND
                    bb.position(bb.position() + len + 4)
                    break
                }
                else -> bb.position(bb.position() + len)
            }
            bb.int // CRC
        }

        assertEquals("PNG bit depth", 8, bitDepth)
        val bpp = when (colorType) {
            2 -> 3 // RGB
            6 -> 4 // RGBA
            else -> error("Unsupported PNG colorType=$colorType")
        }

        val compressed = idat.toByteArray()
        val inflater = Inflater()
        inflater.setInput(compressed)
        val rowBytes = width * bpp
        val raw = ByteArray(height * (1 + rowBytes))
        var offset = 0
        while (!inflater.finished() && offset < raw.size) {
            val n = inflater.inflate(raw, offset, raw.size - offset)
            if (n == 0) break
            offset += n
        }
        inflater.end()
        assertEquals("Decompressed PNG bytes", raw.size, offset)

        fun paeth(a: Int, b: Int, c: Int): Int {
            val p = a + b - c
            val pa = abs(p - a)
            val pb = abs(p - b)
            val pc = abs(p - c)
            return when {
                pa <= pb && pa <= pc -> a
                pb <= pc -> b
                else -> c
            }
        }

        val recon = ByteArray(height * rowBytes)
        for (y in 0 until height) {
            val fType = raw[y * (1 + rowBytes)].toInt() and 0xFF
            val srcOff = y * (1 + rowBytes) + 1
            val dstOff = y * rowBytes
            val prevOff = (y - 1) * rowBytes
            for (x in 0 until rowBytes) {
                val cur = raw[srcOff + x].toInt() and 0xFF
                val a = if (x >= bpp) recon[dstOff + x - bpp].toInt() and 0xFF else 0
                val b = if (y > 0) recon[prevOff + x].toInt() and 0xFF else 0
                val c = if (x >= bpp && y > 0) recon[prevOff + x - bpp].toInt() and 0xFF else 0
                val v = when (fType) {
                    0 -> cur
                    1 -> (cur + a) and 0xFF
                    2 -> (cur + b) and 0xFF
                    3 -> (cur + ((a + b) ushr 1)) and 0xFF
                    4 -> (cur + paeth(a, b, c)) and 0xFF
                    else -> error("Unknown PNG filter $fType")
                }
                recon[dstOff + x] = v.toByte()
            }
        }

        val rgb = if (bpp == 3) recon else {
            val out = ByteArray(width * height * 3)
            for (i in 0 until width * height) {
                out[i * 3] = recon[i * 4]
                out[i * 3 + 1] = recon[i * 4 + 1]
                out[i * 3 + 2] = recon[i * 4 + 2]
            }
            out
        }
        return Triple(width, height, rgb)
    }

    private fun loadPngCubeRgb(pngFile: File, size: Int = 33, cols: Int = 6): FloatArray {
        val (imgW, imgH, rgb) = decodePngRgb(pngFile.readBytes())
        assertEquals("${pngFile.name} width", size * cols, imgW)
        assertEquals("${pngFile.name} height", size * cols, imgH)
        val data = FloatArray(size * size * size * 3)
        var dst = 0
        for (b in 0 until size) {
            val ox = (b % cols) * size
            val oy = (b / cols) * size
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val idx = ((oy + g) * imgW + (ox + r)) * 3
                    data[dst] = (rgb[idx].toInt() and 0xFF) / 255.0f
                    data[dst + 1] = (rgb[idx + 1].toInt() and 0xFF) / 255.0f
                    data[dst + 2] = (rgb[idx + 2].toInt() and 0xFF) / 255.0f
                    dst += 3
                }
            }
        }
        return data
    }

    /**
     * Independent tetrahedral reference sampler supporting R-major and R/B-swapped negative controls
     * (mirrors `scripts/verify_clu1_luts.py`).
     */
    private fun sampleTetrahedralRgb3(
        n: Int,
        minD: FloatArray,
        maxD: FloatArray,
        dataRgb3: FloatArray,
        rIn: Float,
        gIn: Float,
        bIn: Float,
        rMajor: Boolean = false,
        swapRb: Boolean = false
    ): FloatArray {
        val r = ((rIn - minD[0]) / (maxD[0] - minD[0])).coerceIn(0f, 1f) * (n - 1)
        val g = ((gIn - minD[1]) / (maxD[1] - minD[1])).coerceIn(0f, 1f) * (n - 1)
        val b = ((bIn - minD[2]) / (maxD[2] - minD[2])).coerceIn(0f, 1f) * (n - 1)
        val r0 = min(n - 2, r.toInt())
        val g0 = min(n - 2, g.toInt())
        val b0 = min(n - 2, b.toInt())
        val fr = r - r0
        val fg = g - g0
        val fb = b - b0

        val sR: Int
        val sG: Int
        val sB: Int
        if (!rMajor) {
            sR = 3; sG = n * 3; sB = n * n * 3
        } else {
            sR = n * n * 3; sG = n * 3; sB = 3
        }

        val base = r0 * sR + g0 * sG + b0 * sB
        val i111 = base + sR + sG + sB

        val i1: Int
        val i2: Int
        val w1: Float
        val w2: Float
        val w3: Float
        if (fr >= fg) {
            if (fg >= fb) {
                i1 = base + sR; i2 = base + sR + sG; w1 = fr; w2 = fg; w3 = fb
            } else if (fr >= fb) {
                i1 = base + sR; i2 = base + sR + sB; w1 = fr; w2 = fb; w3 = fg
            } else {
                i1 = base + sB; i2 = base + sR + sB; w1 = fb; w2 = fr; w3 = fg
            }
        } else {
            if (fr >= fb) {
                i1 = base + sG; i2 = base + sR + sG; w1 = fg; w2 = fr; w3 = fb
            } else if (fg >= fb) {
                i1 = base + sG; i2 = base + sG + sB; w1 = fg; w2 = fb; w3 = fr
            } else {
                i1 = base + sB; i2 = base + sG + sB; w1 = fb; w2 = fg; w3 = fr
            }
        }

        val out = FloatArray(3)
        for (ch in 0 until 3) {
            val v = (1f - w1) * dataRgb3[base + ch] +
                (w1 - w2) * dataRgb3[i1 + ch] +
                (w2 - w3) * dataRgb3[i2 + ch] +
                w3 * dataRgb3[i111 + ch]
            out[ch] = v.coerceIn(0f, 1f)
        }
        return if (swapRb) floatArrayOf(out[2], out[1], out[0]) else out
    }

    private fun evalCurve(pts: List<Float>, x: Float): Float {
        val x255 = x.coerceIn(0f, 1f) * 255.0f
        if (pts.size < 4) return x.coerceIn(0f, 1f)
        if (x255 <= pts[0]) return pts[1] / 255.0f
        if (x255 >= pts[pts.size - 2]) return pts[pts.size - 1] / 255.0f
        var i = 0
        while (i < pts.size - 2) {
            val x0 = pts[i]
            val y0 = pts[i + 1]
            val x1 = pts[i + 2]
            val y1 = pts[i + 3]
            if (x255 <= x1) {
                val t = ((x255 - x0) / max(1e-4f, x1 - x0)).coerceIn(0f, 1f)
                return (y0 + (y1 - y0) * t) / 255.0f
            }
            i += 2
        }
        return x.coerceIn(0f, 1f)
    }

    @Test
    fun clu1GoldenSelfTestPasses() {
        CameraLookToneEngine.runCLU1GoldenSelfTest()
    }

    @Test
    fun verifyAll23Clu1TablesAgainstPngReferenceCubesAndParams() {
        val assets = assetsDir()
        val cluDir = File(assets, "leica_engine/cameralook")
        val pngDir = File(assets, "luts")
        val paramsFile = File(assets, "leica_engine/cameralook_tone_params.json")

        val paramsAll = CameraLookToneEngine.parseCatalogJson(paramsFile.readText(Charsets.UTF_8))
        assertEquals(23, CameraLookToneEngine.cluKeyOrder.size)

        // 9x9x9 = 729 probe colors spanning full RGB cube
        val probes = ArrayList<FloatArray>(729)
        for (bi in 0..8) {
            for (gi in 0..8) {
                for (ri in 0..8) {
                    probes.add(floatArrayOf(ri / 8.0f, gi / 8.0f, bi / 8.0f))
                }
            }
        }

        val unitMin = floatArrayOf(0f, 0f, 0f)
        val unitMax = floatArrayOf(1f, 1f, 1f)
        var worstBMajorMad = 0.0
        var minNegRMajorMad = 999.0
        var minNegSwapRbMad = 999.0

        CameraLookToneEngine.cluKeyOrder.forEachIndexed { idx, key ->
            val lutFile = File(cluDir, "tone-$idx.lut")
            val pngFile = File(pngDir, "$key.png")
            assertTrue("Missing ${lutFile.path}", lutFile.exists())
            assertTrue("Missing ${pngFile.path}", pngFile.exists())
            val params = paramsAll[key]
            assertNotNull("Missing params for $key", params)

            val raw = lutFile.readBytes()
            val table = CameraLookToneEngine.parseCLU1Table(raw, verifyCornerPolarity = true)
            assertNotNull("$key failed to parse", table)
            table!!

            val n = table.dimension
            assertTrue("$key unexpected dim $n", n == 32 || n == 33)
            assertEquals("$key exact byte length", 32 + n * n * n * 12, raw.size)
            for (c in 0 until 3) {
                assertTrue(table.minDomain[c].isFinite() && table.maxDomain[c].isFinite())
                assertTrue(table.maxDomain[c] > table.minDomain[c])
            }

            // Convert RGBA4 table to RGB3 view for negative-control checks
            val cluRgb3 = FloatArray(n * n * n * 3)
            for (i in 0 until n * n * n) {
                cluRgb3[i * 3] = table.rgbaFloats[i * 4]
                cluRgb3[i * 3 + 1] = table.rgbaFloats[i * 4 + 1]
                cluRgb3[i * 3 + 2] = table.rgbaFloats[i * 4 + 2]
            }

            // 1. Verify B-major corner-axis dominance
            fun corner(r: Int, g: Int, b: Int): FloatArray {
                val off = ((b * n + g) * n + r) * 4
                return floatArrayOf(table.rgbaFloats[off], table.rgbaFloats[off + 1], table.rgbaFloats[off + 2])
            }
            val rc = corner(n - 1, 0, 0)
            val gc = corner(0, n - 1, 0)
            val bc = corner(0, 0, n - 1)
            assertTrue("$key R corner not red-dominant", rc[0] > rc[1] && rc[0] > rc[2])
            assertTrue("$key G corner not green-dominant", gc[1] > gc[0] && gc[1] > gc[2])
            assertTrue("$key B corner not blue-dominant", bc[2] > bc[0] && bc[2] > bc[1])

            // 2. Cross-check against shipped cl_*.png reference cube (8-bit 33^3)
            val pngRgb3 = loadPngCubeRgb(pngFile, size = 33, cols = 6)
            var errBMajor = 0.0
            var errRMajor = 0.0
            var errSwapRb = 0.0
            val outProbe = FloatArray(3)
            for (p in probes) {
                val ref = sampleTetrahedralRgb3(33, unitMin, unitMax, pngRgb3, p[0], p[1], p[2])
                val gotBm = CameraLookToneEngine.sampleCLU1Tetrahedral(table, p[0], p[1], p[2], outProbe)
                val gotRm = sampleTetrahedralRgb3(n, table.minDomain, table.maxDomain, cluRgb3, p[0], p[1], p[2], rMajor = true)
                val gotSw = sampleTetrahedralRgb3(n, table.minDomain, table.maxDomain, cluRgb3, p[0], p[1], p[2], swapRb = true)
                for (c in 0 until 3) {
                    errBMajor += abs(ref[c] - gotBm[c])
                    errRMajor += abs(ref[c] - gotRm[c])
                    errSwapRb += abs(ref[c] - gotSw[c])
                }
            }

            val denom = probes.size * 3.0 / 255.0
            val madBm = errBMajor / denom
            val madRm = errRMajor / denom
            val madSw = errSwapRb / denom
            worstBMajorMad = max(worstBMajorMad, madBm)
            minNegRMajorMad = min(minNegRMajorMad, madRm)
            minNegSwapRbMad = min(minNegSwapRbMad, madSw)

            assertTrue("$key B-major raw MAD too high: $madBm >= 0.50", madBm < 0.5)
            assertTrue("$key R-major negative control did not diverge: $madRm", madRm > 40.0)
            assertTrue("$key BGR-swap negative control did not diverge: $madSw", madSw > 40.0)

            // 3. Validate ToneMath.toned (curves + ToneMath.intensify) against cameralook_tone_params.json
            val st = params!!.strength
            assertTrue("$key unexpected strength $st", st in 1.0f..1.8f)
            var prevGrayY = -1.0f
            var maxDeltaVsRaw = 0.0f
            for (p in probes) {
                val rawOut = CameraLookToneEngine.sampleCLU1Tetrahedral(table, p[0], p[1], p[2])
                var c0 = evalCurve(params.rgb, rawOut[0])
                var c1 = evalCurve(params.rgb, rawOut[1])
                var c2 = evalCurve(params.rgb, rawOut[2])
                val y = 0.2126f * c0 + 0.7152f * c1 + 0.0722f * c2
                val yc = evalCurve(params.luma, y)
                if (y > 1e-6f) {
                    c0 = (c0 * yc / y).coerceIn(0f, 1f)
                    c1 = (c1 * yc / y).coerceIn(0f, 1f)
                    c2 = (c2 * yc / y).coerceIn(0f, 1f)
                } else {
                    val v = yc.coerceIn(0f, 1f)
                    c0 = v; c1 = v; c2 = v
                }
                val t0 = CameraLookToneEngine.toneIntensify(p[0], c0, st)
                val t1 = CameraLookToneEngine.toneIntensify(p[1], c1, st)
                val t2 = CameraLookToneEngine.toneIntensify(p[2], c2, st)

                assertTrue(t0.isFinite() && t0 in 0f..1f)
                assertTrue(t1.isFinite() && t1 in 0f..1f)
                assertTrue(t2.isFinite() && t2 in 0f..1f)

                maxDeltaVsRaw = max(maxDeltaVsRaw, max(abs(rawOut[0] - t0), max(abs(rawOut[1] - t1), abs(rawOut[2] - t2))))
                if (p[0] == p[1] && p[1] == p[2]) {
                    val gy = 0.2126f * t0 + 0.7152f * t1 + 0.0722f * t2
                    assertTrue("$key non-monotonic toned grayscale $prevGrayY -> $gy", gy + 1e-4f >= prevGrayY)
                    prevGrayY = gy
                }
            }
            assertTrue("$key ToneMath.toned produced no change over raw cube ($maxDeltaVsRaw)", maxDeltaVsRaw > 0.01f)
        }

        assertTrue("Worst B-major MAD $worstBMajorMad >= 0.5", worstBMajorMad < 0.5)
        assertTrue("Min R-major MAD $minNegRMajorMad <= 40", minNegRMajorMad > 40.0)
        assertTrue("Min BGR-swap MAD $minNegSwapRbMad <= 40", minNegSwapRbMad > 40.0)
    }

    @Test
    fun parseClu1RejectsInvalidInputsAndHashesDeterministically() {
        assertNull(CameraLookToneEngine.parseCLU1Table(ByteArray(16)))
        assertNull(CameraLookToneEngine.parseCLU1Table(ByteArray(64)))

        // FNV-1a 32-bit standard check ("": 0x811C9DC5, "cl_ricoh_gr3" deterministic)
        assertEquals(0x811C9DC5.toInt(), CameraLookToneEngine.fnv1a32(""))
        assertEquals(CameraLookToneEngine.fnv1a32("cl_ricoh_gr3"), CameraLookToneEngine.fnv1a32("cl_ricoh_gr3"))

        // buildCurve256 identity and piecewise linear interpolation
        val id = CameraLookToneEngine.buildCurve256(listOf(0f, 0f, 255f, 255f))
        assertEquals(0f, id[0], 1e-6f)
        assertEquals(128f / 255f, id[128], 1e-6f)
        assertEquals(1f, id[255], 1e-6f)
    }
}
