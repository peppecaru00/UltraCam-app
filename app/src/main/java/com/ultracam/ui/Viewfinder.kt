package com.ultracam.ui

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.ultracam.Aid
import com.ultracam.CameraController
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.FocusArea
import com.ultracam.FrameSize
import com.ultracam.LOOK_REC709
import com.ultracam.LensCaps
import com.ultracam.Phase
import com.ultracam.R
import com.ultracam.SHADED_AIDS
import com.ultracam.Sharpness
import com.ultracam.Spot
import com.ultracam.Target
import com.ultracam.look.Luts
import com.ultracam.look.Shading
import com.ultracam.look.Source
import com.ultracam.ui.glass.Changing
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.Shown
import com.ultracam.ui.glass.liquid
import com.ultracam.ui.glass.swing
import com.ultracam.ui.glass.taken
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** How far the finger moves for a third of a stop. */
private val EV_CLICK = 16.dp
private val RETICLE = if (GLASS) 24.dp else 22.dp
private const val RETICLE_AWAKE_MS = 2_500L

/** So long after a touch the camera may still tell the place of the one before. */
private const val ANSWER_MS = 300L

/** Two places of the camera's focus are the same one, although it moves along with a face. */
private const val SAME = 0.03f

/** A finger this far from a face, as a share of the picture's width, still means it. It is what the camera takes for one, too. */
private const val REACH = 0.06f

/** Takes a touched spot to where the camera puts it. It slows down towards the end and never swings past it. */
private val glide = swing(0.24f, until = Offset(5e-4f, 5e-4f))

/** So many pictures of a camera that has just started have the wrong brightness and aren't shown. */
private const val SETTLING = 5

/** Out of focus until the camera has started again with other settings. */
@Stable
class Sight {
    /** Whether the picture is still the one from before. */
    internal var old by mutableStateOf(true)
}

/**
 * Takes the picture of a [Viewfinder] from one shape and place, [size] below [top], to the next and from one side of the phone to the other,
 * all without measuring anything again.
 */
@Composable
internal fun Modifier.changing(sight: Sight, top: Dp, size: DpSize, front: Boolean?): Modifier {
    // The surface is empty when the app comes back, so the last picture is there at once until the camera has started.
    var back by remember { mutableStateOf(false) }
    val soft = animateFloatAsState(if (sight.old) 1f else 0f, if (sight.old && back) snap() else Motion.smooth(), label = "soft")
    val goal = with(LocalDensity.current) { Rect(Offset(-size.width.toPx() / 2, top.toPx()), size.toSize()) }
    val frame = remember { Animatable(goal, Rect.VectorConverter) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(goal) { scope.launch { frame.animateTo(goal, liquid) } }
    var side by remember { mutableStateOf(front) }
    var turns by remember { mutableIntStateOf(0) }
    LaunchedEffect(front) {
        if (side != null && front != null && side != front) turns++
        side = front ?: side
    }
    val turned = animateFloatAsState(turns * 180f, swing(0.6f), label = "side")
    // The new picture appears out of the last one, for which the same surface has no room any more.
    val layer = rememberGraphicsLayer()
    val context = LocalGraphicsContext.current
    val density = LocalDensity.current
    var last by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(sight.old) {
        if (!sight.old) {
            back = false
            snapshotFlow { soft.value }.first { it == 0f }
            last = null
        } else if (!back) last = layer.taken(context, density, 0.25f)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (!sight.old) scope.launch { last = layer.taken(context, density, 0.25f) } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        back = true
        sight.old = true
    }
    return graphicsLayer {
        val now = frame.value
        scaleX = now.width / goal.width
        scaleY = now.height / goal.height
        translationX = now.center.x - goal.center.x
        translationY = now.center.y - goal.center.y
        // Never seen from behind.
        rotationY = (turned.value + 90).mod(180f) - 90
        cameraDistance = 40f
    }.clipToBounds().graphicsLayer {
        val blur = 20.dp.toPx() * soft.value
        renderEffect = if (blur > 0.5f) BlurEffect(blur, blur) else null
    }.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
        if (soft.value == 0f) return@drawWithContent
        last?.let { drawImage(it, dstSize = IntSize(this.size.width.roundToInt(), this.size.height.roundToInt()), alpha = soft.value) }
        drawRect(Body, alpha = 0.25f * soft.value)
    }
}

