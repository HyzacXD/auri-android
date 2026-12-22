package com.auri.camera.raw

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin TIFF / Adobe DNG 1.4 reader supporting Lab development from storage without native
 * libraries or Java heap blowup (memory-maps files via [FileChannel.map]).
 *
 * Supported layouts & features:
 * - Little-endian (`II`) and big-endian (`MM`) TIFF/DNG containers, IFD0 + `SubIFDs` + `ExifIFD`.
 * - Uncompressed (`Compression = 1`) single/multi-strip and tiled Bayer images (8/10/12/14/16-bit),
 *   with zero-copy buffer slicing for contiguous 16-bit uncompressed DNGs (such as Android `DngCreator`).
 * - Lossless JPEG (`Compression = 7`, ITU-T T.81 SOF3) strips and tiles (1, 2, or 4 components,
 *   predictors 1..7, standard Huffman tables) for Apple/Pixel/Adobe compressed DNGs.
 * - Full DNG metadata: `CFAPattern`, `BlackLevelRepeatDim`, `BlackLevel` (SHORT/LONG/RATIONAL),
 *   `BlackLevelDeltaH/V`, `WhiteLevel`, `LinearizationTable`, `ActiveArea`, `DefaultCropOrigin/Size`,
 *   `ColorMatrix1/2`, `CameraCalibration1/2`, `ForwardMatrix1/2`, `AnalogBalance`,
 *   `CalibrationIlluminant1/2`, `AsShotNeutral`, `AsShotWhiteXY`, `BaselineExposure`, `NoiseProfile`,
 *   `OpcodeList1/2/3` (`GainMap` opcode 9 -> 4-channel `(R, G_even, G_odd, B)` LSC, `FixBadPixelsConstant`
 *   opcode 4, `FixBadPixelsList` opcode 5), unsigned `ISOSpeedRatings` (accepting ISO > 32767 such
 *   as 59816 on vivo X300 Pro!), `ExposureTime`, `FNumber`, `FocalLength`, `Orientation`.
 */
object DngReader {

    // Standard TIFF / EXIF / DNG tags
    private const val TAG_NEW_SUBFILE_TYPE = 254
    private const val TAG_IMAGE_WIDTH = 256
    private const val TAG_IMAGE_LENGTH = 257
    private const val TAG_BITS_PER_SAMPLE = 258
    private const val TAG_COMPRESSION = 259
    private const val TAG_PHOTOMETRIC = 262
    private const val TAG_MAKE = 271
    private const val TAG_MODEL = 272
    private const val TAG_STRIP_OFFSETS = 273
    private const val TAG_ORIENTATION = 274
    private const val TAG_SAMPLES_PER_PIXEL = 277
    private const val TAG_ROWS_PER_STRIP = 278
    private const val TAG_STRIP_BYTE_COUNTS = 279
    private const val TAG_TILE_WIDTH = 322
    private const val TAG_TILE_LENGTH = 323
    private const val TAG_TILE_OFFSETS = 324
    private const val TAG_TILE_BYTE_COUNTS = 325
    private const val TAG_SUB_IFDS = 330
    private const val TAG_CFA_REPEAT_DIM = 33421
    private const val TAG_CFA_PATTERN = 33422
    private const val TAG_EXPOSURE_TIME = 33434
    private const val TAG_FNUMBER = 33437
    private const val TAG_EXIF_IFD = 34665
    private const val TAG_ISO_SPEED = 34855
    private const val TAG_STANDARD_OUTPUT_SENSITIVITY = 34864
    private const val TAG_RECOMMENDED_EXPOSURE_INDEX = 34866
    private const val TAG_FOCAL_LENGTH = 37386
    private const val TAG_LINEARIZATION_TABLE = 50712
    private const val TAG_BLACK_LEVEL_REPEAT_DIM = 50713
    private const val TAG_BLACK_LEVEL = 50714
    private const val TAG_BLACK_LEVEL_DELTA_H = 50715
    private const val TAG_BLACK_LEVEL_DELTA_V = 50716
    private const val TAG_WHITE_LEVEL = 50717
    private const val TAG_DEFAULT_CROP_ORIGIN = 50719
    private const val TAG_DEFAULT_CROP_SIZE = 50720
    private const val TAG_COLOR_MATRIX_1 = 50721
    private const val TAG_COLOR_MATRIX_2 = 50722
    private const val TAG_CAMERA_CALIBRATION_1 = 50723
    private const val TAG_CAMERA_CALIBRATION_2 = 50724
    private const val TAG_ANALOG_BALANCE = 50727
    private const val TAG_AS_SHOT_NEUTRAL = 50728
    private const val TAG_AS_SHOT_WHITE_XY = 50729
    private const val TAG_BASELINE_EXPOSURE = 50730
    private const val TAG_CALIBRATION_ILLUMINANT_1 = 50778
    private const val TAG_CALIBRATION_ILLUMINANT_2 = 50779
    private const val TAG_ACTIVE_AREA = 50829
    private const val TAG_FORWARD_MATRIX_1 = 50964
    private const val TAG_FORWARD_MATRIX_2 = 50965
    private const val TAG_OPCODE_LIST_1 = 51008
    private const val TAG_OPCODE_LIST_2 = 51009
    private const val TAG_OPCODE_LIST_3 = 51022
    private const val TAG_NOISE_PROFILE = 51041

    private const val PHOTOMETRIC_CFA = 32803
    private const val COMPRESSION_NONE = 1
    private const val COMPRESSION_JPEG = 7

