package com.auri.camera.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class DngAndFormatTest {

    @Test
    fun raw10AndRaw12AndRaw16UnpackRespectPaddedRowStrideAcrossAllFourCfas() {
        val w = 20 // 5 groups of 4 for RAW10 -> minRowBytes = 25 bytes
        val h = 16
        val formatsAndPads = listOf(
            RawFormat.RAW16 to 0,
            RawFormat.RAW16 to 14, // non-zero padding
            RawFormat.RAW10 to 0,
            RawFormat.RAW10 to 7,  // 25 + 7 = 32 bytes (typical Android alignment!)
            RawFormat.RAW10 to 19, // odd padding (25 + 19 = 44 bytes)
            RawFormat.RAW12 to 6
        )

        for (cfa in CfaPattern.entries) {
            // Distinct black level per CFA channel (verifies nth value = nth CFA channel, NOT always RGGB!)
            val black = floatArrayOf(58f, 64f, 70f, 76f)
            val white = 1023f
            val meta = RawMeta(cfa = cfa, blackLevel = black, whiteLevel = white)

            for ((fmt, extraPad) in formatsAndPads) {
                val frame = RawReferenceCpu.packSyntheticFrame(
                    w = w, h = h, cfa = cfa, format = fmt, meta = meta,
                    extraRowPaddingBytes = extraPad
                ) { x, y, _, _ ->
                    // Unique smooth pattern across x and y
                    ((x * 37 + y * 53) % 800) / 900f
                }

                val unpacked = RawReferenceCpu.unpackNormalizedBayer(frame)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val expected = ((x * 37 + y * 53) % 800) / 900f
                        val actual = unpacked[y * w + x]
                        assertEquals(
                            "Mismatch $cfa $fmt pad=$extraPad at ($x,$y)",
                            expected, actual, 1.5f / (white - 76f)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun allFourCfaLayoutsDistinctBlackLevelLscAndWbGains() {
        // Distinct black levels in CFA order, distinct WB gains in (R, G_even, G_odd, B) order,
        // and distinct 4-channel LSC gains in (R, G_even, G_odd, B) order!
        // A uniform linear white (0.5, 0.5, 0.5) scene attenuated by 1/(wb*lsc) + black[cfaPos]
        // must reconstruct to exact (0.5, 0.5, 0.5) on ALL FOUR CFA layouts.
        val w = 32
        val h = 24
        val wb = floatArrayOf(1.85f, 1.00f, 1.12f, 1.65f) // R, G_even, G_odd, B (notice G_even != G_odd!)
        val ccmId = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        // 4x4 LSC grid with distinct corner shading per channel (R, G_even, G_odd, B)
        val lscGains = FloatArray(4 * 4 * 4) { idx ->
            val ch = idx / 16
            val rem = idx % 16
            val r = rem / 4; val c = rem % 4
            val dx = (c - 1.5f) / 1.5f; val dy = (r - 1.5f) / 1.5f
            val rad2 = dx * dx + dy * dy
            val chScale = floatArrayOf(0.45f, 0.30f, 0.36f, 0.52f)[ch]
            1.0f + chScale * rad2
        }
        val lsc = LensShadingData(4, 4, lscGains)

        for (cfa in CfaPattern.entries) {
            val blackCfa = floatArrayOf(52f, 61f, 69f, 77f) // distinct per CFA position!
            val meta = RawMeta(
                cfa = cfa,
                blackLevel = blackCfa,
                whiteLevel = 4095f,
                wbGains = wb,
                colorCorrectionTransform = ccmId,
                lensShading = lsc
            )
            val resolved = RawColorScience.resolveColor(meta)

            val frame = RawReferenceCpu.packSyntheticFrame(w, h, cfa, RawFormat.RAW16, meta) { x, y, chRggb, _ ->
                val u = (x + 0.5f) / w.toFloat()
                val v = (y + 0.5f) / h.toFloat()
                val totalGain = resolved.wbGainsRggb[chRggb] * lsc.sample(chRggb, u, v)
                0.5f / totalGain
            }

            val bayer = RawReferenceCpu.unpackNormalizedBayer(frame)
            val corr = RawReferenceCpu.correctBayer(bayer, w, h, cfa, meta, resolved, enableHotPixel = false)
            val rgb = RawReferenceCpu.demosaic(corr, w, h, cfa)

            for (y in 4 until h - 4) {
                for (x in 4 until w - 4) {
                    val idx = (y * w + x) * 4
                    assertEquals("$cfa R at ($x,$y)", 0.5f, rgb[idx + 0], 0.002f)
                    assertEquals("$cfa G at ($x,$y)", 0.5f, rgb[idx + 1], 0.002f)
                    assertEquals("$cfa B at ($x,$y)", 0.5f, rgb[idx + 2], 0.002f)
                }
            }
        }
    }

    @Test
    fun cfaShiftHandlesOddActiveArrayOrigin() {
        assertEquals(CfaPattern.GRBG, CfaPattern.RGGB.shifted(1, 0))
        assertEquals(CfaPattern.GBRG, CfaPattern.RGGB.shifted(0, 1))
        assertEquals(CfaPattern.BGGR, CfaPattern.RGGB.shifted(1, 1))
        assertEquals(CfaPattern.RGGB, CfaPattern.BGGR.shifted(1, 1))
        assertEquals(CfaPattern.BGGR, CfaPattern.GRBG.shifted(0, 1))
        assertEquals(CfaPattern.RGGB, CfaPattern.GRBG.shifted(1, 0))
    }

    @Test
    fun dngWriterAndReaderFullRoundTripIncludingGainMapAndHighIso() {
        val w = 32
        val h = 24
        val lscGains = FloatArray(4 * 5 * 4) { i ->
            val ch = i / 20
            val k = i % 20
            1.0f + 0.05f * ch + 0.02f * k
        }
        val meta = RawMeta(
            cfa = CfaPattern.BGGR,
            blackLevel = floatArrayOf(63.68f, 63.70f, 63.59f, 63.62f),
            whiteLevel = 1023f,
            colorMatrix1 = floatArrayOf(0.67f, -0.16f, -0.09f, -0.57f, 1.39f, 0.14f, -0.14f, 0.27f, 0.60f),
            colorMatrix2 = floatArrayOf(1.53f, -0.47f, -0.22f, -0.48f, 1.45f, 0.01f, -0.07f, 0.24f, 0.23f),
            forwardMatrix1 = floatArrayOf(0.67f, 0.20f, 0.10f, 0.28f, 0.82f, -0.09f, 0.02f, -0.23f, 1.04f),
            forwardMatrix2 = floatArrayOf(0.57f, 0.18f, 0.21f, 0.19f, 0.75f, 0.06f, -0.01f, -0.53f, 1.37f),
            calibrationIlluminant1 = 21,
            calibrationIlluminant2 = 17,
            asShotNeutral = floatArrayOf(0.4848f, 1.0f, 0.4923f),
            noiseProfile = floatArrayOf(0.014f, 4e-7f, 0.012f, 3.8e-7f, 0.012f, 3.9e-7f, 0.015f, 4.1e-7f),
            lensShading = LensShadingData(5, 4, lscGains),
            defaultCrop = RawRect(4, 4, 28, 20),
            iso = 59816f, // Exceeds Short.MAX_VALUE (32767) and declared camera range!
            exposureTimeNs = 80_000_000L,
            aperture = 2.67f,
            focalLengthMm = 22.48f,
            orientation = 6,
            make = "vivo",
            model = "V2502A"
        )

        val srcFrame = RawReferenceCpu.packSyntheticFrame(w, h, CfaPattern.BGGR, RawFormat.RAW16, meta) { x, y, _, _ ->
            ((x * 13 + y * 29) % 700) / 900f
        }
        val dngBytes = DngWriter.writeToBytes(srcFrame)
        val parsed = DngReader.read(dngBytes)

        assertEquals(w, parsed.width)
        assertEquals(h, parsed.height)
        assertEquals(CfaPattern.BGGR, parsed.cfa)
        assertEquals(1023f, parsed.meta.whiteLevel, 0.01f)
        for (i in 0 until 4) {
            assertEquals("Black[$i]", meta.blackLevel[i], parsed.meta.blackLevel[i], 0.02f)
        }
        assertEquals(59816f, parsed.meta.iso, 0.5f)
        assertEquals(6, parsed.meta.orientation)
        assertEquals(RawRect(4, 4, 28, 20), parsed.meta.defaultCrop)
        assertEquals(21, parsed.meta.calibrationIlluminant1)
        assertEquals(17, parsed.meta.calibrationIlluminant2)
        assertNotNull(parsed.meta.lensShading)
        assertEquals(5, parsed.meta.lensShading!!.cols)
        assertEquals(4, parsed.meta.lensShading!!.rows)
        for (i in lscGains.indices) {
            assertEquals("LSC[$i]", lscGains[i], parsed.meta.lensShading!!.gains[i], 1e-4f)
        }
        for (i in 0 until 8) {
            assertEquals("NoiseProfile[$i]", meta.noiseProfile!![i], parsed.meta.noiseProfile!![i], 1e-6f)
        }
        // Pixel-for-pixel exact round-trip
        for (y in 0 until h) {
            for (x in 0 until w) {
                assertEquals("DN at ($x,$y)", srcFrame.readRawDn(x, y), parsed.readRawDn(x, y))
            }
        }
    }

    @Test
    fun losslessJpegSof3DecoderDecodesValidStream() {
        // Construct a minimal valid 4x4 12-bit 1-component Lossless JPEG (predictor=1) stream
        // with known values and verify LosslessJpegDecoder recovers every sample exactly.
        val expected = intArrayOf(
            2048, 2049, 2050, 2049,
            2048, 2048, 2047, 2048,
            2049, 2049, 2050, 2051,
            2050, 2049, 2048, 2048
        )
        // Encode differences: diffs are in {-1, 0, +1} -> categories 0 (0) and 1 (-1 -> 0b0, +1 -> 0b1)
        // Huffman table: 1-bit code 0 -> cat 0; 2-bit code 10 -> cat 1
        val bits = StringBuilder()
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val pred = when {
                    x == 0 && y == 0 -> 2048 // 1 << (12 - 1)
                    x == 0 -> expected[(y - 1) * 4]
                    else -> expected[y * 4 + x - 1]
                }
                val diff = expected[y * 4 + x] - pred
                when (diff) {
                    0 -> bits.append("0")
                    1 -> bits.append("101")
                    -1 -> bits.append("100")
                    else -> error("Unexpected diff $diff")
                }
            }
        }
        while (bits.length % 8 != 0) bits.append("1")

        val jpeg = ByteArrayOutputStream()
        jpeg.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) // SOI
        // SOF3: len=11, P=12, Y=4, X=4, Nf=1, comp(1, 0x11, 0)
        jpeg.write(byteArrayOf(
            0xFF.toByte(), 0xC3.toByte(), 0x00, 0x0B, 12, 0, 4, 0, 4, 1, 1, 0x11, 0
        ))
        // DHT: len=21, TcTh=0, counts=[1,1,0..0], syms=[0, 1]
        val dht = ByteArray(23)
        dht[0] = 0xFF.toByte(); dht[1] = 0xC4.toByte(); dht[2] = 0; dht[3] = 21
        dht[4] = 0; dht[5] = 1; dht[6] = 1; dht[21] = 0; dht[22] = 1
        jpeg.write(dht)
        // SOS: len=8, Ns=1, Cs=1, TdTa=0, Ss=1 (predictor 1), Se=0, AhAl=0
        jpeg.write(byteArrayOf(
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 1, 1, 0, 1, 0, 0
        ))
        for (i in 0 until bits.length step 8) {
            val byteVal = bits.substring(i, i + 8).toInt(2)
            jpeg.write(byteVal)
            if (byteVal == 0xFF) jpeg.write(0x00)
        }
        jpeg.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte())) // EOI

        val srcBuf = ByteBuffer.wrap(jpeg.toByteArray())
        val dstBuf = ByteBuffer.allocateDirect(4 * 4 * 2).order(ByteOrder.LITTLE_ENDIAN)
        LosslessJpegDecoder.decodeInto(srcBuf, 0, srcBuf.limit(), dstBuf, 4, 4, 0, 0, 4, 4)

        val actual = IntArray(16) { dstBuf.getShort(it * 2).toInt() and 0xFFFF }
        assertArrayEquals(expected, actual)
        assertTrue(abs(actual[0] - 2048) == 0)
    }
}
