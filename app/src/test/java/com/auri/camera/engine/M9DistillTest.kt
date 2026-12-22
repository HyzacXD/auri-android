package com.auri.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class M9DistillTest {

    private fun mainAssetFile(relPath: String): File {
        val candidates = listOf(
            File("src/main/assets/$relPath"),
            File("app/src/main/assets/$relPath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Main asset file not found: $relPath (cwd=${File(".").absolutePath})")
    }

    private fun androidTestAssetFile(relPath: String): File {
        val candidates = listOf(
            File("src/androidTest/assets/$relPath"),
            File("app/src/androidTest/assets/$relPath")
        )
        val file = candidates.firstOrNull { it.exists() }
        assumeTrue("$relPath is not part of the public repository", file != null)
        return file!!
    }

    @Test
    fun fitLowresShapeMatchesSwiftAspectPreservingRounding() {
        assertEquals(M9ShapeKey(256, 192), M9Distill.fitLowresShape(4032, 3024))
        assertEquals(M9ShapeKey(192, 256), M9Distill.fitLowresShape(3024, 4032))
        assertEquals(M9ShapeKey(256, 256), M9Distill.fitLowresShape(4000, 4000))
        assertEquals(M9ShapeKey(256, 144), M9Distill.fitLowresShape(3840, 2160))
        // XPan 65:24 -> 256 * 24 / 65 = 94.523 -> round(94.523/16)=6 -> 96
        assertEquals(M9ShapeKey(256, 96), M9Distill.fitLowresShape(4096, 1512))
        // Extreme panorama clamps short edge to 64
        assertEquals(M9ShapeKey(256, 64), M9Distill.fitLowresShape(4096, 200))
        assertEquals(M9ShapeKey(64, 256), M9Distill.fitLowresShape(200, 4096))
        // Tiny input scales up to 256x256
        assertEquals(M9ShapeKey(256, 256), M9Distill.fitLowresShape(1, 1))
    }

    @Test
    fun rgbaFloatsToNchwPacksPlanesClampsAndRoundsTo8Bits() {
        val rgba = floatArrayOf(
            -0.2f, 0.25f, 1.5f, 1.0f,
            0.5f, 0.75f, 0.0f, 0.5f
        )
        val nchw = M9Distill.rgbaFloatsToNchw(rgba, width = 2, height = 1)
        // round(clamp(v, 0, 1) * 255) / 255 matching iOS RGBA8 readback
        assertArrayEquals(
            floatArrayOf(
                0.0f, 128.0f / 255.0f,      // R plane
                64.0f / 255.0f, 191.0f / 255.0f, // G plane
                1.0f, 0.0f                  // B plane
            ),
            nchw,
            1e-6f
        )
    }

    @Test
    fun bilinearResizeNchwHalfPixelMatchesExactAnalyticalValues() {
        // 1 channel 2x2: [[0, 1], [2, 3]] upsampled 2x to 4x4 with half_pixel
        // Coordinates: (y+0.5)*0.5 - 0.5 => y=0: -0.25 (clamp 0), y=1: 0.25, y=2: 0.75, y=3: 1.25 (clamp 1)
        val src = floatArrayOf(0f, 1f, 2f, 3f)
        val dst = M9Distill.bilinearResizeNchwHalfPixel(src, channels = 1, srcH = 2, srcW = 2, dstH = 4, dstW = 4)
        val expected = floatArrayOf(
            0.00f, 0.25f, 0.75f, 1.00f,
            0.50f, 0.75f, 1.25f, 1.50f,
            1.50f, 1.75f, 2.25f, 2.50f,
            2.00f, 2.25f, 2.75f, 3.00f
        )
        assertArrayEquals(expected, dst, 1e-6f)
    }

    @Test
    fun packGridMidAndResidualOrderAndResidualClipMatchIos() {
        val shape = M9ShapeKey(64, 64) // midW=16, midH=16, plane=256
        val plane = shape.midW * shape.midH
        val gridMid = FloatArray(12 * plane) { idx ->
            val ch = idx / plane
            val px = idx % plane
            ch * 1000f + px
        }
        val resMid = FloatArray(3 * plane)
        // Put out-of-range values at pixel 0 and normal values at pixel 1
        resMid[0 * plane + 0] = 25.0f
        resMid[1 * plane + 0] = -30.0f
        resMid[2 * plane + 0] = 5.5f
        resMid[0 * plane + 1] = -16.0f
        resMid[1 * plane + 1] = 16.0f
        resMid[2 * plane + 1] = -0.25f

        val packed = M9Distill.packGridMidAndResidual(gridMid, resMid, shape)
        // Pixel 5: a0=(ch0, ch1, ch2, ch9), a1=(ch3, ch4, ch5, ch10), a2=(ch6, ch7, ch8, ch11)
        val p5 = 5 * 4
        assertArrayEquals(floatArrayOf(5f, 1005f, 2005f, 9005f), packed.a0.sliceArray(p5 until p5 + 4), 1e-6f)
        assertArrayEquals(floatArrayOf(3005f, 4005f, 5005f, 10005f), packed.a1.sliceArray(p5 until p5 + 4), 1e-6f)
        assertArrayEquals(floatArrayOf(6005f, 7005f, 8005f, 11005f), packed.a2.sliceArray(p5 until p5 + 4), 1e-6f)

        // Residual clipping [-16, 16] before GPU upsampling
        assertArrayEquals(floatArrayOf(16.0f, -16.0f, 5.5f, 0.0f), packed.res.sliceArray(0 until 4), 1e-6f)
        assertArrayEquals(floatArrayOf(-16.0f, 16.0f, -0.25f, 0.0f), packed.res.sliceArray(4 until 8), 1e-6f)
    }

    @Test
    fun derivedLowresOnnxHasOnlyLowresInputExactOutputsAndByteIdenticalWeights() {
        // Full m9_distill.onnx must live only in androidTest assets, not main production assets
        assertFalse(
            "Full m9_distill.onnx must not be in main assets",
            File("src/main/assets/leica_engine/m9_distill.onnx").exists() ||
                File("app/src/main/assets/leica_engine/m9_distill.onnx").exists()
        )

        val origBytes = androidTestAssetFile("leica_engine/m9_distill.onnx").readBytes()
        val lowresBytes = mainAssetFile("leica_engine/m9_distill_lowres.onnx").readBytes()
        val weightsBin = mainAssetFile("leica_engine/m9_distill_weights.bin").readBytes()

        val orig = inspectOnnxGraph(origBytes)
        val derived = inspectOnnxGraph(lowresBytes)

        assertEquals(listOf("lowres", "full"), orig.inputs)
        assertEquals(listOf("lowres"), derived.inputs)
        assertEquals(
            listOf("/head_grid/Conv_output_0", "/dec/dec.6/Conv_output_0"),
            derived.outputs
        )
        assertFalse("Derived graph must not reference 'full'", derived.nodeInputs.contains("full"))
        assertEquals(26, derived.nodeCount)

        // Every initializer name and raw weight byte must stay 100% byte-identical
        assertEquals(24, derived.initializerNames.size)
        assertEquals(orig.initializerNames, derived.initializerNames)
        assertEquals(654_684, derived.concatenatedWeights.size)
        assertArrayEquals(orig.concatenatedWeights, derived.concatenatedWeights)
        assertArrayEquals(weightsBin, derived.concatenatedWeights)
        assertEquals(
            "64126d104b24a40c116dfa0783f07a6b19db14aac609715a35abb7f4e7988f9f",
            sha256Hex(derived.concatenatedWeights)
        )
    }

    @Test
    fun b43ToneLut17ParsesSignedDeltasExactly() {
        val raw = mainAssetFile("leica_engine/b43tone_lut17.bin").readBytes()
        assertEquals(17 * 17 * 17 * 3, raw.size)
        assertEquals(
            "16975bde3cdf6d2be8e08dd5fe3a2837b73ce8a28a781d162011e07dc7814681",
            sha256Hex(raw)
        )

        val cube = LeicaApkEngine.parseB43ToneCube(raw)
        assertNotNull(cube)
        cube!!
        assertEquals(17, cube.dimension)
        assertEquals(17 * 17 * 17 * 4, cube.rgbaFloats.size)

        // Verify exact voxel at (ri=8, gi=8, bi=8): delta=(+4, 0, -4) -> (0.5+4/255, 0.5, 0.5-4/255, 1)
        val midIdx = ((8 * 17 + 8) * 17 + 8) * 4
        assertEquals(0.5f + 4f / 255f, cube.rgbaFloats[midIdx + 0], 1e-6f)
        assertEquals(0.5f, cube.rgbaFloats[midIdx + 1], 1e-6f)
        assertEquals(0.5f - 4f / 255f, cube.rgbaFloats[midIdx + 2], 1e-6f)
        assertEquals(1.0f, cube.rgbaFloats[midIdx + 3], 1e-6f)

        // Verify all entries clamped to [0, 1] and alpha == 1
        for (i in 0 until 17 * 17 * 17) {
            val p = i * 4
            assertTrue(cube.rgbaFloats[p] in 0f..1f)
            assertTrue(cube.rgbaFloats[p + 1] in 0f..1f)
            assertTrue(cube.rgbaFloats[p + 2] in 0f..1f)
            assertEquals(1.0f, cube.rgbaFloats[p + 3], 0f)
        }
    }

    // Minimal protobuf wire-format reader to verify ONNX graph structure and weights on JVM
    private data class OnnxSummary(
        val inputs: List<String>,
        val outputs: List<String>,
        val nodeCount: Int,
        val nodeInputs: Set<String>,
        val initializerNames: List<String>,
        val concatenatedWeights: ByteArray
    )

    private fun inspectOnnxGraph(modelBytes: ByteArray): OnnxSummary {
        val graphBytes = parseProtoFields(modelBytes).first { it.fieldNumber == 7 }.bytes!!
        val inputs = mutableListOf<String>()
        val outputs = mutableListOf<String>()
        val nodeInputs = mutableSetOf<String>()
        val initNames = mutableListOf<String>()
        val weightsOut = ByteArrayOutputStream()
        var nodeCount = 0

        for (f in parseProtoFields(graphBytes)) {
            when (f.fieldNumber) {
                1 -> {
                    nodeCount++
                    for (nf in parseProtoFields(f.bytes!!)) {
                        if (nf.fieldNumber == 1) nodeInputs.add(nf.bytes!!.toString(Charsets.UTF_8))
                    }
                }
                5 -> {
                    var name = ""
                    var raw = ByteArray(0)
                    for (tf in parseProtoFields(f.bytes!!)) {
                        if (tf.fieldNumber == 8) name = tf.bytes!!.toString(Charsets.UTF_8)
                        if (tf.fieldNumber == 9) raw = tf.bytes!!
                    }
                    initNames.add(name)
                    weightsOut.write(raw)
                }
                11 -> {
                    val name = parseProtoFields(f.bytes!!).first { it.fieldNumber == 1 }.bytes!!.toString(Charsets.UTF_8)
                    inputs.add(name)
                }
                12 -> {
                    val name = parseProtoFields(f.bytes!!).first { it.fieldNumber == 1 }.bytes!!.toString(Charsets.UTF_8)
                    outputs.add(name)
                }
            }
        }
        return OnnxSummary(inputs, outputs, nodeCount, nodeInputs, initNames, weightsOut.toByteArray())
    }

    private data class ProtoField(val fieldNumber: Int, val wireType: Int, val bytes: ByteArray?)

    private fun parseProtoFields(buf: ByteArray): List<ProtoField> {
        val out = mutableListOf<ProtoField>()
        var pos = 0
        fun readVarint(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                val b = buf[pos++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
        }
        while (pos < buf.size) {
            val tag = readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> {
                    readVarint()
                    out.add(ProtoField(fn, wt, null))
                }
                1 -> {
                    pos += 8
                    out.add(ProtoField(fn, wt, null))
                }
                2 -> {
                    val len = readVarint().toInt()
                    val slice = buf.copyOfRange(pos, pos + len)
                    pos += len
                    out.add(ProtoField(fn, wt, slice))
                }
                5 -> {
                    pos += 4
                    out.add(ProtoField(fn, wt, null))
                }
                else -> error("Unexpected protobuf wire type $wt")
            }
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
