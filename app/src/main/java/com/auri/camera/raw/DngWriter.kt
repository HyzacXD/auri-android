package com.auri.camera.raw

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Adobe DNG 1.4 writer (uncompressed 16-bit little-endian single-IFD Bayer DNG).
 *
 * Writes all standard TIFF/DNG tags including CFA pattern, BlackLevel (2x2 CFA order), WhiteLevel,
 * ActiveArea, DefaultCrop, ColorMatrix1/2, ForwardMatrix1/2, CalibrationIlluminant1/2,
 * AsShotNeutral, BaselineExposure, NoiseProfile, GainMap OpcodeList2 (4-channel LSC),
 * ExposureTime, FNumber, ISOSpeedRatings, FocalLength, Orientation, Make and Model.
 *
 * Pure JVM compatible (no Android framework dependency) so single-frame and HDR+-merged DNGs can
 * be written and round-trip verified in JVM unit tests and on device.
 */
object DngWriter {

    private const val TYPE_BYTE = 1
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_UNDEFINED = 7
    private const val TYPE_SRATIONAL = 10
    private const val TYPE_DOUBLE = 12

    private class Field(
        val tag: Int,
        val type: Int,
        val count: Int,
        val data: ByteArray
    )

    fun write(frame: RawFrame, file: File) {
        FileOutputStream(file).buffered().use { out -> write(frame, out) }
    }

    fun writeToBytes(frame: RawFrame): ByteArray {
        val baos = ByteArrayOutputStream(frame.activeWidth * frame.activeHeight * 2 + 16384)
        write(frame, baos)
        return baos.toByteArray()
    }

