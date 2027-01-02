package com.ultracam.ui.glass

import android.net.Uri
import android.view.RoundedCorner
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.Aid
import com.ultracam.CameraController
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.Lens
import com.ultracam.LensCaps
import com.ultracam.LOOK_REC709
import com.ultracam.Phase
import com.ultracam.R
import com.ultracam.RecordingStats
import com.ultracam.camera.closestLens
import com.ultracam.camera.code
import com.ultracam.clips.clipsOf
import com.ultracam.look.BAND_COLOURS
import com.ultracam.look.BANDS
import com.ultracam.look.CLOSE
import com.ultracam.look.LOGS
import com.ultracam.look.Luts
import com.ultracam.look.stops
import com.ultracam.ui.Body
import com.ultracam.ui.DCG_TALL
import com.ultracam.ui.Engraved
import com.ultracam.ui.FALSE_COLOURS
import com.ultracam.ui.Faint
import com.ultracam.ui.Hand
import com.ultracam.ui.KEY_SIZE
import com.ultracam.ui.LOW_STORAGE_SECONDS
import com.ultracam.ui.LINE_GAP
import com.ultracam.ui.LocalLineGap
import com.ultracam.ui.Message
import com.ultracam.ui.PILL
import com.ultracam.ui.PlateButton
import com.ultracam.ui.Sight
import com.ultracam.ui.Space
import com.ultracam.ui.TALL
import com.ultracam.ui.Tally
import com.ultracam.ui.Type
import com.ultracam.ui.UltraCamTheme
import com.ultracam.ui.Upright
import com.ultracam.ui.Viewfinder
import com.ultracam.ui.Warning
import com.ultracam.ui.changing
import com.ultracam.ui.codecName
import com.ultracam.ui.compressionName
import com.ultracam.ui.curveName
import com.ultracam.ui.durationText
import com.ultracam.ui.formatStops
import com.ultracam.ui.formatTimer
import com.ultracam.ui.kindName
import com.ultracam.ui.lutsOf
import com.ultracam.ui.rememberElapsed
import com.ultracam.ui.rememberFreshClip
import com.ultracam.ui.rememberLabelAngle
import com.ultracam.ui.rememberLutShelf
import com.ultracam.ui.rememberPhoneRotation
import com.ultracam.ui.shortSize
import com.ultracam.ui.signed
import com.ultracam.ui.soundLevel
import com.ultracam.ui.squircle
import com.ultracam.ui.thumb
import com.ultracam.ui.toggleRecording
import com.ultracam.ui.upright
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Above this many pictures a second the glass is only flat while recording, and leaves the graphics chip to the clip. */
private const val BENT_UP_TO_FPS = 30

// Everything stands where it does on the phone this is modelled on, measured from the lower edge of the screen.
private val EDGE = 16.dp
private val BAR = 48.dp
private val BAR_BOTTOM = 36.dp
private val SHUTTER = 82.dp
private val SHUTTER_BOTTOM = 116.dp
private val LENSES_BOTTOM = 225.dp
private val VALUES_BOTTOM = 281.dp
private val VALUES = 46.dp

/** So far the values go down while recording, to where the lenses were, once those are gone. */
private val SINKS = VALUES_BOTTOM - LENSES_BOTTOM
private const val LENSES_GO_MS = 220L

/** A tall picture ends above the lowest keys, one that isn't so tall above the shutter, and the lenses are on both. */
private val TALL_BOTTOM = 100.dp
internal val SHORT_BOTTOM = 212.dp

/** Between two pieces of glass side by side. */
private val APART = 10.dp

/** So much higher than its glass a key is, for the finger. */
internal val KEY_MARGIN = 6.dp

/** For the keys above a picture that isn't tall. */
private val KEYS_ROOM = 52.dp

/** After a clip the phone has other things to do first. */
private const val CALM_MS = 1_000L
private const val NEWEST_PX = 192

/** Until keys that appear are all there. */
internal const val APPEARING_MS = 300L

/** Longer than a change of the lens usually takes. */
private const val SLOW_MS = 700L

/** By then the camera has begun or ended a clip, or it won't. */
private const val ANSWERED_MS = 1_500L

/** Where a [picture] begins on a screen of [height] with [above] taken by the front camera. */
internal fun pictureTop(height: Dp, picture: Dp, above: Dp): Dp =
    (height - SHORT_BOTTOM - picture).takeIf { it >= above + KEYS_ROOM } ?: maxOf(height - TALL_BOTTOM - picture, above)

