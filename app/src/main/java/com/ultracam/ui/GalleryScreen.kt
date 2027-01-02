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
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.core.content.edit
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
import com.ultracam.ui.glass.Door
import com.ultracam.ui.glass.GlassKey
import com.ultracam.ui.glass.Grown
import com.ultracam.ui.glass.Header
import com.ultracam.ui.glass.HeaderShade
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.OnGlass
import com.ultracam.ui.glass.Passing
import com.ultracam.ui.glass.RoundKey
import com.ultracam.ui.glass.Shown
import com.ultracam.ui.glass.belowHeader
import com.ultracam.ui.glass.besideCamera
import com.ultracam.ui.glass.clearOfCamera
import com.ultracam.ui.glass.glass
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The least width of a cell, in the sizes that a pinch goes through: upright four, three, two and one beside each other. */
internal val CELL_WIDTHS = listOf(75.dp, 105.dp, 150.dp, 300.dp)
private const val USUAL = 2
private val GAP = 4.dp
internal val CELL_CORNER = 14.dp

/** From so wide on a picture needs more pixels than [PICTURE_PX]. */
private val LARGE = 260.dp

/** In a narrower one there is no room for more than the length. */
private val NARROW = 100.dp
private const val PICTURE_PX = 540
private val Unlit = Faint.copy(alpha = 0.12f)

/** White writing stays readable on it over any picture. */
private val SHADE = Brush.verticalGradient(listOf(Color.Transparent, Body.copy(alpha = 0.7f)))

/** What was read from the clips lately. One that can't be read is tried again the next time; it may still be being saved. */
class Pictures(private val clips: Clips) {
    private val kept = LruCache<Clip, ClipDetails>(100)
    private val shapes = ConcurrentHashMap<Clip, Float>()
    private val work = Dispatchers.IO.limitedParallelism(2)

    operator fun get(clip: Clip): ClipDetails? = kept[clip]

    /** Its width for a height of 1. It is known for longer than the rest, so that nothing moves when the gallery is scrolled back. */
    fun shape(clip: Clip) = shapes[clip] ?: (16 / 9f)