    private data class TagEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val valuePos: Int
    )

    private class ParsedIfd(
        val offset: Int,
        val entries: Map<Int, TagEntry>
    )

    /** Reads a DNG file from storage using read-only memory mapping (minimal Java heap). */
    fun read(file: File): RawFrame {
        require(file.exists() && file.isFile) { "DNG file does not exist: ${file.absolutePath}" }
        val raf = RandomAccessFile(file, "r")
        return try {
            val channel = raf.channel
            val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0L, channel.size())
            parseBuffer(mapped, closeAction = {
                try { channel.close() } catch (_: Throwable) {}
                try { raf.close() } catch (_: Throwable) {}
            })
        } catch (t: Throwable) {
            try { raf.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /** Reads a DNG from an in-memory [ByteArray]. */
    fun read(bytes: ByteArray): RawFrame {
        val direct = ByteBuffer.allocateDirect(bytes.size)
        direct.put(bytes)
        direct.rewind()
        return parseBuffer(direct, closeAction = null)
    }

    /** Reads a DNG from a [ByteBuffer] without mutating its position. */
    fun read(buffer: ByteBuffer): RawFrame = parseBuffer(buffer.duplicate().slice(), closeAction = null)

    private fun parseBuffer(src: ByteBuffer, closeAction: (() -> Unit)?): RawFrame {
        require(src.remaining() >= 8) { "Truncated DNG header (${src.remaining()} bytes)" }
        val b0 = src.get(0).toInt() and 0xFF
        val b1 = src.get(1).toInt() and 0xFF
        val order = when {
            b0 == 'I'.code && b1 == 'I'.code -> ByteOrder.LITTLE_ENDIAN
            b0 == 'M'.code && b1 == 'M'.code -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Invalid TIFF/DNG byte order marker: 0x${b0.toString(16)}${b1.toString(16)}")
        }
        val buf = src.duplicate().order(order)
        val magic = buf.getShort(2).toInt() and 0xFFFF
        require(magic == 42) { "Invalid TIFF/DNG magic number: $magic (expected 42)" }

        val ifd0Offset = buf.getInt(4)
        require(ifd0Offset in 8 until buf.limit()) { "Invalid IFD0 offset: $ifd0Offset" }

        val allIfds = ArrayList<ParsedIfd>()
        val exifTags = HashMap<Int, TagEntry>()
        val visited = HashSet<Int>()

        fun walkIfd(offset: Int) {
            if (offset <= 0 || offset >= buf.limit() - 2 || !visited.add(offset)) return
            val count = buf.getShort(offset).toInt() and 0xFFFF
            if (offset + 2 + count * 12 + 4 > buf.limit()) return
            val map = LinkedHashMap<Int, TagEntry>(count)
            val subIfds = ArrayList<Int>()
            var exifOff = 0
            for (i in 0 until count) {
                val eOff = offset + 2 + i * 12
                val tag = buf.getShort(eOff).toInt() and 0xFFFF
                val type = buf.getShort(eOff + 2).toInt() and 0xFFFF
                val cnt = buf.getInt(eOff + 4)
                if (cnt < 0) continue
                val elemSize = tiffTypeSize(type)
                val totalBytes = cnt.toLong() * elemSize.toLong()
                val valPos = if (totalBytes <= 4L) eOff + 8 else buf.getInt(eOff + 8)
                if (valPos < 0 || valPos + totalBytes > buf.limit()) continue
                val entry = TagEntry(tag, type, cnt, valPos)
                map[tag] = entry
                if (tag == TAG_SUB_IFDS) {
                    val offs = readIntArray(buf, entry)
                    for (so in offs) subIfds.add(so)
                } else if (tag == TAG_EXIF_IFD) {
                    exifOff = readInt(buf, entry)
                }
            }
            allIfds.add(ParsedIfd(offset, map))
            for (so in subIfds) walkIfd(so)
            if (exifOff > 0 && exifOff < buf.limit() - 2 && visited.add(exifOff)) {
                val eCount = buf.getShort(exifOff).toInt() and 0xFFFF
                if (exifOff + 2 + eCount * 12 <= buf.limit()) {
                    for (i in 0 until eCount) {
                        val eOff = exifOff + 2 + i * 12
                        val tag = buf.getShort(eOff).toInt() and 0xFFFF
                        val type = buf.getShort(eOff + 2).toInt() and 0xFFFF
                        val cnt = buf.getInt(eOff + 4)
                        val totalBytes = cnt.toLong() * tiffTypeSize(type).toLong()
                        val valPos = if (totalBytes <= 4L) eOff + 8 else buf.getInt(eOff + 8)
                        if (valPos >= 0 && valPos + totalBytes <= buf.limit()) {
                            exifTags[tag] = TagEntry(tag, type, cnt, valPos)
                        }
                    }
                }
            }
            val nextIfd = buf.getInt(offset + 2 + count * 12)
            if (nextIfd > 0) walkIfd(nextIfd)
        }

        walkIfd(ifd0Offset)
        require(allIfds.isNotEmpty()) { "No IFDs found in DNG" }

        val ifd0 = allIfds[0]
        // Select the primary full-resolution CFA RAW IFD (PhotometricInterpretation == 32803)
        val rawIfd = allIfds
            .filter { readIntOpt(buf, it.entries[TAG_PHOTOMETRIC]) == PHOTOMETRIC_CFA }
            .maxByOrNull { ifd ->
                val sub = readIntOpt(buf, ifd.entries[TAG_NEW_SUBFILE_TYPE]) ?: 0
                val w = readIntOpt(buf, ifd.entries[TAG_IMAGE_WIDTH]) ?: 0
                val h = readIntOpt(buf, ifd.entries[TAG_IMAGE_LENGTH]) ?: 0
                val primaryBonus = if ((sub and 1) == 0) 1_000_000_000_000L else 0L
                primaryBonus + w.toLong() * h.toLong()
            }
            ?: throw IllegalArgumentException("DNG contains no Bayer CFA image IFD (PhotometricInterpretation=32803)")

        // Helper looking up a tag in rawIfd first, then ifd0, then exifTags
        fun tag(id: Int): TagEntry? = rawIfd.entries[id] ?: ifd0.entries[id] ?: exifTags[id]

        val width = readInt(buf, requireNotNull(rawIfd.entries[TAG_IMAGE_WIDTH]) { "Missing ImageWidth" })
        val height = readInt(buf, requireNotNull(rawIfd.entries[TAG_IMAGE_LENGTH]) { "Missing ImageLength" })
        val bitsPerSample = readIntOpt(buf, rawIfd.entries[TAG_BITS_PER_SAMPLE]) ?: 16
        val compression = readIntOpt(buf, rawIfd.entries[TAG_COMPRESSION]) ?: COMPRESSION_NONE

        // CFA Pattern
        val cfaEntry = requireNotNull(tag(TAG_CFA_PATTERN)) { "Missing DNG CFAPattern (tag 33422)" }
        val cfaBytes = readByteArray(buf, cfaEntry)
        val cfa = CfaPattern.fromDngPattern(cfaBytes)

        // ActiveArea: DNG stores [top, left, bottom, right]
        val activeArea = tag(TAG_ACTIVE_AREA)?.let { e ->
            val a = readIntArray(buf, e)
            if (a.size >= 4) RawRect(left = a[1], top = a[0], right = a[3], bottom = a[2]) else null
        }?.takeIf { it.isValid && it.right <= width && it.bottom <= height }
            ?: RawRect(0, 0, width, height)

        // DefaultCropOrigin [x, y] and DefaultCropSize [w, h] (relative to ActiveArea per DNG spec)
        val defaultCrop = run {
            val orig = tag(TAG_DEFAULT_CROP_ORIGIN)?.let { readFloatArray(buf, it) }
            val size = tag(TAG_DEFAULT_CROP_SIZE)?.let { readFloatArray(buf, it) }
            if (orig != null && orig.size >= 2 && size != null && size.size >= 2) {
                val l = orig[0].toInt().coerceIn(0, activeArea.width - 2)
                val t = orig[1].toInt().coerceIn(0, activeArea.height - 2)
                val r = (l + size[0].toInt()).coerceIn(l + 2, activeArea.width)
                val b = (t + size[1].toInt()).coerceIn(t + 2, activeArea.height)
                RawRect(l, t, r, b)
            } else {
                null
            }
        }

        // BlackLevel (1 or 4 entries in row-major 2x2 order relative to ActiveArea)
        val rawBlack = tag(TAG_BLACK_LEVEL)?.let { readFloatArray(buf, it) }
        val blackLevel = when {
            rawBlack == null || rawBlack.isEmpty() -> floatArrayOf(0f, 0f, 0f, 0f)
            rawBlack.size >= 4 -> floatArrayOf(rawBlack[0], rawBlack[1], rawBlack[2], rawBlack[3])
            else -> FloatArray(4) { rawBlack[0] }
        }
        val blackDeltaH = tag(TAG_BLACK_LEVEL_DELTA_H)?.let { readFloatArray(buf, it) }
        val blackDeltaV = tag(TAG_BLACK_LEVEL_DELTA_V)?.let { readFloatArray(buf, it) }

        // WhiteLevel
        val whiteLevel = tag(TAG_WHITE_LEVEL)?.let { readFloatArray(buf, it).firstOrNull() }
            ?: ((1 shl bitsPerSample.coerceIn(8, 16)) - 1).toFloat()

        // LinearizationTable
        val linTable = tag(TAG_LINEARIZATION_TABLE)?.let { readFloatArray(buf, it) }

        // Color & calibration matrices
        val cm1 = tag(TAG_COLOR_MATRIX_1)?.let { readFloatArray(buf, it) }
        val cm2 = tag(TAG_COLOR_MATRIX_2)?.let { readFloatArray(buf, it) }
        val cc1 = tag(TAG_CAMERA_CALIBRATION_1)?.let { readFloatArray(buf, it) }
        val cc2 = tag(TAG_CAMERA_CALIBRATION_2)?.let { readFloatArray(buf, it) }
        val fm1 = tag(TAG_FORWARD_MATRIX_1)?.let { readFloatArray(buf, it) }
        val fm2 = tag(TAG_FORWARD_MATRIX_2)?.let { readFloatArray(buf, it) }
        val ab = tag(TAG_ANALOG_BALANCE)?.let { readFloatArray(buf, it) }
        val illum1 = readIntOpt(buf, tag(TAG_CALIBRATION_ILLUMINANT_1)) ?: 21
        val illum2 = readIntOpt(buf, tag(TAG_CALIBRATION_ILLUMINANT_2)) ?: 0
        val asShotNeutral = tag(TAG_AS_SHOT_NEUTRAL)?.let { readFloatArray(buf, it) }
        val asShotWhiteXY = tag(TAG_AS_SHOT_WHITE_XY)?.let { readFloatArray(buf, it) }
        val baselineExp = tag(TAG_BASELINE_EXPOSURE)?.let { readFloatArray(buf, it).firstOrNull() } ?: 0f

        // NoiseProfile (DNG tag 51041: 2, 6, or 8 doubles -> map to 8-float CFA-order array)
        val effCfa = cfa.shifted(activeArea.left, activeArea.top)
        val noiseProfile = tag(TAG_NOISE_PROFILE)?.let { e ->
            val d = readDoubleArray(buf, e)
            when {
                d.size >= 8 -> FloatArray(8) { d[it].toFloat() }
                d.size >= 6 -> FloatArray(8) { idx ->
                    val cfaPos = idx / 2
                    val rgbIdx = effCfa.rgbIndexAt(cfaPos)
                    d[rgbIdx * 2 + (idx and 1)].toFloat()
                }
                d.size >= 2 -> FloatArray(8) { idx -> d[idx and 1].toFloat() }
                else -> null
            }
        }

        // OpcodeList1/2/3: parse GainMap (opcode 9) + FixBadPixels (opcodes 4, 5)
        var lensShading: LensShadingData? = null
        var badPixelConstant = -1
        val hotPixelList = ArrayList<Int>()
        for (opTag in intArrayOf(TAG_OPCODE_LIST_1, TAG_OPCODE_LIST_2, TAG_OPCODE_LIST_3)) {
            tag(opTag)?.let { opEntry ->
                val opResult = parseOpcodeList(buf, opEntry, effCfa, activeArea)
                if (opResult.lensShading != null) lensShading = opResult.lensShading
                if (opResult.badPixelConstant >= 0) badPixelConstant = opResult.badPixelConstant
                if (opResult.hotPixels.isNotEmpty()) hotPixelList.addAll(opResult.hotPixels)
            }
        }

        // Exposure, ISO (unsigned 16-bit + REI/SOS fallback!), FNumber, FocalLength, Orientation
        val isoTag = readIntOpt(buf, tag(TAG_ISO_SPEED)) ?: 0
        val reiTag = readIntOpt(buf, tag(TAG_RECOMMENDED_EXPOSURE_INDEX)) ?: 0
        val sosTag = readIntOpt(buf, tag(TAG_STANDARD_OUTPUT_SENSITIVITY)) ?: 0
        val iso = when {
            isoTag in 1..65534 -> isoTag.toFloat()
            reiTag > 0 -> reiTag.toFloat()
            sosTag > 0 -> sosTag.toFloat()
            isoTag > 0 -> isoTag.toFloat()
            else -> 100f
        }
        val expSec = tag(TAG_EXPOSURE_TIME)?.let { readDoubleArray(buf, it).firstOrNull() } ?: 0.01
        val expNs = max(1L, (expSec * 1e9).toLong())
        val aperture = tag(TAG_FNUMBER)?.let { readFloatArray(buf, it).firstOrNull() } ?: 1.8f
        val focal = tag(TAG_FOCAL_LENGTH)?.let { readFloatArray(buf, it).firstOrNull() } ?: 0f
        val rawOrientation = readIntOpt(buf, tag(TAG_ORIENTATION)) ?: 1
        val orientation = if (rawOrientation in 1..8) rawOrientation else 1
        val make = tag(TAG_MAKE)?.let { readAscii(buf, it) } ?: ""
        val model = tag(TAG_MODEL)?.let { readAscii(buf, it) } ?: ""

        val meta = RawMeta(
            cfa = cfa,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            colorMatrix1 = cm1,
            colorMatrix2 = cm2,
            cameraCalibration1 = cc1,
            cameraCalibration2 = cc2,
            forwardMatrix1 = fm1,
            forwardMatrix2 = fm2,
            analogBalance = ab,
            calibrationIlluminant1 = illum1,
            calibrationIlluminant2 = illum2,
            asShotNeutral = asShotNeutral,
            asShotWhiteXY = asShotWhiteXY,
            baselineExposure = baselineExp,
            noiseProfile = noiseProfile,
            lensShading = lensShading,
            lensShadingApplied = false,
            linearizationTable = linTable,
            blackLevelDeltaH = blackDeltaH,
            blackLevelDeltaV = blackDeltaV,
            hotPixels = if (hotPixelList.isNotEmpty()) hotPixelList.toIntArray() else null,
            badPixelConstant = badPixelConstant,
            defaultCrop = defaultCrop,
            iso = iso,
            exposureTimeNs = expNs,
            aperture = aperture,
            focalLengthMm = focal,
            orientation = orientation,
            make = make,
            model = model,
            preferDngMatrices = true
        )

        // Decode raster pixel data into a 16-bit LE RawFrame (zero-copy when contiguous uncompressed 16-bit!)
        val (pixelBuffer, rowStride, pixelBigEndian, ownsFile) = decodeRawRaster(
            buf = buf,
            rawIfd = rawIfd,
            width = width,
            height = height,
            bitsPerSample = bitsPerSample,
            compression = compression,
            order = order
        )
        if (!ownsFile) {
            // We decoded into an independent direct buffer, so close the file mapping right away.
            closeAction?.invoke()
        }

        return RawFrame(
            width = width,
            height = height,
            rowStride = rowStride,
            format = RawFormat.RAW16,
            buffer = pixelBuffer,
            cfa = cfa,
            activeArray = activeArea,
            meta = meta,
            bigEndian = pixelBigEndian,
            closeAction = if (ownsFile) closeAction else null
        )
    }

    private data class DecodedRaster(
        val buffer: ByteBuffer,
        val rowStride: Int,
        val bigEndian: Boolean,
        val referencesSourceBuffer: Boolean
    )

    private fun decodeRawRaster(
        buf: ByteBuffer,
        rawIfd: ParsedIfd,
        width: Int,
        height: Int,
        bitsPerSample: Int,
        compression: Int,
        order: ByteOrder
    ): DecodedRaster {
        val isTiled = rawIfd.entries.containsKey(TAG_TILE_OFFSETS)
        if (compression == COMPRESSION_NONE && !isTiled) {
            val offsets = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_STRIP_OFFSETS]) { "Missing StripOffsets" })
            val counts = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_STRIP_BYTE_COUNTS]) { "Missing StripByteCounts" })
            val rowsPerStrip = readIntOpt(buf, rawIfd.entries[TAG_ROWS_PER_STRIP]) ?: height

            // Fast zero-copy path for contiguous 16-bit uncompressed DNGs (e.g. Android DngCreator)
            if (bitsPerSample == 16 && offsets.isNotEmpty() && offsets.size == counts.size) {
                val expectedRowBytes = width * 2
                var contiguous = true
                var expectedOff = offsets[0].toLong()
                var totalBytes = 0L
                for (i in offsets.indices) {
                    if (offsets[i].toLong() != expectedOff) {
                        contiguous = false
                        break
                    }
                    expectedOff += counts[i].toLong()
                    totalBytes += counts[i].toLong()
                }
                if (contiguous && totalBytes >= expectedRowBytes.toLong() * height.toLong()) {
                    val slice = buf.duplicate()
                    slice.position(offsets[0])
                    slice.limit(offsets[0] + expectedRowBytes * height)
                    return DecodedRaster(
                        buffer = slice.slice().order(order),
                        rowStride = expectedRowBytes,
                        bigEndian = (order == ByteOrder.BIG_ENDIAN),
                        referencesSourceBuffer = true
                    )
                }
            }

            // General uncompressed strip unpacking (8/10/12/14/16-bit -> 16-bit LE direct buffer)
            val rowStride = width * 2
            val out = ByteBuffer.allocateDirect(rowStride * height).order(ByteOrder.LITTLE_ENDIAN)
            var y = 0
            for (s in offsets.indices) {
                val stripRows = min(rowsPerStrip, height - y)
                if (stripRows <= 0) break
                unpackBitsStrip(buf, offsets[s], counts[s], width, stripRows, bitsPerSample, order, out, y * rowStride)
                y += stripRows
            }
            out.rewind()
            return DecodedRaster(out, rowStride, bigEndian = false, referencesSourceBuffer = false)
        }

        if (compression == COMPRESSION_NONE && isTiled) {
            val tileW = readInt(buf, requireNotNull(rawIfd.entries[TAG_TILE_WIDTH]))
            val tileH = readInt(buf, requireNotNull(rawIfd.entries[TAG_TILE_LENGTH]))
            val offsets = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_TILE_OFFSETS]))
            val counts = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_TILE_BYTE_COUNTS]))
            val tilesAcross = (width + tileW - 1) / tileW
            val rowStride = width * 2
            val out = ByteBuffer.allocateDirect(rowStride * height).order(ByteOrder.LITTLE_ENDIAN)
            val tileTmp = ByteBuffer.allocateDirect(tileW * tileH * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (t in offsets.indices) {
                val tx = (t % tilesAcross) * tileW
                val ty = (t / tilesAcross) * tileH
                tileTmp.clear()
                unpackBitsStrip(buf, offsets[t], counts[t], tileW, tileH, bitsPerSample, order, tileTmp, 0)
                val copyW = min(tileW, width - tx)
                val copyH = min(tileH, height - ty)
                for (ry in 0 until copyH) {
                    val dstRow = (ty + ry) * rowStride + tx * 2
                    val srcRow = ry * tileW * 2
                    for (rx in 0 until copyW) {
                        out.putShort(dstRow + rx * 2, tileTmp.getShort(srcRow + rx * 2))
                    }
                }
            }
            out.rewind()
            return DecodedRaster(out, rowStride, bigEndian = false, referencesSourceBuffer = false)
        }

        if (compression == COMPRESSION_JPEG) {
            val rowStride = width * 2
            val out = ByteBuffer.allocateDirect(rowStride * height).order(ByteOrder.LITTLE_ENDIAN)
            if (isTiled) {
                val tileW = readInt(buf, requireNotNull(rawIfd.entries[TAG_TILE_WIDTH]))
                val tileH = readInt(buf, requireNotNull(rawIfd.entries[TAG_TILE_LENGTH]))
                val offsets = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_TILE_OFFSETS]))
                val counts = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_TILE_BYTE_COUNTS]))
                val tilesAcross = (width + tileW - 1) / tileW
                for (t in offsets.indices) {
                    val tx = (t % tilesAcross) * tileW
                    val ty = (t / tilesAcross) * tileH
                    LosslessJpegDecoder.decodeInto(
                        src = buf,
                        offset = offsets[t],
                        length = counts[t],
                        dst = out,
                        dstWidth = width,
                        dstHeight = height,
                        dstX = tx,
                        dstY = ty,
                        tileWidth = tileW,
                        tileHeight = tileH
                    )
                }
            } else {
                val offsets = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_STRIP_OFFSETS]))
                val counts = readIntArray(buf, requireNotNull(rawIfd.entries[TAG_STRIP_BYTE_COUNTS]))
                val rowsPerStrip = readIntOpt(buf, rawIfd.entries[TAG_ROWS_PER_STRIP]) ?: height
                var y = 0
                for (s in offsets.indices) {
                    val stripH = min(rowsPerStrip, height - y)
                    if (stripH <= 0) break
                    LosslessJpegDecoder.decodeInto(
                        src = buf,
                        offset = offsets[s],
                        length = counts[s],
                        dst = out,
                        dstWidth = width,
                        dstHeight = height,
                        dstX = 0,
                        dstY = y,
                        tileWidth = width,
                        tileHeight = stripH
                    )
                    y += stripH
                }
            }
            out.rewind()
            return DecodedRaster(out, rowStride, bigEndian = false, referencesSourceBuffer = false)
        }

        throw UnsupportedOperationException("Unsupported DNG compression mode: $compression")
    }

    private fun unpackBitsStrip(
        src: ByteBuffer,
        offset: Int,
        byteCount: Int,
        width: Int,
        rows: Int,
        bps: Int,
        order: ByteOrder,
        dst: ByteBuffer,
        dstByteOffset: Int
    ) {
        if (bps == 16) {
            var sOff = offset
            var dOff = dstByteOffset
            val total = width * rows
            for (i in 0 until total) {
                val b0 = src.get(sOff++).toInt() and 0xFF
                val b1 = src.get(sOff++).toInt() and 0xFF
                val v = if (order == ByteOrder.BIG_ENDIAN) (b0 shl 8) or b1 else b0 or (b1 shl 8)
                dst.putShort(dOff, v.toShort())
                dOff += 2
            }
            return
        }
        if (bps == 8) {
            var sOff = offset
            var dOff = dstByteOffset
            val total = width * rows
            for (i in 0 until total) {
                val v = src.get(sOff++).toInt() and 0xFF
                dst.putShort(dOff, v.toShort())
                dOff += 2
            }
            return
        }
        // Bit-packed MSB-first TIFF/DNG samples (10, 12, 14-bit)
        var bitBuf = 0L
        var bitsAvail = 0
        var sOff = offset
        val sEnd = min(src.limit(), offset + byteCount)
        var dOff = dstByteOffset
        val mask = (1L shl bps) - 1L
        val rowBytes = (width * bps + 7) / 8
        for (r in 0 until rows) {
            val rowStart = offset + r * rowBytes
            sOff = rowStart
            bitBuf = 0L
            bitsAvail = 0
            for (x in 0 until width) {
                while (bitsAvail < bps && sOff < sEnd) {
                    bitBuf = (bitBuf shl 8) or (src.get(sOff++).toLong() and 0xFFL)
                    bitsAvail += 8
                }
                bitsAvail -= bps
                val v = ((bitBuf ushr max(0, bitsAvail)) and mask).toInt()
                dst.putShort(dOff, v.toShort())
                dOff += 2
            }
        }
    }

    private data class OpcodeParseResult(
        val lensShading: LensShadingData?,
        val badPixelConstant: Int,
        val hotPixels: List<Int>
    )

    /**
     * Parses big-endian DNG OpcodeList (`OpcodeList1/2/3`, DNG 1.4 spec Chapter 7).
     */
    private fun parseOpcodeList(
        src: ByteBuffer,
        entry: TagEntry,
        cfa: CfaPattern,
        activeArea: RawRect
    ): OpcodeParseResult {
        val len = entry.count
        if (len < 4) return OpcodeParseResult(null, -1, emptyList())
        val op = src.duplicate()
        op.position(entry.valuePos)
        op.limit(entry.valuePos + len)
        val be = op.slice().order(ByteOrder.BIG_ENDIAN)

        val numOps = be.getInt(0)
        var pos = 4
        var badConst = -1
        val hotPixels = ArrayList<Int>()

        // Collect up to 4 GainMap opcodes (one per Bayer channel, as written by Android DngCreator)
        var mapCols = 0
        var mapRows = 0
        var mapOrigU = 0f
        var mapOrigV = 0f
        var mapSpU = 1f
        var mapSpV = 1f
        val channelGains = arrayOfNulls<FloatArray>(4)

        for (i in 0 until numOps) {
            if (pos + 16 > len) break
            val opId = be.getInt(pos)
            // val ver = be.getInt(pos + 4)
            // val flags = be.getInt(pos + 8)
            val paramSize = be.getInt(pos + 12)
            pos += 16
            if (paramSize < 0 || pos + paramSize > len) break

            when (opId) {
                4 -> { // FixBadPixelsConstant
                    if (paramSize >= 8) {
                        badConst = be.getInt(pos)
                    }
                }
                5 -> { // FixBadPixelsList
                    if (paramSize >= 12) {
                        val bayerPhase = be.getInt(pos) // unused; coords are relative to ActiveArea
                        val ptCount = be.getInt(pos + 4)
                        val rectCount = be.getInt(pos + 8)
                        var p = pos + 12
                        val maxPts = min(ptCount, (paramSize - 12) / 8)
                        for (k in 0 until maxPts) {
                            val row = be.getInt(p)
                            val col = be.getInt(p + 4)
                            p += 8
                            if (col in 0 until activeArea.width && row in 0 until activeArea.height) {
                                hotPixels.add(col)
                                hotPixels.add(row)
                            }
                        }
                        // Bad rects: ignore huge blocks, expand small bad pixel clusters
                        val maxRects = min(rectCount, (pos + paramSize - p) / 16)
                        for (k in 0 until maxRects) {
                            val top = be.getInt(p)
                            val left = be.getInt(p + 4)
                            val bottom = be.getInt(p + 8)
                            val right = be.getInt(p + 12)
                            p += 16
                            if ((right - left) * (bottom - top) <= 64) {
                                for (r in top until bottom) {
                                    for (c in left until right) {
                                        if (c in 0 until activeArea.width && r in 0 until activeArea.height) {
                                            hotPixels.add(c)
                                            hotPixels.add(r)
                                        }
                                    }
                                }
                            }
                        }
                        @Suppress("UNUSED_VARIABLE") val unused = bayerPhase
                    }
                }
                9 -> { // GainMap
                    if (paramSize >= 76) {
                        val top = be.getInt(pos + 0)
                        val left = be.getInt(pos + 4)
                        // val bottom = be.getInt(pos + 8)
                        // val right = be.getInt(pos + 12)
                        // val plane = be.getInt(pos + 16)
                        // val planes = be.getInt(pos + 20)
                        val rowPitch = be.getInt(pos + 24)
                        val colPitch = be.getInt(pos + 28)
                        val mapPtsV = be.getInt(pos + 32)
                        val mapPtsH = be.getInt(pos + 36)
                        val spV = be.getDouble(pos + 40).toFloat()
                        val spH = be.getDouble(pos + 48).toFloat()
                        val origV = be.getDouble(pos + 56).toFloat()
                        val origH = be.getDouble(pos + 64).toFloat()
                        val mapPlanes = be.getInt(pos + 72)

                        val gainCount = mapPtsV * mapPtsH * mapPlanes
                        if (mapPtsV >= 2 && mapPtsH >= 2 && mapPlanes == 1 && 76 + gainCount * 4 <= paramSize) {
                            val arr = FloatArray(gainCount) { k -> be.getFloat(pos + 76 + k * 4) }
                            if (rowPitch == 2 && colPitch == 2) {
                                val rggbCh = cfa.rggbChannel(left and 1, top and 1)
                                if (mapCols == 0 || (mapCols == mapPtsH && mapRows == mapPtsV)) {
                                    mapCols = mapPtsH
                                    mapRows = mapPtsV
                                    mapOrigU = origH
                                    mapOrigV = origV
                                    mapSpU = spH
                                    mapSpV = spV
                                    channelGains[rggbCh] = arr
                                }
                            } else if (rowPitch == 1 && colPitch == 1) {
                                // Single uniform gain map applied to all 4 channels
                                mapCols = mapPtsH
                                mapRows = mapPtsV
                                mapOrigU = origH
                                mapOrigV = origV
                                mapSpU = spH
                                mapSpV = spV
                                for (ch in 0 until 4) channelGains[ch] = arr.copyOf()
                            }
                        }
                    }
                }
            }
            pos += paramSize
        }

        val lsc = if (mapCols >= 2 && mapRows >= 2 && channelGains.any { it != null }) {
            val planeSize = mapCols * mapRows
            val combined = FloatArray(4 * planeSize)
            val fallback = channelGains.first { it != null }!!
            for (ch in 0 until 4) {
                val srcArr = channelGains[ch] ?: fallback
                System.arraycopy(srcArr, 0, combined, ch * planeSize, planeSize)
            }
            LensShadingData(
                cols = mapCols,
                rows = mapRows,
                gains = combined,
                originU = mapOrigU,
                originV = mapOrigV,
                spacingU = mapSpU,
                spacingV = mapSpV
            )
        } else {
            null
        }
        return OpcodeParseResult(lsc, badConst, hotPixels)
    }

    // --- TIFF field readers ---

    private fun tiffTypeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 1
    }

    private fun readIntOpt(buf: ByteBuffer, e: TagEntry?): Int? = e?.let { readInt(buf, it) }

    private fun readInt(buf: ByteBuffer, e: TagEntry): Int = when (e.type) {
        1, 7 -> buf.get(e.valuePos).toInt() and 0xFF
        3 -> buf.getShort(e.valuePos).toInt() and 0xFFFF // Always unsigned SHORT!
        4 -> buf.getInt(e.valuePos)
        6 -> buf.get(e.valuePos).toInt()
        8 -> buf.getShort(e.valuePos).toInt()
        9 -> buf.getInt(e.valuePos)
        else -> buf.getInt(e.valuePos)
    }

    private fun readIntArray(buf: ByteBuffer, e: TagEntry): IntArray = IntArray(e.count) { i ->
        when (e.type) {
            1, 7 -> buf.get(e.valuePos + i).toInt() and 0xFF
            3 -> buf.getShort(e.valuePos + i * 2).toInt() and 0xFFFF
            4, 9 -> buf.getInt(e.valuePos + i * 4)
            6 -> buf.get(e.valuePos + i).toInt()
            8 -> buf.getShort(e.valuePos + i * 2).toInt()
            else -> buf.getInt(e.valuePos + i * 4)
        }
    }

    private fun readByteArray(buf: ByteBuffer, e: TagEntry): ByteArray = ByteArray(e.count) { i ->
        buf.get(e.valuePos + i)
    }

    private fun readFloatArray(buf: ByteBuffer, e: TagEntry): FloatArray = FloatArray(e.count) { i ->
        when (e.type) {
            1, 7 -> (buf.get(e.valuePos + i).toInt() and 0xFF).toFloat()
            3 -> (buf.getShort(e.valuePos + i * 2).toInt() and 0xFFFF).toFloat()
            4 -> (buf.getInt(e.valuePos + i * 4).toLong() and 0xFFFFFFFFL).toFloat()
            5 -> {
                val num = buf.getInt(e.valuePos + i * 8).toLong() and 0xFFFFFFFFL
                val den = buf.getInt(e.valuePos + i * 8 + 4).toLong() and 0xFFFFFFFFL
                if (den != 0L) (num.toDouble() / den.toDouble()).toFloat() else 0f
            }
            6 -> buf.get(e.valuePos + i).toInt().toFloat()
            8 -> buf.getShort(e.valuePos + i * 2).toInt().toFloat()
            9 -> buf.getInt(e.valuePos + i * 4).toFloat()
            10 -> {
                val num = buf.getInt(e.valuePos + i * 8)
                val den = buf.getInt(e.valuePos + i * 8 + 4)
                if (den != 0) (num.toDouble() / den.toDouble()).toFloat() else 0f
            }
            11 -> buf.getFloat(e.valuePos + i * 4)
            12 -> buf.getDouble(e.valuePos + i * 8).toFloat()
            else -> 0f
        }
    }

    private fun readDoubleArray(buf: ByteBuffer, e: TagEntry): DoubleArray = DoubleArray(e.count) { i ->
        when (e.type) {
            5 -> {
                val num = buf.getInt(e.valuePos + i * 8).toLong() and 0xFFFFFFFFL
                val den = buf.getInt(e.valuePos + i * 8 + 4).toLong() and 0xFFFFFFFFL
                if (den != 0L) num.toDouble() / den.toDouble() else 0.0
            }
            10 -> {
                val num = buf.getInt(e.valuePos + i * 8)
                val den = buf.getInt(e.valuePos + i * 8 + 4)
                if (den != 0) num.toDouble() / den.toDouble() else 0.0
            }
            11 -> buf.getFloat(e.valuePos + i * 4).toDouble()
            12 -> buf.getDouble(e.valuePos + i * 8)
            else -> readFloatArray(buf, e)[i].toDouble()
        }
    }

    private fun readAscii(buf: ByteBuffer, e: TagEntry): String {
        val bytes = ByteArray(e.count) { buf.get(e.valuePos + it) }
        val end = bytes.indexOf(0.toByte()).let { if (it >= 0) it else bytes.size }
        return String(bytes, 0, end, Charsets.US_ASCII).trim()
    }
}