/** The camera screen: the picture, what everyone needs on glass around it, and everything else one tap away in [Sheets]. */
@Composable
fun GlassScreen(
    controller: CameraController,
    rotation: Int = rememberPhoneRotation(),
    onRetry: () -> Unit = {},
    luts: Luts = lutsOf(LocalContext.current),
    onPlay: () -> Unit = {},
) {
    val now = controller.state.collectAsStateWithLifecycle()
    // What changes several times a second stays out of here: only what shows it reads it, from [now].
    val state by remember(now) { derivedStateOf { now.value.copy(live = null, faces = emptyList(), target = null, stats = RecordingStats()) } }
    // The faces come with every picture, everything else ten times a second.
    val slower = remember(now) { derivedStateOf { now.value.copy(faces = emptyList(), target = null) } }
    val previewSize by controller.previewSize.collectAsStateWithLifecycle()
    val angle = rememberLabelAngle(rotation)
    val settings = state.settings
    val caps = state.caps
    val recording = state.phase == Phase.RECORDING
    val ready = state.phase == Phase.READY

    val glass = rememberGlass()
    SideEffect { glass.plain = recording && settings != null && settings.fps > BENT_UP_TO_FPS }

    var requested by remember { mutableStateOf(Sheet.NONE) }
    val open = when {
        settings == null || caps == null -> Sheet.NONE
        // A choice may restart the camera, and the panel it was made in stays.
        !ready && !recording && (requested.dial || state.phase != Phase.STARTING) -> Sheet.NONE
        requested == Sheet.FORMAT && recording -> Sheet.NONE
        !caps.offers(requested, settings.pro) -> Sheet.NONE
        else -> requested
    }
    // The keys that open something, and the one that did: the panel grows out of it and goes back into it.
    val formatKey = remember { Door() }
    val controlsKey = remember { Door() }
    val valuesKey = remember { Door() }
    var from by remember { mutableStateOf(controlsKey) }
    fun show(sheet: Sheet, key: Door = from) {
        if (open == Sheet.NONE) from = key
        requested = sheet
    }
    val close = { requested = Sheet.NONE }
    // The LUTs are a part of the controls.
    val back = { if (open == Sheet.LOOK) show(Sheet.CONTROLS) else close() }
    // Otherwise the menu would open again by itself after the clip.
    LaunchedEffect(recording) { if (recording && requested == Sheet.FORMAT) close() }
    // Nor the choice for focus by itself with the next PRO.
    LaunchedEffect(settings?.pro) { if (requested == Sheet.FOCUS) close() }
    // A choice can give the picture another shape, which moves the keys at the top. What is open stays where it is.
    var heldTop by remember { mutableStateOf<Dp?>(null) }
    // Nothing stands under or shines through what is open, also while that shrinks back into its key.
    // Each key has a glass of its own, so that a menu never comes out of the key that another one is still going back into.
    val density = LocalDensity.current
    val sheets = remember(density) { listOf(formatKey, controlsKey, valuesKey).map { SheetGlass(it, density) } }
    SideEffect { sheets.last().leaves = settings?.pro != true }
    val covered by remember { derivedStateOf { sheets.any { it.covers } } }
    val clear = open == Sheet.NONE && !covered
    // The small pill for focus only takes the place of the values.
    val around = clear || open == Sheet.FOCUS
    val shelf = rememberLutShelf(luts, settings?.look, state.caps?.curve?.let(::setOf) ?: LOGS) { look -> controller.update { it.copy(look = look) } }
    val freshClip = rememberFreshClip(state.lastClip)
    val newest = rememberNewest(state.lastClip, ready)
    val landing = remember { Landing() }
    LandsWithClip(landing, glass, state.phase, newest)

    // While recording, back only closes what is open: leaving the app by accident would end the clip.
    BackHandler(open != Sheet.NONE || recording, back)

    UltraCamTheme {
        CompositionLocalProvider(LocalGlass provides glass) {
            BoxWithConstraints(Modifier.fillMaxSize().background(Body).lights(glass)) {
                val above = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
                val aspect = (previewSize ?: FrameSize(16, 9)).run { width.toFloat() / height }
                val width = min(maxWidth, (maxHeight - TALL_BOTTOM - above) / aspect)
                val picture = DpSize(width, width * aspect)
                val top = pictureTop(maxHeight, picture.height, above)
                val keysTop = if (top >= above + KEYS_ROOM) top - KEYS_ROOM else top + 11.dp
                if (clear && heldTop != keysTop) heldTop = keysTop
                val sheetTop = heldTop ?: keysTop
                // They glide to another place, and what closes meanwhile already goes to where they will be.
                val keysAt = animateDpAsState(keysTop, Motion.snappy(), label = "keys")
                var keysWere by remember { mutableStateOf(keysTop) }
                val moved = with(LocalDensity.current) { (keysTop - keysWere).toPx() }

                Box(Modifier.align(Alignment.TopCenter).offset(y = top).size(picture).behind(glass)) {
                    val sight = remember { Sight() }
                    previewSize?.let { Viewfinder(controller, now, state, it, luts, rotation, angle, Modifier.fillMaxSize().changing(sight, top, picture, settings?.lens?.front), sight) }
                }
                // Nobody changes the lens while PRO records, so the values take that place and leave more of the picture free.
                val sinks = recording && settings?.pro == true
                val sunk = remember { Animatable(0f) }
                LaunchedEffect(sinks) {
                    if (sinks) delay(LENSES_GO_MS)
                    sunk.animateTo(if (sinks) 1f else 0f, Motion.gentle())
                }
                // The lenses come back when the values are out of their way.
                val lensesFit by remember { derivedStateOf { sunk.value < 0.1f } }
                val sinking = Modifier.offset { IntOffset(0, (SINKS * sunk.value).roundToPx()) }
                GlassLayer(glass)
                val stays = animateFloatAsState(if (recording) 0f else 1f, Motion.away(), label = "landed")
                Spacer(Modifier.fillMaxSize().drawBehind { with(landing) { fly(stays.value) } })
                if (open != Sheet.NONE) {
                    val name = stringResource(if (open == Sheet.LOOK) R.string.controls else R.string.close)
                    Spacer(Modifier.fillMaxSize().clickable(null, null, onClickLabel = name, onClick = back).semantics { contentDescription = name })
                }

                if (settings != null && caps != null) {
                    Shown(around, Modifier.offset { IntOffset(0, keysAt.value.roundToPx()) }.onGloballyPositioned { keysWere = keysAt.value }, comes = Motion.away()) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = EDGE), Arrangement.spacedBy(APART), Alignment.Top) {
                            Box(Modifier.weight(1f)) {
                                FormatKey(settings, caps, state.secondsLeft.takeIf { recording }, ready, rotation, formatKey) { show(Sheet.FORMAT, formatKey) }
                            }
                            CornerKeys(settings, angle, ready || recording, controller::update, controlsKey) { show(Sheet.CONTROLS, controlsKey) }
                        }
                    }
                    val zoom = state.zoom
                    Shown((!recording || zoom != null) && around && lensesFit, Modifier.align(Alignment.BottomCenter).padding(bottom = LENSES_BOTTOM), leaves = if (settings.pro && open == Sheet.NONE) Motion.gentle() else Motion.away()) {
                        val lenses = if (recording && zoom != null) zoom.lenses else state.lenses.filter { it.front == settings.lens.front }
                        // By the number, because the camera only changes the lens once nobody can see it.
                        val selected = zoom?.run { this.lenses.lastOrNull { it.equivalentMm <= mm + 0.5f } } ?: settings.lens
                        LensRow(lenses, selected, zoom?.mm, ready || recording, angle) { lens ->
                            if (zoom != null && lens in zoom.lenses) controller.zoom(lens.equivalentMm.toFloat()) else controller.update { it.copy(lens = lens) }
                        }
                    }
                    Shown(zoom != null && clear, Modifier.align(Alignment.BottomCenter).padding(start = EDGE, end = EDGE, bottom = VALUES_BOTTOM)) {
                        // As it was, while it goes.
                        val last = remember { arrayOf(zoom) }
                        if (zoom != null) last[0] = zoom
                        last[0]?.let { ZoomScale(it, angle, Modifier, controller::zoom) }
                    }
                }
                if (settings != null && caps != null) Shown(
                    settings.pro && clear, Modifier.align(Alignment.BottomCenter).padding(start = EDGE, end = EDGE, bottom = VALUES_BOTTOM).then(sinking), comes = Motion.away(),
                ) {
                    // NORMAL has fewer of them, but they go all at once.
                    val last = remember { arrayOf(settings to caps) }
                    if (settings.pro) last[0] = settings to caps
                    ValueStrip(last[0].first, last[0].second, slower, angle, rotation % 180 != 0, valuesKey, Modifier) { show(it, valuesKey) }
                }
                if (settings != null && caps != null) {
                    Shown(settings.focus != null && around, Modifier.align(Alignment.BottomCenter).padding(start = EDGE, end = EDGE, bottom = VALUES_BOTTOM + VALUES + APART).then(sinking)) {
                        // Its last place while it goes.
                        val last = remember { floatArrayOf(0f) }
                        settings.focus?.let { last[0] = it }
                        FocusScale(last[0], caps, angle, Modifier, controller::update)
                    }
                }
                // Everything that opens ends above these.
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = SHUTTER_BOTTOM)) { Shutter(state.phase) { controller.toggleRecording(rotation) } }
                Box(Modifier.align(Alignment.BottomCenter).padding(start = EDGE, end = EDGE, bottom = BAR_BOTTOM).fillMaxWidth()) {
                    Bar(state, controller::sound, angle, landing, controller::update, onPlay)
                }

                // Under an open sheet there is only room for the clock, above it.
                val low = open == Sheet.NONE || open.dial || open == Sheet.FOCUS
                if (low || recording) Upright(if (low) rotation else 0, Modifier.fillMaxSize()) { turn ->
                    val room = when (turn) {
                        0 -> if (recording) keysTop + 6.dp else keysTop + KEYS_ROOM
                        180 -> VALUES_BOTTOM + 60.dp + (if (settings?.focus != null) FOCUS_SCALE + APART else 0.dp) - if (sinks) SINKS else 0.dp
                        else -> Space.m
                    }
                    // The clock beside the keys goes while what comes after it is already on its way below them.
                    val at = animateDpAsState(room, Motion.smooth(), label = "notices")
                    // Recording closes the menu, whose glass is still in the clock's place then.
                    Shown(clear || open != Sheet.NONE || from != formatKey, Modifier.align(Alignment.TopCenter).offset { IntOffset(0, at.value.roundToPx()) }) {
                        Notices(slower, state, freshClip, !low, Modifier, controller::dismissMessage, onRetry)
                    }
                }
                val (turn, turned) = rememberTurn(rotation)
                val upright = maxWidth - 20.dp
                for (moving in sheets) Sheets(
                    if (moving.door == from) open else Sheet.NONE, moving.door != from && open != Sheet.NONE, moving.door.place.translate(0f, if (moving.door == valuesKey) 0f else moved), moving,
                ) { sheet, surface ->
                    if (settings == null || caps == null) return@Sheets
                    // Each opens where its key is.
                    val corner = sheet == Sheet.CONTROLS || sheet == Sheet.LOOK
                    val place = Modifier.align(if (sheet.dial) Alignment.BottomCenter else if (corner) Alignment.TopEnd else Alignment.TopCenter)
                        .padding(start = 10.dp, top = if (recording) sheetTop + KEYS_ROOM else sheetTop + KEY_MARGIN, end = 10.dp, bottom = SHORT_BOTTOM).then(surface)
                    // On its side as wide as upright, so that it stays in the corner of its key.
                    val small = place.turned(turn).appearing(turned).widthIn(max = upright)
                    when {
                        sheet == Sheet.FORMAT -> CompositionLocalProvider(LocalLineGap provides if (turn % 180 == 0) LINE_GAP else 2.dp) {
                            FormatSheet(settings, caps, state.secondsLeft, place.turned(turn).appearing(turned), controller::update)
                        }
                        sheet == Sheet.CONTROLS -> ControlsSheet(settings, caps, recording, small, controller::update, ::show)
                        sheet == Sheet.FOCUS -> FocusSheet(
                            focusMode(settings, caps), angle,
                            Modifier.align(Alignment.BottomCenter).padding(start = EDGE, end = EDGE, bottom = VALUES_BOTTOM - (FOCUS_CHOICE - VALUES) / 2).then(sinking)
                                .then(if (turn % 180 == 0) Modifier.fillMaxWidth() else Modifier).then(surface),
                        ) { mode ->
                            // By hand it goes on from where the lens is.
                            val here = now.value.live?.focus ?: 0f
                            controller.update { if (mode == null) it.copy(focus = it.focus ?: here) else it.copy(focus = null, area = mode) }
                            close()
                        }
                        sheet == Sheet.LOOK -> LookSheet(settings, caps, luts, shelf, recording, small, controller::update)
                        sheet.dial -> DialSheet(sheet, settings, caps, slower, angle, place, controller::update, ::show)
                    }
                }
                // It stays while a value is changed, but not under a menu from the keys above it.
                val menus by remember { derivedStateOf { sheets.any { it.door != valuesKey && it.covers } } }
                val log = caps?.viewCurve.takeIf { it != Curve.REC709 }
                val aside = turn % 180 != 0
                Box(Modifier.fillMaxSize().padding(start = EDGE, top = keysTop + KEYS_ROOM, end = EDGE, bottom = VALUES_BOTTOM + VALUES)) {
                    Shown(
                        settings != null && Aid.FALSE_COLOUR in settings.aids && log != null && low && !menus && turn == rotation,
                        Modifier.align(if (aside) Alignment.TopCenter else Alignment.CenterEnd),
                    ) {
                        // As it was, while it goes.
                        val last = remember { arrayOf(Curve.OLOG2 to 0f) }
                        if (log != null && caps != null) last[0] = log to log.stops(caps.clipCode.toDouble()).toFloat().coerceAtMost(SCALE_TOP)
                        last[0].let { (curve, white) -> FalseColourScale(curve, white, turn >= 180, Modifier.turned(turn)) }
                    }
                }
                TallyLight(recording)
            }
        }
    }
}