/**
 * The whole recorded picture, never cropped, with everything that belongs to a place in it. While recording a red frame
 * runs around it, outside the picture. [state] is without what changes several times a second, which is only in [now].
 */
@Composable
fun Viewfinder(
    controller: CameraController,
    now: State<CameraState>,
    state: CameraState,
    buffer: FrameSize,
    luts: Luts,
    rotation: Int,
    angle: State<Float>,
    modifier: Modifier,
    sight: Sight = remember { Sight() },
) {
    val recording = state.phase == Phase.RECORDING
    // With the glass the red clock tells it.
    val frame by animateColorAsState(if (recording && !GLASS) Tally else Color.Transparent, label = "recording frame")
    Box(
        modifier.drawBehind {
            val line = 3.dp.toPx()
            drawRect(
                frame,
                Offset(-line / 2, -line / 2),
                Size(size.width + line, size.height + line),
                style = Stroke(line),
            )
        },
    ) {
        val settings = state.settings
        val caps = state.caps
        // A new surface for every size: the camera then never sees a surface that is still being resized. The last picture stays until the new surface has one.
        val current = remember(controller, buffer) { Shot(buffer) }
        var last by remember { mutableStateOf<Shot?>(null) }
        if (settings != null && caps != null) {
            for (shot in listOfNotNull(last?.takeIf { it !== current }, current)) key(shot) {
                Picture(controller, shot, shot === current, state.phase == Phase.STARTING, sight, luts, settings, caps) { last = shot }
            }
            Shown(state.phase != Phase.STARTING && state.phase != Phase.FAILED, soft = false) {
                Shown(Aid.GRID in settings.aids, soft = false) { Thirds() }
                TouchFocus(controller, now, settings, caps, rotation, angle)
            }
        }
    }
}

/** One surface for the camera, and how much of its picture is there. */
private class Shot(val size: FrameSize) {
    val seen = Animatable(0f)
}

/**
 * A SurfaceView would need less power, but only a TextureView takes a RenderEffect, and changing from one to the other
 * would start the camera anew with every aid that is switched on. Only the [current] one belongs to the camera.
 */
@Composable
private fun Picture(
    controller: CameraController, shot: Shot, current: Boolean, starting: Boolean, sight: Sight, luts: Luts, settings: CameraSettings, caps: LensCaps, onSeen: () -> Unit,
) {
    // TextureView gives its surface the size of the view, also when the app comes back and without telling its listener. The camera would then send a square picture.
    val texture = remember {
        object : SurfaceTexture(false) {
            override fun setDefaultBufferSize(width: Int, height: Int) = super.setDefaultBufferSize(shot.size.width, shot.size.height)
        }.apply { setDefaultBufferSize(shot.size.width, shot.size.height) }
    }
    val waits by rememberUpdatedState(starting || !current)
    LaunchedEffect(starting, current) { if (starting && current) sight.old = true }
    LaunchedEffect(shot) {
        sight.old = true
        snapshotFlow { sight.old }.first { !it }
        shot.seen.animateTo(1f, Motion.smooth())
        onSeen()
    }
    val fresh = remember { intArrayOf(0) }
    // A picture from before keeps the look that it was made for.
    val made = remember { arrayOf(settings to caps) }
    if (current && !sight.old) made[0] = settings to caps
    val (set, can) = made[0]
    var dataSpace by remember { mutableIntStateOf(DataSpace.DATASPACE_UNKNOWN) }
    val shading = remember(luts) { Shading(luts) }
    val effect = shading.effect(
        if (can.hasLook) set.look else LOOK_REC709, can.viewCurve, set.aids intersect SHADED_AIDS, Source.VIEWFINDER, can.clipCode, dataSpace,
    )
    // It keeps its surface in the background, where the camera has to be let go.
    LifecycleStartEffect(texture, current) {
        val surface = if (current) Surface(texture) else null
        surface?.let(controller::attachPreview)
        onStopOrDispose {
            if (surface != null) controller.detachPreview()
            surface?.release()
        }
    }
    AndroidView(
        { context ->
            TextureView(context).apply {
                setSurfaceTexture(texture)
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = Unit
                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                        if (waits || !sight.old) fresh[0] = 0 else if (++fresh[0] == SETTLING) sight.old = false
                        dataSpace = surface.dataSpace
                        shading.brighten(controller.missingGain(surface.timestamp))?.let(::setRenderEffect)
                    }
                }
            }
        },
        // A shader also colours what lies around the picture.
        Modifier.fillMaxSize().graphicsLayer { alpha = shot.seen.value }.clipToBounds(),
    ) { it.setRenderEffect(effect) }
}