/**
 * Minimal ITU-T T.81 Lossless JPEG (SOF3, Huffman, predictors 1..7) decoder for compressed DNG
 * tiles/strips (e.g. Adobe DNG Converter, iPhone RAW DNG, Pixel DNG).
 */
internal object LosslessJpegDecoder {

    private class HuffTable {
        val minCode = IntArray(17)
        val maxCode = IntArray(17) { -1 }
        val valPtr = IntArray(17)
        var values = IntArray(0)
        // Fast 8-bit lookup table: low 8 bits = symbol, bits 8..15 = bit length (0 = miss)
        val fast = IntArray(256)

        fun build(counts: IntArray, symbols: IntArray) {
            values = symbols
            var code = 0
            var idx = 0
            for (bits in 1..16) {
                minCode[bits] = code
                valPtr[bits] = idx
                val c = counts[bits]
                if (c > 0) {
                    maxCode[bits] = code + c - 1
                    if (bits <= 8) {
                        val shift = 8 - bits
                        for (k in 0 until c) {
                            val sym = symbols[idx + k] and 0xFF
                            val base = (code + k) shl shift
                            val fill = 1 shl shift
                            val entry = (bits shl 8) or sym
                            for (f in 0 until fill) fast[base + f] = entry
                        }
                    }
                    code += c
                    idx += c
                } else {
                    maxCode[bits] = -1
                }
                code = code shl 1
            }
        }
    }

