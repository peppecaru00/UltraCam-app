package com.ultracam.ui

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.SurfaceView
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.R
import com.ultracam.clips.Clip
import com.ultracam.clips.ClipDetails
import com.ultracam.clips.ClipKind
import com.ultracam.clips.ExportSettings
import com.ultracam.clips.RawPlayer
import com.ultracam.clips.openProres
import com.ultracam.clips.openRaw
import com.ultracam.look.LOGS
import com.ultracam.look.Luts
import com.ultracam.look.Source
import com.ultracam.ui.glass.Door
import com.ultracam.ui.glass.LocalGlass
import com.ultracam.ui.glass.LocalTouches
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.OnGlass
import com.ultracam.ui.glass.Passing
import com.ultracam.ui.glass.Pill
import com.ultracam.ui.glass.RoundKey
import com.ultracam.ui.glass.SLIDER_KNOB
import com.ultracam.ui.glass.Shown
import com.ultracam.ui.glass.SliderFace
import com.ultracam.ui.glass.Swap
import com.ultracam.ui.glass.clearOfCamera
import com.ultracam.ui.glass.closing
import com.ultracam.ui.glass.dimmed
import com.ultracam.ui.glass.glass
import com.ultracam.ui.glass.liquid
import com.ultracam.ui.glass.place
import com.ultracam.ui.glass.rememberGlass
import com.ultracam.ui.glass.swelling
import com.ultracam.ui.glass.swells
import com.ultracam.ui.glass.swing
import java.io.IOException
import java.text.DecimalFormatSymbols
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val CONTROLS_MS = 3_000L
private val SWIPE = 56.dp

/** A timeline that has less than this gets a line of its own. */
private val SHORTEST = 260.dp

/** The timeline as measured in Apple's Photos: as high as a key, and higher while a finger moves it, where the keys on it give way to the times. */
private val GROWN = 70.dp
private const val HOLD_MS = 80L

private enum class Side { DETAILS, LOOK, EXPORT }

/** What the gallery remembers: the look clips are shown with and the last export. */
fun galleryChoices(context: Context) = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)!!

/**
 * One clip of [clips] in the whole window, with controls that a tap shows and that go away by themselves while it plays. Two
 * fingers or a double tap magnify. It is as much [there] as its picture has grown out of its place in the grid, [home], into which it goes back when it [leaves].
 * The question before [onDelete] comes out of the key that is [bin]. [onHdr] tells whether its picture is one that no glass can show.
 */