@Composable
private fun Thirds() = Spacer(Modifier.fillMaxSize().drawWithCache {
    val lines = Path().apply {
        for (third in 1..2) {
            moveTo(size.width * third / 3, 0f)
            lineTo(size.width * third / 3, size.height)
            moveTo(0f, size.height * third / 3)
            lineTo(size.width, size.height * third / 3)
        }
    }
    onDrawBehind { engrave(lines, Engraved, 0.75.dp.toPx(), 0.45f) }
})

private fun DrawScope.engrave(path: Path, color: Color, width: Float, alpha: Float = 1f, cap: StrokeCap = StrokeCap.Butt) =
    drawPath(path, color, alpha, Stroke(width, cap = cap))

private fun Spot.toOffset() = Offset(x, y)
private fun circle(at: Offset, radius: Float) = Path().apply { addOval(Rect(at, radius)) }

/** The four corners of a rounded box, larger for a larger one. [half] is half its width and height. */
private fun corners(at: Offset, half: Offset, path: Path) = path.apply {
    rewind()
    val short = min(half.x, half.y)
    val round = short * 0.5f
    val arm = short * 0.58f // the sides are open from here to the other corner
    for (x in listOf(-1f, 1f)) for (y in listOf(-1f, 1f)) {
        fun point(right: Float, down: Float) = at + Offset(x * (half.x - right), y * (half.y - down))
        point(0f, arm).let { moveTo(it.x, it.y) }
        point(0f, round).let { lineTo(it.x, it.y) }
        val a = point(0f, round * 0.45f)
        val b = point(round * 0.45f, 0f)
        point(round, 0f).let { cubicTo(a.x, a.y, b.x, b.y, it.x, it.y) }
        point(arm, 0f).let { lineTo(it.x, it.y) }
    }
}

private fun FaceBox.middle(picture: Size) = Offset(at.x * picture.width, at.y * picture.height)

/** Half the width and height of the box around a face, as the face is, but never too small to see. */
private fun Density.half(box: FaceBox, picture: Size) =
    Offset((box.size.x * picture.width / 2).coerceAtLeast(12.dp.toPx()), (box.size.y * picture.height / 2).coerceAtLeast(12.dp.toPx()))

/** The corners' own thickness grows with them, too. */
private fun Density.line(half: Offset) = (min(half.x, half.y) * 0.05f).coerceIn(1.25.dp.toPx(), 2.5.dp.toPx())

/** Small corners around the eye that focus is on, from the middle of the [box]. */
private fun DrawScope.eye(box: FaceBox, from: Offset, alpha: Float, path: Path) {
    val eye = box.eye ?: return
    val half = (min(box.size.x * size.width, box.size.y * size.height) * 0.13f).coerceAtLeast(5.dp.toPx())
    engrave(corners(Offset(eye.x * size.width, eye.y * size.height) - box.middle(size) + from, Offset(half, half), path), Hand, 1.5.dp.toPx(), alpha, StrokeCap.Round)
}

/** A box around everyone who can be touched, a yellow one where automatic focus is. The [touched] one has its own mark. */
@Composable
private fun Faces(boxes: State<List<FaceBox>>, touched: () -> Int?) {
    val subjects by remember(boxes) { derivedStateOf { boxes.value.map { it.subject } } }
    for (subject in subjects) key(subject) {
        // What is drawn 30 times a second is read only while drawing.
        val box = { boxes.value.find { it.subject == subject } }
        val shown by remember { derivedStateOf { box()?.shown == true && touched() != subject } }
        val followed by remember { derivedStateOf { box()?.followed == true } }
        val there = remember { Animatable(0f) }
        // Its touch mark takes over at once.
        LaunchedEffect(shown) { if (!shown && touched() == subject) there.snapTo(0f) else there.animateTo(if (shown) 1f else 0f, Motion.smooth()) }
        val clear = animateFloatAsState(if (followed) 1f else 0f, label = "clear")
        val path = remember { Path() }
        Canvas(Modifier.fillMaxSize()) {
            val now = box() ?: return@Canvas
            if (there.value == 0f) return@Canvas
            val half = half(now, size)
            engrave(corners(now.middle(size), half, path), lerp(Engraved, Hand, clear.value), line(half), there.value * (0.75f + 0.25f * clear.value), StrokeCap.Round)
            eye(now, now.middle(size), there.value * clear.value, path)
        }
    }
}