    private class BitReader(private val buf: ByteBuffer, start: Int, private val end: Int) {
        private var pos = start
        private var bitBuf = 0L
        private var bitCount = 0

        private fun refill() {
            while (bitCount <= 56 && pos < end) {
                val b = buf.get(pos++).toInt() and 0xFF
                if (b == 0xFF) {
                    if (pos < end) {
                        val next = buf.get(pos).toInt() and 0xFF
                        if (next == 0x00) {
                            pos++ // byte-stuffed 0xFF00 -> literal 0xFF
                        } else {
                            // Hit marker; stop reading entropy data and pad zeros
                            pos = end
                            bitBuf = bitBuf shl 8
                            bitCount += 8
                            continue
                        }
                    }
                }
                bitBuf = (bitBuf shl 8) or b.toLong()
                bitCount += 8
            }
            if (bitCount < 24) {
                val pad = 24 - bitCount
                bitBuf = bitBuf shl pad
                bitCount += pad
            }
        }

        fun decodeSymbol(table: HuffTable): Int {
            if (bitCount < 16) refill()
            val peek8 = ((bitBuf ushr (bitCount - 8)) and 0xFFL).toInt()
            val fast = table.fast[peek8]
            if (fast != 0) {
                bitCount -= (fast ushr 8)
                return fast and 0xFF
            }
            var code = 0
            for (bits in 1..16) {
                if (bitCount < 1) refill()
                bitCount--
                code = (code shl 1) or ((bitBuf ushr bitCount) and 1L).toInt()
                val maxC = table.maxCode[bits]
                if (maxC >= 0 && code <= maxC) {
                    val idx = table.valPtr[bits] + (code - table.minCode[bits])
                    return table.values[idx]
                }
            }
            return 0
        }