@Composable
fun ViewerScreen(
    clips: List<Clip>,
    clip: Clip,
    pictures: Pictures,
    startExporting: Boolean,
    there: State<Float>,
    leaves: Boolean,
    home: () -> Rect?,
    bin: Door,
    onClip: (Clip) -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onExport: (ExportSettings) -> Unit,
    onHdr: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var shown by remember { mutableStateOf(!GLASS) }
    var side by remember { mutableStateOf<Side?>(null) }
    var touches by remember { mutableIntStateOf(0) }
    var scrubbing by remember { mutableStateOf(false) }
    // While a finger holds the timeline there is nothing else.
    var alone by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    BackHandler(!leaves, onClose)
    BackHandler(!leaves && side != null) { side = null }

    // Also tell where to go on after the app was in the background.
    var positionMs by remember(clip.file) { mutableLongStateOf(0) }
    var playing by remember(clip.file) { mutableStateOf(clip.kind != ClipKind.CINEMADNG) }

    var durationMs by remember(clip.file) { mutableLongStateOf(pictures[clip]?.durationMs ?: 0) }
    var playback by remember(clip.file) { mutableStateOf<Playback?>(null) }
    var problem by remember(clip.file) { mutableStateOf<String?>(null) }
    var trimMs by remember(clip.file) { mutableStateOf<LongRange?>(null) }
    val one = remember { Mutex() }
    if (clip.kind != ClipKind.CINEMADNG) LaunchedEffect(clip.file) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Waits until the clip before is closed; the phone may not have the memory or the decoders for two.
            one.withLock {
                var opened: Playback? = null
                try {
                    // Assigned inside, so that one that opens after the person went on is closed too.
                    withContext(Dispatchers.IO) { opened = (if (clip.kind == ClipKind.UCRAW) openRaw(context, clip) else openProres(context, clip))?.let(::RawPlayback) }
                    if (opened == null) opened = MoviePlayback(context, clip)
                    val now = opened ?: return@withLock
                    now.seekTo(positionMs)
                    now.muted = muted
                    now.playing = playing
                    playback = now
                    while (true) {
                        if (!scrubbing) {
                            positionMs = now.positionMs
                            playing = now.playing
                        }
                        if (now.durationMs > 0) durationMs = now.durationMs
                        // As smooth as the screen. Only what is drawn follows it.
                        if (playing && !scrubbing) withFrameMillis {} else delay(50)
                    }
                } catch (e: IOException) {
                    problem = e.message
                } finally {
                    playback = null
                    opened?.close()
                }
            }
        }
    }

    LaunchedEffect(leaves) {
        shown = !leaves
        side = if (startExporting && !leaves) Side.EXPORT else null
        if (leaves) {
            playing = false
            playback?.playing = false
        }
    }

    val window = LocalWindowInfo.current.containerSize
    var details by remember(clip.file) { mutableStateOf(pictures[clip]) }
    var tried by remember(clip.file) { mutableStateOf(false) }
    LaunchedEffect(clip.file) {
        if (clip.kind == ClipKind.CINEMADNG) pictures.large(clip, maxOf(window.width, window.height))?.let { details = it }
        else if (details == null) details = pictures.load(clip)
        tried = true
    }

    val movie = playback as? MoviePlayback
    val hdr = movie?.let { it.curve == null && it.hdr } == true
    DisposableEffect(hdr) {
        onHdr(hdr)
        onDispose { onHdr(false) }
    }
    val luts = lutsOf(context)
    val choices = remember { galleryChoices(context) }
    var chosen by remember { mutableStateOf(choices.getString("look", null) ?: LOOK_REC709) }
    val onLook = { it: String ->
        chosen = it
        choices.edit { putString("look", it) }
    }
    val raw = (playback as? RawPlayback)?.raw
    val curves = (movie?.curve ?: raw?.curve)?.let(::setOf) ?: LOGS
    // A LUT for the other curve waits for the next clip in that.
    val look = if (luts.fits(chosen, curves)) chosen else LOOK_REC709
    val shelf = rememberLutShelf(luts, look, curves, onLook)
    val log = movie?.curve != null || raw?.curve != null
    val exports = clip.kind == ClipKind.UCRAW || details?.log == true
    // Stays open while the next clip opens, and goes when that one isn't log.
    val panel = side.takeUnless { it == Side.LOOK && (clip.kind != ClipKind.MOVIE || (raw != null || movie?.known == true) && !log) }

    val runs = playback != null && playing
    val view = LocalView.current
    DisposableEffect(runs) {
        view.keepScreenOn = runs
        onDispose { view.keepScreenOn = false }
    }
    val controlsMs = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(CONTROLS_MS, containsControls = true) ?: CONTROLS_MS
    LaunchedEffect(shown, runs, scrubbing, alone, side, touches) {
        if (shown && runs && !scrubbing && !alone && side == null) {
            delay(controlsMs)
            shown = false
        }
    }

    val at = clips.indexOf(clip)
    fun go(by: Int) {
        touches++
        clips.getOrNull(at + by)?.let(onClip)
    }

    val picture = @Composable {
        AnimatedContent(clip, Modifier.fillMaxSize(), {
            val way = if (clips.indexOf(targetState) < clips.indexOf(initialState)) -1 else 1
            val slides = swing(0.42f, until = IntOffset.VisibilityThreshold)
            slideInHorizontally(slides) { it * way } togetherWith slideOutHorizontally(slides) { -it * way } using null
        }, contentKey = { it.file }, label = "clip") { one ->
            // The player already belongs to the next one while this slides away.
            val here = one.file == clip.file
            Picture(
                one, movie.takeIf { here }, raw.takeIf { here }, if (here) details else pictures[one], look, luts, there, leaves, home,
                onTap = { if (panel == null) shown = !shown else if (panel != Side.EXPORT) side = null },
                onSwipe = { if (panel != Side.EXPORT) go(it) },
            )
        }
    }
    val onScrub = { it: Long ->
        if (!scrubbing) playback?.scrub(true)
        scrubbing = true
        positionMs = it
        playback?.seekTo(it)
        Unit
    }
    val onScrubbed = {
        if (scrubbing) playback?.scrub(false)
        scrubbing = false
    }
    val onPlay = {
        touches++
        playing = !playing
        playback?.playing = playing
    }
    val timeline = @Composable {
        val marks = trimMs.takeIf { panel == Side.EXPORT }
        if (GLASS) Scrubber({ positionMs }, durationMs, marks, playing, playback != null, muted, alone, { alone = it }, onScrub, onScrubbed, onPlay) {
            touches++
            muted = !muted
            playback?.muted = muted
        } else Timeline(positionMs, durationMs, marks, onScrub, onScrubbed)
    }
    val room = remember { mutableStateOf(IntSize.Zero) }
    val opened = animateFloatAsState(if (panel != null) 1f else 0f, if (panel != null) swing(0.4f, 0.18f) else swing(0.36f), label = "panel")
    // The panel is on it too, although it is beside the picture: the light on its edge comes from there.
    val glass = rememberGlass()
    Halves(there, opened, panel, room, {
        val text = when {
            problem != null -> problem
            movie?.failed == true -> stringResource(R.string.cant_play)
            clip.kind == ClipKind.CINEMADNG && tried && details == null -> stringResource(R.string.unreadable)
            else -> null
        }
        val problemText = @Composable {
            Passing(text, Modifier.align(Alignment.Center)) { Text(it, Modifier.padding(Space.xl).background(Band, plate).padding(Space.m), textAlign = TextAlign.Center) }
        }
        if (GLASS) OnGlass({ picture() }, hdr, glass) {
            problemText()
            // Also beside a panel as wide as the window, so that what goes then stays where it is.
            Box(Modifier.fillMaxHeight().wrapContentWidth(Alignment.Start, unbounded = true).width(with(LocalDensity.current) { window.width.toDp() })) {
                Shown(panel == null && shown, Modifier.align(Alignment.TopCenter)) {
                    Row(Modifier.fillMaxWidth().clearOfCamera().padding(horizontal = Space.l, vertical = Space.s), Arrangement.spacedBy(Space.m), Alignment.CenterVertically) {
                        RoundKey(R.drawable.gl_back, stringResource(R.string.close), onClick = onClose)
                        val previous = stringResource(R.string.previous_clip)
                        val next = stringResource(R.string.next_clip)
                        Box(Modifier.weight(1f), Alignment.Center) {
                            Pill {
                                Swap(clip.name, at = Alignment.Center) { Text(it, Modifier.padding(horizontal = Space.l).semantics {
                                    heading()
                                    // With the eyes one swipes over the picture.
                                    customActions = listOfNotNull(
                                        CustomAccessibilityAction(previous) { go(-1); true }.takeIf { panel != Side.EXPORT && at > 0 },
                                        CustomAccessibilityAction(next) { go(1); true }.takeIf { panel != Side.EXPORT && at < clips.lastIndex },
                                    )
                                }, style = Type.format, overflow = TextOverflow.MiddleEllipsis, maxLines = 1) }
                            }
                        }
                        Spacer(Modifier.size(KEY_SIZE))
                    }
                }
                val aside = window.width > window.height
                // It goes up and down with the panel, although the room for it changes at once. Beside a panel there is another one.
                val lifted = Modifier.offset { IntOffset(0, if (aside) 0 else (room.value.height * ((if (panel != null) 1 else 0) - opened.value)).roundToInt()) }
                Shown(shown || panel != null, Modifier.align(Alignment.BottomCenter).then(lifted)) {
                    Swap(aside && panel != null) { beside ->
                        val all = if (aside) !beside else panel == null
                        val place = if (!beside) Modifier else Modifier.layout { measurable, space ->
                            val it = measurable.measure(space.copy(minWidth = 0, maxWidth = space.maxWidth - room.value.width))
                            layout(space.maxWidth, it.height) { it.place(0, 0) }
                        }
                        Column(
                            place.clearOfCamera(right = !beside).padding(start = Space.l, end = Space.l, bottom = if (aside) Space.l else Space.xl), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally,
                        ) {
                            Console {
                                if (clip.kind == ClipKind.CINEMADNG) Pill { Text(stringResource(R.string.cinemadng_opens), Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s), textAlign = TextAlign.Center) }
                                else timeline()
                                // They keep their places while the timeline is alone.
                                val keys = @Composable { content: @Composable RowScope.() -> Unit ->
                                    Box { Shown(all) { Shown(!alone, stays = true, leaves = swing(0.2f), comes = Motion.away()) { Pill(content = content) } } }
                                }
                                keys { IconButton(R.drawable.gl_share, stringResource(R.string.share), onClick = onShare) }
                                keys {
                                    val apart = Modifier.width(54.dp)
                                    if (log) IconButton(R.drawable.gl_look, stringResource(R.string.look), apart) { side = Side.LOOK }
                                    IconButton(R.drawable.gl_info, stringResource(R.string.details), apart) { side = Side.DETAILS }
                                    if (exports) IconButton(R.drawable.gl_export, stringResource(R.string.export), apart) { side = Side.EXPORT }
                                }
                                keys { IconButton(R.drawable.gl_delete, stringResource(R.string.delete), Modifier.onGloballyPositioned { bin.place = it.place() }, onClick = onDelete) }
                            }
                        }
                    }
                }
            }
        }
        if (GLASS) return@Halves
        picture()
        problemText()
        if (panel == null && shown) TopBar(clip.name, Modifier.align(Alignment.TopCenter)) {
            IconButton(R.drawable.ic_close, stringResource(R.string.close), onClick = onClose)
        }
        if (shown || panel != null) Column(Modifier.align(Alignment.BottomCenter)) {
            if (log && panel == null) ViewButton(look, look != LOOK_NONE, Modifier.align(Alignment.End).displayCutoutPadding().padding(Space.s)) { side = Side.LOOK }
            Column(Modifier.fillMaxWidth().background(Band).displayCutoutPadding().padding(bottom = Space.s)) {
                if (clip.kind == ClipKind.CINEMADNG) Text(
                    stringResource(R.string.cinemadng_opens), Modifier.fillMaxWidth().padding(Space.l), textAlign = TextAlign.Center,
                )
                else timeline()
                Box(Modifier.fillMaxWidth().padding(horizontal = Space.m)) {
                    if (panel == null) Row {
                        IconButton(R.drawable.ic_info, stringResource(R.string.details)) { side = Side.DETAILS }
                        IconButton(R.drawable.ic_share, stringResource(R.string.share), onClick = onShare)
                    }
                    Row(Modifier.align(Alignment.Center)) {
                        IconButton(R.drawable.ic_previous, stringResource(R.string.previous_clip), enabled = panel != Side.EXPORT && at > 0) { go(-1) }
                        if (clip.kind == ClipKind.CINEMADNG) Spacer(Modifier.size(KEY_SIZE))
                        else IconButton(if (playing) R.drawable.ic_pause else R.drawable.ic_play, stringResource(if (playing) R.string.pause else R.string.play), enabled = playback != null, onClick = onPlay)
                        IconButton(R.drawable.ic_next, stringResource(R.string.next_clip), enabled = panel != Side.EXPORT && at < clips.lastIndex) { go(1) }
                    }
                    if (panel == null) Row(Modifier.align(Alignment.CenterEnd)) {
                        if (exports) IconButton(R.drawable.ic_export, stringResource(R.string.export)) { side = Side.EXPORT }
                        IconButton(R.drawable.ic_delete, stringResource(R.string.delete), onClick = onDelete)
                    }
                }
            }
        }
    }) {
        CompositionLocalProvider(LocalGlass provides glass) {
            when (it) {
                Side.DETAILS -> Panel({}, { side = null }, Modifier) { Details(clip, details) }
                Side.LOOK -> Panel({ AddLut(shelf) }, { side = null }, Modifier, shelf.problem, shelf::forgetProblem) { Looks(look, luts, shelf) }
                Side.EXPORT -> ExportPanel(Modifier, { onExport(it.copy(trimMs = trimMs)) }, { side = null }, logs = setOf(clip.log).takeIf { clip.kind == ClipKind.MOVIE }, look = look, onLook = onLook) {
                    Trim(trimMs, { positionMs }, durationMs) { trimMs = it }
                }
            }
        }
    }
}

