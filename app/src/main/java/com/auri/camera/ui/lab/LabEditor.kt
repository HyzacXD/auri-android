package com.auri.camera.ui.lab

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.library.AuriAsset
import com.auri.camera.library.EditRecipe
import com.auri.camera.library.LibraryPolicy
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.ExifMetadata
import com.auri.camera.model.LeicaGlobalStyle
import com.auri.camera.model.RenderParams
import com.auri.camera.model.SavedPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class LabTab(val title: String) { LOOKS("Looks"), LIGHT("Light"), ADJUST("Adjust"), APERTURE("Aperture"), CROP("Crop") }

sealed interface LabSource {
    class Asset(val asset: AuriAsset) : LabSource

    /** A capture that is not in the library, because the library is switched off. */
    class Session(val image: Bitmap, val exif: ExifMetadata, val params: RenderParams) : LabSource
}

fun interface LabRenderer {
    suspend fun render(base: Bitmap, params: RenderParams, exif: ExifMetadata, framed: Boolean): Bitmap
}

/**
 * One open photo of the Lab (`PhotoLabView`). Edits are saved to the library half a second after the last change, and at
 * once by [flush] and [saveEverything]. Main thread only.
 */
class LabEditor(val source: LabSource, private val store: LibraryStore, private val renderer: LabRenderer) {
    private class Request(val params: RenderParams, val framed: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val asset = (source as? LabSource.Asset)?.asset
    val exif: ExifMetadata = when (source) {
        is LabSource.Asset -> source.asset.exif.metadata()
        is LabSource.Session -> source.exif
    }
    val pixelWidth = asset?.pixelWidth ?: (source as LabSource.Session).image.width
    val pixelHeight = asset?.pixelHeight ?: (source as LabSource.Session).image.height

    var params by mutableStateOf(asset?.recipe?.renderParams ?: (source as LabSource.Session).params)
        private set
    var tab by mutableStateOf(LabTab.LOOKS)
        private set
    var image by mutableStateOf<Bitmap?>(null)
        private set
    /** Ungraded, in the same crop. */
    var before by mutableStateOf<Bitmap?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    private var savedParams = params
    private var saving: Job? = null
    private var thumbOutdated = false

    /** Not in [scope], because the album picture is still made after the editor closed. */
    private val base = background.async {
        when (source) {
            is LabSource.Asset -> store.loadMaster(source.asset, PREVIEW_EDGE)
            is LabSource.Session -> source.image.let {
                val k = min(1.0, PREVIEW_EDGE.toDouble() / max(it.width, it.height))
                Bitmap.createScaledBitmap(it, max(1, (it.width * k).roundToInt()), max(1, (it.height * k).roundToInt()), true)
            }
        }
    }

    /** Holds only the newest request, so previews that nobody will see are skipped. */
    private val requests = MutableStateFlow<Request?>(null)

    init {
        request()
        scope.launch {
            val picture = base.await()
            if (picture == null) {
                failed = true
                return@launch
            }
            var beforeBody: CaptureBody? = null
            requests.filterNotNull().collect { r ->
                try {
                    if (beforeBody != r.params.body) {
                        before = renderer.render(picture, RenderParams(body = r.params.body), exif, false)
                        beforeBody = r.params.body
                    }
                    image = renderer.render(picture, r.params, exif, r.framed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "preview failed", e)
                    if (image == null) failed = true
                }
            }
        }
    }

    private fun request() {
        // The Aperture tab shows the picture without its frame, so that a tap maps straight onto the photo
        val bare = tab == LabTab.APERTURE
        requests.value = Request(if (bare) params.copy(showLunaBadge = false) else params, framed = !bare)
    }

    // MARK: - Editing

    fun edit(change: (RenderParams) -> RenderParams) {
        val new = change(params)
        if (new == params) return
        params = new
        request()
        if (asset == null) return
        saving?.cancel()
        saving = scope.launch {
            delay(500)
            flush()
        }
    }

    fun open(next: LabTab) {
        val redraw = (next == LabTab.APERTURE) != (tab == LabTab.APERTURE)
        tab = next
        if (redraw) request()
    }

    /** [x] and [y]: 0..1 in the picture shown by the Aperture tab. */
    fun setFocus(x: Double, y: Double) = edit {
        it.copy(aperture = it.aperture.copy(orientation = 0, focusX = x.coerceIn(0.0, 1.0), focusY = y.coerceIn(0.0, 1.0), enabled = true))
    }

    fun setBody(body: CaptureBody) = edit { p ->
        val moved = p.aperture.uprightFocus?.let { (x, y) ->
            LibraryPolicy.remapFocus(
                x, y, pixelWidth.toDouble(), pixelHeight.toDouble(), p.body.aspectRatio.toDouble(), body.aspectRatio.toDouble()
            )
        }
        if (body == p.body) p else p.copy(body = body, aperture = p.aperture.copy(orientation = 0, focusX = moved?.first, focusY = moved?.second))
    }

    fun resetToAsShot() {
        asset?.let { a -> edit { a.initialRecipe.renderParams } }
    }

    fun resetToUngraded() = edit { p ->
        // Facts about the shot and label texts are not edits
        RenderParams(
            sceneTier = p.sceneTier, exposureSec = p.exposureSec, zoomRatio = p.zoomRatio, lensAperture = p.lensAperture, body = p.body,
            lunaBadgeText = p.lunaBadgeText, customDeviceName = p.customDeviceName, customSubtitle = p.customSubtitle, masterLensName = p.masterLensName
        )
    }

    /** `false` for an empty name. */
    fun saveRecipe(catalog: LutCatalog, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        catalog.saveUserPreset(recipePreset(params, catalog.byKey(params.filterKey).savedPreset, UUID.randomUUID().toString().take(8), clean))
        return true
    }

    // MARK: - Saving

    fun flush() {
        saving?.cancel()
        saving = null
        if (asset == null || savedParams == params) return
        savedParams = params
        thumbOutdated = true
        store.updateRecipe(asset.id, EditRecipe.of(params))
    }

    /** Also brings the album picture up to date. For leaving the editor or the app. */
    fun saveEverything() {
        flush()
        if (asset == null || !thumbOutdated) return
        thumbOutdated = false
        val final = params
        background.launch {
            try {
                val picture = base.await() ?: return@launch
                store.updateRecipe(asset.id, EditRecipe.of(final), renderer.render(picture, final, exif, true))
            } catch (e: Exception) {
                Log.e(TAG, "album picture failed", e)
            }
        }
    }

    fun close() {
        saveEverything()
        scope.cancel()
    }

    companion object {
        private const val TAG = "AuriLab"
        private const val PREVIEW_EDGE = 1080
        private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Presets do not nest: a recipe on top of a recipe stores the filter underneath. */
        internal fun recipePreset(p: RenderParams, base: SavedPreset?, id: String, name: String) = SavedPreset(
            id = id, name = name, baseFilterKey = base?.baseFilterKey ?: p.filterKey, filterStrength = p.filterStrength * (base?.filterStrength ?: 1.0),
            leicaStyle = if (p.leicaStyle == LeicaGlobalStyle.OFF) base?.leicaStyle ?: 0 else p.leicaStyle.rawValue,
            palette = if (p.palette.isNeutral) base?.palette ?: p.palette else p.palette,
            adjust = if (p.adjust.isZero) base?.adjust ?: p.adjust else p.adjust
        )
    }
}
