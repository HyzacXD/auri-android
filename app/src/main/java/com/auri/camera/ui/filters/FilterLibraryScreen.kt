package com.auri.camera.ui.filters

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.AutoAwesomeMotion
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Theaters
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.WbTwilight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.catalog.FilterCollection
import com.auri.camera.catalog.LutCatalog
import com.auri.camera.engine.LeicaFilterPipeline
import com.auri.camera.model.AppSettings
import com.auri.camera.model.FilterEntry
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.Confirm
import com.auri.camera.ui.common.LocalUiFeedback
import com.auri.camera.ui.common.SearchField
import com.auri.camera.ui.common.SectionHeader
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal fun FilterEntry.subtitle(): String = when {
    customPath != null -> "Custom .cube LUT"
    savedPreset != null -> "Saved recipe"
    else -> lookDescriptions[key] ?: LeicaFilterPipeline.resolve(this).shortDescription
}

internal fun FilterEntry.badge(): String? = when {
    customPath != null -> "CUBE"
    savedPreset != null -> "RECIPE"
    else -> LeicaFilterPipeline.resolve(this).badge
}

internal val FilterEntry.accent: Color
    get() = when {
        isLunaAi || cat == "Leica" -> XPanTheme.leicaRed
        cat == "Camera Looks" -> XPanTheme.amber
        cat == "XPan & Film" || cat == "Film" -> XPanTheme.orange
        else -> Color(0.45f, 0.72f, 0.96f)
    }

private val FilterCollection.accent: Color
    get() = when (this) {
        FilterCollection.LEICA_SIGNATURE -> XPanTheme.leicaRed
        FilterCollection.FILM_AND_CAMERAS -> XPanTheme.amber
        FilterCollection.CINEMA_PORTRAIT -> XPanTheme.orange
        FilterCollection.SCENES_EVERYDAY -> Color(0.36f, 0.74f, 0.96f)
        FilterCollection.LOG_PRO -> Color(0.65f, 0.72f, 0.84f)
        FilterCollection.CUSTOM_RECIPES -> Color(0.35f, 0.85f, 0.62f)
    }

private val FilterCollection.icon: ImageVector
    get() = when (this) {
        FilterCollection.LEICA_SIGNATURE -> Icons.Filled.Camera
        FilterCollection.FILM_AND_CAMERAS -> Icons.Filled.Theaters
        FilterCollection.CINEMA_PORTRAIT -> Icons.Filled.AutoAwesomeMotion
        FilterCollection.SCENES_EVERYDAY -> Icons.Filled.WbTwilight
        FilterCollection.LOG_PRO -> Icons.AutoMirrored.Filled.ShowChart
        FilterCollection.CUSTOM_RECIPES -> Icons.Filled.ViewInAr
    }

/** Opens the system's file picker and adds the chosen .cube file; [onResult] gets the text for the user. */
@Composable
fun rememberCubeImport(catalog: LutCatalog, onResult: (FilterEntry?, String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            try {
                val entry = withContext(Dispatchers.IO) { catalog.importCube(context, uri) }
                onResult(entry, "Imported “${entry.name}”.")
            } catch (e: IOException) {
                onResult(null, "Import failed: ${e.localizedMessage}")
            }
        }
    }
    // Android knows no type for .cube files, so every file must be offered
    return { launcher.launch(arrayOf("*/*")) }
}