/** A red line around the whole screen that says from afar: it is recording. */
@Composable
internal fun TallyLight(on: Boolean) {
    val lit = animateFloatAsState(if (on) 1f else 0f, Motion.smooth(), label = "tally")
    val view = LocalView.current
    Spacer(Modifier.fillMaxSize().drawBehind {
        if (lit.value <= 0f) return@drawBehind
        val round = view.rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f
        // Its outer half is off the screen, so that no gap is left at corners of a slightly other shape.
        drawPath(squircle(size.toRect(), round), Record, lit.value.coerceAtMost(1f), Stroke(2 * TALLY.toPx()))
    })
}

private val TALLY = 3.5.dp

/** What is laid out anew for a turned phone goes out of sight for that: the turn it is laid out for, and how much of it is there. */
@Composable
private fun rememberTurn(rotation: Int): Pair<Int, State<Float>> {
    var turn by remember { mutableIntStateOf(rotation) }
    val there = remember { Animatable(1f) }
    LaunchedEffect(rotation) {
        if (turn != rotation) there.animateTo(0f, Motion.away())
        turn = rotation
        there.animateTo(1f, Motion.smooth())
    }
    return turn to there.asState()
}

/** Lays the content out for the way the phone is held, in the same place. With [shrink] it gets smaller where it doesn't fit. */
internal fun Modifier.turned(rotation: Int, shrink: Boolean = false) = layout { measurable, room ->
    val aside = rotation % 180 != 0
    val content = measurable.measure(
        if (shrink) Constraints() else if (aside) Constraints(maxWidth = room.maxHeight, maxHeight = room.maxWidth) else Constraints(maxWidth = room.maxWidth, maxHeight = room.maxHeight),
    )
    val scale = if (shrink) minOf(1f, room.maxWidth / (if (aside) content.height else content.width).toFloat()) else 1f
    val width = ((if (aside) content.height else content.width) * scale).roundToInt()
    val height = ((if (aside) content.width else content.height) * scale).roundToInt()
    layout(width, height) {
        content.placeWithLayer((width - content.width) / 2, (height - content.height) / 2) {
            rotationZ = -rotation.toFloat()
            scaleX = scale
            scaleY = scale
        }
    }
}