/**
 * The [picture] with its controls and, when it is [opened], the panel of a [side] below it or, with the phone on its side, beside it. The
 * picture has its new size at once, and what is in it moves there by itself; [room] is what the panel takes of it.
 */
@Composable
private fun Halves(there: State<Float>, opened: State<Float>, side: Side?, room: MutableState<IntSize>, picture: @Composable BoxScope.() -> Unit, panel: @Composable (Side) -> Unit) {
    val open by remember { derivedStateOf { opened.value > 0 } }
    var last by remember { mutableStateOf(side) }
    if (side != null) last = side
    Layout(
        {
            Box(content = picture)
            // It lies in the lower right corner.
            val room = WindowInsets.displayCutout.only(WindowInsetsSides.Right + WindowInsetsSides.Bottom)
            last?.takeIf { open || side != null }?.let { Box(Modifier.windowInsetsPadding(room)) { panel(it) } }
        },
        Modifier.fillMaxSize().drawBehind { drawRect(Body, alpha = there.value.coerceIn(0f, 1f)) }.pointerInput(Unit) {},
    ) { parts, space ->
        val (width, height) = IntSize(space.maxWidth, space.maxHeight)
        val wide = width > height
        val second = parts.getOrNull(1)?.measure(Constraints(maxWidth = width, maxHeight = if (wide) height else height * 3 / 5))
        if (second != null) room.value = IntSize(second.width, second.height)
        val taken = second?.takeIf { side != null }
        val first = parts[0].measure(
            Constraints.fixed(if (wide) width - (taken?.width ?: 0) else width, if (wide) height else height - (taken?.height ?: 0)),
        )
        layout(width, height) {
            first.place(0, 0)
            second?.placeWithLayer(width - second.width, height - second.height) {
                val left = 1 - opened.value
                if (wide) translationX = left * second.width else translationY = left * second.height
            }
        }
    }
}

