package com.ultracam.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.R
import com.ultracam.clips.Clip
import com.ultracam.clips.ClipDetails
import com.ultracam.clips.ClipKind
import com.ultracam.clips.Clips
import com.ultracam.clips.ExportPhase
import com.ultracam.clips.ExportSettings
import com.ultracam.clips.clipsOf
import com.ultracam.clips.exportsOf
import com.ultracam.raw.ClipFolder
import com.ultracam.ui.glass.GlassKey
import com.ultracam.ui.glass.Header
import com.ultracam.ui.glass.HeaderShade
import com.ultracam.ui.glass.LocalThere
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.OnGlass
import com.ultracam.ui.glass.Passing
import com.ultracam.ui.glass.RoundKey
import com.ultracam.ui.glass.Shown
import com.ultracam.ui.glass.belowHeader
import com.ultracam.ui.glass.besideCamera
import com.ultracam.ui.glass.clearOfCamera
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CELL_WIDTH = 150.dp
private const val PICTURE_PX = 540
private val Unlit = Faint.copy(alpha = 0.12f)

/** White writing stays readable on it over any picture. */
private val SHADE = Brush.verticalGradient(listOf(Color.Transparent, Body.copy(alpha = 0.7f)))

/** What was read from the clips lately. One that can't be read is tried again the next time; it may still be being saved. */
class Pictures(private val clips: Clips) {
    private val kept = LruCache<Clip, ClipDetails>(100)
    private val work = Dispatchers.IO.limitedParallelism(2)

    operator fun get(clip: Clip): ClipDetails? = kept[clip]

    suspend fun load(clip: Clip): ClipDetails? = kept[clip] ?: withContext(work) { clips.details(clip, PICTURE_PX)?.also { kept.put(clip, it) } }

    /** Whether [these] take the same settings. A movie that nobody looked at yet may turn out not to be log; then its export says so. */
    fun canExport(these: Collection<Clip>) =
        these.all { it.kind == ClipKind.UCRAW } || these.all { it.kind == ClipKind.MOVIE && kept[it]?.log != false }

    suspend fun large(clip: Clip, widthPx: Int): ClipDetails? = withContext(Dispatchers.IO) { clips.details(clip, widthPx) }
}

fun <T> byDay(items: List<T>, zone: ZoneId, takenMs: (T) -> Long): Map<LocalDate, List<T>> =
    items.groupBy { Instant.ofEpochMilli(takenMs(it)).atZone(zone).toLocalDate() }

/** What to show when all of [gone] were deleted while [open] was on the screen: the next one, or at the end the one before. */
fun <T> neighbour(items: List<T>, open: T, gone: Set<T>): T? = items.indexOf(open).let { at ->
    items.drop(at).firstOrNull { it !in gone } ?: items.take(at).lastOrNull { it !in gone }
}