/** Writing on glass, as high as a finger needs although the glass isn't. */
@Composable
internal fun GlassKey(name: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, above: Dp = 8.dp, door: Door? = null, content: @Composable BoxScope.() -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Box(
        modifier
            .clickable(touches, null, enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = name }
            .heightIn(min = KEY_SIZE)
            .padding(vertical = KEY_MARGIN)
            .glass(touched = touched, flat = true, door = door)
            .swells(touched)
            .padding(horizontal = 13.dp, vertical = above),
        Alignment.Center,
        content = content,
    )
}

/** A value and smaller what it is of. */
@Composable
private fun Beside(value: String, unit: String?) = Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
    Text(value, Modifier.alignByBaseline(), style = Type.format)
    if (unit != null) Text(unit, Modifier.alignByBaseline(), style = Type.small)
}

/** The same in two lines, turned to be read on a phone on its side and never wider than the key is high. */
@Composable
private fun Stacked(value: String, unit: String?, rotation: Int) = Column(
    Modifier.layout { measurable, _ ->
        val content = measurable.measure(Constraints())
        val scale = minOf(1f, 32.dp.toPx() / content.width)
        layout((content.height * scale).roundToInt(), 32.dp.roundToPx()) {
            content.placeWithLayer(((content.height * scale).roundToInt() - content.width) / 2, (32.dp.roundToPx() - content.height) / 2) {
                rotationZ = -rotation.toFloat()
                scaleX = scale
                scaleY = scale
            }
        }
    },
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(value, style = Type.format.copy(lineHeight = 16.sp))
    if (unit != null) Text(unit, style = Type.small)
}

/** What the clip gets, or while recording how much more still fits. */
@Composable
private fun FormatKey(settings: CameraSettings, caps: LensCaps, secondsLeft: Long?, enabled: Boolean, rotation: Int, door: Door, onClick: () -> Unit) =
    GlassKey(stringResource(if (secondsLeft == null) R.string.format else R.string.left), onClick, enabled = enabled && secondsLeft == null, above = if (rotation % 180 == 0) 8.dp else 2.dp, door = door) {
        Swap(secondsLeft to rotation, key = { (left, turn) -> (left != null) to turn }) { (left, turn) ->
            // On a phone on its side the words stand upright below each other.
            val aside = turn % 180 != 0
            Row(Modifier.turned(0, shrink = true), Arrangement.spacedBy(if (aside) 14.dp else 9.dp)) {
                @Composable
                fun Worth(value: String, unit: String?) = if (aside) Stacked(value, unit, turn) else Beside(value, unit)
                // Hours and minutes together would touch the clock beside it.
                if (left != null) return@Row left.let { Worth(if (it >= 60) stringResource(R.string.time_minutes, it / 60) else stringResource(R.string.time_seconds, it), stringResource(R.string.left)) }
                val both = caps.dualGain && settings.pro
                val size = shortSize(settings.size, both)
                if (aside && size == DCG_TALL) Worth(stringResource(R.string.dcg), TALL)
                else Worth(size, if (size == DCG_TALL) null else stringResource(if (both) R.string.dcg else R.string.format_res))
                Worth("${settings.fps}", stringResource(R.string.format_fps))
                val codec = stringResource(when (settings.codec) { Codec.HEVC10 -> R.string.codec_hevc; Codec.APV -> R.string.codec_apv_short; else -> codecName(settings.codec) })
                val kind = listOfNotNull(
                    kindName(settings.codec),
                    caps.burnt?.let { if (it == LOOK_REC709) R.string.rec709 else R.string.lut } ?: caps.curve?.takeIf { caps.curves.isNotEmpty() }?.let(::curveName) ?: caps.compression.takeIf { caps.compressions.isNotEmpty() }?.let(::compressionName),
                ).map { stringResource(it) }.joinToString(" ").ifEmpty { null }
                // In one line, a name of two words would be too small to read there.
                if (aside && kind == null) Worth(codec.substringBefore(' '), codec.substringAfter(' ', "").ifEmpty { null })
                else Worth(codec, kind)
            }
        }
    }