/** All looks in six collections, with search and the quick bar (`FilterLibrarySheet`). */
@Composable
fun FilterLibraryScreen(
    settings: AppSettings, catalog: LutCatalog, onImportCube: () -> Unit, onSaveRecipe: () -> Unit, initial: FilterCollection? = null, onClose: () -> Unit
) {
    val feedback = LocalUiFeedback.current
    val version by catalog.version.collectAsStateWithLifecycle()
    val filterKey by settings.filterKey.collectAsStateWithLifecycle()
    val pinned by settings.pinnedFavorites.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var collection by rememberSaveable { mutableStateOf(initial) }
    var deleting by remember { mutableStateOf<FilterEntry?>(null) }
    val choose = { key: String ->
        feedback.tick()
        settings.setFilterKey(key)
        onClose()
    }
    val row = @Composable { e: FilterEntry ->
        LookRow(e, e.key == filterKey, e.key in pinned, { choose(e.key) }, {
            feedback.selection()
            settings.togglePinFavorite(e.key)
        }, { deleting = e }.takeIf { e.customPath != null || e.savedPreset != null })
    }
    BackHandler { if (collection != null) collection = null else onClose() }

    Column(Modifier.fillMaxSize().background(AuriColors.sheet).systemBarsPadding().imePadding()) {
        val open = collection
        if (open == null) {
            TopBar("Look Library", start = {
                BarButton("Original", if (filterKey == "original") XPanTheme.orange else white(0.72f)) { choose("original") }
            }, end = { BarButton("Done", onClick = onClose) })
            SearchField(query, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { query = it }
            if (query.isNotBlank()) {
                val hits = remember(version, query) { catalog.search(query) }
                LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { Text("${hits.size} MATCHES", color = XPanTheme.orange, fontSize = 10.5.sp, fontWeight = FontWeight.Black, letterSpacing = 1.3.sp) }
                    if (hits.isEmpty()) item { Text("No looks match “$query”.", Modifier.padding(vertical = 24.dp), white(0.5f), 13.sp) }
                    items(hits, { it.key }) { row(it) }
                }
            } else LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { QuickBar(remember(version, pinned) { catalog.top5Entries(pinned) }, filterKey, choose) { feedback.selection(); settings.togglePinFavorite(it) } }
                item {
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("COLLECTIONS", Modifier.weight(1f), white(0.55f), 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.3.sp)
                        Text("${remember(version) { catalog.all().size }} looks", color = white(0.4f), fontSize = 11.sp)
                    }
                }
                items(FilterCollection.entries.chunked(2)) { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (c in pair) Card(c, remember(version) { catalog.entries(c).size }) { collection = c }
                    }
                }
                item {
                    Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(10.dp)) {
                        Action("Import .cube LUT", Icons.Filled.FileDownload, XPanTheme.orange.copy(alpha = 0.92f), onImportCube)
                        Action("Save Recipe", Icons.Filled.Bookmark, white(0.10f), onSaveRecipe)
                    }
                }
            }
        } else Collection(open, catalog, version, onImportCube, { collection = null }, row)
    }
    deleting?.let { e ->
        Confirm("Delete “${e.name}”?", "It is removed from your looks. Photos you already took keep their look.", "Delete", { deleting = null }) {
            if (settings.filterKey.value == e.key) settings.setFilterKey("original")
            catalog.deleteCustomEntry(e)
        }
    }
}

@Composable
private fun QuickBar(pinned: List<FilterEntry>, selected: String, onChoose: (String) -> Unit, onUnpin: (String) -> Unit) =
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Star, null, Modifier.size(13.dp), XPanTheme.amber)
            Text("QUICK BAR", Modifier.weight(1f), XPanTheme.amber, 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.3.sp)
            Text("${pinned.size}/5 pinned", color = white(0.45f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
        if (pinned.isEmpty()) Text(
            "Tap ★ on any look to pin it here.", Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(white(0.05f)).padding(12.dp), white(0.5f), 12.sp
        ) else Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            for (e in pinned) {
                val on = e.key == selected
                Row(
                    Modifier.clip(CircleShape).background(if (on) XPanTheme.orange.copy(alpha = 0.24f) else white(0.08f))
                        .border(1.dp, if (on) XPanTheme.orange else white(0.12f), CircleShape),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(Modifier.tap { onChoose(e.key) }.padding(start = 11.dp, top = 8.dp, bottom = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(e.accent, CircleShape))
                        Text(e.name, color = Color.White, fontSize = 12.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1)
                    }
                    Icon(Icons.Filled.Close, "Unpin ${e.name}", Modifier.size(30.dp).tap { onUnpin(e.key) }.padding(9.dp), white(0.5f))
                }
            }
        }
    }