// region Touch focus

/**
 * The mark of one touch, there from the moment of the tap. It stands where the finger was, or around the face there and goes along with it.
 * [before] is what was touched until then.
 */
private class TouchMark(finger: Spot, box: FaceBox?, sharpness: Sharpness?, private var before: Target?) {
    private val sinceMs = SystemClock.uptimeMillis()

    /** Around whom, also while they can't be seen for a moment. */
    var box by mutableStateOf(box)
        private set
    var at by mutableStateOf(finger)
        private set
    var target by mutableStateOf(Target(finger, sharpness, false))
        private set
    var answered = false
        private set

    /** With the exposure scale and the mark to close it. */
    var awake by mutableStateOf(true)

    fun follow(now: Target, followed: FaceBox?) {
        if (before?.let { hypot(it.at.x - now.at.x, it.at.y - now.at.y) < SAME } == true && SystemClock.uptimeMillis() - sinceMs < ANSWER_MS) {
            before = now
            return
        }
        answered = true
        // Focus that stays somewhere isn't on anybody, also when somebody was followed just before.
        if (now.stays) box = null else if (followed != null) box = followed
        at = now.at
        target = now
    }
}

/**
 * A tap focuses and measures the light there, or with [FocusArea.SPOT] only takes focus there. A long press focuses and measures once and
 * keeps both. While something is touched, a finger going up or down turns the exposure.
 */
