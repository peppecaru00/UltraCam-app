package com.ultracam.ui.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.Aid
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.FocusArea
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.LensCaps
import com.ultracam.R
import com.ultracam.SHADED_AIDS
import com.ultracam.WhiteBalance
import com.ultracam.Zoom
import com.ultracam.look.LOGS
import com.ultracam.look.Luts
import com.ultracam.ui.Best
import com.ultracam.ui.Body
import com.ultracam.ui.CHOICE_GROWS
import com.ultracam.ui.CHOICE_LIES
import com.ultracam.ui.CHOICE_SIDE
import com.ultracam.ui.Cell
import com.ultracam.ui.Choices
import com.ultracam.ui.Engraved
import com.ultracam.ui.Faint
import com.ultracam.ui.FollowChoices
import com.ultracam.ui.FormatChoices
import com.ultracam.ui.Hand
import com.ultracam.ui.INSET
import com.ultracam.ui.ISO_CLICK
import com.ultracam.ui.KEY_SIZE
import com.ultracam.ui.LutShelf
import com.ultracam.ui.Message
import com.ultracam.ui.SMOOTH_ISO_CLICK
import com.ultracam.ui.Space
import com.ultracam.ui.Tip
import com.ultracam.ui.chosen
import com.ultracam.ui.Stop
import com.ultracam.ui.TINT_STOPS
import com.ultracam.ui.Type
import com.ultracam.ui.curveName
import com.ultracam.ui.durationText
import com.ultracam.ui.focusStops
import com.ultracam.ui.formatAngle
import com.ultracam.ui.formatFocus
import com.ultracam.ui.formatShutter
import com.ultracam.ui.isoStops
import com.ultracam.ui.kelvinStops
import com.ultracam.ui.rememberDialTurn
import com.ultracam.ui.roundIso
import com.ultracam.ui.shutterAngle
import com.ultracam.ui.shutterStops
import com.ultracam.ui.signed
import com.ultracam.ui.stabilizationName
import com.ultracam.ui.turns
import com.ultracam.ui.upright
import com.ultracam.ui.whiteBalanceIcon
import com.ultracam.ui.whiteBalanceName
import com.ultracam.ui.whiteBalances
import com.ultracam.ui.zoomStops
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** What can be open over the picture. [FOCUS] is only a small pill, [LOOK] takes the place of [CONTROLS], and the dials share one panel. */
internal enum class Sheet(val dial: Boolean = false) {
    NONE, FORMAT, CONTROLS, LOOK, FOCUS, SHUTTER(true), ISO(true), WHITE_BALANCE(true)
}

/** Whether there is anything to choose on it. Without PRO there are no dials. */
internal fun LensCaps.offers(sheet: Sheet, pro: Boolean) = when (sheet) {
    Sheet.SHUTTER, Sheet.ISO, Sheet.WHITE_BALANCE -> pro
    Sheet.FOCUS -> pro && nearestFocus > 0f
    Sheet.LOOK -> hasLook
    else -> true
}

private val SHEET_CORNER = 34.dp
private val NOTHING = GenericShape { _, _ -> }

/** The glass of the [Sheets] that open out of [door]: it melts out of that key and back into it. */
@Stable
internal class SheetGlass(val door: Door, density: Density) {
    /** Where the key is, or will be when this has become it again. */
    var home by mutableStateOf(Rect.Zero)
    val pour = Pour(SHEET_CORNER, density) { home }.also { door.pour = it }

    /** Goes to 0 when something else opens before this has become the key again. */
    val seen = Animatable(1f)

    /** Whether it is still so large that the keys can't come back. The small pill for focus never is. */
    val covers get() = pour.there.value > 0.7f && (pour.goal?.height ?: 0f) > 2 * home.height

    /** Whether it goes instead of becoming the key again. */
    var leaves = false

    val pane = pour.pane({ door.pane?.touched?.invoke() ?: 0f }, { door.pane?.lifted?.invoke() ?: 0f }, { seen.value * if (leaves) pour.there.value.coerceIn(0f, 1f) else 1f })
}

/**
 * One piece of glass for everything that opens out of one key. It pours out of that, flows from the shape of one sheet into that of the next, and ends as the
 * key again, which is at [home] then, or goes when something else opens meanwhile, [aside] from this. What is on a sheet grows with the glass, because it gets
 * [content]'s modifier.
 */