/** False colour with PRO, and the way to everything else, on one piece of glass. */
@Composable
private fun CornerKeys(
    settings: CameraSettings, angle: State<Float>, enabled: Boolean, update: ((CameraSettings) -> CameraSettings) -> Unit, door: Door, onControls: () -> Unit,
) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Box {
        // Alone, the way to everything else is round.
        val aside = animateDpAsState(if (settings.pro) (-3).dp else KEY_MARGIN, Motion.snappy(), label = "aside")
        Spacer(Modifier.matchParentSize().padding(start = if (settings.pro) 0.dp else KEY_MARGIN * 2, top = KEY_MARGIN, bottom = KEY_MARGIN).glass(touched = touched, flat = true, door = door))
        Row(Modifier.swells(touched).face(door)) {
            val on = Aid.FALSE_COLOUR in settings.aids
            val name = stringResource(R.string.false_colour)
            val value = stringResource(if (on) R.string.on else R.string.off)
            if (settings.pro) Box(
                Modifier.size(KEY_SIZE)
                    .toggleable(on, touches, null, enabled, Role.Switch) { update { it.toggled(Aid.FALSE_COLOUR) } }
                    .semantics {
                        contentDescription = name
                        stateDescription = value
                    },
                Alignment.Center,
            ) { FalseColourIcon(on, Modifier.padding(start = 6.dp).turned(angle)) }
            val controls = stringResource(R.string.controls)
            Box(
                Modifier.size(KEY_SIZE).clickable(touches, null, enabled, role = Role.Button, onClick = onControls).semantics { contentDescription = controls },
                Alignment.Center,
            ) { Icon(painterResource(R.drawable.gl_controls), null, Modifier.offset { IntOffset(aside.value.roundToPx(), 0) }.size(22.dp).turned(angle)) }
        }
    }
}

private fun Modifier.turned(angle: State<Float>) = graphicsLayer { rotationZ = angle.value }

internal fun CameraSettings.toggled(aid: Aid) = copy(aids = if (aid in aids) aids - aid else aids + aid)

/** The steps from dark to bright, in the colours they get when it is on. */
@Composable
internal fun FalseColourIcon(on: Boolean, modifier: Modifier = Modifier) {
    val coloured = animateFloatAsState(if (on) 1f else 0f, Motion.smooth(), label = "coloured")
    Spacer(modifier.size(22.dp).drawBehind {
        val bar = size.width / 11
        FALSE_COLOURS.forEachIndexed { i, colour ->
            val height = size.height * (0.32f + 0.105f * i)
            drawRoundRect(
                lerp(Engraved, colour, coloured.value), Offset(bar * 2 * i, (size.height + size.height * 0.845f) / 2 - height), Size(bar, height), CornerRadius(bar / 2),
            )
        }
    })
}