@Composable
private fun TouchFocus(
    controller: CameraController,
    now: State<CameraState>,
    settings: CameraSettings,
    caps: LensCaps,
    rotation: Int,
    angle: State<Float>,
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    var picture by remember { mutableStateOf(IntSize.Zero) }
    var mark by remember { mutableStateOf<TouchMark?>(null) }
    val boxes = remember { mutableStateOf(emptyList<FaceBox>()) }
    val hasEv = caps.evRange.start < caps.evRange.endInclusive
    // The camera answers a moment later, so a turn counts from here.
    var from by remember { mutableFloatStateOf(0f) }
    var ev by remember { mutableFloatStateOf(0f) }
    var travel by remember { mutableFloatStateOf(0f) }

    fun spot(at: Offset) = spotAt(at.x, at.y, picture.width.toFloat(), picture.height.toFloat())

    /** Whose box the finger is in, or next to if that is small, and of several the closest. */
    fun boxAt(at: Spot) = boxes.value.filter(FaceBox::shown).map { box ->
        val way = Offset(at.x * picture.width, at.y * picture.height) - box.middle(picture.toSize())
        val half = with(density) { half(box, picture.toSize()) } * 1.2f
        Triple(box, way.getDistance(), abs(way.x) < half.x && abs(way.y) < half.y)
    }.filter { (_, distance, inside) -> inside || distance < REACH * picture.width }.minByOrNull { it.second }?.first

    fun focus(at: Spot, lock: Boolean = false) {
        mark = TouchMark(at, boxAt(at), Sharpness.SEARCHING.takeIf { settings.focus == null }, now.value.target)
        // What takes the taps knows only the first settings.
        if (!lock && now.value.caps?.area == FocusArea.SPOT) controller.update { it.copy(spot = at) } else controller.focusAt(at, lock)
    }

    LaunchedEffect(now) {
        val follower = FaceFollower()
        snapshotFlow { now.value.run { target to faces } }.collectLatest { (target, faces) ->
            boxes.value = follower.follow(faces, SystemClock.uptimeMillis())
            if (target == null) {
                if (mark?.answered == true) mark = null
            } else (mark ?: TouchMark(target.at, null, target.sharpness, null).also { mark = it }).follow(target, boxes.value.find { it.followed && it.shown })
            // Without news nothing would take away the box of someone who has gone.
            if (boxes.value.size > faces.size) {
                delay(LOST_MS)
                boxes.value = follower.follow(faces, SystemClock.uptimeMillis())
            }
        }
    }
    LaunchedEffect(mark) {
        // The camera may be busy with something else and never answer.
        delay(ANSWER_MS * 3)
        if (now.value.target == null) mark = null
    }

    /** What is touched already, when the finger is on its mark or on the one that closes it. */
    fun touched(touch: Offset) = mark?.takeIf {
        val box = it.box
        if (box != null) return@takeIf boxAt(spot(touch))?.subject == box.subject
        with(density) {
            val at = Offset(it.at.x * picture.width, it.at.y * picture.height)
            val close = at + closeMark(at, picture.toSize(), angle.value).turned(angle.value)
            (touch - at).getDistance() < (if (GLASS) 18 else 30).dp.toPx() || !GLASS && it.awake && (touch - close).getDistance() < 22.dp.toPx()
        }
    }

    fun startTurn() {
        from = settings.ev
        ev = settings.ev
        travel = 0f
    }

    fun turn(clicks: Int) {
        val next = turnedEv(from, clicks, caps.evRange)
        if (mark == null || next == ev) return
        ev = next
        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        controller.update { it.copy(ev = next) }
    }

    val name = stringResource(R.string.viewfinder)
    val faces by remember(now) { derivedStateOf { now.value.faces.size } }
    val facesFound = pluralStringResource(R.plurals.faces, faces, faces)
    val middle = Spot(0.5f, 0.5f)
    val actions = buildList {
        if (faces > 0) add(CustomAccessibilityAction(stringResource(R.string.follow_next)) {
            val all = boxes.value.filter(FaceBox::shown).sortedBy { it.at.x }
            all.getOrNull((all.indexOfFirst { it.subject == mark?.box?.subject } + 1) % all.size.coerceAtLeast(1))?.let { focus(it.at) }
            true
        })
        add(CustomAccessibilityAction(stringResource(R.string.focus_middle)) { focus(middle); true })
        add(CustomAccessibilityAction(stringResource(R.string.lock_middle)) { focus(middle, lock = true); true })
        if (hasEv && mark != null) {
            add(CustomAccessibilityAction(stringResource(R.string.brighter)) { startTurn(); turn(1); true })
            add(CustomAccessibilityAction(stringResource(R.string.darker)) { startTurn(); turn(-1); true })
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { picture = it }
            .semantics {
                contentDescription = name
                if (faces > 0) stateDescription = facesFound
                customActions = actions
            }
            .pointerInput(controller) {
                detectTapGestures(
                    onLongPress = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        touched(it)?.let { mark -> controller.focusAt(mark.target.at, lock = true) } ?: focus(spot(it), lock = true)
                    },
                    onTap = { if (touched(it)?.target?.stays == false) controller.focusAt(null) else focus(spot(it)) },
                )
            }
            .draggable(
                rememberDraggableState { delta ->
                    travel += if (rotation == 0 || rotation == 90) -delta else delta
                    turn((travel / with(density) { EV_CLICK.toPx() }).roundToInt())
                },
                // Up and down as the person sees it. Also when it turns nothing, or it would count as a tap where the finger leaves.
                if (rotation % 180 == 0) Orientation.Vertical else Orientation.Horizontal,
                onDragStarted = { startTurn() },
            ),
    ) {
        Faces(boxes) { mark?.box?.subject }
        Changing(mark, Modifier.fillMaxSize()) { shown, there ->
            if (shown != null) Reticle(shown, there, shown === mark, settings.ev, caps.evRange.takeIf { hasEv }, angle) { controller.focusAt(null) }
        }
    }
}

/** This place next to a reticle, in the picture, when the phone is turned by [degrees]. */
private fun Offset.turned(degrees: Float): Offset {
    val turn = Math.toRadians(degrees.toDouble())
    val across = cos(turn).toFloat()
    val along = sin(turn).toFloat()
    return Offset(x * across - y * along, x * along + y * across)
}

/** 1 when what belongs next to the reticle has room on its right, -1 where the picture ends there. */
private fun Density.reticleSide(at: Offset, picture: Size, angle: Float, half: Float = RETICLE.toPx()) =
    if (picture.toRect().contains(at + Offset(half + 40.dp.toPx(), 0f).turned(angle))) 1 else -1

private fun Density.closeMark(at: Offset, picture: Size, angle: Float): Offset {
    val above = Offset(reticleSide(at, picture, angle) * (RETICLE + 9.dp).toPx(), -(RETICLE + 5.dp).toPx())
    return if (picture.toRect().contains(at + above.turned(angle))) above else Offset(above.x, -above.y)
}