@Composable
internal fun Sheets(open: Sheet, aside: Boolean, home: Rect, moving: SheetGlass, content: @Composable BoxScope.(Sheet, Modifier) -> Unit) {
    val current by rememberUpdatedState(open)
    val scope = rememberCoroutineScope()
    val pour = moving.pour
    val closed = open == Sheet.NONE
    SideEffect { moving.home = home }
    // Not in the effect's own scope: what is stopped from there would lose its speed, and here it only gets another goal.
    LaunchedEffect(closed) { if (!closed || pour.there.value > 0f) scope.launch { pour.run(!closed) } }
    LaunchedEffect(aside) { moving.seen.animateTo(if (aside) 0f else 1f, Motion.away()) }
    GlassPane(moving.pane)
    Changing(open, Modifier.fillMaxSize(), key = { if (it.dial) "dial" else it.name }) { sheet, there ->
        var place by remember { mutableStateOf(Rect.Zero) }
        // What the drop itself brings comes and goes with that, and what follows on it by itself.
        var first by remember { mutableStateOf(pour.there.value < 0.5f) }
        SideEffect { if (current != sheet && current != Sheet.NONE) first = false }
        fun shown() = if (first) 1f else seen(there.value)
        Box(Modifier.fillMaxSize()) {
            if (sheet != Sheet.NONE) content(
                sheet,
                Modifier
                    .onGloballyPositioned {
                        place = it.place()
                        if (current != Sheet.NONE && current.name == sheet.name) pour.put(place, scope)
                    }
                    // A finger on a dial turns it, wherever it goes.
                    .then(if (sheet.dial) Modifier else Modifier.pulls(pour))
                    .graphicsLayer {
                        // Nobody sees it any more, and a tap is meant for the key below it.
                        clip = current != sheet && pour.written.value * shown() == 0f
                        if (clip) shape = NOTHING
                    }
                    .poured(pour, { place }, ::shown)
                    // What goes changes nothing any more.
                    .pointerInput(sheet) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { if (current != sheet) it.consume() } } }
                    // Only outside of it a tap closes.
                    .clickable(null, null) {},
            )
        }
    }
}

@Composable
internal fun FormatSheet(settings: CameraSettings, caps: LensCaps, secondsLeft: Long, modifier: Modifier, update: ((CameraSettings) -> CameraSettings) -> Unit) =
    Column(modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = Space.l)) {
        FormatChoices(settings, caps, update)
        Text(
            stringResource(R.string.time_fits, durationText(secondsLeft)), Modifier.fillMaxWidth().padding(start = INSET, end = INSET, bottom = Space.l), color = Faint, style = Type.label, textAlign = TextAlign.Center,
        )
    }

// region LUTs