/**
 * The timeline and the keys on the left, in the middle and on the right. The keys are below the timeline, or with the phone on its side on one line with it,
 * which leaves more of the picture free. There a timeline that grows does so upwards.
 */
@Composable
private fun Console(parts: @Composable () -> Unit) = Layout(parts, Modifier.fillMaxWidth()) { all, room ->
    val (left, middle, right) = all.drop(1).map { it.measure(Constraints()) }
    val apart = if (middle.width > 0) 10.dp.roundToPx() else 0
    val rest = room.maxWidth - left.width - middle.width - right.width - 3 * apart
    val beside = rest >= SHORTEST.roundToPx()
    val line = all[0].measure(Constraints.fixedWidth(if (beside) rest else room.maxWidth))
    val keys = maxOf(left.height, middle.height, right.height)
    val height = if (beside) maxOf(line.height, keys) else line.height + if (keys > 0) 38.dp.roundToPx() + keys else 0
    layout(room.maxWidth, height) {
        line.place(if (beside) left.width + apart else 0, if (beside) height - line.height else 0)
        left.place(0, height - left.height)
        middle.place(if (beside) left.width + line.width + 2 * apart else (room.maxWidth - middle.width) / 2, height - middle.height)
        right.place(room.maxWidth - right.width, height - right.height)
    }
}