/**
 * The corners of a rounded box, as around a face. They are further apart while the lens searches, close when the picture is sharp and are
 * faint when it isn't. With a dot it only measures light. The small sun shows the exposure, the padlock that everything stays as it is.
 * After a moment only the faint corners are left. Without [GLASS] it is a ring that opens like the split picture in an old rangefinder.
 */
@Composable
private fun Reticle(
    mark: TouchMark,
    there: State<Float>,
    present: Boolean,
    ev: Float,
    evRange: ClosedFloatingPointRange<Float>?,
    angle: State<Float>,
    onRelease: () -> Unit,
) {
    val (_, sharpness, locked, stays) = mark.target
    val glided = animateOffsetAsState(mark.at.toOffset(), glide, label = "touched")
    val at = remember(mark) { derivedStateOf { mark.box?.at?.toOffset() ?: glided.value } }
    val searching = sharpness == Sharpness.SEARCHING
    // What is always there would light up again whenever the camera moves.
    LaunchedEffect(sharpness.takeUnless { stays }, locked, ev) {
        mark.awake = true
        if (!searching || stays) {
            delay(RETICLE_AWAKE_MS)
            mark.awake = false
        }
    }
    val lit by animateFloatAsState(if (mark.awake) 1f else 0f, swing(0.6f), label = "reticle")
    val opened by animateFloatAsState(if (searching) 1f else 0f, Motion.smooth(), label = "searching")
    val apart by animateFloatAsState(if (sharpness == Sharpness.BLURRED) 1f else 0f, Motion.snappy(), label = "blurred")
    // The corners come in large, settle around the spot and blink twice.
    val arriving = remember(mark) { Animatable(if (GLASS) 0.9f else 0f) }
    val blinking = remember(mark) { Animatable(1f) }
    LaunchedEffect(mark) {
        arriving.animateTo(0f, swing(0.32f, 0.2f))
        if (GLASS) repeat(2) {
            blinking.animateTo(0.35f, swing(0.16f))
            blinking.animateTo(1f, swing(0.2f))
        }
    }
    // The sun glides from click to click.
    val sun = animateFloatAsState(ev, Motion.touch(), label = "sun")
    val square = remember { Path() }
    val breath by if (searching && !GLASS) rememberInfiniteTransition(label = "searching")
        .animateFloat(0.4f, 1f, infiniteRepeatable(tween(450), RepeatMode.Reverse), label = "searching")
    else remember { mutableFloatStateOf(1f) }

    val padlock = painterResource(R.drawable.wb_locked)
    Canvas(Modifier.fillMaxSize()) {
        val middle = Offset(at.value.x * size.width, at.value.y * size.height)
        val box = mark.box
        val half = if (box == null) RETICLE.toPx().let { Offset(it, it) } else half(box, size)
        // How far it reaches to the side and down as the person sees it.
        val turned = if (box == null) listOf(half) else listOf(half.turned(angle.value), half.turned(-angle.value))
        val across = turned.maxOf { abs(it.x) }
        val down = turned.maxOf { abs(it.y) }
        val side = reticleSide(middle, size, angle.value, across)
        // Around a large face there may be no room at all, and then it is inside.
        fun beside(way: Offset, room: Float) = if (size.toRect().contains(middle + Offset(way.x * (across + room), way.y * (down + room)).turned(angle.value))) 1 else -1
        val alpha = (0.55f + 0.45f * lit) * there.value
        withTransform({
            translate(middle.x, middle.y)
            rotate(angle.value, Offset.Zero)
        }) {
            if (box != null || GLASS) {
                val seen = (if (box != null) 0.8f + 0.2f * lit else 0.55f + 0.45f * lit) * there.value * blinking.value * (1 - 0.4f * apart.coerceIn(0f, 1f))
                val large = 1 + if (box != null) arriving.value * 0.3f else arriving.value + 0.12f * opened
                // The box lies as the picture does, however the phone is held.
                rotate(-angle.value, Offset.Zero) {
                    engrave(corners(Offset.Zero, half * large, square), Hand, line(half) * (if (locked) 2f else 1.5f), seen, StrokeCap.Round)
                    if (box != null) eye(box, Offset.Zero, seen, square) else if (sharpness == null) drawCircle(Hand, 2.dp.toPx(), Offset.Zero, seen)
                }
            } else if (sharpness == null) {
                engrave(circle(Offset.Zero, 12.dp.toPx()), Engraved, 1.5.dp.toPx(), alpha)
                drawCircle(Engraved, 2.dp.toPx(), Offset.Zero, alpha)
            } else {
                val gap = 24f * opened
                val ring = Path().apply {
                    for (up in listOf(-1, 1)) {
                        val shift = Offset(up * apart * 4.dp.toPx(), up * apart * 1.dp.toPx())
                        arcTo(Rect(shift, half.x), up * gap, up * (180f - 2 * gap), forceMoveTo = true)
                    }
                }
                engrave(ring, if (sharpness == Sharpness.SHARP) Hand else Engraved, (if (locked) 2.5f else 1.5f).dp.toPx(), alpha * breath)
            }
            if (locked) {
                val lock = 18.dp.toPx()
                translate(-lock / 2, if (beside(Offset(0f, 1f), 24.dp.toPx()) > 0) down + 5.dp.toPx() else down - 5.dp.toPx() - lock) {
                    drawCircle(Body, lock * 0.62f, Offset(lock / 2, lock / 2), alpha * 0.45f)
                    with(padlock) { draw(Size(lock, lock), alpha, ColorFilter.tint(Hand)) }
                }
            }
            val close = 3.5.dp.toPx()
            val corner = closeMark(middle, size, angle.value)
            if (!GLASS && lit > 0f) engrave(Path().apply {
                moveTo(corner.x - close, corner.y - close)
                lineTo(corner.x + close, corner.y + close)
                moveTo(corner.x + close, corner.y - close)
                lineTo(corner.x - close, corner.y + close)
            }, Engraved, 1.5.dp.toPx(), lit)
            if (evRange != null && lit > 0f) evScale(sun.value, evRange, side * (across + beside(Offset(side.toFloat(), 0f), 40.dp.toPx()) * 22.dp.toPx()), lit * there.value)
        }
    }

    val name = stringResource(R.string.focus_point)
    val value = stringResource(
        when (sharpness) {
            Sharpness.SEARCHING -> R.string.focus_searching
            Sharpness.SHARP -> R.string.focus_sharp
            Sharpness.BLURRED -> R.string.focus_blurred
            null -> R.string.only_light
        },
    )
    val spoken = if (locked) stringResource(R.string.locked_state, value) else value
    val release = stringResource(R.string.automatic_again)
    // Touches go to the picture below, which knows a tap from a turn.
    if (present) Box(
        Modifier
            .layout { measurable, constraints ->
                val placed = measurable.measure(Constraints())
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placed.place(
                        (at.value.x * constraints.maxWidth - placed.width / 2f).roundToInt(),
                        (at.value.y * constraints.maxHeight - placed.height / 2f).roundToInt(),
                    )
                }
            }
            .size(64.dp)
            .semantics {
                contentDescription = name
                stateDescription = spoken
                if (!stays) {
                    liveRegion = LiveRegionMode.Polite
                    onClick(release) { onRelease(); true }
                }
            },
    )
}