/** What false colour paints at which brightness, in stops above middle grey. Above [white] everything is lost. The bar is on the outer side, which can be the [left] one. */
@Composable
private fun FalseColourScale(log: Curve, white: Float, left: Boolean, modifier: Modifier) =
    Row(modifier.glass(16.dp, flat = true).padding(8.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(6.dp)) {
        fun down(stops: Float) = (SCALE_TOP - stops) / (SCALE_TOP - SCALE_END)
        val bar = @Composable {
            Spacer(Modifier.size(9.dp, SCALE).clip(PILL).drawBehind {
                fun band(from: Float, to: Float, colour: Int) = drawRect(Color(0xFF000000 or colour.toLong()), Offset(0f, size.height * down(to)), Size(size.width, size.height * (down(from) - down(to))))
                // Between the colours the picture is grey.
                drawRect(Brush.verticalGradient((SCALE_TOP.toInt() downTo SCALE_END.toInt()).map { stops -> lerp(Color.Black, Color.White, log.code(0.18 * 2.0.pow(stops)).toFloat()) }))
                val (black, dark, grey, skin) = BAND_COLOURS
                band(SCALE_END, BANDS[0], black)
                band(BANDS[0], BANDS[1], dark)
                band(BANDS[2], BANDS[3], grey)
                band(BANDS[4], BANDS[5], skin)
                band(white - CLOSE, white, BAND_COLOURS[4])
                band(white, SCALE_TOP, BAND_COLOURS[5])
            })
        }
        if (left) bar()
        Box(Modifier.height(SCALE)) {
            for ((stops, text, name) in listOf(
                Triple(white, formatStops(white), R.string.band_lost), Triple(1f, signed(1), R.string.band_skin), Triple(0f, signed(0), R.string.band_grey),
                Triple(BANDS[1], signed(BANDS[1].toInt()), R.string.band_dark), Triple(BANDS[0], signed(BANDS[0].toInt()), R.string.band_black),
            )) Row(
                Modifier.align(if (left) Alignment.TopStart else Alignment.TopEnd).layout { measurable, room ->
                    val line = measurable.measure(room.copy(minHeight = 0))
                    layout(line.width, line.height) { line.place(0, (SCALE.toPx() * down(stops) - line.height / 2f).roundToInt()) }
                },
                Arrangement.spacedBy(3.dp),
            ) {
                Text(text, style = Type.small)
                Text(stringResource(name), color = Faint, style = Type.small)
            }
        }
        if (!left) bar()
    }

private val SCALE = 210.dp
private const val SCALE_TOP = 8f
private const val SCALE_END = -7f

/**
 * The focal lengths there are on this side of the phone, and a drop that lifts off, goes to the chosen one and lies down there. Hidden when there is only one.
 * The chosen one says how far it is zoomed, [mm], if it can be.
 */
@Composable
private fun LensRow(lenses: List<Lens>, selected: Lens, mm: Float?, enabled: Boolean, angle: State<Float>, onSelect: (Lens) -> Unit) {
    if (lenses.size < 2) return
    val ordered = remember(lenses) { lenses.sortedBy { it.equivalentMm } }
    val haptics = LocalHapticFeedback.current
    val touches = remember { MutableInteractionSource() }
    val cell = 52.dp
    val drop = key(ordered) { rememberDrop(ordered.indexOf(selected), ordered.size, 8.dp) }
    val there = LocalThere.current
    GlassPane(remember(drop, there) { Pane(100.dp, { 0.5f * drop.lifted }, { there.value }, { drop.lifted }, drop::window) })
    Box {
        Row(Modifier.drop(drop, { enabled }, { onSelect(ordered[it]) }, atOnce = true, body = false) { _, _ -> }) {
            ordered.forEachIndexed { i, lens ->
                val chosen = animateFloatAsState(if (i == drop.on) 1f else 0f, Motion.snappy(), label = "chosen")
                val colour = fading(if (drop.lights(i)) Hand else Engraved)
                val description = stringResource(if (lens.front) R.string.lens_front_description else R.string.lens_description, lens.equivalentMm)
                Box(
                    Modifier.padding(horizontal = 2.dp).onPlaced { drop.put(i, it, 2.dp) }.size(cell - 4.dp, KEY_SIZE)
                        .selectable(lens == selected, touches, null, enabled, Role.RadioButton) {
                            if (lens != selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            onSelect(lens)
                        }
                        .semantics { contentDescription = description }
                        // Without glass, white needs something dark behind it over a white picture.
                        .drawBehind { drawCircle(Color.Black, 17.dp.toPx(), alpha = 0.46f * (1 - chosen.value).coerceIn(0f, 1f)) },
                ) {
                    Box(Modifier.upright(angle).clearAndSetSemantics {}, Alignment.Center) {
                        // The number of the chosen one is larger and makes room for what it is in.
                        BasicText("${if (lens == selected && mm != null) mm.roundToInt() else lens.equivalentMm}", Modifier.graphicsLayer {
                            scaleX = 0.82f + 0.18f * chosen.value
                            scaleY = scaleX
                            translationY = -5.dp.toPx() * chosen.value
                        }, Type.value.copy(lineHeight = 17.sp), color = colour)
                        BasicText(stringResource(R.string.lens_mm), Modifier.graphicsLayer {
                            alpha = seen(chosen.value)
                            scaleX = chosen.value
                            scaleY = scaleX
                            translationY = 8.5.dp.toPx() * chosen.value
                        }, Type.small.copy(fontSize = 9.sp, lineHeight = 10.sp), color = colour)
                    }
                }
            }
        }
    }
}

@Composable
private fun Shutter(phase: Phase, onClick: () -> Unit) {
    val recording = phase == Phase.RECORDING
    val haptics = LocalHapticFeedback.current
    val name = stringResource(if (recording) R.string.record_stop else R.string.record_start)
    val stateName = stringResource(
        when (phase) {
            Phase.STARTING -> R.string.starting
            Phase.READY -> R.string.state_ready
            Phase.RECORDING -> R.string.state_recording
            Phase.SAVING -> R.string.saving
            Phase.FAILED -> R.string.failed
        },
    )
    // The camera needs a moment to begin and to end, and the key answers the finger at once.
    var asked by remember(phase) { mutableStateOf(false) }
    LaunchedEffect(asked) {
        if (asked) delay(ANSWERED_MS)
        asked = false
    }
    val stop = animateFloatAsState(if (recording != asked) 1f else 0f, swing(0.35f, 0.22f), label = "stop")
    // Slowly dimmer, because mostly it is back in a moment.
    val usable = recording || phase == Phase.READY
    val lit = animateFloatAsState(if (usable) 1f else 0.4f, if (usable) Motion.smooth() else swing(1.5f), label = "lit")
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    val shape = remember { Path() }
    Box(
        Modifier.size(SHUTTER)
            .clip(CircleShape)
            .clickable(touches, null, usable, role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                asked = true
                onClick()
            }
            .semantics {
                contentDescription = name
                stateDescription = stateName
            }
            .glass(touched = touched)
            .drawBehind {
                // A disc that becomes a rounded square and gives way under the finger.
                val side = (69 - 37 * stop.value).dp.toPx() * (1 - 0.1f * touched.value)
                val corner = side / 2 + (7.dp.toPx() - side / 2) * stop.value.coerceIn(0f, 1f)
                drawPath(squircle(Rect(center, side / 2), corner, shape), Record, lit.value)
            },
    )
}

/** Brighter than [Tally], which has white writing on it. */
private val Record = Color(0xFFFF4245)

/** The newest clip, NORMAL or PRO, and the other side's camera. While recording there is only the sound. */
@Composable
private fun Bar(
    state: CameraState, sound: () -> List<Float>, angle: State<Float>, landing: Landing,
    update: ((CameraSettings) -> CameraSettings) -> Unit, onPlay: () -> Unit,
) = Box(Modifier.fillMaxWidth().heightIn(min = BAR)) {
    val settings = state.settings
    val recording = state.phase == Phase.RECORDING
    Shown(!recording && state.phase != Phase.FAILED, Modifier.align(Alignment.CenterStart)) {
        Round(stringResource(R.string.clips), state.phase == Phase.READY, onPlay) {
            Swap(landing.newest.takeUnless { landing.covers } to landing.covers, Modifier.fillMaxSize().onGloballyPositioned { landing.key = it.place() }, Alignment.Center) { (newest, covered) ->
                if (covered) Unit
                else if (newest == null) Box(Modifier.fillMaxSize(), Alignment.Center) { Icon(painterResource(R.drawable.ic_clips), null, Modifier.size(22.dp).turned(angle)) }
                else Image(newest, null, Modifier.size(BAR).padding(1.dp).clip(CircleShape).turned(angle), contentScale = ContentScale.Crop)
            }
        }
    }
    if (settings != null) {
        val drop = rememberDrop(if (settings.pro) 1 else 0, 2, 10.dp)
        val lifted = remember(drop) { derivedStateOf { drop.lifted.coerceAtLeast(0f) } }
        val held = remember { Held() }
        // It swells as a whole with the drop that lies in it.
        Box(Modifier.align(Alignment.Center).glass(touched = lifted, flat = true, held = held).graphicsLayer {
            scaleX = swell(size, lifted.value)
            scaleY = scaleX
        }) {
            Swap(recording, at = Alignment.Center) { films ->
                if (films) Meters(sound, angle)
                else Modes(settings.pro, state.phase == Phase.READY, drop, held) { pro -> update { it.copy(pro = pro) } }
            }
        }
    }
    val other = settings?.let { closestLens(state.lenses, 24, front = !it.lens.front) }?.takeIf { it.front != settings.lens.front }
    // Back to the lens that was used before.
    var back by remember { mutableStateOf<Lens?>(null) }
    SideEffect { settings?.lens?.takeIf { !it.front }?.let { back = it } }
    if (other != null) Shown(!recording, Modifier.align(Alignment.CenterEnd)) {
        var flips by remember { mutableIntStateOf(0) }
        val flip = animateFloatAsState(flips * 180f, swing(0.5f, 0.15f), label = "flip")
        Round(stringResource(if (other.front) R.string.front_camera else R.string.back_camera), state.phase == Phase.READY, {
            flips++
            update { it.copy(lens = if (other.front) other else back ?: other) }
        }) { Icon(painterResource(R.drawable.gl_flip), null, Modifier.size(26.dp).graphicsLayer { rotationZ = angle.value - flip.value }) }
    }
}

@Composable
internal fun Round(name: String, enabled: Boolean, onClick: () -> Unit, door: Door? = null, content: @Composable BoxScope.() -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Box(
        Modifier.size(BAR).clickable(touches, null, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = name }.glass(touched = touched, flat = true, door = door).swells(touched, 0.08f),
        Alignment.Center, content = content,
    )
}

/** One bar of [Meters]: up quickly and down slowly, with the loudest moment held for a while. */
internal class Meter {
    var level by mutableFloatStateOf(0f)
        private set
    var held by mutableFloatStateOf(0f)
        private set
    private var heldFor = 0f

    fun hear(sound: Float, seconds: Float) {
        // Over a few pictures of the screen, so that it glides instead of jumping.
        level = if (sound > level) sound + (level - sound) * exp(-seconds / RISE) else maxOf(sound, level - FALL * seconds)
        heldFor += seconds
        if (sound >= held) heldFor = 0f
        held = maxOf(sound, if (heldFor > HOLD) held - FALL * seconds else held)
    }

    private companion object {
        /** Of the whole bar each second. */
        const val FALL = 0.5f
        const val RISE = 0.03f
        const val HOLD = 1.5f
    }
}

/** How loud the sound is, one bar for each channel. Yellow is loud, and red is about to clip. */
@Composable
private fun Meters(sound: () -> List<Float>, angle: State<Float>) {
    val meters = remember { listOf(Meter(), Meter()) }
    LaunchedEffect(Unit) {
        var last = 0L
        // With every picture of the screen, which is what makes them smooth.
        while (true) withFrameNanos { time ->
            val sounds = sound()
            if (last != 0L) meters.forEachIndexed { i, meter -> meter.hear(soundLevel(sounds.getOrNull(i) ?: 0f), (time - last) / 1e9f) }
            last = time
        }
    }
    // Often enough for a screen reader.
    val tenths by remember { derivedStateOf { (meters.maxOf { it.level } * 10).roundToInt() } }
    val description = stringResource(R.string.sound_level, tenths * 10)
    Row(Modifier.fillMaxWidth().height(BAR).semantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.gl_sound), null, Modifier.size(52.dp, 20.dp).turned(angle))
        Canvas(Modifier.weight(1f).height(18.dp).padding(end = Space.xl)) {
            val thick = 6.dp.toPx()
            meters.forEachIndexed { i, meter ->
                val top = i * (size.height - thick)
                clipPath(squircle(Rect(0f, top, size.width, top + thick), thick)) {
                    for ((from, to, colour) in METER) {
                        fun part(until: Float, alpha: Float) {
                            if (until > from) drawRect(colour, Offset(size.width * from, top), Size(size.width * (until - from), thick), alpha)
                        }
                        part(to, 0.22f)
                        part(minOf(meter.level, to), 1f)
                    }
                    if (meter.held > 0.02f) drawRect(
                        METER.first { meter.held <= it.second }.third, Offset(size.width * meter.held - 3.dp.toPx(), top), Size(3.dp.toPx(), thick),
                    )
                }
            }
        }
    }
}

