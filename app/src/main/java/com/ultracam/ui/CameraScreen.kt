package com.ultracam.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.Aid
import com.ultracam.CameraController
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.FrameSize
import com.ultracam.LOOK_NONE
import com.ultracam.Phase
import com.ultracam.R
import com.ultracam.WhiteBalance
import com.ultracam.look.LOGS
import com.ultracam.look.Luts
import com.ultracam.ui.glass.Motion
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

enum class Open(val panel: Boolean = false) { NOTHING, SHUTTER, ISO, FOCUS, WHITE_BALANCE, FORMAT(panel = true), VIEW(panel = true) }

private val FRAME_MARGIN = 4.dp
private const val SAVED_NOTICE_MS = 4_000L

/** Starts or stops, whichever makes sense now; does nothing while the camera is busy. */
fun CameraController.toggleRecording(rotation: Int) = when (state.value.phase) {
    Phase.READY -> startRecording(rotation)
    Phase.RECORDING -> stopRecording()
    else -> Unit
}

@Composable
fun CameraScreen(
    controller: CameraController,
    rotation: Int = rememberPhoneRotation(),
    onRetry: () -> Unit = {},
    luts: Luts = lutsOf(LocalContext.current),
    onPlay: () -> Unit = {},
) {
    val now = controller.state.collectAsStateWithLifecycle()
    // Faces and target change several times a second, so they stay out of here: only their marks read them, from [now].
    val state by remember(now) { derivedStateOf { now.value.copy(faces = emptyList(), target = null) } }
    val previewSize by controller.previewSize.collectAsStateWithLifecycle()
    val angle = rememberLabelAngle(rotation)
    val recording = state.phase == Phase.RECORDING
    val usable = recording || state.phase == Phase.READY

    var requested by remember { mutableStateOf(Open.NOTHING) }
    val open = when {
        state.settings == null || state.caps == null -> Open.NOTHING
        // A choice may restart the camera, and the panel it was made in stays.
        !usable && !(requested.panel && state.phase == Phase.STARTING) -> Open.NOTHING
        requested == Open.FORMAT && recording -> Open.NOTHING
        requested == Open.FOCUS && state.caps?.nearestFocus == 0f -> Open.NOTHING
        else -> requested
    }
    val freshClip = rememberFreshClip(state.lastClip)
    val close = { requested = Open.NOTHING }
    val toggle = { target: Open -> requested = if (open == target) Open.NOTHING else target }

    val shelf = rememberLutShelf(luts, state.settings?.look, state.caps?.curve?.let(::setOf) ?: LOGS) { look -> controller.update { it.copy(look = look) } }

    // While recording, back only closes what is open: leaving the app by accident would end the clip.
    BackHandler(open != Open.NOTHING || recording, close)

    UltraCamTheme {
        Column(Modifier.fillMaxSize().background(Body).displayCutoutPadding().padding(top = FRAME_MARGIN)) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val picture = previewSize?.let { pictureSize(it) } ?: DpSize(maxWidth, maxHeight)
                // The ring sits below the picture or, when that is too tall, on it, but never across its edge. If there is
                // room for an open one as well, the picture makes it.
                val room = maxHeight - BASE_HEIGHT - picture.height
                val pictureTop = if (room < 0.dp) maxHeight - picture.height
                else min(room / 2, room - (DIAL_HEIGHT - BASE_HEIGHT + Space.s)).coerceAtLeast(0.dp)
                // The outer lenses stand over the outer values, however wide the picture is.
                val ringWidth = Modifier.width(min(picture.width, maxWidth - Space.m * 2))
                val underPicture = (maxHeight - BASE_HEIGHT - pictureTop - picture.height).coerceAtLeast(0.dp)
                previewSize?.let {
                    val place = Modifier.align(Alignment.TopCenter).absoluteOffset(y = pictureTop).size(picture)
                    Viewfinder(controller, now, state, it, luts, rotation, angle, place)
                }
                if (open != Open.NOTHING) {
                    Spacer(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { close() } })
                }
                Column(Modifier.align(Alignment.BottomCenter).width(picture.width), horizontalAlignment = Alignment.CenterHorizontally) {
                    OpenDial(open, state, controller, onPicture = room < 0.dp, angle) {
                        LensRing(state.lenses, state.settings?.lens, state.phase == Phase.READY, angle, ringWidth) { lens ->
                            controller.update { it.copy(lens = lens) }
                        }
                    }
                    // One ring, one scale at a time; only the sound stays in view under an open dial.
                    if (recording) SoundTape(state.stats, angle)
                }
                // Nothing in here moves when a ring opens: what is read stays clear of it, and the two keys make room.
                Upright(
                    rotation,
                    Modifier.align(Alignment.Center).width(picture.width).fillMaxHeight()
                        .padding(top = pictureTop, bottom = BASE_HEIGHT),
                ) { turn ->
                    val settings = state.settings
                    val caps = state.caps
                    // Where the controls are as the person sees it: on the left, below or on the right.
                    val near = when (turn) { 90 -> -1f; 270 -> 1f; else -> 0f }
                    val turned = near != 0f
                    val covered = if (!turned || !open.panel) underPicture else if (open == Open.FORMAT) FORMAT_WIDTH else PANEL_WIDTH
                    val beside = Modifier.fillMaxSize().absolutePadding(left = if (near < 0) covered else 0.dp, right = if (near > 0) covered else 0.dp)
                    Box(beside.padding(bottom = if (turned) 0.dp else covered).padding(Space.s)) {
                        Notices(state, freshClip, controller::dismissMessage, onRetry)
                    }
                    if (open == Open.NOTHING) Box(beside.padding(Space.s)) {
                        if (usable && settings != null && caps != null) Row(
                            Modifier.align(BiasAlignment(if (turned) near else 1f, 1f)), Arrangement.spacedBy(Space.s),
                        ) {
                            if (settings.ev != 0f && caps.evRange.start < caps.evRange.endInclusive) EvKey(settings.ev) { controller.update { it.copy(ev = 0f) } }
                            FalseColourKey(Aid.FALSE_COLOUR in settings.aids) { on ->
                                controller.update { it.copy(aids = if (on) it.aids + Aid.FALSE_COLOUR else it.aids - Aid.FALSE_COLOUR) }
                            }
                            ViewButton(
                                settings.look.takeIf { caps.hasLook },
                                caps.hasLook && settings.look != LOOK_NONE || (settings.aids - Aid.FALSE_COLOUR).isNotEmpty(),
                            ) { requested = Open.VIEW }
                        }
                        if (state.phase == Phase.READY) IconButton(
                            R.drawable.ic_clips, stringResource(R.string.clips),
                            Modifier.align(BiasAlignment(if (turned) near else -1f, if (turned) -1f else 1f)).widthIn(min = CORNER_KEY_WIDTH).clip(plate).background(Band), onClick = onPlay,
                        )
                    }
                    val panel = Modifier.align(BiasAlignment(near, 1f))
                    if (open == Open.FORMAT && settings != null && caps != null) {
                        FormatPanel(settings, caps, state.secondsLeft, panel, controller::update, close)
                    }
                    if (open == Open.VIEW && settings != null && caps != null) {
                        ViewPanel(settings, caps, luts, shelf, recording, panel, controller::update, close)
                    }
                }
            }
            ValuesRow(state, open, usable, angle, toggle)
            Deck(state, open, angle, { toggle(Open.FORMAT) }, controller::update) { controller.toggleRecording(rotation) }
        }
    }
}

