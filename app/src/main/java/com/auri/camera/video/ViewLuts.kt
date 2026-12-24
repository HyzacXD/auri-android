package com.auri.camera.video

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.CubePayload
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** From scene light to a normal screen. `vd_colour.comp` holds the same formula. */
enum class ViewContrast(val label: String, /** Steepness around middle grey. */ val gamma: Double) {
    /** What BT.2100 gives scene light on a display. */
    NEUTRAL("Neutral", 1.2),
    STRONG("Contrast", 1.5);

    fun encode(light: Double): Double {
        val up = 0.18 * (max(light, 0.0) / 0.18).pow(gamma)
        val over = max(up - 0.5, 0.0)
        return VideoCurve.STANDARD.encode(min(up, 0.5) + 0.5 * over / (0.5 + over)).coerceIn(0.0, 1.0)
    }
}

/** A user's own .cube for the screen. */
data class OwnLut(val id: String, val label: String)

/** LUTs that only change what the screen shows of a log film, and the files that do the same in an editor. */
object ViewLuts {
    /** For [VideoParams.view]: normal contrast, more of it, the look of the photos on top, or [OWN] with the name of a file. */
    const val NEUTRAL = ""
    const val STRONG = "strong"
    const val LOOK = "look"
    const val OWN = "own:"
    /** With 33 points the bend towards white is off by up to 10 of 255 between them. */
    private const val SIZE = 65
    private const val MOST_BYTES = 32_000_000

    private fun folder(context: Context) = File(context.filesDir, "view_luts").apply { mkdirs() }

    fun all(context: Context): List<OwnLut> = folder(context).listFiles { f -> f.extension == "cube" }.orEmpty().sortedBy { it.lastModified() }.map { OwnLut(OWN + it.name, it.nameWithoutExtension) }

    /** The table of a [VideoParams.view], or `null` when it is no file of the user or gone. */
    internal fun load(context: Context, view: String): CubePayload? {
        if (!view.startsWith(OWN)) return null
        val f = File(folder(context), File(view.removePrefix(OWN)).name)
        return try {
            LutCatalog.parseCubeFile(f.readText())
        } catch (e: IOException) {
            null
        }
    }

    fun add(context: Context, uri: Uri): OwnLut {
        val shown = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "LUT"
        val text = context.contentResolver.openInputStream(uri)?.use { s ->
            val bytes = s.readNBytesCompat(MOST_BYTES + 1)
            if (bytes.size > MOST_BYTES) throw IOException("The file is too large")
            String(bytes)
        } ?: throw IOException("The file cannot be opened")
        if (LutCatalog.parseCubeFile(text) == null) throw IOException("This is not a 3D .cube LUT")
        val name = shown.removeSuffix(".cube").removeSuffix(".CUBE").replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").trim().take(40).trimStart('.').ifEmpty { "LUT" }
        // Never in the place of another one: it may be on the screen
        val f = generateSequence(1) { it + 1 }.map { File(folder(context), if (it == 1) "$name.cube" else "$name $it.cube") }.first { !it.exists() }
        val part = File(folder(context), "$name.part")
        part.writeText(text)
        if (!part.renameTo(f)) throw IOException("The LUT could not be stored")
        return OwnLut(OWN + f.name, f.nameWithoutExtension)
    }

    fun remove(context: Context, id: String) {
        File(folder(context), File(id.removePrefix(OWN)).name).delete()
    }

    private fun java.io.InputStream.readNBytesCompat(most: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        while (out.size() < most) {
            val n = read(buffer, 0, min(buffer.size, most - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** What a pixel of a film in [curve] looks like on a normal screen. */
    fun shown(curve: VideoCurve, contrast: ViewContrast, signal: DoubleArray): DoubleArray =
        Gamut.times(curve.gamut.matrixTo(Gamut.REC709), DoubleArray(3) { curve.decode(signal[it]) }).also { for (i in 0..2) it[i] = contrast.encode(it[i]) }

    /** A .cube file with the conversion for editors. */
    fun cube(curve: VideoCurve, contrast: ViewContrast): String = buildString {
        append("# Made by Auri from the formulas published for ${curve.label}\n")
        append("TITLE \"${curve.label} to Rec.709 ${contrast.label}\"\nLUT_3D_SIZE $SIZE\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
        val m = curve.gamut.matrixTo(Gamut.REC709)
        val light = DoubleArray(SIZE) { curve.decode(it / (SIZE - 1.0)) }
        for (b in 0 until SIZE) for (g in 0 until SIZE) for (r in 0 until SIZE) {
            val x = Gamut.times(m, doubleArrayOf(light[r], light[g], light[b]))
            append(String.format(Locale.US, "%.6f %.6f %.6f\n", contrast.encode(x[0]), contrast.encode(x[1]), contrast.encode(x[2])))
        }
    }

    /** Writes the LUTs for [curve] to Download/Auri; those already there stay. */
    fun export(context: Context, curve: VideoCurve) {
        val resolver = context.contentResolver
        val place = "${Environment.DIRECTORY_DOWNLOADS}/Auri"
        for (c in ViewContrast.entries) {
            val name = "Auri ${curve.short} to Rec709 ${c.label}.cube"
            val there = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf(name, "$place%"), null
            )?.use { it.count > 0 } ?: false
            if (there) continue
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, place)
            }) ?: throw IOException("The LUT could not be saved")
            try {
                resolver.openOutputStream(uri)?.use { it.write(cube(curve, c).toByteArray()) } ?: throw IOException("The LUT could not be saved")
            } catch (e: IOException) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
    }
}