/** All looks in one line, so that the picture they are judged by stays free. Above them is what else can be done with the chosen one. */
@Composable
internal fun LookSheet(
    settings: CameraSettings, caps: LensCaps, luts: Luts, shelf: LutShelf, recording: Boolean, modifier: Modifier, update: ((CameraSettings) -> CameraSettings) -> Unit,
) = Column(modifier.fillMaxWidth().padding(top = Space.s)) {
    val names = luts.curves.collectAsStateWithLifecycle().value.keys
    val look = settings.look
    var removing by remember(look) { mutableStateOf(false) }
    shelf.problem?.let { Box(Modifier.padding(Space.s)) { Message(it, shelf::forgetProblem) } }
    Swap(shelf.asked ?: (removing && !recording)) { asks ->
        Row(Modifier.fillMaxWidth().height(KEY_SIZE).padding(start = INSET), verticalAlignment = Alignment.CenterVertically) {
            if (asks is String) {
                Text(stringResource(R.string.lut_made_for, asks), Modifier.weight(1f), style = Type.format, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                for (curve in LOGS) Answer(stringResource(curveName(curve)), Hand) { shelf.answer(curve) }
            } else if (asks == true) {
                Text(stringResource(R.string.remove_lut, look), Modifier.weight(1f), style = Type.format, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Answer(stringResource(R.string.keep), Engraved) { removing = false }
                Answer(stringResource(R.string.remove), Hand) { shelf.remove(look) }
            } else {
                Text(stringResource(R.string.lut), Modifier.padding(end = Space.s), style = Type.format)
                // The file picker would end the clip.
                if (!recording) {
                    Small(R.drawable.ic_add, stringResource(if (shelf.adding) R.string.adding_lut else R.string.add_lut), !shelf.adding, shelf.pick)
                    if (look in names) Small(R.drawable.gl_delete, stringResource(R.string.remove_lut, look)) { removing = true }
                }
                Spacer(Modifier.weight(1f))
                val burn = stringResource(R.string.burn_in)
                Sliding(caps.burnt != null, burn, Modifier.fillMaxHeight().padding(end = INSET), enabled = look != LOOK_NONE && !recording, onChange = { on -> update { it.copy(burn = on) } }) { face ->
                    Row(Modifier.fillMaxHeight(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        Text(burn, style = Type.format)
                        face()
                    }
                }
            }
        }
    }
    val all = listOf(LOOK_NONE, LOOK_REC709) + names
    // A look that is in the clip stays until that ends.
    val possible = !recording || caps.burnt == null
    val drop = rememberDrop(all.indexOf(look), all.size, CHOICE_GROWS)
    val line = rememberScrollState()
    val side = INSET - CHOICE_SIDE
    val before = with(LocalDensity.current) { side.toPx() }
    val end = before - with(LocalDensity.current) { CHOICE_GROWS.toPx() }
    SideEffect { drop.seen = { (line.value - before + end)..(line.value - before + line.viewportSize - end) } }
    // The chosen one is in the middle, so that the next ones are seen on both sides.
    val place = drop.places[all.indexOf(look)]
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(place, line.viewportSize) {
        val to = before + (place ?: return@LaunchedEffect).center.x - line.viewportSize / 2
        if (shown) line.animateScrollTo(to.roundToInt(), swing(GLIDES)) else line.scrollTo(to.roundToInt())
        shown = true
    }
    // So is one that was refused, with why above it.
    var refused by remember { mutableIntStateOf(-1) }
    shelf.refused?.let { refused = all.indexOf(it) }
    val there = drop.places[refused].takeIf { shelf.refused != null }
    LaunchedEffect(there) { if (there != null) line.animateScrollTo((before + there.center.x - line.viewportSize / 2).roundToInt(), swing(GLIDES)) }
    Box {
        Row(
            Modifier.fillMaxWidth().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                // The corners of the glass are round. Where the line ends there is nothing to hide, and a drop needs the room.
                val soft = before / size.width
                fun end(more: Int) = Color.Black.copy(alpha = 1 - (more / before).coerceIn(0f, 1f))
                drawRect(Brush.horizontalGradient(0f to end(line.value), soft to Color.Black, 1 - soft to Color.Black, 1f to end(line.maxValue - line.value)), blendMode = BlendMode.DstIn)
            }.horizontalScroll(line).padding(start = side, top = Space.m, end = side, bottom = Space.l)
                .drop(drop, { possible && all.getOrNull(it)?.let(shelf::fits) == true }, { shelf.choose(all[it]) }, slides = line.maxValue > 0) { at, rests -> if (look in all) chosen(rests, at) },
        ) {
            all.forEachIndexed { i, name ->
                Cell(
                    if (name == LOOK_NONE) stringResource(R.string.look_none) else name, drop.lights(i),
                    // One name alone would fill the line. The gallery has all of it.
                    Modifier.widthIn(max = 168.dp).selectable(name == look, possible, Role.RadioButton) { shelf.choose(name) }, (possible || name == look) && !shelf.refuses(name),
                ) { drop.put(i, it, CHOICE_LIES) }
            }
        }
        Tip(shelf.tip(), Space.m) { room, half ->
            val edge = half + before.roundToInt()
            (before + (drop.places[refused]?.center?.x ?: 0f) - line.value).roundToInt().coerceIn(edge, room - edge)
        }
    }
}

@Composable
private fun Small(icon: Int, name: String, enabled: Boolean = true, onClick: () -> Unit) =
    Box(Modifier.size(KEY_SIZE).clickable(enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = name }.dimmed(!enabled, 0.3f), Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(22.dp))
    }

@Composable
private fun Answer(text: String, colour: Color, onClick: () -> Unit) =
    Box(Modifier.height(KEY_SIZE).clickable(role = Role.Button, onClick = onClick).padding(horizontal = Space.l), Alignment.Center) { Text(text, color = colour, style = Type.format) }

// endregion

// region Focus

/** Where focus is, or null when it is set by hand, with its name and icon. */
internal val focusModes = listOf(
    Triple(FocusArea.AUTO, R.string.auto, R.drawable.gl_focus_auto),
    Triple(FocusArea.CENTRE, R.string.focus_centre, R.drawable.gl_focus_centre),
    Triple(FocusArea.SPOT, R.string.focus_spot, R.drawable.gl_focus_spot),
    Triple(null, R.string.focus_manual, R.drawable.gl_focus_manual),
)

/** Which of [focusModes] it is. */
internal fun focusMode(settings: CameraSettings, caps: LensCaps) = caps.area.takeIf { settings.focus == null }

@Composable
internal fun FocusSheet(mode: FocusArea?, angle: State<Float>, modifier: Modifier, onSelect: (FocusArea?) -> Unit) {
    val gliding = rememberGliding()
    Row(modifier.glides(gliding).padding(horizontal = 10.dp), Arrangement.SpaceEvenly) {
        for ((choice, name, icon) in focusModes) Named(choice == mode, stringResource(name), icon, angle, gliding, Modifier.size(60.dp, FOCUS_CHOICE)) { onSelect(choice) }
    }
}

internal val FOCUS_CHOICE = 54.dp

/** The distance to focus on under a needle, from one side of the screen to the other. */
@Composable
internal fun FocusScale(focus: Float, caps: LensCaps, angle: State<Float>, modifier: Modifier, update: ((CameraSettings) -> CameraSettings) -> Unit) =
    ScalePane(modifier) {
        // Not snapped: with a long lens the sharp distance is almost always between two clicks.
        Scale(
            stringResource(R.string.focus), remember(caps.nearestFocus) { focusStops(caps.nearestFocus) }, focus.toDouble(), manual = true, snap = false, angle,
            spoken = { formatFocus(it.toFloat(), fine = true) }, onValue = { dioptres -> update { it.copy(focus = dioptres.toFloat()) } }, Modifier.fillMaxSize(),
        )
    }

internal val FOCUS_SCALE = 64.dp

/** What a scale lies on: glass for as long as a finger is there, whatever that does. */
@Composable
private fun ScalePane(modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Box(
        modifier.fillMaxWidth().height(FOCUS_SCALE).pointerInput(touches) {
            awaitEachGesture {
                val press = PressInteraction.Press(awaitFirstDown(requireUnconsumed = false).position)
                touches.tryEmit(press)
                try {
                    do {
                        val down = awaitPointerEvent().changes.any { it.pressed }
                    } while (down)
                } finally {
                    touches.tryEmit(PressInteraction.Release(press))
                }
            }
        }.glass(WHEEL_CORNER, touched, flat = true).swells(touched, 0.02f).padding(bottom = 3.dp),
        content = content,
    )
}

/** The curve then takes all of the height, but as a squircle and not as half a circle. */
private val WHEEL_CORNER = 20.dp

/** How far the picture is zoomed, from the widest lens to beyond the longest. A finger on it already gets the next lens ready with [onZoom]. */
@Composable
internal fun ZoomScale(zoom: Zoom, angle: State<Float>, modifier: Modifier, onZoom: (Float) -> Unit) {
    val here = rememberUpdatedState(zoom.mm)
    ScalePane(
        modifier.pointerInput(onZoom) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                onZoom(here.value)
            }
        },
    ) {
        val spoken = stringResource(R.string.zoom_value)
        Scale(
            stringResource(R.string.zoom), remember(zoom.lenses, zoom.range) { zoomStops(zoom.lenses.map { it.equivalentMm }, zoom.range.endInclusive.roundToInt()) }, zoom.mm.toDouble(), manual = true, snap = false, angle,
            spoken = { spoken.format(it.roundToInt()) }, onValue = { onZoom(it.toFloat()) }, Modifier.fillMaxSize(), ZOOM_CLICK,
        )
    }
}