/**
 * As large as fits, whole. The buffer is in sensor orientation, so its height is the picture's width on a phone held
 * upright. The margin leaves room for the red frame.
 */
private fun BoxWithConstraintsScope.pictureSize(buffer: FrameSize): DpSize {
    val aspect = buffer.width.toFloat() / buffer.height
    val width = min(maxWidth - FRAME_MARGIN * 2, maxHeight / aspect)
    return DpSize(width, width * aspect)
}

/** The open ring, or else the [lensRing], which is of no use while recording. They fade in place, so nothing slides. */
@Composable
private fun OpenDial(open: Open, state: CameraState, controller: CameraController, onPicture: Boolean, angle: State<Float>, lensRing: @Composable () -> Unit) {
    val settings = state.settings ?: return
    val caps = state.caps ?: return
    val live = state.live
    // While recording it reaches a little into a picture that ends above it, and there hides the red frame too.
    val back = if (onPicture) Modifier.background(Band) else Modifier.drawBehind {
        drawRect(Body, Offset(-FRAME_MARGIN.toPx(), 0f), Size(size.width + 2 * FRAME_MARGIN.toPx(), size.height))
    }
    Crossfade(if (open.panel) Open.NOTHING else open, Modifier.height(DIAL_HEIGHT), tween(160), "dial") { shown ->
        Box(Modifier.fillMaxSize().wrapContentHeight(Alignment.Bottom).then(back), Alignment.Center) { when (shown) {
            Open.SHUTTER -> {
                val stops = remember(caps, settings.fps) { shutterStops(caps.shutterRangeNs, settings.fps) }
                val turn = { ns: Double -> formatAngle(shutterAngle(ns.toLong(), settings.fps)) }
                val spoken = stringResource(R.string.shutter_value)
                Dial(
                    name = stringResource(R.string.shutter),
                    stops = stops,
                    value = settings.shutterNs?.toDouble() ?: live?.shutterNs?.toDouble() ?: stops.first().value,
                    manual = settings.shutterNs != null,
                    snap = true,
                    angle = angle,
                    readout = { formatShutter(it.toLong()) },
                    spoken = { spoken.format(formatShutter(it.toLong()), turn(it)) },
                    side = turn,
                    onValue = { ns -> controller.update { it.copy(shutterNs = ns.toLong()) } },
                    onAuto = { controller.update { it.copy(shutterNs = null) } },
                )
            }

            Open.ISO -> { val best = stringResource(R.string.iso_best); Dial(
                name = stringResource(R.string.iso),
                stops = remember(caps.isoRange, caps.bestIsos, settings.isoSmooth) { isoStops(caps.isoRange, caps.bestIsos, settings.isoSmooth) },
                value = (settings.iso ?: live?.iso ?: caps.isoRange.first).toDouble(),
                manual = settings.iso != null,
                snap = !settings.isoSmooth,
                angle = angle,
                readout = { roundIso(it).toString() },
                spoken = { value -> roundIso(value).let { if (it in caps.bestIsos) best.format(it) else "$it" } },
                side = { null },
                onValue = { iso -> controller.update { it.copy(iso = roundIso(iso)) } },
                onAuto = { controller.update { it.copy(iso = null) } },
                click = if (settings.isoSmooth) SMOOTH_ISO_CLICK else ISO_CLICK,
            ) }

            // Not snapped: with a long lens the sharp distance is almost always between two clicks.
            Open.FOCUS -> Dial(
                name = stringResource(R.string.focus),
                stops = remember(caps) { focusStops(caps.nearestFocus) },
                value = (settings.focus ?: live?.focus ?: 0f).toDouble(),
                manual = settings.focus != null,
                snap = false,
                angle = angle,
                readout = { formatFocus(it.toFloat(), fine = true) },
                spoken = { formatFocus(it.toFloat(), fine = true) },
                side = { null },
                onValue = { dioptres -> controller.update { it.copy(focus = dioptres.toFloat()) } },
                onAuto = { controller.update { it.copy(focus = null) } },
            )

            Open.WHITE_BALANCE ->
                if (settings.whiteBalance == WhiteBalance.KELVIN && caps.kelvinRange != null) KelvinDial(settings, caps.kelvinRange, controller, angle)
                else WhiteBalanceRow(settings.whiteBalance, caps.kelvinRange != null, angle) { choice: WhiteBalance ->
                    controller.update { it.copy(whiteBalance = choice) }
                }

            Open.NOTHING, Open.FORMAT, Open.VIEW -> if (state.phase != Phase.RECORDING) lensRing()
        } }
    }
}

