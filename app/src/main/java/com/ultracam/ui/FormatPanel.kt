package com.ultracam.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.ultracam.CameraSettings
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LensCaps
import com.ultracam.Microphones
import com.ultracam.R
import com.ultracam.RawCompression
import com.ultracam.camera.COMPRESSIONS
import com.ultracam.camera.isRaw
import com.ultracam.camera.prores
import com.ultracam.camera.videoBitrate
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.dimmed
import com.ultracam.ui.glass.drop
import com.ultracam.ui.glass.fading
import com.ultracam.ui.glass.glass
import com.ultracam.ui.glass.rememberDrop

/** One panel for the choices that make up the format, with what is left on the phone at the bottom. */
@Composable
fun FormatPanel(
    settings: CameraSettings,
    caps: LensCaps,
    secondsLeft: Long,
    modifier: Modifier,
    update: ((CameraSettings) -> CameraSettings) -> Unit,
    onClose: () -> Unit,
) = Panel({ Note(stringResource(R.string.time_fits, durationText(secondsLeft))) }, onClose, modifier, width = FORMAT_WIDTH) {
    FormatChoices(settings, caps, update)
}

/**
 * With PRO every line is always there and in the same place, whatever is chosen: what doesn't go with the rest is only dimmed.
 * Otherwise the menu would jump under the finger.
 */
@Composable
fun FormatChoices(settings: CameraSettings, caps: LensCaps, update: ((CameraSettings) -> CameraSettings) -> Unit) {
    // All kinds of ProRes are one codec here, and the kind is its quality.
    fun shown(codec: Codec) = if (codec.prores == null) codec else Codec.PRORES
    val codecs = caps.codecs.associateWith { stringResource(codecName(it)) }
    Choices(stringResource(R.string.codec), caps.codecs.map(::shown).distinct(), shown(settings.codec), codecs::getValue) { codec ->
        update { if (shown(it.codec) == codec) it else it.copy(codec = codec) }
    }
    if (settings.pro) {
        val quality = stringResource(R.string.quality)
        if (settings.codec.prores != null) {
            val kinds = caps.codecs.filter { it.prores != null }
            val names = kinds.associateWith { stringResource(kindName(it)!!) }
            Choices(quality, kinds, settings.codec, names::getValue) { codec -> update { it.copy(codec = codec) } }
        } else if (caps.compressions.isEmpty()) {
            val rate = if (settings.codec.isRaw) stringResource(R.string.uncompressed)
            else stringResource(R.string.megabits, videoBitrate(settings.codec, settings.size, settings.fps) / 1_000_000)
            Section(quality) { Cell(rate, on = false, Modifier) } // nothing to choose
        } else {
            val names = COMPRESSIONS.associateWith { stringResource(compressionName(it)) }
            Choices(quality, caps.compressions, caps.compression, names::getValue, COMPRESSIONS) { compression -> update { it.copy(compression = compression) } }
        }
        val curves = Curve.entries.associateWith { stringResource(curveName(it)) }
        Choices(stringResource(R.string.curve), caps.curves, if (settings.codec.isRaw) null else caps.curve ?: Curve.REC709, { curves.getValue(it!!) }, Curve.entries) { curve ->
            update { it.copy(curve = curve!!) }
        }
    }
    // RAW in the shape of 4K is a little larger, but it has the same place.
    val sizes = caps.everySize.map { shortSize(it, dualGain = false) }.distinct()
    Choices(stringResource(R.string.size), caps.sizes.map { shortSize(it, dualGain = false) }, shortSize(settings.size, dualGain = false), { it }, sizes) { name ->
        update { it.copy(size = caps.sizes.first { size -> shortSize(size, dualGain = false) == name }) }
    }
    val dcg = @Composable {
        val on = stringResource(R.string.on)
        val off = stringResource(R.string.off)
        val both = listOf(true, false)
        Choices(stringResource(R.string.dcg), if (caps.offersDualGain) both else emptyList(), if (caps.offersDualGain) settings.dualGain else caps.dualGain, { if (it) on else off }, both) { dual ->
            update { it.copy(dualGain = dual) }
        }
    }
    val denoise = @Composable {
        Choices(stringResource(R.string.noise_reduction), caps.noiseReductions, caps.noiseReduction, Int::toString, (0..3).toList()) { level ->
            update { if (it.pro) it.copy(noiseReduction = level) else it.copy(noiseReductionNormal = level) }
        }
    }
    if (settings.pro && LocalLineGap.current < LINE_GAP) {
        // The two shortest share a line on a phone on its side, or the menu would be higher than the screen.
        Row {
            Box(Modifier.weight(2f)) { dcg() }
            Box(Modifier.weight(3f)) { denoise() }
        }
    } else {
        if (settings.pro) dcg()
        denoise()
    }
    Choices(stringResource(R.string.frame_rate), caps.frameRates, settings.fps, Int::toString, caps.everyFrameRate) { fps ->
        // An exposure can't last longer than a frame.
        update { it.copy(fps = fps, shutterNs = it.shutterNs?.coerceAtMost(1_000_000_000L / fps)) }
    }
    if (settings.pro) {
        val names = Microphones.entries.associateWith { stringResource(microphonesName(it)) }
        Choices(stringResource(R.string.microphones), Microphones.entries, settings.microphones, names::getValue) { microphones ->
            update { it.copy(microphones = microphones) }
        }
    }
}

