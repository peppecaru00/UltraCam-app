package com.ultracam.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ultracam.Codec
import com.ultracam.LOOK_NONE
import com.ultracam.R
import com.ultracam.clips.ExportPhase
import com.ultracam.clips.ExportSettings
import com.ultracam.clips.ExportTask
import com.ultracam.clips.Exports
import com.ultracam.ui.glass.GlassKey
import com.ultracam.ui.glass.Header
import com.ultracam.ui.glass.HeaderShade
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.OnGlass
import com.ultracam.ui.glass.RoundKey
import com.ultracam.ui.glass.Shown
import com.ultracam.ui.glass.Swap
import com.ultracam.ui.glass.belowHeader
import com.ultracam.ui.glass.besideCamera
import com.ultracam.ui.glass.swing
import kotlin.math.roundToInt

private fun ExportTask.finished() = phase != ExportPhase.WAITING && phase != ExportPhase.RUNNING

/** What the key says that opens the list. */
@Composable
fun queueName(tasks: List<ExportTask>): String {
    val running = tasks.find { it.phase == ExportPhase.RUNNING } ?: return stringResource(R.string.exports)
    return stringResource(R.string.exporting, (running.progress * 100).roundToInt())
}

@Composable
fun QueueScreen(tasks: List<ExportTask>, pictures: Pictures, exports: Exports, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    if (GLASS) OnGlass({
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(besideCamera(), belowHeader(), besideCamera(), Space.xl)) {
            items(tasks, { it.id }) { Export(it, pictures, exports, Modifier.animateItem()) }
        }
        Shown(tasks.isEmpty(), Modifier.align(Alignment.Center)) { Text(stringResource(R.string.no_exports)) }
        HeaderShade()
    }) {
        Header(stringResource(R.string.exports)) {
            val clear = stringResource(R.string.clear_finished)
            Shown(tasks.any { it.finished() }) { GlassKey(clear, exports::clearFinished) { Text(clear, style = Type.format) } }
            RoundKey(R.drawable.gl_close, stringResource(R.string.close), onClick = onClose)
        }
    }
    else OldQueue(tasks, pictures, exports, onClose)
}

@Composable
private fun OldQueue(tasks: List<ExportTask>, pictures: Pictures, exports: Exports, onClose: () -> Unit) = Column(Modifier.displayCutoutPadding()) {
    TopBar(stringResource(R.string.exports)) {
        if (tasks.any { it.finished() }) TextKey(stringResource(R.string.clear_finished), onClick = exports::clearFinished)
        IconButton(R.drawable.ic_close, stringResource(R.string.close), onClick = onClose)
    }
    if (tasks.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) { Text(stringResource(R.string.no_exports)) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(tasks, { it.id }) { Export(it, pictures, exports) }
    }
}

@Composable
private fun Export(task: ExportTask, pictures: Pictures, exports: Exports, modifier: Modifier = Modifier) = Row(
    modifier.fillMaxWidth().padding(start = Space.l, top = Space.m, bottom = Space.m), Arrangement.spacedBy(Space.m),
) {
    var details by remember(task.clip) { mutableStateOf(pictures[task.clip]) }
    LaunchedEffect(task.clip) { details = pictures.load(task.clip) }
    // As wide as all others, or as high when it stands.
    Box(Modifier.width(96.dp).heightIn(max = 96.dp).wrapContentSize().aspectRatio(pictures.shape(task.clip)).then(if (GLASS) Modifier.clip(Squircle(10.dp)) else Modifier).background(Faint.copy(alpha = 0.12f))) {
        Shown(details?.picture != null, Modifier.fillMaxSize(), soft = false) {
            details?.picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
    }
    Column(Modifier.weight(1f), Arrangement.spacedBy(Space.xs)) {
        Text(task.clip.name.substringBeforeLast('.'), style = Type.format, overflow = TextOverflow.MiddleEllipsis, maxLines = 1)
        Text(settingsText(task.settings), color = Faint, style = Type.label)
        Swap(task, room = Motion.smooth(), key = { it.phase }) { now ->
            when (now.phase) {
                ExportPhase.WAITING -> Text(stringResource(R.string.waiting))
                ExportPhase.RUNNING -> Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    val percent = stringResource(R.string.percent, (now.progress * 100).roundToInt())
                    Text(listOfNotNull(percent, now.secondsLeft?.let { stringResource(R.string.time_left, durationText(it.toLong())) }).joinToString())
                    val done = animateFloatAsState(now.progress, swing(0.6f), label = "done")
                    LinearProgressIndicator(
                        { done.value }, Modifier.fillMaxWidth(), Engraved, Faint.copy(alpha = 0.35f), if (GLASS) StrokeCap.Round else StrokeCap.Butt, 0.dp,
                    ) {}
                }
                // They all go to the same folder.
                ExportPhase.DONE -> Text(stringResource(R.string.saved_as, now.result.orEmpty().substringAfterLast('/')), style = Type.label)
                ExportPhase.CANCELLED -> Text(stringResource(R.string.cancelled))
                ExportPhase.FAILED -> Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(20.dp))
                    Text(now.result ?: stringResource(R.string.export_failed))
                }
            }
        }
    }
    val again = task.finished()
    IconButton(if (again) R.drawable.ic_repeat else R.drawable.ic_close, stringResource(if (again) R.string.repeat_export else R.string.cancel_export, task.clip.name)) {
        if (again) exports.repeat(task.id) else exports.cancel(task.id)
    }
}

/** Only what differs from the clip and what tells one export from another. */
@Composable
private fun settingsText(settings: ExportSettings): String = buildList {
    add(stringResource(codecName(settings.codec)))
    if (settings.codec != Codec.RAW) {
        add(if (settings.look == LOOK_NONE) stringResource(curveName(settings.curve)) else settings.look)
        if (settings.half) add(stringResource(R.string.half_size))
        if (settings.ev != 0f) add(stringResource(R.string.stops, formatStops(settings.ev)))
        settings.kelvin?.let { add(stringResource(R.string.kelvin_value, it)) }
        if (settings.tint != 0) add(stringResource(if (settings.tint < 0) R.string.tint_green else R.string.tint_magenta, kotlin.math.abs(settings.tint)))
    }
    settings.trimMs?.let { add(stringResource(R.string.from_to, formatTimer(it.first), formatTimer(it.last))) }
}.joinToString()