private val ZOOM_CLICK = 10.dp

// endregion

// region Controls

/** What isn't on [ValueStrip], as round keys with their names below. Yellow is what was set by hand or switched on. */
@Composable
internal fun ControlsSheet(
    settings: CameraSettings, caps: LensCaps, recording: Boolean, modifier: Modifier,
    update: ((CameraSettings) -> CameraSettings) -> Unit, onOpen: (Sheet) -> Unit,
) {
    val on = stringResource(R.string.on)
    val off = stringResource(R.string.off)
    val scroll = rememberScrollState()
    // On a menu that is too high for the screen a finger scrolls instead.
    val gliding = rememberGliding { scroll.maxValue == 0 }
    val tiles = buildList<@Composable (Modifier) -> Unit> {
        if (caps.hasLook) add { place ->
            Tile(
                stringResource(R.string.lut), if (settings.look == LOOK_NONE) stringResource(R.string.look_none) else settings.look, settings.look != LOOK_REC709, gliding, place,
                onClick = { onOpen(Sheet.LOOK) },
            ) { colour -> Icon(painterResource(R.drawable.gl_look), colour, null, Modifier.size(25.dp)) }
        }
        if (caps.hasTorch) add { place ->
            Tile(
                stringResource(R.string.torch), if (settings.torch) on else off, settings.torch, gliding, place, Role.Switch,
                onClick = { update { it.copy(torch = !it.torch) } },
            ) { colour -> Icon(painterResource(R.drawable.gl_torch), colour, null, Modifier.size(25.dp)) }
        }
        for ((aid, name, icon) in aids) if (settings.pro || aid !in SHADED_AIDS) add { place ->
            val value = aid in settings.aids
            Tile(stringResource(name), if (value) on else off, value, gliding, place, Role.Switch, onClick = { update { it.toggled(aid) } }) { colour ->
                if (icon == null) FalseColourIcon(value, Modifier.size(24.dp)) else Icon(painterResource(icon), colour, null, Modifier.size(25.dp))
            }
        }
    }
    Column(modifier.widthIn(max = 480.dp).fillMaxWidth().glides(gliding).verticalScroll(scroll).padding(top = INSET, bottom = INSET - TILE_GAP)) {
        // The outer keys are as far from the edges as the texts of the lines below.
        for (line in tiles.chunked(4)) Row(Modifier.fillMaxWidth().padding(start = INSET, end = INSET, bottom = TILE_GAP), Arrangement.SpaceBetween) {
            for (tile in line) tile(Modifier.width(TILE))
            repeat(4 - line.size) { Spacer(Modifier.width(TILE)) }
        }
        FollowChoices(caps, update)
        // Each one starts the camera anew, so it is chosen at once and not step by step.
        if (caps.stabilizations.size > 1) {
            val names = caps.stabilizations.associateWith { stringResource(stabilizationName(it)) }
            Choices(stringResource(R.string.stabilization), if (recording) emptyList() else caps.stabilizations, caps.stabilization, names::getValue, caps.stabilizations) { chosen ->
                update { it.copy(stabilization = chosen) }
            }
        }
    }
}