val PANEL_WIDTH = 360.dp

/** On a phone on its side all lines fit only when the codecs and the sizes take fewer of them. */
val FORMAT_WIDTH = 424.dp

/** Choices over a part of the picture. [foot] and the way out are always in view, however far the choices scroll. */
@Composable
fun Panel(
    foot: @Composable BoxScope.() -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
    problem: String? = null,
    onDismiss: () -> Unit = {},
    width: Dp = PANEL_WIDTH,
    content: @Composable ColumnScope.() -> Unit,
) = Column(
    modifier
        // Leaves a part of the picture to see what a choice does.
        .sizeIn(maxWidth = if (GLASS) FORMAT_WIDTH else width, maxHeight = 420.dp)
        .then(if (GLASS) Modifier.padding(Space.s).glass(28.dp, panel = true).clip(Squircle(28.dp)).padding(top = Space.m, bottom = Space.xs) else Modifier.background(Color(0xF0000000)))
        .clickable(null, null) {},
) {
    val scroll = rememberScrollState()
    Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), content = content)
    if (problem != null) Message(problem, onDismiss)
    // The line tells that there is more below.
    Row(
        Modifier.drawBehind { if (scroll.canScrollForward) drawRect(Faint, size = Size(size.width, 1.dp.toPx())) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), content = foot)
        val close = stringResource(R.string.close)
        Box(
            Modifier.size(KEY_SIZE).clickable(role = Role.Button, onClick = onClose).semantics { contentDescription = close },
            Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), null, Modifier.size(20.dp), tint = Engraved)
        }
    }
}

fun curveName(curve: Curve) = when (curve) {
    Curve.OLOG2 -> R.string.olog2
    Curve.LOGC3 -> R.string.logc3
    Curve.REC709 -> R.string.rec709
}

private fun microphonesName(microphones: Microphones) = when (microphones) {
    Microphones.STEREO -> R.string.stereo
    Microphones.RAW -> R.string.untouched
    Microphones.TOP -> R.string.top
    Microphones.BOTTOM -> R.string.bottom
}

internal fun compressionName(compression: RawCompression) = when (compression) {
    RawCompression.LOSSLESS -> R.string.lossless
    RawCompression.DENSE -> R.string.dense
    RawCompression.FINE -> R.string.fine
    RawCompression.SMALL -> R.string.small
}

@Composable
fun Note(text: String) = Text(text, Modifier.padding(start = Space.l))

/** The index mark under what is chosen, switched on or open. */
fun Modifier.marked(on: Boolean) = drawBehind { if (on) indexMark(center.x, Engraved) }

fun DrawScope.indexMark(x: Float, color: Color) {
    val mark = MARK_SIZE.toSize()
    val place = Rect(Offset(x - mark.width / 2, size.height - mark.height), mark)
    if (GLASS) drawPath(squircle(place, mark.width / 2), color) else drawRect(color, place.topLeft, mark)
}