/** Everything in the clip folder, one clip in the whole window, and the exports, of which [queue] opens the list. */
@Composable
fun GalleryScreen(queue: Boolean, onQueue: (Boolean) -> Unit, onClose: () -> Unit) = UltraCamTheme {
    val context = LocalContext.current
    val resources = LocalResources.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val clips = remember { clipsOf(context) }
    val pictures = remember { Pictures(clips) }
    val exports = remember { exportsOf(context) }
    val tasks by exports.tasks.collectAsStateWithLifecycle()

    var all by remember { mutableStateOf<List<Clip>?>(null) }
    var approved by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf(emptySet<Clip>()) }
    var open by remember { mutableStateOf<Clip?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<List<Clip>?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val grid = rememberLazyGridState()

    var visit by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(Unit) {
        visit++
        onStopOrDispose {}
    }
    LaunchedEffect(visit, tasks.count { it.phase == ExportPhase.DONE }) {
        approved = ClipFolder.approved(context)
        val now = withContext(Dispatchers.IO) { clips.list() }
        all = now
        // The same files; what is known about them may have changed.
        open = open?.let { old -> now.find { it.file == old.file } }
        val files = selected.map { it.file }.toSet()
        selected = now.filter { it.file in files }.toSet()
    }

    val askFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        folder?.let {
            context.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        visit++
    }

    fun share(these: Collection<Clip>) {
        message = when {
            these.any { it.kind == ClipKind.CINEMADNG } -> resources.getString(R.string.cant_share)
            context.share(these.map { it.file }, if (these.all { it.kind == ClipKind.MOVIE }) "video/*" else "application/octet-stream") -> null
            else -> resources.getString(R.string.nothing_to_share_with)
        }
    }

    fun delete(these: List<Clip>) {
        deleting = true
        scope.launch {
            val left = withContext(Dispatchers.IO) { clips.delete(these) }.toSet()
            val gone = these.toSet() - left
            open = open?.let { neighbour(all.orEmpty(), it, gone) }
            all = all.orEmpty() - gone
            // Those that couldn't be deleted stay selected, which shows which they are.
            selected -= gone
            message = if (left.isEmpty()) null else resources.getQuantityString(R.plurals.not_deleted, left.size, left.size)
            deleting = false
        }
    }

    var ready by remember { mutableStateOf<Pair<List<Clip>, ExportSettings>?>(null) }
    fun start() {
        ready?.let { (these, settings) -> exports.add(these, settings) }
        ready = null
        exporting = false
        selected = emptySet()
        onQueue(true)
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }
    fun export(these: List<Clip>, settings: ExportSettings) {
        ready = these to settings
        // Android tells that it was refused before; it isn't asked for a second time then.
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ActivityResultContracts.RequestPermission().getSynchronousResult(context, permission) != null ||
            activity?.shouldShowRequestPermissionRationale(permission) == true
        ) start()
        else askNotifications.launch(permission)
    }

    // The open clip grows out of its cell and shrinks back into it, with the grid below.
    val viewing = open.takeUnless { queue }
    val away = animateFloatAsState(if (viewing != null) 1f else 0f, Motion.smooth(), label = "away")
    val viewer by remember { derivedStateOf { away.value > 0 } }
    var last by remember { mutableStateOf(viewing) }
    if (viewing != null) last = viewing
    val days = remember(all) { byDay(all.orEmpty(), ZoneId.systemDefault(), Clip::takenMs) }
    LaunchedEffect(viewing) {
        // After a swipe to another clip the way back leads to that one's cell.
        if (viewing != null && grid.placeOf(viewing) == null) cellOf(viewing, days, if (approved) 0 else 1)?.let { grid.scrollToItem(it) }
    }

    Box(Modifier.fillMaxSize().background(Body)) {
        val exportsClip = exporting && open == null
        BackHandler(selected.isNotEmpty()) { selected = emptySet() }
        BackHandler(exportsClip) { exporting = false }
        Box(
            Modifier.fillMaxSize().drawWithContent { if (away.value < 1) drawContent() }.then(if (viewing != null || queue) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
            val exportSelected = {
                // One clip can be trimmed, which needs its picture.
                if (selected.size == 1) {
                    open = selected.single()
                    selected = emptySet()
                }
                exporting = true
            }
            val folder: @Composable () -> Unit = {
                val side = if (GLASS) besideCamera() else 0.dp
                Row(Modifier.padding(start = side + Space.l, end = side), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.folder_needed), Modifier.weight(1f), color = Faint)
                    TextKey(stringResource(R.string.folder_allow)) {
                        File(Environment.getExternalStorageDirectory(), ClipFolder.PATH).mkdirs()
                        Toast.makeText(context, R.string.folder_why_all, Toast.LENGTH_LONG).show()
                        askFolder.launch(ClipFolder.place)
                    }
                }
            }
            val onTouch = { it: Clip -> selected = if (it in selected) selected - it else selected + it }
            if (GLASS) OnGlass({
                ClipGrid(
                    days, pictures, grid, selected, { open = it }, onTouch, folder.takeIf { !approved }, PaddingValues(top = belowHeader(), bottom = 96.dp),
                ) { if (it == last && solid(away.value) == 1f) 0f else 1f }
                Shown(all?.isEmpty() == true, Modifier.align(Alignment.Center)) { Text(stringResource(R.string.no_clips)) }
                HeaderShade()
            }) {
                Header(if (deleting) stringResource(R.string.deleting) else if (selected.isEmpty()) stringResource(R.string.clips) else stringResource(R.string.clips_selected, selected.size)) {
                    val name = queueName(tasks)
                    Shown(tasks.isNotEmpty() && selected.isEmpty()) { GlassKey(name, { onQueue(true) }) { Text(name, style = Type.format) } }
                    RoundKey(R.drawable.gl_close, stringResource(if (selected.isEmpty()) R.string.close else R.string.clear_selection)) { if (selected.isEmpty()) onClose() else selected = emptySet() }
                }
                Shown(selected.isNotEmpty(), Modifier.align(Alignment.BottomCenter).clearOfCamera().padding(bottom = 28.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xl)) {
                        val usable = !deleting && selected.isNotEmpty()
                        RoundKey(R.drawable.gl_share, stringResource(R.string.share), usable) { share(selected) }
                        RoundKey(R.drawable.gl_export, stringResource(R.string.export), usable && pictures.canExport(selected), exportSelected)
                        RoundKey(R.drawable.gl_delete, stringResource(R.string.delete), usable) { asking = selected.toList() }
                    }
                }
            }
            else Column(Modifier.displayCutoutPadding()) {
                if (selected.isEmpty()) TopBar(stringResource(R.string.clips)) {
                    if (tasks.isNotEmpty()) TextKey(queueName(tasks)) { onQueue(true) }
                    IconButton(R.drawable.ic_close, stringResource(R.string.close), onClick = onClose)
                }
                else TopBar(if (deleting) stringResource(R.string.deleting) else stringResource(R.string.clips_selected, selected.size)) {
                    IconButton(R.drawable.ic_share, stringResource(R.string.share), enabled = !deleting) { share(selected) }
                    IconButton(R.drawable.ic_export, stringResource(R.string.export), enabled = !deleting && pictures.canExport(selected), onClick = exportSelected)
                    IconButton(R.drawable.ic_delete, stringResource(R.string.delete), enabled = !deleting) { asking = selected.toList() }
                    IconButton(R.drawable.ic_close, stringResource(R.string.clear_selection)) { selected = emptySet() }
                }
                if (!approved) folder()
                if (all?.isEmpty() == true) Box(Modifier.fillMaxSize(), Alignment.Center) { Text(stringResource(R.string.no_clips)) }
                else ClipGrid(days, pictures, grid, selected, { open = it }, onTouch) { if (it == last && solid(away.value) == 1f) 0f else 1f }
            }
            // Covers the grid, so that nothing else can be selected meanwhile.
            Shown(exportsClip, Modifier.fillMaxSize(), soft = false) {
                val there = LocalThere.current
                Box(Modifier.fillMaxSize().background(Band).clickable(null, null) { exporting = false }.displayCutoutPadding()) {
                    val rising = Modifier.graphicsLayer { translationY = (1 - there.value) * size.height }
                    ExportPanel(Modifier.align(Alignment.BottomEnd).then(rising), { export(selected.toList(), it) }, { exporting = false }, selected.size.coerceAtLeast(1), logs = selected.filter { it.kind == ClipKind.MOVIE }.map { it.log }.toSet().ifEmpty { null })
                }
            }
        }
        last?.takeIf { viewer || viewing != null }?.let { clip ->
            ViewerScreen(
                all.orEmpty(), clip, pictures, exporting, away, viewing == null, { grid.placeOf(clip) },
                onClip = { open = it }, onShare = { share(listOf(clip)) }, onDelete = { asking = listOf(clip) }, onExport = { export(listOf(clip), it) },
            ) {
                open = null
                exporting = false
            }
        }
        // Only fades: with all of the window out of focus the chip took twice as long for each picture.
        Shown(queue, Modifier.fillMaxSize(), soft = false) { Box(Modifier.fillMaxSize().background(Body).pointerInput(Unit) {}) { QueueScreen(tasks, pictures, exports) { onQueue(false) } } }
        Passing(message, Modifier.align(Alignment.TopCenter).clearOfCamera().padding(top = if (GLASS) 72.dp else KEY_SIZE + Space.s, start = Space.l, end = Space.l)) { Message(it) { message = null } }
        asking?.let { these ->
            DeleteQuestion(these, { asking = null }) {
                asking = null
                delete(these)
            }
        }
    }
}