/** From, to and the colour. The bounds are at -12 and -3 dB. */
private val METER = listOf(Triple(0f, 0.75f, Color(0xFF34C759)), Triple(0.75f, 0.94f, Color(0xFFFFD60A)), Triple(0.94f, 1f, Color(0xFFFF4245)))

/** With NORMAL the camera decides and clips play everywhere. With PRO everything can be set. It stays as it is when the phone is turned. */
@Composable
private fun Modes(pro: Boolean, enabled: Boolean, drop: Drop, bar: Held, onPro: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    // On a screen of 360 dp this leaves 16 dp to the round keys.
    val cell = DpSize(100.dp, BAR)
    val touches = remember { MutableInteractionSource() }
    val glass = LocalGlass.current
    val density = LocalDensity.current
    Row(
        Modifier.drop(
            drop, { enabled }, { onPro(it == 1) }, atOnce = true,
            scene = {
                // The row is drawn larger while it is touched, but what is below it is not. By the density from outside: that of a recording asks itself for it without end.
                scale(1 / density.swell(size, drop.lifted.coerceAtLeast(0f))) {
                    translate(-drop.corner.x, -drop.corner.y) {
                        translate(glass.picture.left, glass.picture.top) { drawLayer(glass.behind) }
                        bar.pane?.again?.invoke(this)
                    }
                }
            },
        ) { place, rests -> thumb(place, rests) },
    ) {
        for (mode in listOf(false, true)) Box(
            Modifier.onPlaced { drop.put(if (mode) 1 else 0, it, 3.dp) }.size(cell).selectable(mode == pro, touches, null, enabled, Role.Tab) {
                if (mode != pro) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onPro(mode)
            },
            Alignment.Center,
        ) {
            BasicText(stringResource(if (mode) R.string.mode_pro else R.string.mode_normal), style = Type.mode, color = fading(if (drop.lights(if (mode) 1 else 0)) Hand else Engraved))
        }
    }
}