    fun write(frame: RawFrame, output: OutputStream) {
        val w = frame.activeWidth
        val h = frame.activeHeight
        val meta = frame.meta
        val cfa = frame.effectiveCfa
        val fields = ArrayList<Field>(40)

        fun addShort(tag: Int, vararg vals: Int) {
            val b = ByteBuffer.allocate(vals.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) b.putShort((v and 0xFFFF).toShort())
            fields.add(Field(tag, TYPE_SHORT, vals.size, b.array()))
        }

        fun addLong(tag: Int, vararg vals: Int) {
            val b = ByteBuffer.allocate(vals.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) b.putInt(v)
            fields.add(Field(tag, TYPE_LONG, vals.size, b.array()))
        }

        fun addBytes(tag: Int, type: Int, bytes: ByteArray) {
            fields.add(Field(tag, type, bytes.size, bytes))
        }

        fun addAscii(tag: Int, s: String) {
            val raw = s.toByteArray(Charsets.US_ASCII)
            val nul = ByteArray(raw.size + 1)
            System.arraycopy(raw, 0, nul, 0, raw.size)
            fields.add(Field(tag, TYPE_ASCII, nul.size, nul))
        }

        fun addRational(tag: Int, pairs: List<Pair<Int, Int>>) {
            val b = ByteBuffer.allocate(pairs.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for ((n, d) in pairs) {
                b.putInt(n)
                b.putInt(d)
            }
            fields.add(Field(tag, TYPE_RATIONAL, pairs.size, b.array()))
        }

        fun addSRational(tag: Int, vals: FloatArray, denom: Int = 65536) {
            val b = ByteBuffer.allocate(vals.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) {
                b.putInt((v.toDouble() * denom).roundToInt())
                b.putInt(denom)
            }
            fields.add(Field(tag, TYPE_SRATIONAL, vals.size, b.array()))
        }

        fun addDoubles(tag: Int, vals: DoubleArray) {
            val b = ByteBuffer.allocate(vals.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) b.putDouble(v)
            fields.add(Field(tag, TYPE_DOUBLE, vals.size, b.array()))
        }

        val rasterBytes = w * h * 2
        val stripOffsetPlaceholderIndex: Int

        addLong(254, 0) // NewSubfileType = full-resolution
        addLong(256, w) // ImageWidth
        addLong(257, h) // ImageLength
        addShort(258, 16) // BitsPerSample
        addShort(259, 1) // Compression = uncompressed
        addShort(262, 32803) // PhotometricInterpretation = CFA
        if (meta.make.isNotEmpty()) addAscii(271, meta.make)
        if (meta.model.isNotEmpty()) addAscii(272, meta.model)
        stripOffsetPlaceholderIndex = fields.size
        addLong(273, 0) // StripOffsets (patched once header size is known)
        addShort(274, meta.normalizedOrientation()) // Orientation
        addShort(277, 1) // SamplesPerPixel
        addLong(278, h) // RowsPerStrip (single contiguous strip)
        addLong(279, rasterBytes) // StripByteCounts
        addShort(284, 1) // PlanarConfiguration = chunky
        addShort(33421, 2, 2) // CFARepeatPatternDim
        addBytes(33422, TYPE_BYTE, cfa.dngPattern.copyOf()) // CFAPattern

        // Exposure / EXIF inline in IFD0 (matches Android DngCreator convention)
        val expNum = (meta.exposureTimeNs / 1000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        addRational(33434, listOf(expNum to 1_000_000)) // ExposureTime
        addRational(33437, listOf((meta.aperture * 100f).roundToInt().coerceAtLeast(1) to 100)) // FNumber
        val isoInt = meta.iso.roundToInt().coerceAtLeast(1)
        if (isoInt <= 65534) {
            addShort(34855, isoInt) // ISOSpeedRatings (unsigned SHORT)
        } else {
            addShort(34855, 65535)
            addLong(34866, isoInt) // RecommendedExposureIndex for ISO >= 65535
        }
        if (meta.focalLengthMm > 0f) {
            addRational(37386, listOf((meta.focalLengthMm * 100f).roundToInt() to 100))
        }

        // DNG 1.4 tags
        addBytes(50706, TYPE_BYTE, byteArrayOf(1, 4, 0, 0)) // DNGVersion
        addBytes(50707, TYPE_BYTE, byteArrayOf(1, 1, 0, 0)) // DNGBackwardVersion
        if (meta.model.isNotEmpty()) addAscii(50708, "${meta.model}-${meta.make}")
        addBytes(50710, TYPE_BYTE, byteArrayOf(0, 1, 2)) // CFAPlaneColor (R, G, B)
        addShort(50711, 1) // CFALayout = Rectangular
        addShort(50713, 2, 2) // BlackLevelRepeatDim
        addRational(50714, (0 until 4).map { (meta.blackLevel[it] * 100f).roundToInt().coerceAtLeast(0) to 100 })
        addLong(50717, meta.whiteLevel.roundToInt().coerceAtLeast(1)) // WhiteLevel
        meta.defaultCrop?.let { dc ->
            addLong(50719, dc.left, dc.top)
            addLong(50720, dc.width, dc.height)
        }
        meta.colorMatrix1?.let { if (it.size >= 9) addSRational(50721, it.copyOf(9)) }
        meta.colorMatrix2?.let { if (it.size >= 9) addSRational(50722, it.copyOf(9)) }
        meta.cameraCalibration1?.let { if (it.size >= 9) addSRational(50723, it.copyOf(9)) }
        meta.cameraCalibration2?.let { if (it.size >= 9) addSRational(50724, it.copyOf(9)) }
        meta.analogBalance?.let { ab ->
            if (ab.size >= 3) addRational(50727, (0 until 3).map { (ab[it] * 65536f).roundToInt().coerceAtLeast(1) to 65536 })
        }
        val neutralToWrite = meta.asShotNeutral?.takeIf { it.size >= 3 }
            ?: meta.wbGains?.takeIf { it.size >= 4 && it.all { g -> g > 0.05f } }?.let { g ->
                val gMid = 0.5f * (g[1] + g[2])
                floatArrayOf(gMid / g[0], 1f, gMid / g[3])
            }
        neutralToWrite?.let { n ->
            addRational(50728, (0 until 3).map { (n[it] * 65536f).roundToInt().coerceAtLeast(1) to 65536 })
        }
        meta.asShotWhiteXY?.let { xy ->
            if (xy.size >= 2) addRational(50729, (0 until 2).map { (xy[it] * 65536f).roundToInt().coerceAtLeast(1) to 65536 })
        }
        if (meta.baselineExposure != 0f) {
            addSRational(50730, floatArrayOf(meta.baselineExposure), denom = 1000)
        }
        addShort(50778, meta.calibrationIlluminant1)
        if (meta.calibrationIlluminant2 != 0) addShort(50779, meta.calibrationIlluminant2)
        addLong(50829, 0, 0, h, w) // ActiveArea [top, left, bottom, right]
        meta.forwardMatrix1?.let { if (it.size >= 9) addSRational(50964, it.copyOf(9)) }
        meta.forwardMatrix2?.let { if (it.size >= 9) addSRational(50965, it.copyOf(9)) }

        // Optional OpcodeList2 GainMap for Lens Shading Correction
        if (!meta.lensShadingApplied && meta.lensShading != null) {
            addBytes(51009, TYPE_UNDEFINED, encodeGainMapOpcodeList(meta.lensShading, cfa, w, h))
        }

        // NoiseProfile (tag 51041, 8 doubles in CFA order)
        meta.noiseProfile?.let { np ->
            if (np.size >= 8) {
                addDoubles(51041, DoubleArray(8) { np[it].toDouble() })
            }
        }

        // TIFF spec requires IFD entries sorted in strictly ascending tag order
        fields.sortBy { it.tag }
        val stripEntryIdx = fields.indexOfFirst { it.tag == 273 }

        val ifdOffset = 8
        val ifdSize = 2 + fields.size * 12 + 4
        var extraCursor = (ifdOffset + ifdSize + 3) and 3.inv()
        val extraOffsets = IntArray(fields.size)
        for (i in fields.indices) {
            val f = fields[i]
            if (f.data.size > 4) {
                extraOffsets[i] = extraCursor
                extraCursor = (extraCursor + f.data.size + 3) and 3.inv()
            }
        }
        val pixelOffset = (extraCursor + 15) and 15.inv()

        // Patch StripOffsets with final pixelOffset
        val stripBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pixelOffset).array()
        fields[stripEntryIdx] = Field(273, TYPE_LONG, 1, stripBuf)
        @Suppress("UNUSED_VARIABLE") val unused = stripOffsetPlaceholderIndex

        // Serialize header + IFD + extra tag payloads
        val header = ByteBuffer.allocate(pixelOffset).order(ByteOrder.LITTLE_ENDIAN)
        header.put('I'.code.toByte())
        header.put('I'.code.toByte())
        header.putShort(42)
        header.putInt(ifdOffset)
        header.putShort(fields.size.toShort())
        for (i in fields.indices) {
            val f = fields[i]
            header.putShort(f.tag.toShort())
            header.putShort(f.type.toShort())
            header.putInt(f.count)
            if (f.data.size <= 4) {
                header.put(f.data)
                for (p in f.data.size until 4) header.put(0)
            } else {
                header.putInt(extraOffsets[i])
            }
        }
        header.putInt(0) // next IFD = 0
        for (i in fields.indices) {
            val f = fields[i]
            if (f.data.size > 4) {
                header.position(extraOffsets[i])
                header.put(f.data)
            }
        }
        output.write(header.array())

        // Stream 16-bit LE active-area pixels row by row (low heap footprint)
        val rowBuf = ByteArray(w * 2)
        val aLeft = frame.activeArray.left
        val aTop = frame.activeArray.top
        for (y in 0 until h) {
            val sy = aTop + y
            var p = 0
            for (x in 0 until w) {
                val dn = frame.readRawDn(aLeft + x, sy)
                rowBuf[p++] = (dn and 0xFF).toByte()
                rowBuf[p++] = ((dn ushr 8) and 0xFF).toByte()
            }
            output.write(rowBuf)
        }
    }

    private fun encodeGainMapOpcodeList(
        lsc: LensShadingData,
        cfa: CfaPattern,
        width: Int,
        height: Int
    ): ByteArray {
        val planeSize = lsc.cols * lsc.rows
        val paramSize = 76 + planeSize * 4
        val total = 4 + 4 * (16 + paramSize)
        val be = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        be.putInt(4) // 4 GainMap opcodes (one per Bayer phase)
        for (pos in 0 until 4) {
            val top = pos shr 1
            val left = pos and 1
            val ch = cfa.rggbChannel(left, top)
            be.putInt(9) // OpcodeID = GainMap
            be.putInt(0x01030000) // DNG 1.3
            be.putInt(1) // Flags = Optional
            be.putInt(paramSize)
            be.putInt(top)
            be.putInt(left)
            be.putInt(height)
            be.putInt(width)
            be.putInt(0) // Plane
            be.putInt(1) // Planes
            be.putInt(2) // RowPitch
            be.putInt(2) // ColPitch
            be.putInt(lsc.rows)
            be.putInt(lsc.cols)
            be.putDouble(lsc.spacingV.toDouble())
            be.putDouble(lsc.spacingU.toDouble())
            be.putDouble(lsc.originV.toDouble())
            be.putDouble(lsc.originU.toDouble())
            be.putInt(1) // MapPlanes
            val base = ch * planeSize
            for (k in 0 until planeSize) {
                be.putFloat(lsc.gains[base + k])
            }
        }
        return be.array()
    }
}
