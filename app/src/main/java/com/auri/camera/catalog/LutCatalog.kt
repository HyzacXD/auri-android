package com.auri.camera.catalog

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.auri.camera.engine.CubePayload
import com.auri.camera.model.FilterEntry
import com.auri.camera.model.SavedPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Grouped section of filters returned by [LutCatalog.sections] and [LutCatalog.groupedSections].
 */
data class FilterSection(
    val id: String,
    val title: String,
    val subtitle: String,
    val isFavorites: Boolean,
    val items: List<FilterEntry>
)

/**
 * Curated top-level filter collections (ported verbatim from `LutCatalog.swift`).
 */
enum class FilterCollection(
    val rawValue: String,
    val iconName: String,
    val tagline: String,
    val rawCategories: List<String>
) {
    LEICA_SIGNATURE(
        rawValue = "Leica Signature",
        iconName = "camera.aperture",
        tagline = "M9, M3 & iconic Leica",
        rawCategories = listOf("Leica Neural", "Leica")
    ),
    FILM_AND_CAMERAS(
        rawValue = "Film & Cameras",
        iconName = "film",
        tagline = "Film stocks & camera looks",
        rawCategories = listOf("Camera Looks", "XPan & Film", "Film")
    ),
    CINEMA_PORTRAIT(
        rawValue = "Cinema & Portrait",
        iconName = "sparkles.rectangle.stack",
        tagline = "Cinema, portrait & light",
        rawCategories = listOf("Cinematic", "Portrait", "Lighting")
    ),
    SCENES_EVERYDAY(
        rawValue = "Scenes & Everyday",
        iconName = "sun.haze",
        tagline = "Scenes & everyday tones",
        rawCategories = listOf("AI Scenes", "Standard")
    ),
    LOG_PRO(
        rawValue = "Log & Pro",
        iconName = "waveform.path.ecg",
        tagline = "Log & tonal presets",
        rawCategories = listOf("Log / Pro")
    ),
    CUSTOM_RECIPES(
        rawValue = "Custom & Recipes",
        iconName = "cube.transparent",
        tagline = "Custom LUTs & recipes",
        rawCategories = listOf("Custom")
    );

    val id: String get() = rawValue

    companion object {
        fun fromRawValue(raw: String?): FilterCollection? = entries.find { it.rawValue == raw }
    }
}

/**
 * Raised when importing a `.cube` 3D LUT fails validation or I/O.
 */
class CubeImportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Port of `LutCatalog` (`LutCatalog.swift`): loads `assets/luts/catalog.json`, bundled 198x198
 * 33^3 PNG LUT strips, user-imported `.cube` LUTs (via Android Storage Access Framework, stored
 * in app files), saved recipes (`saved_presets.json`), and persisted favorites.
 *
 * Uses [com.auri.camera.engine.CubePayload] directly without duplicating it.
 */