/** The picture of the newest clip. Only a clip that wasn't shown yet is opened, and never while one is being recorded. */
@Composable
private fun rememberNewest(lastClip: String?, idle: Boolean): ImageBitmap? {
    val context = LocalContext.current
    val clips = remember { clipsOf(context) }
    var newest by remember { mutableStateOf<Pair<Uri, ImageBitmap?>?>(null) }
    LaunchedEffect(lastClip, idle) {
        if (!idle) return@LaunchedEffect
        if (newest != null) delay(CALM_MS)
        newest = withContext(Dispatchers.IO) {
            clips.list().firstOrNull()?.let { if (it.file == newest?.first) newest else it.file to clips.details(it, NEWEST_PX)?.picture?.asImageBitmap() }
        }
    }
    return newest?.second
}

/** The last picture of a clip, on its way from the viewfinder into the key that opens the clips. It lies there until the clip itself was read. */
@Stable
private class Landing {
    var key by mutableStateOf(Rect.Zero)
    var newest by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Whether it lies there instead of [newest]. */
    var covers by mutableStateOf(false)
        private set
    private var picture by mutableStateOf<ImageBitmap?>(null)
    private var from = Rect.Zero
    private val way = Animatable(0f)
    private val shape = Path()

    suspend fun start(glass: Glass, context: GraphicsContext, density: Density) {
        if (glass.picture.isEmpty) return
        val taken = glass.behind.taken(context, density, 0.5f) ?: return
        way.snapTo(0f)
        from = glass.picture
        picture = taken
        covers = true
        way.animateTo(1f, swing(0.5f, 0.08f))
    }

    /** Null brings back the one from before, when a clip couldn't be saved or read. */
    suspend fun read(clip: ImageBitmap?) {
        if (clip != null) newest = clip
        covers = false
        delay(APPEARING_MS)
        picture = null
    }

    /** Never turned: it was taken off the screen, so it already lies as the clip's picture will in the key, however the phone is held. */
    fun DrawScope.fly(there: Float) {
        val picture = picture ?: return
        val done = way.value
        val place = lerp(from, key.deflate(1.dp.toPx()), done)
        // As much of it as fits, like in the key.
        val fit = max(place.width / picture.width, place.height / picture.height)
        clipPath(squircle(place, place.minDimension / 2 * done.coerceIn(0f, 1f), shape)) {
            translate(place.center.x - picture.width * fit / 2, place.center.y - picture.height * fit / 2) { scale(fit, Offset.Zero) { drawImage(picture, alpha = there) } }
        }
    }
}

@Composable
private fun LandsWithClip(landing: Landing, glass: Glass, phase: Phase, newest: ImageBitmap?) {
    val context = LocalGraphicsContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(phase) {
        // It is still on its way when the clip has been saved.
        if (phase == Phase.SAVING) scope.launch { landing.start(glass, context, density) }
        if (phase == Phase.READY) {
            delay(5 * CALM_MS)
            landing.read(null)
        }
    }
    LaunchedEffect(newest) { landing.read(newest) }
}

// region Messages

/** Everything the person must not miss, along the top edge as they see it; only the clock when it has to be [brief]. Black on white always means a problem. */
@Composable
private fun Notices(
    now: State<CameraState>, state: CameraState, freshClip: String?, brief: Boolean, modifier: Modifier, onDismiss: () -> Unit, onRetry: () -> Unit,
) = Column(modifier.widthIn(max = 320.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Swap(Triple(state.phase, freshClip.takeIf { state.phase == Phase.READY }, state.message.takeIf { state.phase == Phase.FAILED }), at = Alignment.TopCenter, room = Motion.smooth()) { (phase, clip, problem) ->
        when (phase) {
            Phase.STARTING -> Later { Told { Text(stringResource(R.string.starting)) } }
            Phase.SAVING -> Later { Told { Text(stringResource(R.string.saving)) } }
            Phase.FAILED -> Told {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.l)) {
                    Text(problem ?: stringResource(R.string.failed), textAlign = TextAlign.Center)
                    PlateButton(stringResource(R.string.try_again), onRetry)
                }
            }
            Phase.RECORDING -> Clock(state.recordingSinceMs)
            Phase.READY -> if (clip != null) Told {
                Column {
                    Text(stringResource(R.string.clip_saved))
                    Text(clip, color = Faint, style = Type.label, overflow = TextOverflow.MiddleEllipsis, maxLines = 1)
                }
            }
        }
    }
    val dropped by remember { derivedStateOf { now.value.stats.dropped } }
    Passing(dropped.takeIf { it > 0 && state.phase == Phase.RECORDING && !brief }) { Below { Warning(pluralStringResource(R.plurals.dropped, it, it), large = true) } }
    Passing(state.secondsLeft.takeIf { !brief && state.settings != null && state.phase != Phase.FAILED && state.phase != Phase.STARTING && it < LOW_STORAGE_SECONDS }) {
        Below { Warning(stringResource(R.string.time_left, durationText(it))) }
    }
    Passing(state.message.takeIf { !brief && state.phase != Phase.FAILED }) { Below { Message(it, onDismiss) } }
}

@Composable
private fun Below(content: @Composable () -> Unit) = Box(Modifier.padding(top = Space.s)) { content() }

@Composable
private fun Later(content: @Composable () -> Unit) {
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(SLOW_MS)
        late = true
    }
    Shown(late, content = content)
}

@Composable
private fun Told(content: @Composable () -> Unit) =
    Box(Modifier.glass(20.dp, flat = true).padding(horizontal = Space.l, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }) { content() }

@Composable
private fun Clock(sinceMs: Long) {
    val time = formatTimer(rememberElapsed(sinceMs))
    val description = stringResource(R.string.recorded_time, time)
    val there = LocalThere.current
    Box(
        Modifier.graphicsLayer {
            scaleX = 0.7f + 0.3f * there.value
            scaleY = scaleX
            // The format key first makes room.
            alpha = ((there.value - 0.5f) / 0.5f).coerceIn(0f, 1f)
        }.heightIn(min = 36.dp).background(Tally, PILL).padding(horizontal = 14.dp).semantics(mergeDescendants = true) { contentDescription = description },
        Alignment.Center,
    ) {
        // With many pictures a second the graphics chip has enough to do.
        if (LocalGlass.current.plain) Text(time, style = Type.hero) else Rolling(time, Type.hero)
    }
}

// endregion