        fun readDiff(category: Int): Int {
            if (category == 0) return 0
            if (category == 16) return -32768
            if (bitCount < category) refill()
            bitCount -= category
            val raw = ((bitBuf ushr bitCount) and ((1L shl category) - 1L)).toInt()
            val half = 1 shl (category - 1)
            return if (raw < half) raw - ((1 shl category) - 1) else raw
        }
    }

    fun decodeInto(
        src: ByteBuffer,
        offset: Int,
        length: Int,
        dst: ByteBuffer,
        dstWidth: Int,
        dstHeight: Int,
        dstX: Int,
        dstY: Int,
        tileWidth: Int,
        tileHeight: Int
    ) {
        val end = min(src.limit(), offset + length)
        var pos = offset
        var precision = 12
        var sofHeight = tileHeight
        var sofWidth = tileWidth
        var components = 1
        val tables = arrayOfNulls<HuffTable>(4)
        val compTableId = IntArray(4)
        var predictor = 1
        var ptTransform = 0
        var scanStart = -1

        fun u8(p: Int) = src.get(p).toInt() and 0xFF
        fun u16(p: Int) = (u8(p) shl 8) or u8(p + 1)

        while (pos + 1 < end) {
            if (u8(pos) != 0xFF) {
                pos++
                continue
            }
            while (pos < end && u8(pos) == 0xFF) pos++
            if (pos >= end) break
            val marker = u8(pos++)
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x00) continue
            if (pos + 2 > end) break
            val segLen = u16(pos)
            val segEnd = min(end, pos + segLen)
            when (marker) {
                0xC3 -> { // SOF3 (Lossless Huffman)
                    precision = u8(pos + 2)
                    sofHeight = u16(pos + 3)
                    sofWidth = u16(pos + 5)
                    components = u8(pos + 7)
                }
                0xC4 -> { // DHT
                    var p = pos + 2
                    while (p + 17 <= segEnd) {
                        val tcTh = u8(p++)
                        val th = tcTh and 0x0F
                        val counts = IntArray(17)
                        var total = 0
                        for (b in 1..16) {
                            counts[b] = u8(p++)
                            total += counts[b]
                        }
                        if (p + total > segEnd) break
                        val syms = IntArray(total) { u8(p++) }
                        if (th in 0..3) {
                            tables[th] = HuffTable().apply { build(counts, syms) }
                        }
                    }
                }
                0xDA -> { // SOS
                    val ns = u8(pos + 2)
                    var p = pos + 3
                    for (c in 0 until min(ns, 4)) {
                        p++ // cs
                        val tdTa = u8(p++)
                        compTableId[c] = (tdTa ushr 4) and 0x0F
                    }
                    predictor = u8(p)
                    ptTransform = u8(p + 2) and 0x0F
                    scanStart = segEnd
                    break
                }
            }
            pos = segEnd
        }

