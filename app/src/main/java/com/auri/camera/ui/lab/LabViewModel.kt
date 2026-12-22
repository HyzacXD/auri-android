package com.auri.camera.ui.lab

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.gpu.GpuContext
import com.auri.camera.library.AuriAsset
import com.auri.camera.library.LabExporter
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.AppSettings
import com.auri.camera.model.RenderParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** What the Lab shows; survives a change of the window. At most one photo is open. */
class LabViewModel(private val app: Application) : AndroidViewModel(app) {
    sealed interface Route {
        /** Waiting for a photo that is still being written. */
        data object Finishing : Route
        data object Library : Route
        class Photo(val editor: LabEditor) : Route
    }

    val store = LibraryStore.getInstance(app, AppSettings.shared)
    val catalog = LutCatalog.getInstance(app)
    private val exporter by lazy { LabExporter(app) }

    var route by mutableStateOf<Route>(Route.Finishing)
        private set
    /** Text of a running import or export. */
    var busy by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    private var opened = false

    /** Opens the newest photo, waiting for one that is still being saved, so that the thumbnail never leads to an older shot. */
    fun open(session: LabSource.Session?) {
        if (opened) return
        opened = true
        if (session != null) return show(session)
        viewModelScope.launch {
            combine(store.isLoaded, store.pendingSaves) { loaded, saves -> loaded && saves == 0 }.first { it }
            if (route is Route.Finishing && opened) store.assets.value.firstOrNull()?.let { show(LabSource.Asset(it)) } ?: showLibrary()
        }
    }

    fun openAsset(id: String) {
        store.asset(id)?.let { show(LabSource.Asset(it)) }
    }

    private fun show(source: LabSource) = go(Route.Photo(LabEditor(source, store) { base, params, exif, framed ->
        val pipeline = ImagePipeline.getInstance(app)
        GpuContext.stills.submit { pipeline.renderFull(this, base, params, exif, applyCrop = true, applyFrame = framed) }
    }))

    fun showLibrary() = go(Route.Library)

    private fun go(next: Route) {
        (route as? Route.Photo)?.editor?.close()
        route = next
    }

    /** Back to the camera. */
    fun close() {
        go(Route.Finishing)
        opened = false
        message = null
    }

    override fun onCleared() = close()

    fun import(uri: Uri) = work("Importing…", "Import failed") {
        val data = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("The picture could not be read.")
        }
        openAsset(store.import(data).id)
        null
    }

    fun export(editor: LabEditor, fromDng: Boolean = false) {
        editor.flush()
        val params = editor.params
        work("Saving…", "Export failed") {
            when (val s = editor.source) {
                is LabSource.Asset -> exporter.export(s.asset, params, fromDng)
                is LabSource.Session -> exporter.export(s.image, params, s.exif)
            }
            "Saved a full-resolution copy to your gallery."
        }
    }

    fun exportDng(a: AuriAsset) = work("Saving…", "Export failed") {
        exporter.exportDng(a)
        "Saved the DNG to your gallery."
    }

    fun exportAll(batch: List<AuriAsset>) = work("Exporting…", "Export failed") {
        var failed = 0
        batch.forEachIndexed { i, a ->
            busy = "Exporting ${i + 1} of ${batch.size}…"
            try {
                exporter.export(a)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "export", e)
                failed++
            }
        }
        if (failed == 0) "Saved ${photos(batch.size)} to your gallery." else "$failed of ${batch.size} photos could not be exported."
    }

    private fun work(text: String, failure: String, block: suspend () -> String?) {
        if (busy != null) return
        busy = text
        viewModelScope.launch {
            message = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, failure, e)
                "$failure: ${e.localizedMessage ?: e.javaClass.simpleName}"
            } finally {
                busy = null
            }
        }
    }

    companion object {
        private const val TAG = "AuriLab"

        fun photos(n: Int) = if (n == 1) "1 photo" else "$n photos"

        /** What a photo outside the library starts with: the settings it was taken with. */
        fun sessionParams(s: AppSettings) = RenderParams(
            filterKey = s.filterKey.value, filterStrength = s.filterStrength.value, leicaStyle = s.leicaStyle.value,
            authenticLighting = s.authenticLighting.value, body = s.body.value,
            frameStyle = if (s.autoFrame.value) s.frameStyle.value else com.auri.camera.model.FrameStyle.NONE,
            customDeviceName = s.customDeviceName.value, customSubtitle = s.customSubtitle.value, masterLensName = s.masterLensLabel.value,
            ultraHdr = s.ultraHdr.value
        )
    }
}