/** Temperature, or tint after a tap on its key. The auto key leads back to all white balances. */
@Composable
private fun KelvinDial(settings: CameraSettings, range: IntRange, controller: CameraController, angle: State<Float>) {
    var tinting by remember { mutableStateOf(false) }
    val temperature = stringResource(R.string.temperature)
    val tint = stringResource(R.string.tint)
    val kelvin = stringResource(R.string.kelvin_value)
    val green = stringResource(R.string.tint_green)
    val magenta = stringResource(R.string.tint_magenta)
    val tintText = { value: Double -> value.roundToInt().let { if (it == 0) "$tint 0" else (if (it < 0) green else magenta).format(abs(it)) } }
    val kelvinText = { value: Double -> kelvin.format(value.roundToInt()) }
    val auto = { controller.update { it.copy(whiteBalance = WhiteBalance.AUTO) } }
    if (tinting) Dial(
        name = tint,
        stops = TINT_STOPS,
        value = settings.tint.toDouble(),
        manual = true,
        snap = true,
        angle = angle,
        readout = tintText,
        spoken = tintText,
        side = { null },
        onValue = { value -> controller.update { it.copy(tint = value.roundToInt()) } },
        onAuto = auto,
        other = DialKey(stringResource(R.string.wb_kelvin), kelvinText(settings.kelvin.toDouble())) { tinting = false },
    ) else Dial(
        name = temperature,
        stops = remember(range) { kelvinStops(range) },
        value = settings.kelvin.toDouble(),
        manual = true,
        snap = true,
        angle = angle,
        readout = kelvinText,
        spoken = kelvinText,
        side = { null },
        onValue = { value -> controller.update { it.copy(kelvin = value.roundToInt()) } },
        onAuto = auto,
        other = DialKey(tint, signed(settings.tint)) { tinting = true },
    )
}

