package com.auri.camera.ui.library

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auri.camera.library.AuriAsset
import com.auri.camera.library.LibraryStore
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.model.XPanTheme
import com.auri.camera.ui.common.AuriColors
import com.auri.camera.ui.common.BarButton
import com.auri.camera.ui.common.Confirm
import com.auri.camera.ui.common.Pill
import com.auri.camera.ui.common.TopBar
import com.auri.camera.ui.common.tap
import com.auri.camera.ui.common.white
import com.auri.camera.ui.lab.LabViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

enum class LibraryFilter(val title: String) {
    ALL("All"), FAVORITES("★ Favorites"), RAW("RAW / PZ"), XPAN("XPAN"), NIGHT("Night");

    fun matches(a: AuriAsset): Boolean = when (this) {
        ALL -> true
        FAVORITES -> a.isFavorite
        RAW -> a.isRawDeveloped || a.hasDng
        XPAN -> a.recipe.body.isXPan
        NIGHT -> a.captureMode == CaptureMode.NIGHT
    }
}

internal val AuriAsset.badges: List<String>
    get() = buildList {
        if (normalAlgo == NormalAlgo.PROCESS_ZERO) add("PZ") else if (isRawDeveloped) add("RAW")
        if (captureMode == CaptureMode.UP) add("UP")
        if (captureMode == CaptureMode.NIGHT) add("NIGHT")
        if (recipe.body.isXPan) add("XPAN")
        if (hasDng) add("DNG")
    }