/** How much larger a pinch makes the picture that asks for [much]: freely from 1 to [most], and beyond that it gives way less and less. */
internal fun pinched(much: Float, most: Float) = when {
    much < 1 -> much.pow(0.35f)
    much > most -> most * (much / most).pow(0.25f)
    else -> much
}

@Composable
private fun Picture(
    clip: Clip,
    movie: MoviePlayback?,
    raw: RawPlayer?,
    details: ClipDetails?,
    look: String,
    luts: Luts,
    there: State<Float>,
    leaves: Boolean,
    home: () -> Rect?,
    onTap: () -> Unit,
    onSwipe: (Int) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val width = movie?.size?.run { width * pixelWidthHeightRatio } ?: details?.width?.toFloat() ?: 16f
    val height = movie?.size?.height?.toFloat() ?: details?.height?.toFloat() ?: 9f
    val fit = min(constraints.maxWidth / width, constraints.maxHeight / height)
    // How many times as large as it fits. One pixel of the clip on one of the screen, to judge the focus; more for clips that have hardly more than the screen.
    val near = maxOf(1 / fit, 2f)
    // 200 %: two pixels of the screen for one of the clip, each way.
    val most = maxOf(2 / fit, near)
    val scope = rememberCoroutineScope()
    val big = remember(clip.file) { Animatable(1f) }
    val zoomed by remember(big) { derivedStateOf { big.value > 1.001f } }
    // From the middle; while nothing is magnified, a finger moves it to the side.
    val pan = remember(clip.file) { Animatable(Offset.Zero, Offset.VectorConverter) }
    fun panned(to: Offset, big: Float): Offset {
        val x = ((width * fit * big - constraints.maxWidth) / 2).coerceAtLeast(0f)
        val y = ((height * fit * big - constraints.maxHeight) / 2).coerceAtLeast(0f)
        return Offset(to.x.coerceIn(-x, x), to.y.coerceIn(-y, y))
    }

    // Where it stands while nothing is magnified, and where it is seen on its way there from somewhere else or with another size.
    val stands = Rect(Offset(constraints.maxWidth - width * fit, constraints.maxHeight - height * fit) / 2f, Size(width * fit, height * fit))
    val seen = remember(clip.file) { Animatable(home().takeIf { there.value < 1 } ?: stands, Rect.VectorConverter) }
    LaunchedEffect(stands, leaves) {
        val goal = if (leaves) home() ?: stands else stands
        scope.launch { seen.animateTo(goal, if (leaves) closing else liquid) }
        val now = if (leaves) 1f else big.value.coerceAtMost(most)
        if (now != big.value) scope.launch { big.animateTo(now, Motion.smooth()) }
        if (leaves || now > 1) scope.launch { pan.animateTo(panned(pan.value, now), Motion.smooth()) }
    }

    val tap by rememberUpdatedState(onTap)
    val swipe by rememberUpdatedState(onSwipe)
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(clip.file, fit, constraints) {
                detectTapGestures(
                    onDoubleTap = {
                        val to = if (zoomed) 1f else near
                        // What was tapped stays under the finger.
                        val at = panned((it - Offset(size.width / 2f, size.height / 2f)) * (1 - to), to)
                        scope.launch { big.animateTo(to, Motion.smooth()) }
                        scope.launch { pan.animateTo(at, Motion.smooth()) }
                    },
                    onTap = { tap() },
                )
            }
            .pointerInput(clip.file, fit, constraints) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val speed = VelocityTracker()
                    var fingers = 1
                    var moves = false
                    var pinches = false
                    var way = Offset.Zero
                    var much = 1f
                    var at = Offset.Zero
                    do {
                        val event = awaitPointerEvent()
                        val down = event.changes.filter { it.pressed }
                        if (down.size != fingers) speed.resetTracking()
                        fingers = down.size
                        val by = event.calculatePan()
                        way += by
                        if (!moves && (fingers > 1 || way.getDistance() > viewConfiguration.touchSlop)) {
                            moves = true
                            much = big.value
                            at = pan.value
                        } else if (moves && fingers > 0) {
                            if (fingers == 1) speed.addPointerInputChange(down[0])
                            if (pinches || much > 1) {
                                // What is between the fingers stays there.
                                val before = pinched(much, most)
                                much *= event.calculateZoom()
                                val now = pinched(much, most)
                                val middle = event.calculateCentroid(useCurrent = false).takeIf { it.isSpecified }?.minus(Offset(size.width / 2f, size.height / 2f)) ?: Offset.Zero
                                at = panned(middle + by - (middle - at) * (now / before), now)
                                scope.launch { big.snapTo(now) }
                            } else at = Offset(at.x + by.x, 0f)
                            val to = at
                            scope.launch { pan.snapTo(to) }
                        }
                        if (fingers > 1) pinches = true
                        if (moves) event.changes.forEach { it.consume() }
                    } while (fingers > 0)
                    if (!moves) return@awaitEachGesture
                    val now = much.coerceIn(1f, most)
                    if (now > 1.02f) {
                        val pushed = speed.calculateVelocity()
                        scope.launch { big.animateTo(now, Motion.smooth()) }
                        scope.launch { pan.animateTo(panned(at + Offset(ranOn(pushed.x), ranOn(pushed.y)), now), swing(RUN_SECONDS), Offset(pushed.x, pushed.y)) }
                    } else {
                        if (!pinches && abs(at.x) > SWIPE.toPx()) swipe(if (at.x < 0) 1 else -1)
                        scope.launch { big.animateTo(1f, Motion.smooth()) }
                        scope.launch { pan.animateTo(Offset.Zero, Motion.smooth()) }
                    }
                }
            },
        Alignment.Center,
    ) {
        // Magnified it has all its pixels, and what goes beyond only stretches them, which needs no more memory.
        val sharp = if (zoomed) fit * near else fit
        val place = with(LocalDensity.current) { Modifier.requiredSize((width * sharp).toDp(), (height * sharp).toDp()) }
        Box(
            place.graphicsLayer {
                val now = seen.value
                scaleX = big.value * max(now.width / size.width, now.height / size.height)
                scaleY = scaleX
                translationX = now.center.x - stands.center.x + pan.value.x
                translationY = now.center.y - stands.center.y + pan.value.y
                alpha = solid(there.value)
            }.drawWithContent {
                // A cell may show only the middle of it.
                val now = seen.value
                val part = max(now.width / size.width, now.height / size.height)
                val aside = (size.width - now.width / part) / 2
                val above = (size.height - now.height / part) / 2
                // Its corners are those of the cell as long as it is not there.
                val corner = if (GLASS) CELL_CORNER.toPx() * (1 - there.value).coerceIn(0f, 1f) / part else 0f
                if (corner < 0.5f) clipRect(aside, above, size.width - aside, size.height - above) { this@drawWithContent.drawContent() }
                else clipPath(squircle(Rect(aside, above, size.width - aside, size.height - above), corner)) { this@drawWithContent.drawContent() }
            },
        ) {
            if (movie != null) Movie(movie, look, luts, Modifier.fillMaxSize())
            // Until the first one plays. It is on top, because a SurfaceView is black until then.
            if (movie?.visible != true) details?.picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            if (raw != null) {
                val picture by raw.picture.collectAsStateWithLifecycle()
                val effect = raw.curve?.let { rememberShading(luts, look, it, emptySet(), Source.BITMAP) }
                Canvas(Modifier.fillMaxSize().graphicsLayer { renderEffect = effect?.asComposeRenderEffect() }) { picture?.let { drawImage(it.asImageBitmap(), dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())) } }
            }
        }
    }
}