class LutCatalog internal constructor(
    private val catalogJsonLoader: () -> String?,
    private val bundledCubeLoader: (fileName: String) -> CubePayload?,
    private val storageRootDir: File,
    private val prefs: SharedPreferences?
) {
    private val lock = Any()
    private var entries: List<FilterEntry> = emptyList()
    private val cubeCache = HashMap<String, CubePayload>()
    private val cacheOrder = ArrayList<String>()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _favoriteKeys = MutableStateFlow<Set<String>>(emptySet())
    val favoriteKeys: StateFlow<Set<String>> = _favoriteKeys.asStateFlow()

    init {
        val savedFavs = prefs?.getStringSet(FAV_PREFS_KEY, null)?.toSet() ?: emptySet()
        _favoriteKeys.value = savedFavs
        reloadAll()
    }

    fun isFavorite(key: String): Boolean = _favoriteKeys.value.contains(key)

    fun toggleFavorite(key: String) {
        synchronized(lock) {
            val updated = _favoriteKeys.value.toMutableSet()
            if (!updated.remove(key)) updated.add(key)
            _favoriteKeys.value = updated.toSet()
            prefs?.edit()?.putStringSet(FAV_PREFS_KEY, HashSet(updated))?.apply()
            _version.value = _version.value + 1
        }
    }

    fun favoriteEntries(): List<FilterEntry> {
        val favs = _favoriteKeys.value
        return all().filter { favs.contains(it.key) }
    }

    fun entries(collection: FilterCollection): List<FilterEntry> {
        val allowed = collection.rawCategories.toSet()
        return all().filter { allowed.contains(it.cat) }
    }

    fun sections(collection: FilterCollection): List<FilterSection> {
        val list = all()
        val out = ArrayList<FilterSection>()
        for (rawCat in collection.rawCategories) {
            val items = list.filter { it.cat == rawCat }
            if (items.isNotEmpty()) {
                out.add(
                    FilterSection(
                        id = "col_${collection.rawValue}_$rawCat",
                        title = sectionHeaderTitle(rawCat),
                        subtitle = "${items.size} looks",
                        isFavorites = false,
                        items = items
                    )
                )
            }
        }
        return out
    }

    /**
     * Resolves the always-accessible Top 5 favorite entries (excluding `"original"`).
     */
    fun top5Entries(pinnedKeys: List<String>): List<FilterEntry> {
        val resolved = ArrayList<FilterEntry>(5)
        val seen = HashSet<String>().apply { add("original") }
        for (key in pinnedKeys) {
            if (!seen.add(key)) continue
            val e = byKey(key)
            if (e.key == key) {
                resolved.add(e)
            }
            if (resolved.size >= 5) break
        }
        return resolved
    }

    /**
     * Returns organized sections with Favorites pinned at top, supporting the 6 curated
     * collections and legacy category names.
     */
    fun groupedSections(
        category: String,
        searchQuery: String,
        lutOnly: Boolean = false
    ): List<FilterSection> {
        val q = searchQuery.trim().lowercase(Locale.US)
        val favsSet = _favoriteKeys.value
        val baseList: List<FilterEntry> = when {
            q.isNotEmpty() -> search(q)
            lutOnly -> byCategory("Custom")
            category == FAVORITES_CATEGORY -> {
                val favs = favoriteEntries()
                return if (favs.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        FilterSection(
                            id = "fav_only",
                            title = "★ FAVORITES",
                            subtitle = "${favs.size} starred looks",
                            isFavorites = true,
                            items = favs
                        )
                    )
                }
            }
            FilterCollection.fromRawValue(category) != null -> {
                return sections(FilterCollection.fromRawValue(category)!!)
            }
            category != "All" -> {
                val catItems = byCategory(category)
                val favs = catItems.filter { favsSet.contains(it.key) }
                val rest = catItems.filter { !favsSet.contains(it.key) }
                val out = ArrayList<FilterSection>(2)
                if (favs.isNotEmpty()) {
                    out.add(
                        FilterSection(
                            id = "fav_$category",
                            title = "★ FAVORITES IN ${category.uppercase(Locale.US)}",
                            subtitle = "${favs.size} pinned",
                            isFavorites = true,
                            items = favs
                        )
                    )
                }
                if (rest.isNotEmpty()) {
                    out.add(
                        FilterSection(
                            id = "sec_$category",
                            title = sectionHeaderTitle(category),
                            subtitle = "${rest.size} looks",
                            isFavorites = false,
                            items = rest
                        )
                    )
                }
                return out
            }
            else -> all()
        }

        val sections = ArrayList<FilterSection>()
        val favItems = baseList.filter { favsSet.contains(it.key) }
        if (favItems.isNotEmpty()) {
            sections.add(
                FilterSection(
                    id = "sec_favorites",
                    title = "★ FAVORITES",
                    subtitle = "${favItems.size} pinned to top",
                    isFavorites = true,
                    items = favItems
                )
            )
        }

        for (cat in ORDERED_CATEGORIES) {
            val items = baseList.filter { it.cat == cat }
            if (items.isNotEmpty()) {
                sections.add(
                    FilterSection(
                        id = "sec_$cat",
                        title = sectionHeaderTitle(cat),
                        subtitle = "${items.size} looks",
                        isFavorites = false,
                        items = items
                    )
                )
            }
        }
        return sections
    }

    fun reloadAll() {
        val loaded = ArrayList<FilterEntry>()
        val rawJson = catalogJsonLoader()
        val decoded: List<FilterEntry>? = if (rawJson != null) {
            try {
                json.decodeFromString<List<FilterEntry>>(rawJson)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        if (!decoded.isNullOrEmpty()) {
            loaded.addAll(decoded)
        } else {
            loaded.add(
                FilterEntry(
                    cat = "Leica",
                    name = "Original",
                    key = "original",
                    preset = "original"
                )
            )
        }

        // Load user-imported .cube LUTs from app files
        val customDir = customLutDirectory()
        val cubeFiles = customDir.listFiles()?.filter {
            it.isFile && it.extension.equals("cube", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        for (file in cubeFiles) {
            val base = file.nameWithoutExtension
            val display = base.substringAfterLast("__", base)
            loaded.add(
                FilterEntry(
                    cat = "Custom",
                    name = display,
                    key = "custom_${file.name}",
                    customPath = file.absolutePath
                )
            )
        }

        // Load user-saved filter recipes
        for (preset in loadSavedPresets()) {
            loaded.add(
                FilterEntry(
                    cat = "Custom",
                    name = preset.name,
                    key = "preset_${preset.id}",
                    savedPreset = preset
                )
            )
        }

        synchronized(lock) {
            entries = loaded
            _version.value = _version.value + 1
        }
    }

    private fun customLutDirectory(): File {
        val dir = File(storageRootDir, "custom_luts")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun presetsFile(): File {
        if (!storageRootDir.exists()) {
            storageRootDir.mkdirs()
        }
        return File(storageRootDir, "saved_presets.json")
    }

    fun loadSavedPresets(): List<SavedPreset> {
        val file = presetsFile()
        if (!file.isFile) return emptyList()
        return try {
            json.decodeFromString<List<SavedPreset>>(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveUserPreset(preset: SavedPreset) {
        val list = loadSavedPresets().filterNot { it.id == preset.id } + preset
        writeFileAtomically(presetsFile(), json.encodeToString(list))
        reloadAll()
    }

    fun deleteCustomEntry(entry: FilterEntry) {
        val customPath = entry.customPath
        val preset = entry.savedPreset
        if (customPath != null) {
            try {
                File(customPath).delete()
            } catch (_: Throwable) {
            }
            synchronized(lock) {
                cubeCache.remove(entry.key)
                cacheOrder.remove(entry.key)
            }
        } else if (preset != null) {
            val list = loadSavedPresets().filterNot { it.id == preset.id }
            writeFileAtomically(presetsFile(), json.encodeToString(list))
        }
        reloadAll()
    }

    fun all(): List<FilterEntry> = synchronized(lock) { entries }

    fun byCategory(cat: String): List<FilterEntry> {
        if (cat == "All") return all()
        return all().filter { it.cat == cat }
    }

    fun search(query: String): List<FilterEntry> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return all()
        return all().filter {
            it.name.lowercase(Locale.US).contains(q) ||
                it.cat.lowercase(Locale.US).contains(q) ||
                it.key.lowercase(Locale.US).contains(q)
        }
    }

    fun byKey(key: String): FilterEntry {
        val migrated = when (key) {
            "luna_cinema" -> "leica_m9_neural"
            "luna_vibrant" -> "leica_m9_vibrant"
            "luna_real" -> "leica_m3_monopan"
            else -> key
        }
        val list = all()
        return list.firstOrNull { it.key == migrated } ?: list[0]
    }

    fun customLutEntries(): List<FilterEntry> = all().filter { it.customPath != null }

    /**
     * Loads and caches a bundled 198x198 (33^3) LUT PNG directly by filename (e.g. `"cv_bixi_common.png"`).
     */
    fun loadBundledCube(fileName: String): CubePayload? {
        val cleanName = fileName.substringAfterLast('/')
        val cacheKey = "__bundled_$cleanName"
        synchronized(lock) {
            cubeCache[cacheKey]?.let { return it }
        }
        val normalized = if (cleanName.contains('.')) cleanName else "$cleanName.png"
        val payload = bundledCubeLoader(normalized) ?: return null
        synchronized(lock) {
            cubeCache[cacheKey] = payload
        }
        return payload
    }

    /**
     * Loads and caches the 3D LUT for [entry] (bundled PNG strip or user-imported `.cube` file),
     * maintaining an LRU cache of [MAX_CACHED_CUBES] entries.
     */
    fun loadCube(entry: FilterEntry): CubePayload? {
        if (entry.lut == null && entry.customPath == null) return null
        synchronized(lock) {
            cubeCache[entry.key]?.let { return it }
        }

        val payload: CubePayload? = when {
            entry.lut != null -> {
                val fileName = entry.lut.substringAfterLast('/')
                bundledCubeLoader(fileName)
            }
            entry.customPath != null -> {
                val file = File(entry.customPath)
                if (file.isFile) {
                    try {
                        parseCubeFile(file.readText(Charsets.UTF_8))
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
            }
            else -> null
        }

        if (payload != null) {
            synchronized(lock) {
                cubeCache[entry.key] = payload
                cacheOrder.remove(entry.key)
                cacheOrder.add(entry.key)
                while (cacheOrder.size > MAX_CACHED_CUBES) {
                    val evict = cacheOrder.removeAt(0)
                    cubeCache.remove(evict)
                }
            }
        }
        return payload
    }

    /**
     * Imports a `.cube` 3D LUT selected through the Android Storage Access Framework
     * (`ACTION_OPEN_DOCUMENT` URI), validates/parses it with the exact iOS limits and downsampling,
     * and persists it atomically inside app files (`<filesDir>/custom_luts/`).
     */
    @Throws(CubeImportException::class)
    fun importCube(context: Context, uri: Uri): FilterEntry {
        val resolver = context.contentResolver
        val rawName = resolveDocumentDisplayName(context, uri)
            ?.substringBeforeLast('.')
            ?.trim()
            .orEmpty()

        val text = try {
            resolver.openInputStream(uri)?.use { stream ->
                readTextBounded(stream, MAX_CUBE_FILE_BYTES)
            } ?: throw CubeImportException("Unable to open .cube document")
        } catch (e: CubeImportException) {
            throw e
        } catch (e: Throwable) {
            throw CubeImportException("Failed to read .cube document", e)
        }

        return importCube(sourceName = rawName, text = text)
    }

    /**
     * Imports a `.cube` 3D LUT from a local [File] into app files (`custom_luts/`).
     */
    @Throws(CubeImportException::class)
    fun importCube(file: File): FilterEntry {
        if (!file.isFile) {
            throw CubeImportException("Invalid .cube 3D LUT file")
        }
        if (file.length() > MAX_CUBE_FILE_BYTES) {
            throw CubeImportException("Invalid .cube 3D LUT file")
        }
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Throwable) {
            throw CubeImportException("Failed to read .cube file", e)
        }
        return importCube(sourceName = file.nameWithoutExtension, text = text)
    }

    /**
     * Validates, parses, and persists `.cube` text under app files (`custom_luts/<prefix>__<safe>.cube`).
     */
    @Throws(CubeImportException::class)
    fun importCube(sourceName: String, text: String): FilterEntry {
        val cube = parseCubeFile(text)
            ?: throw CubeImportException("Invalid .cube 3D LUT file")

        val rawName = sourceName.trim()
        val displayName = if (rawName.isEmpty()) "Custom LUT" else rawName
        val safe = SAFE_NAME_REGEX.replace(displayName, "_")
        val prefix = UUID.randomUUID().toString().substring(0, 8)
        val dst = File(customLutDirectory(), "${prefix}__${safe}.cube")
        try {
            writeFileAtomically(dst, text)
        } catch (e: IOException) {
            throw CubeImportException("Failed to store .cube file", e)
        }

        val entry = FilterEntry(
            cat = "Custom",
            name = displayName,
            key = "custom_${dst.name}",
            customPath = dst.absolutePath
        )
        synchronized(lock) {
            cubeCache[entry.key] = cube
            cacheOrder.remove(entry.key)
            cacheOrder.add(entry.key)
            while (cacheOrder.size > MAX_CACHED_CUBES) {
                val evict = cacheOrder.removeAt(0)
                cubeCache.remove(evict)
            }
        }
        reloadAll()
        return entry
    }

    private fun resolveDocumentDisplayName(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun writeFileAtomically(target: File, content: String) {
        target.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun readTextBounded(stream: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw CubeImportException("Invalid .cube 3D LUT file")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val FAVORITES_CATEGORY = "★ Favorites"
        const val MAX_CACHED_CUBES = 28
        const val MIN_CUBE_SIZE = 2
        const val MAX_CUBE_SIZE = 65
        const val DIRECT_MAX_CUBE_SIZE = 64
        const val DOWNSAMPLED_CUBE_SIZE = 33
        const val MAX_CUBE_FILE_BYTES = 32 * 1024 * 1024

        private const val FAV_PREFS_KEY = "favorite_filter_keys_v1"
        private const val PREFS_NAME = "auri_lut_catalog"
        private val SAFE_NAME_REGEX = Regex("[^a-zA-Z0-9._ -]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val json = Json { ignoreUnknownKeys = true }

        val categories: List<String> = listOf(
            "All",
            FAVORITES_CATEGORY,
            FilterCollection.LEICA_SIGNATURE.rawValue,
            FilterCollection.FILM_AND_CAMERAS.rawValue,
            FilterCollection.CINEMA_PORTRAIT.rawValue,
            FilterCollection.SCENES_EVERYDAY.rawValue,
            FilterCollection.LOG_PRO.rawValue,
            FilterCollection.CUSTOM_RECIPES.rawValue
        )

        private val ORDERED_CATEGORIES: List<String> = listOf(
            "Leica Neural",
            "Leica",
            "Camera Looks",
            "XPan & Film",
            "Film",
            "Cinematic",
            "Portrait",
            "Standard",
            "Lighting",
            "AI Scenes",
            "Log / Pro",
            "Custom"
        )

        private val instanceLock = Any()

        @Volatile
        private var instance: LutCatalog? = null

        val isInitialized: Boolean get() = instance != null

        fun init(context: Context) {
            if (instance != null) return
            synchronized(instanceLock) {
                if (instance == null) {
                    val appCtx = context.applicationContext
                    instance = LutCatalog(
                        catalogJsonLoader = {
                            try {
                                appCtx.assets.open("luts/catalog.json").bufferedReader().use { it.readText() }
                            } catch (_: IOException) {
                                null
                            }
                        },
                        bundledCubeLoader = { fileName ->
                            loadBundledStripFromAssets(appCtx, fileName)
                        },
                        storageRootDir = appCtx.filesDir,
                        prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    )
                }
            }
        }

        fun getInstance(context: Context): LutCatalog {
            init(context)
            return shared
        }

        val shared: LutCatalog
            get() = instance
                ?: error("LutCatalog.init(context) must be called before accessing LutCatalog.shared")

        internal fun resetForTest() {
            synchronized(instanceLock) {
                instance = null
            }
        }

        fun sectionHeaderTitle(cat: String): String = when (cat) {
            "Leica Neural" -> "LEICA NEURAL"
            "Leica" -> "LEICA SIGNATURE"
            "Camera Looks" -> "CAMERA LOOKS"
            "XPan & Film" -> "XPAN & FILM"
            "Film" -> "FILM STOCKS"
            "Cinematic" -> "CINEMATIC"
            "Portrait" -> "PORTRAIT"
            "Standard" -> "EVERYDAY"
            "Lighting" -> "LIGHTING"
            "AI Scenes" -> "SCENES"
            "Log / Pro" -> "LOG & PRO"
            "Custom" -> "CUSTOM"
            else -> cat.uppercase(Locale.US)
        }

        private fun loadBundledStripFromAssets(context: Context, fileName: String): CubePayload? {
            return try {
                val opts = BitmapFactory.Options().apply {
                    inScaled = false
                    inPremultiplied = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = context.assets.open("luts/$fileName").use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                } ?: return null
                try {
                    stripImageToCube(bmp, size = 33, cols = 6)
                } finally {
                    bmp.recycle()
                }
            } catch (_: IOException) {
                null
            }
        }

        /**
         * Converts a 198x198 (6x6 grid of 33x33 slices) PNG strip [Bitmap] into B-major RGBA
         * float32 [CubePayload] matching `LutCatalog.stripImageToCube` in iOS.
         */
        fun stripImageToCube(bitmap: Bitmap, size: Int = 33, cols: Int = 6): CubePayload? {
            if (size < 2 || cols < 1) return null
            val w = bitmap.width
            val h = bitmap.height
            val rowsNeeded = (size + cols - 1) / cols
            if (w < cols * size || h < rowsNeeded * size) return null

            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val floats = FloatArray(size * size * size * 4)
            val inv = 1.0f / 255.0f
            var dst = 0
            for (b in 0 until size) {
                val ox = (b % cols) * size
                val oy = (b / cols) * size
                for (g in 0 until size) {
                    val rowOff = (oy + g) * w + ox
                    for (r in 0 until size) {
                        val argb = pixels[rowOff + r]
                        floats[dst] = ((argb ushr 16) and 0xFF) * inv
                        floats[dst + 1] = ((argb ushr 8) and 0xFF) * inv
                        floats[dst + 2] = (argb and 0xFF) * inv
                        floats[dst + 3] = 1.0f
                        dst += 4
                    }
                }
            }
            return CubePayload(size, floats)
        }

        /**
         * Pure-JVM variant of [stripImageToCube] operating on tightly packed RGBA8 bytes
         * (`width * height * 4` bytes, row 0 = top).
         */
        fun stripRgbaToCube(
            rgba: ByteArray,
            width: Int,
            height: Int,
            size: Int = 33,
            cols: Int = 6
        ): CubePayload? {
            if (size < 2 || cols < 1) return null
            val rowsNeeded = (size + cols - 1) / cols
            if (width < cols * size || height < rowsNeeded * size) return null
            val bytesPerRow = width * 4
            if (rgba.size < height * bytesPerRow) return null

            val floats = FloatArray(size * size * size * 4)
            val inv = 1.0f / 255.0f
            var dst = 0
            for (b in 0 until size) {
                val ox = (b % cols) * size
                val oy = (b / cols) * size
                for (g in 0 until size) {
                    val rowOff = (oy + g) * bytesPerRow + ox * 4
                    for (r in 0 until size) {
                        val p = rowOff + r * 4
                        floats[dst] = (rgba[p].toInt() and 0xFF) * inv
                        floats[dst + 1] = (rgba[p + 1].toInt() and 0xFF) * inv
                        floats[dst + 2] = (rgba[p + 2].toInt() and 0xFF) * inv
                        floats[dst + 3] = 1.0f
                        dst += 4
                    }
                }
            }
            return CubePayload(size, floats)
        }

        /**
         * Parses standard Adobe/Resolve `.cube` 3D LUT files with exact iOS limits (`size in 2..65`,
         * downsampling `> 64` cubes to `33` via nearest rounded grid index).
         */
        fun parseCubeFile(text: String): CubePayload? {
            var size = 0
            var values = FloatArray(0)
            var count = 0

            fun ensureCapacity(minCap: Int) {
                if (values.size >= minCap) return
                var newCap = max(minCap, values.size * 2)
                if (newCap < 64) newCap = 64
                values = values.copyOf(newCap)
            }

            var lineStart = 0
            val len = text.length
            while (lineStart <= len) {
                var lineEnd = lineStart
                while (lineEnd < len && text[lineEnd] != '\n' && text[lineEnd] != '\r') {
                    lineEnd++
                }
                val rawLine = text.substring(lineStart, lineEnd)
                lineStart = if (lineEnd < len && text[lineEnd] == '\r' && lineEnd + 1 < len && text[lineEnd + 1] == '\n') {
                    lineEnd + 2
                } else {
                    lineEnd + 1
                }

                val commentIdx = rawLine.indexOf('#')
                val trimmed = (if (commentIdx >= 0) rawLine.substring(0, commentIdx) else rawLine).trim()
                if (trimmed.isEmpty()) continue

                if (trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                    val parts = trimmed.split(WHITESPACE_REGEX)
                    if (parts.size >= 2) {
                        val n = parts[1].toIntOrNull()
                        if (n != null && n in MIN_CUBE_SIZE..MAX_CUBE_SIZE) {
                            size = n
                            val expected = n * n * n * 4
                            if (values.size < expected) {
                                values = values.copyOf(expected)
                            }
                        }
                    }
                } else {
                    val first = trimmed[0]
                    if (first in '0'..'9' || first == '-' || first == '.') {
                        val parts = trimmed.split(WHITESPACE_REGEX)
                        if (parts.size >= 3) {
                            val r = parts[0].toFloatOrNull()
                            val g = parts[1].toFloatOrNull()
                            val b = parts[2].toFloatOrNull()
                            if (r != null && g != null && b != null && r.isFinite() && g.isFinite() && b.isFinite()) {
                                ensureCapacity(count + 4)
                                values[count] = max(0.0f, min(1.0f, r))
                                values[count + 1] = max(0.0f, min(1.0f, g))
                                values[count + 2] = max(0.0f, min(1.0f, b))
                                values[count + 3] = 1.0f
                                count += 4
                            }
                        }
                    }
                }
            }

            val expectedFloats = size * size * size * 4
            if (size < MIN_CUBE_SIZE || count < expectedFloats) return null

            if (size <= DIRECT_MAX_CUBE_SIZE) {
                val exact = if (values.size == expectedFloats) values else values.copyOf(expectedFloats)
                return CubePayload(size, exact)
            }

            // Downsample >64 (i.e. 65^3) to 33^3 matching LutCatalog.swift exactly
            val outN = DOWNSAMPLED_CUBE_SIZE
            val out = FloatArray(outN * outN * outN * 4)
            val scale = (size - 1).toFloat() / (outN - 1).toFloat()
            var dst = 0
            for (b in 0 until outN) {
                val bi = (b.toFloat() * scale).roundToInt()
                for (g in 0 until outN) {
                    val gi = (g.toFloat() * scale).roundToInt()
                    for (r in 0 until outN) {
                        val ri = (r.toFloat() * scale).roundToInt()
                        val src = ((bi * size + gi) * size + ri) * 4
                        out[dst] = values[src]
                        out[dst + 1] = values[src + 1]
                        out[dst + 2] = values[src + 2]
                        out[dst + 3] = 1.0f
                        dst += 4
                    }
                }
            }
            return CubePayload(outN, out)
        }
    }
}
