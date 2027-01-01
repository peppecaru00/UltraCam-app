package com.ultracam.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ultracam.Lens
import com.ultracam.R
import com.ultracam.RecordingStats
import com.ultracam.WhiteBalance
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.swing
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val BASE_HEIGHT = 48.dp

/** As much as the base and the keys above it, which make room for a dial. */
val DIAL_HEIGHT = BASE_HEIGHT + Space.s + KEY_SIZE
private val TICKS_HEIGHT = 20.dp
private val CLICK_WIDTH = 14.dp

/** Far enough apart for five digits on every click. */
internal val ISO_CLICK = 40.dp
internal val SMOOTH_ISO_CLICK = 16.dp
private val DIAL_KEY = DpSize(56.dp, KEY_SIZE)

/**
 * A lens ring seen edge-on: clicks sit at equal angles, so they bunch up towards the edges of the picture.
 * Pushed, it runs on for a moment like a real ring.
 * [snap] stops only on clicks; without it the clicks are felt but any value in between can be set.
 */
@Composable
fun Dial(
    name: String,
    stops: List<Stop>,
    value: Double,
    manual: Boolean,
    snap: Boolean,
    angle: State<Float>,
    readout: (Double) -> String,
    spoken: (Double) -> String,
    side: (Double) -> String?,
    onValue: (Double) -> Unit,
    onAuto: () -> Unit,
    other: DialKey? = null,
    click: Dp = CLICK_WIDTH,
) {
    val turn = rememberDialTurn(stops, value, snap, onValue)
    val shown = turn.shown(value)
    val spokenState = stringResource(if (manual) R.string.state_manual else R.string.state_automatic, spoken(shown))
    val dialName = stringResource(R.string.dial_of, name)
    val markColor = if (manual) Hand else Engraved

    Box(
        Modifier
            .fillMaxWidth()
            .height(DIAL_HEIGHT)
            .turns(turn, click, dialName, spokenState),
    ) {
        Scale(stops, { turn.position }, angle, manual, click, Modifier.fillMaxSize())

        Text(
            readout(shown),
            Modifier
                .align(Alignment.TopCenter)
                .size(170.dp, DIAL_HEIGHT - TICKS_HEIGHT)
                // In line with the keys; on its side it needs all of the height.
                .offset { IntOffset(0, ((Space.s + (DIAL_KEY.height - DIAL_HEIGHT + TICKS_HEIGHT) / 2).toPx() * (1 - sideways(angle.value))).roundToInt()) }
                .padding(vertical = Space.s)
                .upright(angle)
                .clearAndSetSemantics {},
            color = markColor,
            style = Type.readout,
        )
        AutoKey(!manual, angle, onAuto, Modifier.align(Alignment.TopStart))
        if (other != null) OtherKey(other, angle, Modifier.align(Alignment.TopEnd))
        else side(shown)?.let {
            Text(
                it,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(Space.s)
                    .size(DIAL_KEY)
                    .upright(angle)
                    .clearAndSetSemantics {},
                style = Type.value,
            )
        }
    }
}

/** Where a dial with these [stops] stands and what a finger does to it, however it is drawn. */
class DialTurn(val stops: List<Stop>, private val snap: Boolean, value: Double, private val haptics: HapticFeedback) {
    var position by mutableFloatStateOf(positionOf(value, stops))
        private set
    var dragging by mutableStateOf(false)
        private set
    private var click by mutableIntStateOf(position.roundToInt())
    internal var setValue: (Double) -> Unit = {}
    private var speed = 0f
    private var running: Job? = null

    /** [value] comes from the camera, which answers a moment after the finger. */
    fun shown(value: Double) = if (dragging) valueAt(if (snap) click.toFloat() else position, stops) else value

    internal suspend fun goTo(target: Float) = animate(position, target, speed, Motion.smooth()) { at, now ->
        position = at
        speed = now
    }

    internal fun turnTo(target: Float) {
        position = target.coerceIn(0f, stops.lastIndex.toFloat())
        val nearest = position.roundToInt()
        val clicked = nearest != click
        click = nearest
        if (clicked) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        if (clicked || !snap) setValue(valueAt(if (snap) nearest.toFloat() else position, stops))
    }

    internal fun start() {
        running?.cancel()
        speed = 0f
        click = position.roundToInt()
        dragging = true
    }