private val TILE = 56.dp
private val TILE_GAP = 14.dp

private val aids = listOf(
    Triple(Aid.FALSE_COLOUR, R.string.false_colour, null),
    Triple(Aid.PEAKING, R.string.peaking, R.drawable.gl_peaking),
    Triple(Aid.GRID, R.string.grid, R.drawable.gl_grid),
)

@Composable
private fun Tile(
    name: String, value: String, on: Boolean, gliding: Gliding, modifier: Modifier, role: Role = Role.Button, enabled: Boolean = true, onClick: () -> Unit,
    face: @Composable (ColorProducer) -> Unit,
) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    val disc = remember { arrayOf<LayoutCoordinates?>(null) }
    Box(
        modifier.glide(gliding, name, 0.dp, onClick, disc).clickable(touches, null, enabled, role = role, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = name
                stateDescription = value
            }
            .dimmed(!enabled, 0.4f),
    ) {
        Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            Box(
                Modifier.onPlaced { disc[0] = it }.size(TILE).swells(touched, 0.08f).drawBehind {
                    drawCircle(Color.Black, alpha = 0.38f)
                    drawCircle(Color.White, alpha = 0.16f * touched.value.coerceIn(0f, 1f))
                },
                Alignment.Center,
            ) { face(fading(if (on) Hand else Engraved)) }
            Fitting(name, 78.dp, Type.narrow, { Engraved })
        }
    }
}

/** One line that gets smaller when large text would not fit. It may be wider than what it belongs to. */
@Composable
private fun Fitting(text: String, width: Dp, style: TextStyle, colour: ColorProducer) = BasicText(
    text, Modifier.requiredWidthIn(max = width), style, softWrap = false, maxLines = 1, color = colour, autoSize = TextAutoSize.StepBased(7.sp, style.fontSize),
)

// endregion

// region Dials

private class DialFace(val sheet: Sheet, val name: String, val short: String, val value: String, val manual: Boolean, val icon: Int? = null, val lit: Boolean = manual)

/** What is set by hand with PRO, as it is now, and last how to focus. */
@Composable
private fun dials(settings: CameraSettings, caps: LensCaps, now: State<CameraState>): List<DialFace> = buildList {
    val live = now.value.live
    val none = stringResource(R.string.no_value)
    val shutter = stringResource(R.string.shutter)
    add(DialFace(Sheet.SHUTTER, shutter, shutter, (settings.shutterNs ?: live?.shutterNs)?.let(::formatShutter) ?: none, settings.shutterNs != null))
    val iso = stringResource(R.string.iso)
    add(DialFace(Sheet.ISO, iso, iso, (settings.iso ?: live?.iso)?.toString() ?: none, settings.iso != null))
    val white = settings.whiteBalance
    val kelvin = white == WhiteBalance.KELVIN
    add(
        DialFace(
            Sheet.WHITE_BALANCE, stringResource(R.string.white_balance), stringResource(R.string.white_balance_short),
            if (kelvin) stringResource(R.string.kelvin_value, settings.kelvin) else stringResource(whiteBalanceName(white)), white != WhiteBalance.AUTO,
            whiteBalanceIcon(white).takeIf { !kelvin && white != WhiteBalance.AUTO },
        ),
    )
    val focus = stringResource(R.string.focus)
    val mode = focusMode(settings, caps)
    val how = settings.focus?.let { formatFocus(it) } ?: stringResource(focusModes.first { it.first == mode }.second)
    if (caps.offers(Sheet.FOCUS, settings.pro)) add(DialFace(Sheet.FOCUS, focus, focus, how, settings.focus != null, lit = mode != FocusArea.AUTO))
}

/** Shutter, ISO, white balance and focus as they are now, always in view. The dials grow out of it, which is [door]. */
@Composable
internal fun ValueStrip(settings: CameraSettings, caps: LensCaps, now: State<CameraState>, angle: State<Float>, aside: Boolean, door: Door, modifier: Modifier, onOpen: (Sheet) -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Row(modifier.widthIn(max = 480.dp).glass(touched = touched, flat = true, door = door).swells(touched, 0.02f).padding(horizontal = Space.s)) {
        // Below each other the values would be far apart, and reach under the messages.
        for (dial in dials(settings, caps, now)) key(dial.sheet) {
            DialValue(dial, angle, (if (aside) Modifier.width(56.dp) else Modifier.weight(1f)).height(46.dp).clickable(touches, null, role = Role.Button) { onOpen(dial.sheet) })
        }
    }
}

