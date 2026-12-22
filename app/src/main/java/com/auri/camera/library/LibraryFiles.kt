package com.auri.camera.library

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The library on disk. Not thread-safe; the store calls it from one thread.
 *
 *     library_index.json
 *     assets/<UUID>/master.jpg, master.dng?, thumb.jpg, sidecar.json
 *
 * The sidecar is written last, so a folder without one is an interrupted save. The index only saves reading every
 * sidecar and can be rebuilt from them.
 */
internal class LibraryFiles(private val root: File) {
    private val index = File(root, "library_index.json")
    private val assets = File(root, "assets")

    fun folder(id: String) = File(assets, id)
    fun master(a: AuriAsset) = File(folder(a.id), a.masterFileName)
    fun thumb(a: AuriAsset) = File(folder(a.id), a.thumbFileName)
    fun dng(a: AuriAsset): File? = a.rawDngFileName?.let { File(folder(a.id), it) }

    /** All photos, newest first; removes the remains of interrupted saves and repairs the index. */
    fun load(): List<AuriAsset> {
        assets.mkdirs()
        val indexed = readIndex()
        val byId = indexed.associateBy { it.id }
        val found = assets.listFiles().orEmpty().mapNotNull { dir ->
            if (!dir.isDirectory || !isId(dir.name)) return@mapNotNull null
            val sidecar = File(dir, SIDECAR)
            byId[dir.name] ?: if (sidecar.exists()) {
                // An unreadable sidecar may be from a newer version: leave its photo alone
                read { LibraryJson.decodeFromString(AuriAsset.serializer(), sidecar.readText()) }?.takeIf { it.id == dir.name }
            } else {
                dir.deleteRecursively()
                null
            }
        }.sortedByDescending { it.createdAt }
        if (found != indexed) writeIndex(found)
        return found
    }

    private fun isId(name: String) = read { UUID.fromString(name).toString().equals(name, ignoreCase = true) } == true

    /** Damaged entries are skipped; their sidecars still hold them. */
    private fun readIndex(): List<AuriAsset> {
        val entries = read { LibraryJson.parseToJsonElement(index.readText()) as JsonArray } ?: return emptyList()
        return entries.mapNotNull { read { LibraryJson.decodeFromJsonElement(AuriAsset.serializer(), it) } }
    }

    private inline fun <T> read(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {  // includes SerializationException
        null
    } catch (_: ClassCastException) {
        null
    }

    @Throws(IOException::class)
    fun writeIndex(items: List<AuriAsset>) =
        write(index) { it.writeText(LibraryJson.encodeToString(ListSerializer(AuriAsset.serializer()), items)) }

    @Throws(IOException::class)
    fun writeSidecar(a: AuriAsset) =
        write(File(folder(a.id), SIDECAR)) { it.writeText(LibraryJson.encodeToString(AuriAsset.serializer(), a)) }

    fun remove(id: String) {
        if (isId(id)) folder(id).deleteRecursively()
    }

    /** Everything, including files the index does not know about. */
    fun clear() {
        assets.deleteRecursively()
        assets.mkdirs()
    }

    companion object {
        private const val SIDECAR = "sidecar.json"

        /** Replaces [target] as a whole or not at all. */
        @Throws(IOException::class)
        fun write(target: File, content: (File) -> Unit) {
            val part = File(target.path + ".part")
            try {
                content(part)
                if (!part.renameTo(target)) throw IOException("could not write ${target.name}")
            } finally {
                part.delete()
            }
        }
    }
}