    /** Runs on from [push], in clicks a second, until the friction stops it, on a click when it has to. */
    internal suspend fun stop(push: Float) = coroutineScope {
        running = launch {
            val still = coroutineContext[MotionDurationScale]?.scaleFactor == 0f
            val end = (position + if (still) 0f else ranOn(push)).coerceIn(0f, stops.lastIndex.toFloat())
            animate(position, if (snap) end.roundToInt().toFloat() else end, push, swing(RUN_SECONDS)) { at, _ -> turnTo(at) }
            dragging = false
        }
    }
}

internal const val RUN_SECONDS = 0.9f

/** How far friction lets something run that is pushed at [speed]. A spring that is let go at this distance slows down just like that. */
internal fun ranOn(speed: Float) = speed * RUN_SECONDS / (2 * PI.toFloat())

@Composable
fun rememberDialTurn(stops: List<Stop>, value: Double, snap: Boolean, onValue: (Double) -> Unit): DialTurn {
    val haptics = LocalHapticFeedback.current
    val turn = remember(stops) { DialTurn(stops, snap, value, haptics) }
    turn.setValue = onValue
    LaunchedEffect(value, stops, turn.dragging) { if (!turn.dragging) turn.goTo(positionOf(value, stops)) }
    return turn
}

/** Lets a finger, or a screen reader, turn the dial. */
@Composable
fun Modifier.turns(turn: DialTurn, clickWidth: Dp, name: String, spoken: String): Modifier {
    val clickPx = with(LocalDensity.current) { clickWidth.toPx() }
    val stops = turn.stops
    return systemGestureExclusion()
        .draggable(
            rememberDraggableState { dx -> turn.turnTo(turn.position - dx / clickPx) },
            Orientation.Horizontal,
            // A finger on the running ring holds it.
            startDragImmediately = turn.dragging,
            onDragStarted = { turn.start() },
            onDragStopped = { turn.stop(-it / clickPx) },
        )
        .semantics {
            contentDescription = name
            stateDescription = spoken
            progressBarRangeInfo =
                ProgressBarRangeInfo(turn.position, 0f..stops.lastIndex.toFloat(), (stops.size - 2).coerceAtLeast(0))
            setProgress { target ->
                turn.setValue(stops[target.roundToInt().coerceIn(0, stops.lastIndex)].value)
                true
            }
        }
}

@Composable
private fun Scale(stops: List<Stop>, position: () -> Float, angle: State<Float>, manual: Boolean, click: Dp, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    // The clicks don't move apart for larger text, so what is engraved on them stays as it is.
    val engraving = with(LocalDensity.current) { Type.scale.copy(fontSize = Type.scale.fontSize.value.dp.toSp(), lineHeight = Type.scale.lineHeight.value.dp.toSp()) }
    val labels: List<TextLayoutResult?> =
        remember(stops, measurer) { stops.map { stop -> stop.label?.let { measurer.measure(it, engraving) } } }
    val engraved = remember(stops) { stops.indices.filter { stops[it].label != null } }
    Canvas(modifier) {
        val radius = size.width / 2
        val turned = sideways(angle.value)
        val gap = Space.xs.toPx()
        fun placeOf(stop: Int) = center.x + radius * sin((stop - position()) * click.toPx() / radius)
        fun length(label: TextLayoutResult) = label.size.width * (1 - turned) + label.size.height * turned
        stops.forEachIndexed { i, stop ->
            val theta = (i - position()) * click.toPx() / radius
            if (abs(theta) >= PI / 2) return@forEachIndexed
            val x = placeOf(i)
            val facing = cos(theta)
            val height = (if (stop.main) 18 else if (stop.label != null) 13 else 8).dp.toPx()
            val width = (if (stop.main) 3 else if (stop.label != null) 2 else 1).dp.toPx() * facing
            val colour = if (stop.best) Best else Engraved
            drawRect(colour, Offset(x - width / 2, size.height - height), Size(width, height), alpha = facing)

            val label = labels[i] ?: return@forEachIndexed
            val top = size.height - TICKS_HEIGHT.toPx() - gap / 2
            val half = (label.size.height * (1 - turned) + label.size.width * turned) / 2
            // On its side the readout needs the middle of the ring, so labels fade out as they pass under it.
            val besideReadout = ((abs(x - center.x) - 24.dp.toPx()) / 8.dp.toPx()).coerceIn(0f, 1f)
            // Then they also stand as high as the keys.
            val besideKeys = ((min(x, size.width - x) - (Space.s + DIAL_KEY.width).toPx() - label.size.height / 2) / 8.dp.toPx()).coerceIn(0f, 1f)
            val clearOfKeys = ((facing - 0.66f) / 0.1f).coerceIn(0f, 1f)
            // Towards the edges the clicks bunch up, and a label gives way to the one nearer to the middle.
            val inner = if (i > position()) engraved.lastOrNull { it < i } else engraved.firstOrNull { it > i }
            val room = inner?.let { abs(x - placeOf(it)) - (length(label) + length(labels[it]!!)) / 2 } ?: gap
            val clearOfLabel = (room / gap).coerceIn(0f, 1f)
            val alpha = clearOfKeys * clearOfLabel * (1 - turned + turned * besideReadout * besideKeys)
            if (alpha > 0f) rotate(angle.value, Offset(x, top - half)) {
                drawText(
                    label,
                    if (stop.main) colour else Faint,
                    Offset(x - label.size.width / 2f, top - half - label.size.height / 2f),
                    alpha,
                )
            }
        }
        val mark = Size(4.dp.toPx(), TICKS_HEIGHT.toPx() + gap / 2)
        drawRect(if (manual) Hand else Engraved, Offset(center.x - mark.width / 2, size.height - mark.height), mark)
    }
}