/** How much a clip stands in the viewer and not in its cell any more, when the viewer is [there]. */
internal fun solid(there: Float) = (6 * there).coerceIn(0f, 1f)

/** Which item of the grid [clip] is, after [before] others that aren't clips. Each day has a title. */
fun <T> cellOf(clip: T, days: Map<LocalDate, List<T>>, before: Int): Int? {
    var at = before
    for (those in days.values) {
        at++
        val here = those.indexOf(clip)
        if (here >= 0) return at + here
        at += those.size
    }
    return null
}

/** Where the cell of [clip] is, or null when it is scrolled away. */
private fun LazyGridState.placeOf(clip: Clip): Rect? = layoutInfo.visibleItemsInfo.find { it.key == clip.file.toString() }?.let {
    Rect(it.offset.toOffset() - Offset(0f, layoutInfo.viewportStartOffset.toFloat()), it.size.toSize())
}

@Composable
private fun ClipGrid(
    days: Map<LocalDate, List<Clip>>, pictures: Pictures, state: LazyGridState, selected: Set<Clip>, onOpen: (Clip) -> Unit, onSelect: (Clip) -> Unit,
    first: (@Composable () -> Unit)? = null, room: PaddingValues = PaddingValues(), seen: (Clip) -> Float,
) {
    val side = if (GLASS) besideCamera() else 0.dp
    LazyVerticalGrid(
        GridCells.Adaptive(if (GLASS) 120.dp else CELL_WIDTH), Modifier.fillMaxSize(), state, room,
        horizontalArrangement = Arrangement.spacedBy(if (GLASS) 2.dp else Space.xs), verticalArrangement = Arrangement.spacedBy(if (GLASS) 2.dp else Space.xs),
    ) {
        if (first != null) item("first", { GridItemSpan(maxLineSpan) }) { first() }
        for ((day, those) in days) {
            item(day.toString(), { GridItemSpan(maxLineSpan) }, "day") {
                Text(
                    dayName(day, those.first().takenMs), Modifier.animateItem().padding(start = side + Space.l, top = Space.l, bottom = Space.xs).semantics { heading() },
                    color = if (GLASS) Engraved else Faint, style = if (GLASS) Type.value else Type.format,
                )
            }
            items(those, { it.file.toString() }, contentType = { "clip" }) { clip ->
                val place = Modifier.animateItem(Motion.smooth(), Motion.smooth(IntOffset.VisibilityThreshold), Motion.away()).graphicsLayer { alpha = seen(clip) }
                ClipCell(clip, pictures, if (selected.isEmpty()) null else clip in selected, place, { if (selected.isEmpty()) onOpen(clip) else onSelect(clip) }) { onSelect(clip) }
            }
        }
    }
}