/** What it is and how it stands, yellow when set by hand. */
@Composable
private fun DialValue(dial: DialFace, angle: State<Float>, modifier: Modifier) {
    val spoken = stringResource(if (dial.manual) R.string.state_manual else R.string.state_automatic, dial.value)
    val colour = fading(if (dial.lit) Hand else Engraved)
    Box(
        modifier.clearAndSetSemantics {
            contentDescription = dial.name
            stateDescription = spoken
        }.padding(horizontal = Space.xs, vertical = 5.dp),
    ) {
        Column(Modifier.upright(angle), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(dial.short, color = Faint, style = Type.small)
            if (dial.icon != null) Icon(painterResource(dial.icon), colour, null, Modifier.size(20.dp))
            else BasicText(dial.value, style = Type.format, maxLines = 1, color = colour)
        }
    }
}

/** The dial of one value under all of them, so that going from one to the next is one tap. */
@Composable
internal fun DialSheet(
    sheet: Sheet, settings: CameraSettings, caps: LensCaps, now: State<CameraState>, angle: State<Float>, modifier: Modifier,
    update: ((CameraSettings) -> CameraSettings) -> Unit, onOpen: (Sheet) -> Unit,
) = Column(modifier.fillMaxWidth().padding(horizontal = Space.s, vertical = 10.dp)) {
    Row(Modifier.padding(horizontal = Space.xs)) {
        for (dial in dials(settings, caps, now)) {
            val open = dial.sheet == sheet
            DialValue(
                dial, angle,
                Modifier.weight(1f).height(52.dp).selectable(open, remember { MutableInteractionSource() }, null, role = Role.Tab) { onOpen(dial.sheet) }
                    .dimmed(!open, 0.5f),
            )
        }
    }
    val kelvin = settings.whiteBalance == WhiteBalance.KELVIN && caps.kelvinRange != null
    Swap(sheet to (sheet == Sheet.WHITE_BALANCE && kelvin), Modifier.padding(top = Space.s).height(64.dp)) { (shown, byKelvin) ->
        when (shown) {
            Sheet.SHUTTER -> {
                val stops = remember(caps, settings.fps) { shutterStops(caps.shutterRangeNs, settings.fps) }
                val turn = { ns: Double -> formatAngle(shutterAngle(ns.toLong(), settings.fps)) }
                val spoken = stringResource(R.string.shutter_value)
                val value = settings.shutterNs?.toDouble() ?: now.value.live?.shutterNs?.toDouble() ?: stops.first().value
                Dial(
                    stringResource(R.string.shutter), stops, value, settings.shutterNs != null, snap = true, angle,
                    spoken = { spoken.format(formatShutter(it.toLong()), turn(it)) }, onValue = { ns -> update { it.copy(shutterNs = ns.toLong()) } },
                    onAuto = { update { it.copy(shutterNs = null) } },
                ) { Text(turn(value), Modifier.fillMaxSize().upright(angle).clearAndSetSemantics {}, style = Type.format) }
            }

            Sheet.ISO -> {
                val best = stringResource(R.string.iso_best)
                val smooth = settings.isoSmooth
                Dial(
                    stringResource(R.string.iso), remember(caps.isoRange, caps.bestIsos, smooth) { isoStops(caps.isoRange, caps.bestIsos, smooth) }, (settings.iso ?: now.value.live?.iso ?: caps.isoRange.first).toDouble(),
                    settings.iso != null, snap = !smooth, angle, spoken = { value -> roundIso(value).let { if (it in caps.bestIsos) best.format(it) else "$it" } },
                    onValue = { iso -> update { it.copy(iso = roundIso(iso)) } }, onAuto = { update { it.copy(iso = null) } }, click = if (smooth) SMOOTH_ISO_CLICK else ISO_CLICK,
                ) { SmoothKey(smooth, angle) { on -> update { it.copy(isoSmooth = on) } } }
            }

            Sheet.WHITE_BALANCE -> {
                val range = caps.kelvinRange
                if (byKelvin && range != null) KelvinDial(settings, range, angle, update)
                else WhiteBalances(settings.whiteBalance, range != null, angle) { choice -> update { it.copy(whiteBalance = choice) } }
            }

            else -> Unit
        }
    }
}