/** Lit like a key on the camera body while the camera is in charge; an outline when the value is set by hand. */
@Composable
private fun AutoKey(active: Boolean, angle: State<Float>, onClick: () -> Unit, modifier: Modifier) = Box(
    modifier
        .selectable(active, role = Role.RadioButton, onClick = onClick)
        .padding(Space.s)
        .size(DIAL_KEY)
        .then(if (active) Modifier.background(Engraved, plate) else Modifier.border(1.5.dp, Engraved, plate)),
) {
    Text(
        stringResource(R.string.auto),
        Modifier.padding(Space.xs).upright(angle),
        color = if (active) Body else Engraved,
        style = Type.body,
    )
}

/** A second value that belongs to the first one, like tint to temperature. The key brings it onto the ring. */
class DialKey(val name: String, val value: String, val onClick: () -> Unit)

@Composable
private fun OtherKey(key: DialKey, angle: State<Float>, modifier: Modifier) = Box(
    modifier
        .clickable(role = Role.Button, onClick = key.onClick)
        .clearAndSetSemantics {
            contentDescription = key.name
            stateDescription = key.value
        }
        .padding(Space.s)
        .size(DIAL_KEY)
        .border(1.5.dp, Engraved, plate),
) {
    Column(Modifier.padding(Space.xs).upright(angle), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(key.value, color = Hand, style = Type.format.copy(fontSize = 14.sp, lineHeight = 16.sp))
        Text(key.name, color = Faint, style = Type.narrow.copy(lineHeight = 14.sp))
    }
}

internal val whiteBalances = listOf(
    Triple(WhiteBalance.AUTO, R.string.wb_auto, R.drawable.wb_auto),
    Triple(WhiteBalance.LOCKED, R.string.wb_locked, R.drawable.wb_locked),
    Triple(WhiteBalance.DAYLIGHT, R.string.wb_daylight, R.drawable.wb_daylight),
    Triple(WhiteBalance.CLOUDY, R.string.wb_cloudy, R.drawable.wb_cloudy),
    Triple(WhiteBalance.TUNGSTEN, R.string.wb_tungsten, R.drawable.wb_tungsten),
    Triple(WhiteBalance.FLUORESCENT, R.string.wb_fluorescent, R.drawable.wb_fluorescent),
    Triple(WhiteBalance.KELVIN, R.string.wb_kelvin, R.drawable.wb_kelvin),
)

fun whiteBalanceName(whiteBalance: WhiteBalance) = whiteBalances.first { it.first == whiteBalance }.second
fun whiteBalanceIcon(whiteBalance: WhiteBalance) = whiteBalances.first { it.first == whiteBalance }.third

@Composable
fun WhiteBalanceRow(selected: WhiteBalance, kelvin: Boolean, angle: State<Float>, onSelect: (WhiteBalance) -> Unit) {
    val offered = whiteBalances.filter { kelvin || it.first != WhiteBalance.KELVIN }
    val index = offered.indexOfFirst { it.first == selected }
    MarkedRow(offered.size, index, if (selected == WhiteBalance.AUTO) Engraved else Hand, Modifier.height(DIAL_HEIGHT)) {
        offered.forEach { (choice, name, icon) ->
            val color = if (choice != selected) Faint else if (choice == WhiteBalance.AUTO) Engraved else Hand
            Box(
                Modifier
                    .weight(1f)
                    .height(DIAL_HEIGHT)
                    .selectable(choice == selected, role = Role.RadioButton) { onSelect(choice) }
                    .padding(bottom = MARK_SIZE.height),
            ) {
                Column(
                    Modifier.upright(angle),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(icon), null, Modifier.size(24.dp), tint = color)
                    Text(stringResource(name), Modifier.padding(top = Space.xs), color = color, style = if (kelvin) Type.narrowest else Type.narrow)
                }
            }
        }
    }
}