/** A line at [x] with a sun that rises as the picture gets brighter. */
private fun DrawScope.evScale(ev: Float, range: ClosedFloatingPointRange<Float>, x: Float, alpha: Float) {
    val reach = 42.dp.toPx()
    val y = -ev / max(-range.start, range.endInclusive) * reach
    val room = 11.dp.toPx()
    val color = if (ev == 0f && !GLASS) Engraved else Hand
    engrave(Path().apply {
        if (y - room > -reach) {
            moveTo(x, -reach)
            lineTo(x, y - room)
        }
        if (y + room < reach) {
            moveTo(x, y + room)
            lineTo(x, reach)
        }
        if (abs(y) > room) {
            moveTo(x - 4.dp.toPx(), 0f)
            lineTo(x + 4.dp.toPx(), 0f)
        }
    }, if (GLASS) Hand else Engraved, 1.25.dp.toPx(), alpha)
    engrave(Path().apply {
        addOval(Rect(Offset(x, y), 3.5.dp.toPx()))
        for (ray in 0 until 8) {
            val direction = Offset(cos(ray * PI / 4).toFloat(), sin(ray * PI / 4).toFloat())
            val start = Offset(x, y) + direction * 6.2.dp.toPx()
            val end = Offset(x, y) + direction * 7.6.dp.toPx()
            moveTo(start.x, start.y)
            lineTo(end.x, end.y)
        }
    }, color, 1.5.dp.toPx(), alpha, StrokeCap.Round)
}

// endregion