/** A [Scale] between the key back to automatic and [side]. */
@Composable
private fun Dial(
    name: String, stops: List<Stop>, value: Double, manual: Boolean, snap: Boolean, angle: State<Float>, spoken: (Double) -> String, onValue: (Double) -> Unit,
    onAuto: () -> Unit, click: Dp = CLICK, side: @Composable BoxScope.() -> Unit = {},
) = Row(Modifier.fillMaxSize().padding(horizontal = Space.s), verticalAlignment = Alignment.CenterVertically) {
    AutoKey(!manual, angle, onAuto)
    // One dial takes the place of another, also when only its steps change.
    Swap(Triple(stops, snap, click), Modifier.weight(1f).fillMaxHeight()) { (steps, snaps, room) -> Scale(name, steps, value, manual, snaps, angle, spoken, onValue, Modifier.fillMaxSize(), room) }
    Box(Modifier.size(56.dp, 48.dp), Alignment.Center, content = side)
}

/** A wheel seen from its edge, under a needle: towards the sides it turns away, gets out of focus and goes behind. */
@Composable
private fun Scale(
    name: String, stops: List<Stop>, value: Double, manual: Boolean, snap: Boolean, angle: State<Float>, spoken: (Double) -> String, onValue: (Double) -> Unit,
    modifier: Modifier, click: Dp = CLICK,
) {
    val turn = rememberDialTurn(stops, value, snap, onValue)
    val state = stringResource(if (manual) R.string.state_manual else R.string.state_automatic, spoken(turn.shown(value)))
    val measurer = rememberTextMeasurer()
    // The clicks don't move apart for larger text, so what is engraved on them stays as it is.
    val engraving = with(LocalDensity.current) { Type.scale.copy(fontSize = 11.dp.toSp(), lineHeight = 13.dp.toSp()) }
    val labels = remember(stops, measurer) { arrayOfNulls<TextLayoutResult>(stops.size) }
    Canvas(
        modifier.turns(turn, click, stringResource(R.string.dial_of, name), state).drawWithContent {
            drawContent()
            val foot = size.height - 4.dp.toPx()
            drawLine(Hand, Offset(center.x, foot + 1.dp.toPx()), Offset(center.x, foot - 27.dp.toPx()), 2.5.dp.toPx(), StrokeCap.Round)
        }.rounding(),
    ) {
        val half = size.width / 2
        val foot = size.height - 4.dp.toPx()
        val seen = (half * PI / 2 / click.toPx()).toInt() + 1
        // Only these, because there can be hundreds.
        for (i in (turn.position.toInt() - seen).coerceAtLeast(0)..(turn.position.toInt() + seen + 1).coerceAtMost(stops.lastIndex)) {
            val stop = stops[i]
            val away = (i - turn.position) * click.toPx() / half
            if (abs(away) >= PI / 2) continue
            val x = half * sin(away)
            val facing = cos(away)
            val height = (if (stop.main) 20 else if (stop.label != null) 15 else 9).dp.toPx()
            val colour = if (stop.best) Best else Engraved
            drawLine(colour, Offset(center.x + x, foot), Offset(center.x + x, foot - height), (if (stop.best) 3 else 1.5f).toFloat().dp.toPx() * facing, StrokeCap.Round, alpha = facing * if (stop.label != null || stop.best) 1f else 0.6f)
            val label = labels[i] ?: measurer.measure(stop.label ?: continue, engraving).also { labels[i] = it }
            // With the phone on its side a long number would reach down to the needle.
            val turned = angle.value * PI / 180
            val deep = (abs(sin(turned)) * label.size.width + abs(cos(turned)) * label.size.height).toFloat() / 2
            val middle = Offset(center.x + x, min(16.dp.toPx(), foot - 29.dp.toPx() - deep))
            // As narrow as it looks from here, so that two never touch.
            withTransform({
                scale(facing, 1f, middle)
                rotate(angle.value, middle)
            }) { drawText(label, if (stop.main) colour else Faint, middle - Offset(label.size.width / 2f, label.size.height / 2f), facing * facing) }
        }
    }
}

private val CLICK = 12.dp

/** Lit while the camera is in charge. */
@Composable
private fun AutoKey(active: Boolean, angle: State<Float>, onClick: () -> Unit) {
    val name = stringResource(R.string.auto)
    Box(
        Modifier.size(56.dp, 48.dp).selectable(active, remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = onClick).clearAndSetSemantics { contentDescription = name }.padding(start = 2.dp),
        // As far from the edge as what is on the other side.
        Alignment.CenterStart,
    ) {
        val key = fading(if (active) Engraved else Color.Black.copy(alpha = 0.38f))
        Box(Modifier.size(40.dp).drawBehind { drawCircle(key()) }) {
            BasicText(stringResource(R.string.auto_badge), Modifier.fillMaxSize().upright(angle), Type.value, color = fading(if (active) Body else Engraved))
        }
    }
}

/** A switch between the classic numbers and a dial that runs smoothly, with the one that is on below it. A finger can also slide it. */
@Composable
private fun SmoothKey(smooth: Boolean, angle: State<Float>, onChange: (Boolean) -> Unit) =
    // Close to the edge of the screen, where sliding would mean going back.
    Sliding(smooth, stringResource(R.string.iso_smooth), Modifier.fillMaxSize().systemGestureExclusion(), Modifier.upright(angle), onChange = onChange) { face ->
        Column(verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            face()
            Text(stringResource(if (smooth) R.string.iso_dial_smooth else R.string.iso_dial_classic), color = Faint, style = Type.small)
        }
    }