@Composable
fun LensRing(lenses: List<Lens>, selected: Lens?, enabled: Boolean, angle: State<Float>, modifier: Modifier, onSelect: (Lens) -> Unit) {
    val ordered = remember(lenses) { lenses.sortedWith(compareBy({ it.front }, { it.equivalentMm })) }
    MarkedRow(ordered.size, ordered.indexOf(selected), Engraved, modifier.height(BASE_HEIGHT).alpha(if (enabled) 1f else 0.4f)) {
        ordered.forEach { lens ->
            val current = lens == selected
            val description = stringResource(
                if (lens.front) R.string.lens_front_description else R.string.lens_description, lens.equivalentMm,
            )
            Box(
                Modifier
                    .weight(1f)
                    .height(BASE_HEIGHT)
                    .selectable(current, enabled, Role.RadioButton) { onSelect(lens) }
                    .semantics { contentDescription = description }
                    .padding(bottom = MARK_SIZE.height),
            ) {
                Column(Modifier.upright(angle).clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                    val color = if (current) Engraved else Faint
                    Text(lens.equivalentMm.toString(), color = color, style = Type.value)
                    Text(
                        stringResource(if (lens.front) R.string.lens_front else R.string.lens_mm),
                        color = color,
                        style = Type.label.copy(lineHeight = 14.sp),
                    )
                }
            }
        }
    }
}

/** Equal cells with the ring's index mark sliding under the chosen one. */
@Composable
private fun MarkedRow(
    count: Int,
    selected: Int,
    color: Color,
    modifier: Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val at by animateFloatAsState(selected.toFloat(), label = "index mark")
    Row(
        modifier.fillMaxWidth().drawBehind { if (selected >= 0) indexMark(size.width / count * (at + 0.5f), color) },
        content = content,
    )
}

private const val TRACE_STEP_MS = 80L

/**
 * While recording the ring becomes a tape: sound height runs past, one bar per step, and a full-height bar with a
 * notch marks the moment frames were dropped. A still tape means nothing is being recorded.
 */
@Composable
fun SoundTape(stats: RecordingStats, angle: State<Float>, modifier: Modifier = Modifier) {
    val latest by rememberUpdatedState(stats)
    val levels = remember { FloatArray(160) }
    val drops = remember { BooleanArray(160) }
    var step by remember { mutableIntStateOf(0) }
    var still by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        still = currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f
        var dropped = latest.dropped
        while (true) {
            val slot = (step + 1) % levels.size
            levels[slot] = soundLevel((latest.sound.maxOrNull() ?: 0f))
            drops[slot] = latest.dropped > dropped
            dropped = latest.dropped
            step++
            delay(TRACE_STEP_MS)
        }
    }
    val description = stringResource(R.string.sound_level, (soundLevel(stats.sound.maxOrNull() ?: 0f) * 100).roundToInt())
    Row(
        modifier.fillMaxWidth().height(BASE_HEIGHT).background(Band).semantics(mergeDescendants = true) { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.sound),
            Modifier.size(64.dp, BASE_HEIGHT).upright(angle).clearAndSetSemantics {},
            color = Faint,
            style = Type.label,
        )
        Canvas(Modifier.weight(1f).height(BASE_HEIGHT).padding(end = Space.s)) {
            val now = step
            val full = size.height - 12.dp.toPx()
            val bar = 2.dp.toPx()
            if (still) {
                val level = levels[now % levels.size]
                drawRect(Faint, Offset(0f, center.y - 1.dp.toPx()), Size(size.width, bar))
                drawRect(Engraved, Offset(0f, center.y - 6.dp.toPx()), Size(size.width * level, 12.dp.toPx()))
                return@Canvas
            }
            val pitch = 4.dp.toPx()
            val visible = minOf((size.width / pitch).toInt(), levels.size - 1, now)
            for (age in 0 until visible) {
                val slot = (now - age).mod(levels.size)
                val x = size.width - age * pitch - bar
                if (drops[slot]) {
                    drawRect(Engraved, Offset(x - bar / 2, 0f), Size(bar * 2, size.height))
                } else {
                    val height = (full * levels[slot]).coerceAtLeast(bar)
                    val fade = if (age == 0) 1f else 0.75f
                    drawRect(Engraved, Offset(x, center.y - height / 2), Size(bar, height), alpha = fade)
                }
            }
        }
    }
}