/** The album (`AuriLibraryView`). */
@Composable
fun LibraryScreen(
    store: LibraryStore, busy: String?, onOpen: (String) -> Unit, onImport: (Uri) -> Unit, onExport: (List<AuriAsset>) -> Unit, onDone: () -> Unit
) {
    val assets by store.assets.collectAsStateWithLifecycle()
    val loaded by store.isLoaded.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(LibraryFilter.ALL) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var deleting by remember { mutableStateOf<Set<String>?>(null) }
    val visible = remember(assets, filter) { assets.filter(filter::matches) }
    val developing by store.developing.collectAsStateWithLifecycle()
    // A finished photo takes the place of its placeholder at once
    val waiting = if (filter != LibraryFilter.ALL) emptyList() else developing.filter { d -> assets.none { it.id == d.id } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { if (it != null) onImport(it) }
    fun select(on: Boolean) {
        selecting = on
        selected = emptySet()
    }
    BackHandler { if (selecting) select(false) else onDone() }

    Box(Modifier.fillMaxSize().background(AuriColors.sheet).systemBarsPadding()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(
                if (selecting) "${selected.size} Selected" else "Auri Library", start = { BarButton("Done", Color.White, onClick = onDone) },
                end = { BarButton("Import") { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } }
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                for (f in LibraryFilter.entries) Pill(f.title, filter == f) {
                    filter = f
                    selected = emptySet()  // never act on photos that are out of sight
                }
            }
            if (visible.isEmpty() && waiting.isEmpty()) {
                Column(Modifier.weight(1f).fillMaxWidth().padding(30.dp), Arrangement.spacedBy(10.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.PhotoLibrary, null, Modifier.size(42.dp), XPanTheme.orange)
                    val text = when {
                        !loaded -> "Loading…"
                        assets.isEmpty() -> "Photos you take appear here, ready to re-edit.\nTap Import to add one from your gallery."
                        else -> "No photos match this filter."
                    }
                    Text(text, color = white(0.6f), fontSize = 13.sp, textAlign = TextAlign.Center)
                }
            } else Box(Modifier.weight(1f)) {
                // The last row can scroll clear of the button
                LazyVerticalGrid(
                    GridCells.Adaptive(110.dp), contentPadding = PaddingValues(bottom = if (selecting) 0.dp else 76.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(waiting, { it.id }, contentType = { "developing" }) { DevelopingThumb(it) }
                    items(visible, { it.id }) { a ->
                        Thumb(store, a, if (selecting) a.id in selected else null, { store.toggleFavorite(a.id) }, { deleting = setOf(a.id) }) {
                            if (selecting) selected = if (a.id in selected) selected - a.id else selected + a.id else onOpen(a.id)
                        }
                    }
                }
                if (!selecting) Row(
                    Modifier.align(Alignment.BottomEnd).padding(16.dp).height(44.dp).clip(CircleShape).background(Color(0.16f, 0.16f, 0.18f, 0.94f))
                        .border(1.dp, white(0.18f), CircleShape).tap { select(true) }.padding(horizontal = 16.dp),
                    Arrangement.spacedBy(6.dp), Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.CheckCircle, null, Modifier.size(18.dp), Color.White)
                    Text("Select", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            AnimatedVisibility(selecting) {
                Row(Modifier.fillMaxWidth().background(Color(0.1f, 0.1f, 0.1f)).padding(horizontal = 20.dp, vertical = 4.dp), Arrangement.spacedBy(24.dp)) {
                    BarButton("Export", enabled = selected.isNotEmpty()) {
                        onExport(assets.filter { it.id in selected })
                        select(false)
                    }
                    BarButton("Delete", AuriColors.destructive, selected.isNotEmpty()) { deleting = selected }
                    Spacer(Modifier.weight(1f))
                    BarButton("Cancel", Color.White) { select(false) }
                }
            }
        }
        if (busy != null) BusyOverlay(busy)
    }
    deleting?.let { ids ->
        Confirm(
            "Delete ${LabViewModel.photos(ids.size)} from Auri Library?", "The ungraded masters and edits are removed. Copies in your gallery stay.",
            "Delete", { deleting = null }
        ) {
            store.delete(ids)
            select(false)
        }
    }
}

/** Covers the screen, so nothing else can be started. */
@Composable
fun BusyOverlay(text: String) = Box(
    Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
    Alignment.Center
) {
    Column(
        Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0.13f, 0.13f, 0.15f, 0.96f)).padding(24.dp), Arrangement.spacedBy(12.dp),
        Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(color = XPanTheme.orange)
        Text(text, color = Color.White, fontSize = 14.sp)
    }
}

/** A photo that is still being processed: nothing can be done with it yet. */
@Composable
private fun DevelopingThumb(d: LibraryStore.Developing) = Box(
    Modifier.aspectRatio(1f).background(Color(0.12f, 0.12f, 0.12f)).clearAndSetSemantics { contentDescription = "Photo, still developing" },
    Alignment.Center
) {
    d.preview?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.55f) }
    CircularProgressIndicator(Modifier.size(30.dp), XPanTheme.orange, 3.dp)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Thumb(store: LibraryStore, a: AuriAsset, checked: Boolean?, onFavorite: () -> Unit, onDelete: () -> Unit, onTap: () -> Unit) {
    var image by remember(a.id) { mutableStateOf<Bitmap?>(null) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(a.id, a.editedAt) { image = withContext(Dispatchers.IO) { store.loadThumbnail(a) } }
    val description = remember(a) {
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(a.createdAt))
        (listOf("Photo", date) + a.badges + listOfNotNull("favorite".takeIf { _ -> a.isFavorite })).joinToString()
    }
    Box(
        Modifier.aspectRatio(1f).background(Color(0.12f, 0.12f, 0.12f)).combinedClickable(onLongClick = { menu = true }, onClick = onTap)
            .clearAndSetSemantics {
                contentDescription = description
                if (checked != null) selected = checked
                onClick { onTap(); true }
                onLongClick("More") { menu = true; true }
            }
    ) {
        image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (a.isFavorite) Icon(Icons.Filled.Star, null, Modifier.align(Alignment.TopEnd).padding(6.dp).size(14.dp), XPanTheme.amber)
        Row(Modifier.align(Alignment.BottomStart).padding(5.dp), Arrangement.spacedBy(3.dp)) {
            for (b in a.badges) Text(
                b, Modifier.clip(RoundedCornerShape(3.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 4.dp), Color.White, 8.sp,
                fontWeight = FontWeight.Black, lineHeight = 13.sp
            )
        }
        if (checked != null) Icon(
            if (checked) Icons.Filled.CheckCircle else Icons.Outlined.Circle, null,
            Modifier.align(Alignment.BottomEnd).padding(6.dp).size(22.dp).background(if (checked) Color.White else Color.Black.copy(alpha = 0.3f), CircleShape),
            if (checked) XPanTheme.orange else Color.White
        )
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text(if (a.isFavorite) "Remove Favorite" else "Favorite") }, { menu = false; onFavorite() })
            DropdownMenuItem({ Text("Delete…", color = AuriColors.destructive) }, { menu = false; onDelete() })
        }
    }
}