/** Log clips are shown with [look]. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun Movie(movie: MoviePlayback, look: String, luts: Luts, modifier: Modifier) = key(movie) {
    val player = movie.player
    val curve = movie.curve
    if (curve != null) {
        val effect = rememberShading(luts, look, curve, emptySet(), Source.CLIP)
        AndroidView(
            { TextureView(it).also(player::setVideoTextureView) }, modifier.clipToBounds(), onRelease = player::clearVideoTextureView,
        ) { it.setRenderEffect(effect) }
    } else if (movie.known && GLASS && !movie.hdr) {
        // The glass can't show a SurfaceView.
        AndroidView({ TextureView(it).also(player::setVideoTextureView) }, modifier.clipToBounds(), onRelease = player::clearVideoTextureView)
    } else if (movie.known) {
        // It needs less power and shows HDR, but only a TextureView takes a RenderEffect.
        AndroidView({ SurfaceView(it).also(player::setVideoSurfaceView) }, modifier, onRelease = player::clearVideoSurfaceView)
    }
}

/**
 * Play, how far the clip is and its sound, on one piece of glass as in Apple's Photos. Under a finger the bar gets thicker; then the glass grows and the times
 * take the place of the keys, and this is [alone]. The bar goes as far as the finger does, from wherever that touched it.
 */
