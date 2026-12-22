package com.auri.camera.ml

import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves a logical model name (e.g. `"m9_distill_lowres"`) or asset path to raw ONNX bytes.
 */
interface ModelResolver {
    fun isAvailable(modelName: String): Boolean
    fun loadBytes(modelName: String): ByteArray?

    /** On-disk copy of a model whose weights live in a second file next to it, or `null` when [loadBytes] applies. */
    fun modelFile(modelName: String): File? = null
}

/**
 * [ModelResolver] backed by Android [AssetManager] plus optional logical-name aliases and
 * in-memory model byte overrides (for tests and dynamically registered models).
 */
class AssetModelResolver(
    private val assets: AssetManager?,
    initialAliases: Map<String, String> = emptyMap(),
    private val storage: File? = null
) : ModelResolver {

    private val aliases = ConcurrentHashMap<String, String>(initialAliases)
    private val inMemoryModels = ConcurrentHashMap<String, ByteArray>()

    fun registerAsset(modelName: String, assetPath: String) {
        aliases[modelName] = assetPath
    }

    /** Models whose weights are a separate `<asset>_data` file; ONNX Runtime can only open those from a real folder. */
    private val split = ConcurrentHashMap.newKeySet<String>()

    fun registerSplitAsset(modelName: String, assetPath: String) {
        aliases[modelName] = assetPath
        split.add(modelName)
    }

    override fun modelFile(modelName: String): File? {
        if (modelName !in split || inMemoryModels.containsKey(modelName)) return null
        val am = assets ?: return null
        val root = storage ?: return null
        val path = resolveAssetPath(modelName)
        return try {
            synchronized(split) {
                val dir = File(root, path.substringBeforeLast('/', "").replace('/', '_'))
                dir.mkdirs()
                copyOnce(am, path + "_data", File(dir, path.substringAfterLast('/') + "_data"))
                // The small graph is written again every time: an update may change it without changing its length
                File(dir, path.substringAfterLast('/')).also { graph -> am.open(path).use { graph.writeBytes(it.readBytes()) } }
            }
        } catch (_: IOException) {
            null
        }
    }

    /** Copies an uncompressed asset, unless the copy already has its size. A half-written copy never gets the real name. */
    private fun copyOnce(am: AssetManager, asset: String, target: File): File {
        am.openFd(asset).use { fd ->
            if (target.length() == fd.length) return target
            val part = File(target.path + ".part")
            fd.createInputStream().use { from -> part.outputStream().use { from.copyTo(it, 1 shl 20) } }
            if (part.length() != fd.length || !part.renameTo(target)) {
                part.delete()
                throw IOException("could not copy $asset")
            }
        }
        return target
    }

    fun registerBytes(modelName: String, bytes: ByteArray) {
        inMemoryModels[modelName] = bytes
    }

    fun resolveAssetPath(modelName: String): String = aliases[modelName] ?: modelName

    override fun isAvailable(modelName: String): Boolean {
        if (inMemoryModels.containsKey(modelName)) return true
        val am = assets ?: return false
        val path = resolveAssetPath(modelName)
        return try {
            am.open(path).use { true }
        } catch (_: IOException) {
            false
        }
    }

    override fun loadBytes(modelName: String): ByteArray? {
        inMemoryModels[modelName]?.let { return it }
        val am = assets ?: return null
        val path = resolveAssetPath(modelName)
        return try {
            am.open(path).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }
}

/**
 * Pure-JVM [ModelResolver] backed solely by an in-memory map (usable in unit tests without Android).
 */
class MemoryModelResolver(
    initialModels: Map<String, ByteArray> = emptyMap()
) : ModelResolver {

    private val models = ConcurrentHashMap<String, ByteArray>(initialModels)

    fun register(modelName: String, bytes: ByteArray) {
        models[modelName] = bytes
    }

    override fun isAvailable(modelName: String): Boolean = models.containsKey(modelName)

    override fun loadBytes(modelName: String): ByteArray? = models[modelName]
}