@Composable
private fun dayName(day: LocalDate, takenMs: Long): String = when (day) {
    LocalDate.now() -> stringResource(R.string.today)
    LocalDate.now().minusDays(1) -> stringResource(R.string.yesterday)
    else -> DateUtils.formatDateTime(LocalContext.current, takenMs, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE)
}

/** [on] is null while nothing is selected. */
@Composable
private fun ClipCell(clip: Clip, pictures: Pictures, on: Boolean?, place: Modifier, onTap: () -> Unit, onHold: () -> Unit) {
    val select = stringResource(R.string.select)
    var details by remember(clip) { mutableStateOf(pictures[clip]) }
    var unreadable by remember(clip) { mutableStateOf(false) }
    // Ends when the cell is scrolled away.
    LaunchedEffect(clip) {
        details = pictures.load(clip)
        unreadable = details == null
    }
    val format = if (unreadable) stringResource(R.string.unreadable) else details?.format ?: formatOf(clip)
    val length = details?.let { formatTimer(it.durationMs) }
    val chosen = animateFloatAsState(if (on == true) 1f else 0f, Motion.snappy(), label = "chosen")
    Box(
        place
            .aspectRatio(if (GLASS) 1f else 16 / 9f)
            .background(Unlit)
            .combinedClickable(onLongClickLabel = select, onLongClick = onHold, onClick = onTap)
            .clearAndSetSemantics {
                contentDescription = listOfNotNull(clip.name, format, length).joinToString()
                if (on != null) selected = on
            },
    ) {
        Shown(details?.picture != null, Modifier.fillMaxSize(), soft = false) {
            details?.picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        if (unreadable) Icon(painterResource(R.drawable.ic_warning), null, Modifier.align(Alignment.Center).padding(bottom = Space.l).size(24.dp), tint = Faint)
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .then(if (GLASS) Modifier.background(SHADE).padding(start = 6.dp, top = Space.l, end = 6.dp, bottom = Space.xs) else Modifier.background(Band).padding(horizontal = Space.s, vertical = Space.xs)),
            Arrangement.spacedBy(Space.s),
        ) {
            val style = if (GLASS) Type.narrow else Type.label
            Text(format, Modifier.weight(1f), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (length != null) Text(length, style = style)
        }
        if (GLASS) {
            Spacer(Modifier.fillMaxSize().drawBehind { if (chosen.value > 0) drawRect(Engraved, alpha = 0.25f * chosen.value.coerceAtMost(1f)) })
            Shown(on != null, Modifier.align(Alignment.TopEnd).padding(6.dp), soft = false) {
                val filled = Modifier.graphicsLayer {
                    alpha = chosen.value.coerceIn(0f, 1f)
                    scaleX = 0.6f + 0.4f * chosen.value
                    scaleY = scaleX
                }
                Box(Modifier.size(24.dp).background(Band, CircleShape)) {
                    Icon(painterResource(R.drawable.gl_check), null, filled.fillMaxSize().background(Hand, CircleShape).padding(3.dp), tint = Body)
                }
            }
        } else if (on == true) {
            Box(Modifier.fillMaxSize().border(3.dp, Engraved))
            Icon(painterResource(R.drawable.ic_check), null, Modifier.align(Alignment.TopEnd).background(Engraved).padding(Space.xs).size(20.dp), tint = Body)
        }
    }
}

/** Until the clip was read. */
@Composable
private fun formatOf(clip: Clip) = when (clip.kind) {
    ClipKind.MOVIE -> ""
    ClipKind.UCRAW -> stringResource(R.string.codec_ucraw)
    ClipKind.CINEMADNG -> stringResource(R.string.codec_raw)
}

@Composable
private fun DeleteQuestion(clips: List<Clip>, onKeep: () -> Unit, onDelete: () -> Unit) = Dialog(onKeep) {
    val bytes = Formatter.formatShortFileSize(LocalContext.current, clips.sumOf { it.bytes ?: 0 })
    Column(
        Modifier.widthIn(max = 320.dp)
            .then(if (GLASS) Modifier.background(Slab, Squircle(30.dp)) else Modifier.background(Body, plate).border(1.dp, Faint.copy(alpha = 0.35f), plate)).padding(Space.xl),
        Arrangement.spacedBy(Space.s),
    ) {
        Text(pluralStringResource(R.plurals.delete_ask, clips.size, clips.size), style = Type.hero)
        Text(
            when {
                clips.all { it.bytes == null } -> stringResource(R.string.delete_for_good)
                clips.any { it.bytes == null } -> stringResource(R.string.delete_size_at_least, bytes)
                else -> stringResource(R.string.delete_size, bytes)
            },
            color = Faint,
        )
        Row(Modifier.fillMaxWidth().padding(top = Space.l), Arrangement.spacedBy(Space.s, Alignment.End)) {
            TextKey(stringResource(R.string.keep), onClick = onKeep)
            PlateButton(stringResource(R.string.delete), onDelete)
        }
    }
}

/** False when no app takes them. */
private fun Context.share(files: List<Uri>, type: String): Boolean {
    val intent = if (files.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, files[0])
    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
    intent.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // Only what is in here may be read by the other app.
    intent.clipData = ClipData.newRawUri(null, files[0]).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } }
    return try {
        startActivity(Intent.createChooser(intent, null))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