@Composable
private fun Scrubber(
    positionMs: () -> Long, durationMs: Long, trimMs: LongRange?, playing: Boolean, ready: Boolean, muted: Boolean, alone: Boolean, onAlone: (Boolean) -> Unit,
    onScrub: (Long) -> Unit, onScrubbed: () -> Unit, onPlay: () -> Unit, onMute: () -> Unit,
) {
    val length = durationMs.coerceAtLeast(1)
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(held) {
        if (held) delay(HOLD_MS)
        onAlone(held)
    }
    val thick = animateFloatAsState(if (held) 1f else 0f, swing(0.2f), label = "thick")
    val grown = animateFloatAsState(if (alone) 1f else 0f, if (alone) swing(0.4f, 0.1f) else swing(0.36f), label = "grown")
    val scrub by rememberUpdatedState(onScrub)
    val scrubbed by rememberUpdatedState(onScrubbed)
    val now by rememberUpdatedState(positionMs)
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    CompositionLocalProvider(LocalTouches provides touches) {
        Box(
            Modifier.fillMaxWidth().layout { measurable, room ->
                val it = measurable.measure(Constraints.fixed(room.maxWidth, lerp(KEY_SIZE, GROWN, grown.value).roundToPx()))
                layout(it.width, it.height) { it.place(0, 0) }
            }.glass(touched = touched, panel = true).swells(touched, 0.02f).drawBehind {
                val inset = lerp(KEY_SIZE, INSET, grown.value).toPx()
                val high = lerp(7.5.dp, 15.dp, thick.value).toPx()
                val middle = size.height - KEY_SIZE.toPx() / 2
                val bar = Rect(inset, middle - high / 2, size.width - inset, middle + high / 2)
                clipPath(Path().apply { addRoundRect(RoundRect(bar, CornerRadius(high / 2))) }) {
                    drawRect(Engraved, bar.topLeft, bar.size, alpha = 0.38f)
                    drawRect(Engraved, bar.topLeft, Size(bar.width * (now() / length.toFloat()).coerceIn(0f, 1f), high), alpha = 0.95f)
                }
                if (trimMs != null) for (ms in listOf(trimMs.first, trimMs.last)) {
                    val wide = 3.dp.toPx()
                    drawRoundRect(Hand, Offset(bar.left + bar.width * ms / length - wide / 2, bar.top - 5.dp.toPx()), Size(wide, high + 10.dp.toPx()), CornerRadius(wide / 2))
                }
            },
        ) {
            val keys = Modifier.padding(2.dp).graphicsLayer { alpha = (1 - 2 * grown.value).coerceIn(0f, 1f) }
            IconButton(if (playing) R.drawable.gl_pause else R.drawable.gl_play, stringResource(if (playing) R.string.pause else R.string.play), keys.align(Alignment.TopStart), ready, onPlay)
            IconButton(if (muted) R.drawable.gl_muted else R.drawable.gl_speaker, stringResource(if (muted) R.string.unmute else R.string.mute), keys.align(Alignment.TopEnd), ready, onMute)
            val times by remember { derivedStateOf { grown.value > 0.5f } }
            if (times) Row(
                Modifier.fillMaxWidth().height(KEY_SIZE).padding(horizontal = INSET).graphicsLayer { alpha = (2 * grown.value - 1).coerceIn(0f, 1f) }.clearAndSetSemantics {},
                Arrangement.SpaceBetween, Alignment.CenterVertically,
            ) {
                Text(formatTimer(now()) + DecimalFormatSymbols.getInstance().decimalSeparator + "%02d".format(now() / 10 % 100), style = Type.format)
                Text(formatTimer(durationMs - now()), style = Type.format)
            }
            val seconds by remember { derivedStateOf { now() / 1000 } }
            val name = stringResource(R.string.position)
            val spoken = stringResource(R.string.position_of, formatTimer(seconds * 1000), formatTimer(durationMs))
            Spacer(Modifier.fillMaxSize().padding(horizontal = KEY_SIZE).semantics {
                contentDescription = name
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(seconds * 1000f, 0f..length.toFloat())
                setProgress {
                    scrub(it.toLong().coerceIn(0, length))
                    scrubbed()
                    true
                }
            }.pointerInput(ready, length) {
                if (ready) awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    held = true
                    var at = now().toFloat()
                    try {
                        drag(down.id) {
                            val wide = size.width + 2 * (KEY_SIZE - INSET).toPx() * grown.value
                            at = (at + it.positionChange().x / wide * length).coerceIn(0f, length.toFloat())
                            it.consume()
                            scrub(at.toLong())
                        }
                    } finally {
                        held = false
                        scrubbed()
                    }
                }
            })
        }
    }
}