/** A switch to tap or to slide. [content] is all that does it and gets the face to put somewhere, [turned] how it stands in there. */
@Composable
private fun Sliding(
    on: Boolean, name: String, modifier: Modifier, turned: Modifier = Modifier, enabled: Boolean = true, onChange: (Boolean) -> Unit, content: @Composable (face: @Composable () -> Unit) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val touches = remember { MutableInteractionSource() }
    val lifted = touches.swelling()
    val run = with(LocalDensity.current) { SWITCH_RUN.toPx() }
    val at = remember { Animatable(if (on) 1f else 0f) }
    LaunchedEffect(on) { at.animateTo(if (on) 1f else 0f, Motion.snappy()) }
    val change = { next: Boolean ->
        if (next != on) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        onChange(next)
    }
    Box(
        modifier.toggleable(on, touches, null, enabled, Role.Switch, change).clearAndSetSemantics { contentDescription = name }.dimmed(!enabled, 0.3f).then(turned).draggable(
            rememberDraggableState { dx -> scope.launch { at.snapTo((at.value + dx / run).coerceIn(0f, 1f)) } }, Orientation.Horizontal, enabled, touches,
            onDragStopped = {
                val next = at.value > 0.5f
                change(next)
                at.animateTo(if (next) 1f else 0f, Motion.snappy())
            },
        ),
    ) { content { SwitchFace({ at.value }, { lifted.value }) } }
}

/** Temperature, or tint after a tap on its key. The auto key leads back to all white balances. */
@Composable
private fun KelvinDial(settings: CameraSettings, range: IntRange, angle: State<Float>, update: ((CameraSettings) -> CameraSettings) -> Unit) {
    var tinting by remember { mutableStateOf(false) }
    val temperature = stringResource(R.string.temperature)
    val tint = stringResource(R.string.tint)
    val kelvin = stringResource(R.string.kelvin_value)
    val green = stringResource(R.string.tint_green)
    val magenta = stringResource(R.string.tint_magenta)
    val auto = { update { it.copy(whiteBalance = WhiteBalance.AUTO) } }

    @Composable
    fun Other(name: String, value: String) = Column(
        Modifier.fillMaxSize().clickable(role = Role.Button) { tinting = !tinting }.clearAndSetSemantics {
            contentDescription = name
            stateDescription = value
        }.upright(angle),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, color = Hand, style = Type.format)
        Text(name, color = Faint, style = Type.small)
    }
    Swap(tinting) { turnsTint -> if (turnsTint) Dial(
        tint, TINT_STOPS, settings.tint.toDouble(), manual = true, snap = true, angle,
        spoken = { value -> value.roundToInt().let { if (it == 0) "$tint 0" else (if (it < 0) green else magenta).format(abs(it)) } },
        onValue = { value -> update { it.copy(tint = value.roundToInt()) } }, onAuto = auto,
    ) { Other(stringResource(R.string.wb_kelvin), "${settings.kelvin}") }
    else Dial(
        temperature, remember(range) { kelvinStops(range) }, settings.kelvin.toDouble(), manual = true, snap = true, angle, spoken = { kelvin.format(it.roundToInt()) },
        onValue = { value -> update { it.copy(kelvin = value.roundToInt()) } }, onAuto = auto,
    ) { Other(tint, signed(settings.tint)) } }
}

@Composable
private fun WhiteBalances(selected: WhiteBalance, kelvin: Boolean, angle: State<Float>, onSelect: (WhiteBalance) -> Unit) {
    val gliding = rememberGliding()
    Row(Modifier.fillMaxSize().glides(gliding)) {
        for ((choice, name, icon) in whiteBalances) if (kelvin || choice != WhiteBalance.KELVIN) {
            Named(choice == selected, stringResource(name), icon, angle, gliding, Modifier.weight(1f).fillMaxHeight()) { onSelect(choice) }
        }
    }
}

/** One of several to choose from, with its name below. */
@Composable
private fun Named(on: Boolean, name: String, icon: Int, angle: State<Float>, gliding: Gliding, modifier: Modifier, onSelect: () -> Unit) =
    Box(modifier.glide(gliding, name, 3.dp, onSelect).selectable(on, remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = onSelect)) {
        val colour = fading(if (on) Hand else Engraved)
        Column(Modifier.upright(angle), Arrangement.spacedBy(5.dp), Alignment.CenterHorizontally) {
            Icon(painterResource(icon), colour, null, Modifier.size(26.dp))
            Fitting(name, 60.dp, Type.small, colour)
        }
    }

// endregion