@Composable
fun <T> Choices(name: String, options: List<T>, selected: T, label: (T) -> String, every: List<T> = options, onSelect: (T) -> Unit) {
    val drop = rememberDrop(every.indexOf(selected), every.size, CHOICE_GROWS)
    val lit = animateFloatAsState(if (selected !in every) 0f else if (selected in options) 1f else 0.3f, Motion.smooth(), label = "lit")
    val line = if (GLASS) Modifier.drop(drop, { every.getOrNull(it) in options }, { onSelect(every[it]) }) { place, rests -> chosen(rests * lit.value, place) } else Modifier
    Section(name, line) {
        every.forEachIndexed { i, option ->
            val possible = option in options
            Cell(label(option), if (GLASS) drop.lights(i) else option == selected, Modifier.selectable(option == selected, possible, Role.RadioButton) { onSelect(option) }, possible) { drop.put(i, it, CHOICE_LIES) }
        }
    }
}

/** What a choice has around the shape behind it, and by how much that grows when it becomes a drop. */
internal val CHOICE_LIES = 2.dp
internal val CHOICE_GROWS = 6.dp

/** So much of the flat shape behind what is chosen. */
internal fun DrawScope.chosen(lit: Float, place: Rect = size.toRect().deflate(CHOICE_LIES.toPx())) =
    drawPath(squircle(place, place.minDimension / 2), Color.White, 0.15f * lit)

/**
 * A name and what belongs to it, on as many lines as that needs. On glass both end at [INSET] from the edges, the name on the left and the choices on
 * the right; with [list] they start at the same place on every line instead.
 */
@Composable
fun Section(name: String, line: Modifier = Modifier, list: Boolean = !GLASS, content: @Composable FlowRowScope.() -> Unit) = Row(
    // What belongs together is closer than what doesn't.
    if (GLASS) Modifier.fillMaxWidth().padding(start = INSET, end = INSET - CHOICE_SIDE, bottom = LocalLineGap.current) else Modifier.fillMaxWidth().padding(start = Space.l, end = Space.s),
) {
    Box((if (GLASS) Modifier.widthIn(min = if (list) 72.dp else 0.dp) else Modifier.width(64.dp)).heightIn(min = LINE), Alignment.CenterStart) {
        if (GLASS) Text(name, style = Type.format) else Text(name, color = Faint, style = Type.label)
    }
    FlowRow(Modifier.weight(1f).then(line), if (list) Arrangement.Start else Arrangement.End, content = content)
}

/** Between the lines of a panel on glass. On a phone on its side they have to be closer to all fit. */
internal val LocalLineGap = staticCompositionLocalOf { LINE_GAP }
internal val LINE_GAP = 10.dp

/** From the edges of a menu on glass to what is written on it, and what a choice has beside its text for the shape behind it. */
internal val INSET = 20.dp
internal val CHOICE_SIDE = 9.dp

/** Of choices. On glass they are closer than [KEY_SIZE], because each of them is wide. */
internal val LINE = if (GLASS) 34.dp else KEY_SIZE

/**
 * What [modifier] chooses or switches, with the mark under it. The texts of all lines start at the same place. Where [onPlace] is
 * given, the shape behind it is drawn by who asks.
 */
@Composable
fun Cell(
    text: String, on: Boolean, modifier: Modifier, enabled: Boolean = true, style: TextStyle = Type.choice, onPlace: ((LayoutCoordinates) -> Unit)? = null,
) = Box(
    Modifier
        .then(if (onPlace != null) Modifier.onPlaced(onPlace) else Modifier)
        .sizeIn(minWidth = if (GLASS) 38.dp else KEY_SIZE, minHeight = LINE)
        .then(modifier)
        .then(if (GLASS) Modifier.dimmed(!enabled, 0.3f) else Modifier.alpha(if (enabled) 1f else 0.4f))
        .then(if (GLASS) Modifier.lit(on && onPlace == null).heightIn(min = LINE - 4.dp).padding(horizontal = CHOICE_SIDE) else Modifier.padding(horizontal = Space.s)),
    if (GLASS) Alignment.Center else Alignment.CenterStart,
) {
    if (GLASS) BasicText(text, style = style, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, color = fading(if (on) Hand else Faint))
    else Box(Modifier.heightIn(min = KEY_SIZE).marked(on), Alignment.Center) {
        Text(text, color = if (on) Engraved else Faint, style = style, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

@Composable
private fun Modifier.lit(on: Boolean): Modifier {
    val lit = animateFloatAsState(if (on) 1f else 0f, Motion.smooth(), label = "lit")
    return drawBehind { if (lit.value > 0) chosen(lit.value) }
}