        require(scanStart >= 0) { "Lossless JPEG stream missing SOS marker" }
        require(components in 1..4) { "Unsupported Lossless JPEG component count: $components" }

        val reader = BitReader(src, scanStart, end)
        val initPred = 1 shl (precision - ptTransform - 1)
        val lineStride = sofWidth * components
        var prevRow = IntArray(lineStride)
        var curRow = IntArray(lineStride)
        val mask = (1 shl precision) - 1

        val totalRows = min(sofHeight, tileHeight)
        for (y in 0 until totalRows) {
            for (x in 0 until sofWidth) {
                for (c in 0 until components) {
                    val idx = x * components + c
                    val table = tables[compTableId[c]] ?: tables[0]
                        ?: throw IllegalStateException("Missing Huffman table for component $c")
                    val pred = when {
                        x == 0 && y == 0 -> initPred
                        y == 0 -> curRow[idx - components]
                        x == 0 -> prevRow[idx]
                        else -> {
                            val ra = curRow[idx - components]
                            val rb = prevRow[idx]
                            val rc = prevRow[idx - components]
                            when (predictor) {
                                1 -> ra
                                2 -> rb
                                3 -> rc
                                4 -> ra + rb - rc
                                5 -> ra + ((rb - rc) shr 1)
                                6 -> rb + ((ra - rc) shr 1)
                                7 -> (ra + rb) shr 1
                                else -> ra
                            }
                        }
                    }
                    val cat = reader.decodeSymbol(table)
                    val diff = reader.readDiff(cat)
                    val sample = ((pred + diff) shl ptTransform) and mask
                    curRow[idx] = sample
                }
            }

            // Scatter decoded row into destination Bayer raster
            val outY = dstY + y
            if (outY in 0 until dstHeight) {
                val dstRowOff = outY * dstWidth * 2
                val copyCols = min(lineStride, min(tileWidth, dstWidth - dstX))
                for (col in 0 until copyCols) {
                    val outX = dstX + col
                    dst.putShort(dstRowOff + outX * 2, curRow[col].toShort())
                }
            }
            val tmp = prevRow
            prevRow = curRow
            curRow = tmp
        }
    }
}