/** Lays its content out for the way the phone is held, over the same area. */
@Composable
internal fun Upright(rotation: Int, modifier: Modifier, content: @Composable BoxScope.(turn: Int) -> Unit) {
    Crossfade(rotation, modifier, Motion.smooth(), "upright") { turn ->
        BoxWithConstraints(Modifier.fillMaxSize(), Alignment.Center) {
            val onItsSide = turn % 180 != 0
            Box(
                Modifier
                    .requiredSize(if (onItsSide) maxHeight else maxWidth, if (onItsSide) maxWidth else maxHeight)
                    .rotate(-turn.toFloat()),
            ) { content(turn) }
        }
    }
}

/** Milliseconds since recording started, refreshed as each second passes. */
@Composable
fun rememberElapsed(sinceMs: Long): Long {
    // The contract doesn't say which clock is used. Boot time can't reach 2001 in milliseconds, so the value tells.
    val wallClock = sinceMs > 1_000_000_000_000
    fun elapsed() = (if (wallClock) System.currentTimeMillis() else SystemClock.elapsedRealtime()) - sinceMs
    var now by remember(sinceMs) { mutableLongStateOf(elapsed()) }
    LaunchedEffect(sinceMs) {
        while (true) {
            now = elapsed()
            delay(1000 - now.mod(1000L))
        }
    }
    return now
}

/** The clip saved most recently on this screen, for a few seconds after it was saved. */
@Composable
fun rememberFreshClip(lastClip: String?): String? {
    val known = remember { lastClip }
    var fresh by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lastClip) {
        if (lastClip != known) {
            fresh = lastClip
            delay(SAVED_NOTICE_MS)
            fresh = null
        }
    }
    return fresh
}