    suspend fun load(clip: Clip): ClipDetails? = kept[clip] ?: withContext(work) {
        clips.details(clip, PICTURE_PX)?.also {
            shapes[clip] = it.width / it.height.toFloat()
            kept.put(clip, it)
        }
    }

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
    var hdr by remember { mutableStateOf(false) }
    val bin = remember { Door() }
    val viewersBin = remember { Door() }
    val out = remember { Door() }
    // Which of the two the question came from, also when the viewer has gone meanwhile.
    var asked by remember { mutableStateOf(bin) }
    var deleting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val grid = rememberLazyStaggeredGridState()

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
        // Glass over all of it. What is darker then belongs to the picture, or it would lie on the glass.
        val dark = animateFloatAsState(if (exportsClip || asking != null) 1f else 0f, Motion.smooth(), label = "dark")
        OnGlass({
            Box(Modifier.fillMaxSize().then(if (asking != null) Modifier.clearAndSetSemantics {} else Modifier)) {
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
                                RoundKey(R.drawable.gl_export, stringResource(R.string.export), usable && pictures.canExport(selected), out, exportSelected)
                                RoundKey(R.drawable.gl_delete, stringResource(R.string.delete), usable, bin) {
                                    asked = bin
                                    asking = selected.toList()
                                }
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
                }
                last?.takeIf { viewer || viewing != null }?.let { clip ->
                    ViewerScreen(
                        all.orEmpty(), clip, pictures, exporting, away, viewing == null, { grid.placeOf(clip) }, viewersBin,
                        onClip = { open = it }, onShare = { share(listOf(clip)) }, onDelete = {
                            asked = viewersBin
                            asking = listOf(clip)
                        }, onExport = { export(listOf(clip), it) }, onHdr = { hdr = it },
                    ) {
                        open = null
                        exporting = false
                    }
                }
                // Only fades: with all of the window out of focus the chip took twice as long for each picture.
                Shown(queue, Modifier.fillMaxSize(), soft = false) { Box(Modifier.fillMaxSize().background(Body).pointerInput(Unit) {}) { QueueScreen(tasks, pictures, exports) { onQueue(false) } } }
                Passing(message, Modifier.align(Alignment.TopCenter).clearOfCamera().padding(top = if (GLASS) 72.dp else KEY_SIZE + Space.s, start = Space.l, end = Space.l)) { Message(it) { message = null } }
            }
            Spacer(Modifier.fillMaxSize().drawBehind { drawRect(Body, alpha = (if (GLASS) 0.35f else Band.alpha) * dark.value.coerceIn(0f, 1f)) })
        }, plain = hdr) {
            // Covers the grid, so that nothing else can be selected meanwhile.
            Grown(exportsClip, out, 28.dp, Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().then(if (exportsClip) Modifier.clickable(null, null) { exporting = false } else Modifier).displayCutoutPadding()) {
                    ExportPanel(Modifier.align(Alignment.BottomEnd), { if (exportsClip) export(selected.toList(), it) }, { exporting = false }, selected.size.coerceAtLeast(1), logs = selected.filter { it.kind == ClipKind.MOVIE }.map { it.log }.toSet().ifEmpty { null })
                }
            }
            if (asking != null) {
                val keep = stringResource(R.string.keep)
                // The newest one is asked first, so this comes before those of the viewer.
                BackHandler { asking = null }
                Spacer(Modifier.fillMaxSize().clickable(null, null, onClickLabel = keep) { asking = null }.semantics { contentDescription = keep })
            }
            Grown(asking != null, asked, QUESTION_CORNER, Modifier.align(Alignment.Center).padding(if (GLASS) 22.dp else Space.l)) {
                // As it was, while it goes.
                var these by remember { mutableStateOf(asking.orEmpty()) }
                asking?.let { these = it }
                DeleteQuestion(these, { asking = null }) {
                    asking?.let(::delete)
                    asking = null
                }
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

/**
 * The size that cells of [widths] have after the one at [size] was pinched to [zoom] times that, and the zoom that is then left: both make up for each other, so
 * nothing jumps under the fingers. It changes a little past the middle, or it would go back and forth there.
 */
internal fun pinchedCells(size: Int, zoom: Float, widths: List<Float>): Pair<Int, Float> {
    var now = size
    var left = zoom
    while (now < widths.lastIndex && left > (widths[now + 1] / widths[now]).pow(0.6f)) left *= widths[now] / widths[++now]
    while (now > 0 && left < (widths[now - 1] / widths[now]).pow(0.6f)) left *= widths[now] / widths[--now]
    return now to left
}

/** What was under the fingers at [y] when they chose another [size], [part] of its height down. */
private class Kept(val size: Int, val clip: String, val part: Float, val y: Float)

/** Where the cell of [clip] is, or null when it is scrolled away. */
private fun LazyStaggeredGridState.placeOf(clip: Clip): Rect? = layoutInfo.visibleItemsInfo.find { it.key == clip.file.toString() }?.let {
    Rect(it.offset.toOffset() - Offset(0f, layoutInfo.viewportStartOffset.toFloat()), it.size.toSize())
}

@Composable
private fun ClipGrid(
    days: Map<LocalDate, List<Clip>>, pictures: Pictures, state: LazyStaggeredGridState, selected: Set<Clip>, onOpen: (Clip) -> Unit, onSelect: (Clip) -> Unit,
    first: (@Composable () -> Unit)? = null, room: PaddingValues = PaddingValues(), seen: (Clip) -> Float,
) {
    val side = if (GLASS) besideCamera() else 0.dp
    val context = LocalContext.current
    val choices = remember { galleryChoices(context) }
    var size by remember { mutableIntStateOf(choices.getInt("size", USUAL).coerceIn(CELL_WIDTHS.indices)) }
    val zoom = remember { Animatable(1f) }
    var pinching by remember { mutableStateOf(false) }
    var at by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gap = with(LocalDensity.current) { GAP.toPx() }
        val wide = constraints.maxWidth - 2 * gap
        val columns = with(LocalDensity.current) { CELL_WIDTHS.map { ((wide + gap) / (it.toPx() + gap)).toInt().coerceAtLeast(1) } }
        val widths = columns.map { (wide + gap) / it - gap }
        // What was under the fingers stays there when a pinch changes the columns.
        val kept = remember { arrayOfNulls<Kept>(1) }
        SideEffect {
            val keep = kept[0]?.takeIf { it.size == size } ?: return@SideEffect
            kept[0] = null
            val clip = days.values.firstNotNullOfOrNull { those -> those.find { it.file.toString() == keep.clip } } ?: return@SideEffect
            val index = cellOf(clip, days, if (first == null) 0 else 1) ?: return@SideEffect
            state.requestScrollToItem(index, (keep.part * widths[size] / pictures.shape(clip) - keep.y).roundToInt())
        }
        // Two fingers belong to the pinch before the grid and its cells see them.
        val pinch = Modifier.pointerInput(widths) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var event = currentEvent
                while (event.changes.count { it.pressed } < 2) {
                    if (event.changes.none { it.pressed }) return@awaitEachGesture
                    event = awaitPointerEvent(PointerEventPass.Initial)
                }
                at = event.calculateCentroid()
                pinching = true
                var left = zoom.value
                try {
                    while (event.changes.any { it.pressed }) {
                        left *= event.calculateZoom()
                        event.changes.forEach { it.consume() }
                        val (next, rest) = pinchedCells(size, left, widths)
                        if (next != size) {
                            val y = at.y + state.layoutInfo.viewportStartOffset
                            state.layoutInfo.visibleItemsInfo.filter { it.contentType == "clip" }.minByOrNull {
                                abs(it.offset.y + it.size.height / 2 - y) + abs(it.offset.x + it.size.width / 2 - at.x)
                            }?.let { kept[0] = Kept(next, it.key.toString(), ((y - it.offset.y) / it.size.height).coerceIn(0f, 1f), y) }
                            if (columns[next] != columns[size]) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            size = next
                            choices.edit { putInt("size", next) }
                        }
                        left = rest
                        // Past the last size it gives way less and less.
                        val end = if (left > 1) size == widths.lastIndex else size == 0
                        val shown = if (end) left.pow(0.3f) else left
                        scope.launch { zoom.snapTo(shown) }
                        event = awaitPointerEvent(PointerEventPass.Initial)
                    }
                    event.changes.forEach { it.consume() }
                } finally {
                    scope.launch {
                        zoom.animateTo(1f, Motion.snappy())
                        pinching = false
                    }
                }
            }
        }
        LazyVerticalStaggeredGrid(
            StaggeredGridCells.Fixed(columns[size]),
            Modifier.fillMaxSize().then(pinch).clipToBounds().graphicsLayer {
                scaleX = zoom.value
                scaleY = scaleX
                transformOrigin = TransformOrigin(at.x / this.size.width, at.y / this.size.height)
            },
            state, PaddingValues(GAP, room.calculateTopPadding(), GAP, room.calculateBottomPadding()), verticalItemSpacing = GAP, horizontalArrangement = Arrangement.spacedBy(GAP),
        ) {
            if (first != null) item("first", span = StaggeredGridItemSpan.FullLine) { first() }
            for ((day, those) in days) {
                item(day.toString(), "day", StaggeredGridItemSpan.FullLine) {
                    Text(
                        dayName(day, those.first().takenMs), Modifier.animateItem().padding(start = side + Space.l, top = Space.l, bottom = Space.xs).semantics { heading() },
                        color = if (GLASS) Engraved else Faint, style = if (GLASS) Type.value else Type.format,
                    )
                }
                items(those, { it.file.toString() }, contentType = { "clip" }) { clip ->
                    val place = Modifier.animateItem(Motion.smooth(), if (pinching) null else Motion.smooth(IntOffset.VisibilityThreshold), Motion.away()).graphicsLayer { alpha = seen(clip) }
                    ClipCell(clip, pictures, widths[size], if (selected.isEmpty()) null else clip in selected, place, { if (selected.isEmpty()) onOpen(clip) else onSelect(clip) }) { onSelect(clip) }
                }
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
private fun ClipCell(clip: Clip, pictures: Pictures, wide: Float, on: Boolean?, place: Modifier, onTap: () -> Unit, onHold: () -> Unit) {
    val select = stringResource(R.string.select)
    var details by remember(clip) { mutableStateOf(pictures[clip]) }
    var unreadable by remember(clip) { mutableStateOf(false) }
    // Ends when the cell is scrolled away.
    LaunchedEffect(clip) {
        details = pictures.load(clip)
        unreadable = details == null
    }
    val large = with(LocalDensity.current) { wide > LARGE.toPx() }
    LaunchedEffect(clip, large, details != null) { if (large && details != null) pictures.large(clip, wide.roundToInt())?.let { details = it } }
    val format = if (unreadable) stringResource(R.string.unreadable) else details?.format ?: formatOf(clip)
    val length = details?.let { formatTimer(it.durationMs) }
    val chosen = animateFloatAsState(if (on == true) 1f else 0f, Motion.snappy(), label = "chosen")
    Box(
        place
            .aspectRatio(pictures.shape(clip))
            // What swells in it stays in its cell.
            .then(if (GLASS) Modifier.clip(Squircle(CELL_CORNER)) else Modifier.clipToBounds())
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
            Text(if (wide < with(LocalDensity.current) { NARROW.toPx() }) "" else format, Modifier.weight(1f), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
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

private val QUESTION_CORNER = 38.dp

@Composable
private fun DeleteQuestion(clips: List<Clip>, onKeep: () -> Unit, onDelete: () -> Unit) {
    val question = pluralStringResource(R.plurals.delete_ask, clips.size, clips.size)
    val bytes = Formatter.formatShortFileSize(LocalContext.current, clips.sumOf { it.bytes ?: 0 })
    Column(
        // Only outside of it a tap keeps them.
        Modifier.widthIn(max = if (GLASS) 360.dp else 320.dp).semantics { paneTitle = question }.clickable(null, null) {}
            .then(if (GLASS) Modifier.glass(QUESTION_CORNER).padding(start = 18.dp, top = 26.dp, end = 18.dp, bottom = 18.dp) else Modifier.background(Body, plate).border(1.dp, Faint.copy(alpha = 0.35f), plate).padding(Space.xl)),
        Arrangement.spacedBy(Space.s),
    ) {
        // The writing is as far from the edge as that in the round ends of the keys.
        val inset = if (GLASS) Modifier.padding(horizontal = 14.dp) else Modifier
        Text(question, inset, style = if (GLASS) Type.value else Type.hero)
        Text(
            when {
                clips.all { it.bytes == null } -> stringResource(R.string.delete_for_good)
                clips.any { it.bytes == null } -> stringResource(R.string.delete_size_at_least, bytes)
                else -> stringResource(R.string.delete_size, bytes)
            },
            inset,
            color = Faint,
        )
        if (GLASS) Row(Modifier.fillMaxWidth().padding(top = Space.m), Arrangement.spacedBy(10.dp)) {
            GreyKey(stringResource(R.string.keep), Modifier.weight(1f), onKeep)
            GreyKey(stringResource(R.string.delete), Modifier.weight(1f), onDelete)
        } else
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