@Composable
private fun RowScope.Card(c: FilterCollection, count: Int, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.weight(1f).heightIn(min = 112.dp).clip(shape).background(white(0.06f)).border(1.dp, white(0.10f), shape).tap(onClick = onClick).padding(13.dp),
        Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(c.icon, null, Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(c.accent.copy(alpha = 0.16f)).padding(7.dp), c.accent)
            Spacer(Modifier.weight(1f))
            Text(
                "$count", Modifier.clip(CircleShape).background(white(0.07f)).padding(horizontal = 7.dp, vertical = 2.dp), white(0.55f), 11.5.sp,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
            )
        }
        Column {
            Text(c.rawValue, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(c.tagline, color = white(0.52f), fontSize = 10.5.sp, lineHeight = 14.sp, maxLines = 2)
        }
    }
}

@Composable
private fun RowScope.Action(text: String, icon: ImageVector, color: Color, onClick: () -> Unit) = Row(
    Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).background(color).tap(onClick = onClick).padding(horizontal = 8.dp),
    Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically
) {
    Icon(icon, null, Modifier.size(16.dp), Color.White)
    Text(text, color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Collection(c: FilterCollection, catalog: LutCatalog, version: Int, onImport: () -> Unit, onBack: () -> Unit, row: @Composable (FilterEntry) -> Unit) {
    val sections = remember(c, version) { catalog.sections(c) }
    TopBar(c.rawValue, start = {
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, Modifier.size(20.dp), XPanTheme.orange)
        BarButton("Back", onClick = onBack)
    }, end = { if (c == FilterCollection.CUSTOM_RECIPES) BarButton("+ .cube", onClick = onImport) })
    if (sections.isEmpty()) Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        Icon(Icons.Filled.ViewInAr, null, Modifier.size(36.dp), XPanTheme.orange.copy(alpha = 0.8f))
        Text("No custom LUTs or recipes yet.", color = white(0.7f), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.padding(horizontal = 80.dp)) { Action("Import .cube File", Icons.Filled.FileDownload, XPanTheme.orange, onImport) }
    } else LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (sec in sections) {
            stickyHeader(sec.id) { SectionHeader(sec.title, c.accent, sec.subtitle) }
            items(sec.items, { "${sec.id}/${it.key}" }) { row(it) }
        }
    }
}

@Composable
private fun LookRow(e: FilterEntry, on: Boolean, pinned: Boolean, onClick: () -> Unit, onPin: () -> Unit, onDelete: (() -> Unit)?) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (on) XPanTheme.orange.copy(alpha = 0.18f) else white(0.05f))
            .border(1.2.dp, if (on) XPanTheme.orange else Color.Transparent, shape).padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).semantics(mergeDescendants = true) { selected = on }.tap(onClick = onClick).padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically
        ) {
            Box(Modifier.size(4.dp, 30.dp).background(e.accent, CircleShape))
            Column(Modifier.weight(1f)) {
                Text(e.name, color = Color.White, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(e.subtitle(), color = white(0.48f), fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            e.badge()?.let {
                Text(
                    it, Modifier.clip(CircleShape).background(if (e.isLunaAi) XPanTheme.leicaRed else white(0.14f)).padding(horizontal = 6.5.dp, vertical = 1.dp),
                    Color.White, 9.5.sp, fontWeight = FontWeight.Black
                )
            }
        }
        if (e.key != "original") Icon(
            if (pinned) Icons.Filled.Star else Icons.Filled.StarBorder, if (pinned) "Unpin ${e.name}" else "Pin ${e.name}",
            Modifier.size(40.dp).tap(onClick = onPin).padding(10.dp), if (pinned) XPanTheme.amber else white(0.32f)
        )
        if (onDelete != null) Icon(Icons.Outlined.Delete, "Delete ${e.name}", Modifier.size(36.dp).tap(onClick = onDelete).padding(9.dp), AuriColors.destructive)
    }
}