@Composable
private fun Timeline(positionMs: Long, durationMs: Long, trimMs: LongRange?, onScrub: (Long) -> Unit, onScrubbed: () -> Unit) = Row(
    Modifier.padding(horizontal = Space.l), Arrangement.spacedBy(Space.m), Alignment.CenterVertically,
) {
    Text(formatTimer(positionMs), style = Type.value)
    val name = stringResource(R.string.position)
    val spoken = stringResource(R.string.position_of, formatTimer(positionMs), formatTimer(durationMs))
    PlainSlider(
        positionMs.toFloat(), 0f..durationMs.coerceAtLeast(1).toFloat(), { onScrub(it.toLong()) },
        Modifier.weight(1f).drawWithContent {
            drawContent()
            if (trimMs != null) for (ms in listOf(trimMs.first, trimMs.last)) indexMark(size.width * ms / durationMs.coerceAtLeast(1), Hand)
        }.semantics {
            contentDescription = name
            stateDescription = spoken
        },
        onDone = onScrubbed,
    )
    Text(formatTimer(durationMs), style = Type.value)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlainSlider(value: Float, range: ClosedFloatingPointRange<Float>, onValue: (Float) -> Unit, modifier: Modifier, onDone: () -> Unit = {}) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    if (GLASS) Slider(
        value.coerceIn(range), onValue, modifier, valueRange = range, onValueChangeFinished = onDone, interactionSource = touches,
        // Drawn with the track, which it bends as glass.
        thumb = { Spacer(Modifier.size(SLIDER_KNOB)) },
        track = { state -> SliderFace({ (state.value - range.start) / (range.endInclusive - range.start) }, { touched.value }) },
    ) else Slider(
        value.coerceIn(range), onValue, modifier, valueRange = range, onValueChangeFinished = onDone,
        colors = SliderDefaults.colors(thumbColor = Engraved, activeTrackColor = Engraved, inactiveTrackColor = Faint.copy(alpha = 0.35f)),
    )
}

@Composable
private fun Details(clip: Clip, details: ClipDetails?) = Column(Modifier.padding(start = Space.l, end = Space.l, top = Space.l)) {
    val context = LocalContext.current
    Fact(R.string.name, clip.name)
    if (details != null) {
        Fact(R.string.codec, details.format)
        Fact(R.string.size, "${details.width} × ${details.height}")
        Fact(R.string.frame_rate, stringResource(R.string.fps_value, details.fps))
        Fact(R.string.length, formatTimer(details.durationMs))
    }
    Fact(R.string.recorded, DateUtils.formatDateTime(context, clip.takenMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR))
    clip.bytes?.let { Fact(R.string.file_size, Formatter.formatShortFileSize(context, it)) }
}

@Composable
private fun Fact(name: Int, value: String) = Row(Modifier.padding(bottom = Space.s).semantics(mergeDescendants = true) {}) {
    Text(stringResource(name), Modifier.width(96.dp), color = Faint, style = Type.label.copy(lineHeight = Type.format.lineHeight))
    Text(value, style = Type.format)
}

@Composable
fun TopBar(title: String, modifier: Modifier = Modifier, keys: @Composable RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().background(Band).displayCutoutPadding().padding(start = Space.l),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(title, Modifier.weight(1f).semantics { heading() }, style = Type.value, overflow = TextOverflow.MiddleEllipsis, maxLines = 1)
    keys()
}

@Composable
fun IconButton(icon: Int, name: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val around = LocalTouches.current
    if (around != null) LaunchedEffect(around) { touches.interactions.collect(around::emit) }
    Box(
        // On glass seven of them side by side have to leave room between their pieces.
        modifier.size(if (GLASS) 44.dp else KEY_SIZE).clickable(touches, LocalIndication.current, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = name }
            .dimmed(!enabled, 0.4f),
        Alignment.Center,
    ) { Swap(icon) { Icon(painterResource(it), null, Modifier.size(24.dp)) } }
}
