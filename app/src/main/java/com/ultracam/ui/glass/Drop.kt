package com.ultracam.ui.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ultracam.ui.Body
import com.ultracam.ui.CHOICE_GROWS
import com.ultracam.ui.EDGE
import com.ultracam.ui.Hand
import com.ultracam.ui.bend
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** So a drop goes along a row that slides itself, in seconds as in [swing]. The row goes the same way, or one would run after the other. It is there as soon as any other drop. */
internal const val GLIDES = 0.35f

/** Around a row, for a drop that is larger than what it lies on. */
private val ROOM = 28.dp

/** So far in a second it stretches as much as it can, which is [STRETCH] of its length, but never more than of [LONG]. */
private val FAST = 1100.dp
private const val STRETCH = 0.28f
private val LONG = 120.dp

/** So wide is the edge that bends, and so much larger is what is written below. */
private val BEZEL = 18.dp
private const val SWELL = 0.18f

/** The same for a choice: its writing goes up to the ends, which would be smeared. */
private val THIN = 7.dp

/** So far it can be pulled out of its row. */
private val GIVE = 8.dp

/** Farther out of its row it never is, because there are other keys. */
private val OUT = 14.dp

/** So long the camera has to take over what was chosen, or the drop goes back. */
private const val WAIT_MS = 800L

/**
 * What lies on the chosen one in a row, as in the bars of iOS 27. At rest it is flat, and whoever has the row draws it. When something else is chosen or a
 * finger takes it, it lifts off as a drop of clear glass, [grow] larger on every side: it stretches the way it goes, lags behind the finger a little and
 * swings when it stops.
 */
@Stable
internal class Drop(private val scope: CoroutineScope, private var chosen: Int, private val density: Density, private val grow: Dp) {
    /** In the row. */
    internal val places = mutableStateMapOf<Int, Rect>()
    internal var row: LayoutCoordinates? = null

    /** From the corner of the window to that of the row. What shows the window is drawn again when it changes. */
    internal var corner by mutableStateOf(Offset.Zero)
    private val centre = Animatable(Offset.Zero, Offset.VectorConverter)
    private val size = Animatable(Size.Zero, Size.VectorConverter)
    private val up = Animatable(0f)
    private var held by mutableStateOf(false)
    private var waiting: Job? = null

    /** What can be seen of a row that slides, in the row. Lifted off it stays in there. */
    internal var seen: (() -> ClosedFloatingPointRange<Float>)? = null

    /** The chosen one, or the one the finger is at. */
    var on by mutableIntStateOf(chosen)
        private set

    /** Whether the writing of [i] has the colour of what is chosen by itself. While a finger has the drop, only what is below that has it. */
    fun lights(i: Int) = i == on && !held

    /** From 0, flat, to 1, but it swings a little past both. */
    val lifted get() = up.value

    /** What it looks like now, in the row. Null while there is nothing to lie on. */
    val place: Rect?
        get() {
            if (size.value.isEmpty()) return null
            val more = with(density) { 2 * grow.toPx() } * lifted
            val fast = with(density) { FAST.toPx() }
            val most = STRETCH * min(1f, with(density) { LONG.toPx() } / size.value.width)
            val x = min(abs(centre.velocity.x) / fast, 1f) * most
            val y = min(abs(centre.velocity.y) / fast, 1f) * most
            val now = Size((size.value.width + more) * (1 + x - y / 2), (size.value.height + more) * (1 + y - x / 2))
            val place = between(Rect(centre.value - Offset(now.width / 2, now.height / 2), now), row?.size?.width ?: return null, with(density) { OUT.toPx() })
            return if (lifted > 0) seen?.let { within(place, it(), min(lifted, 1f)) } ?: place else place
        }

    private val full = grow <= CHOICE_GROWS
    val bezel get() = with(density) { (if (full) THIN else BEZEL).toPx() }
    fun swell(wide: Float) = if (full) swell(wide, with(density) { grow.toPx() }) else SWELL

    fun window() = place?.translate(corner)

    /** Draws the piece of [glass] that the row is on, with the picture around it. */
    internal fun on(glass: Glass): (DrawScope.() -> Unit)? {
        val row = row?.takeIf { it.isAttached } ?: return null
        val middle = row.findRootCoordinates().localPositionOf(row, (place ?: return null).center)
        val again = glass.panes.lastOrNull { it.there() > 0 && it.place?.contains(middle) == true }?.again ?: return null
        return { around(glass, again) }
    }

    /** The row may be turned, or larger while it is touched. */
    internal fun DrawScope.around(glass: Glass, again: (DrawScope.() -> Unit)?) {
        val row = row?.takeIf { it.isAttached && corner.isSpecified } ?: return
        val window = Matrix().also { row.transformFrom(row.findRootCoordinates(), it) }
        withTransform({ transform(window) }) {
            translate(glass.picture.left, glass.picture.top) { drawLayer(glass.behind) }
            again?.invoke(this)
        }
    }

    /** [i] is at [at], and the flat drop on it [inset] smaller. */
    fun put(i: Int, at: LayoutCoordinates, inset: Dp) {
        val place = row?.takeIf { it.isAttached }?.localBoundingBoxOf(at, clipBounds = false)?.deflate(with(density) { inset.toPx() }) ?: return
        if (places[i] != place) places[i] = place
    }

    internal fun choose(next: Int) {
        if (next == chosen) return
        val none = chosen < 0
        chosen = next
        if (held || on == next) return
        on = next
        if (none) scope.launch { size.snapTo(Size.Zero) } else if (next >= 0) lie()
    }

    /** What it lies on is at [to] now. Only what appears is there at once. */
    internal suspend fun follow(to: Rect) {
        if (size.value.isEmpty()) {
            centre.snapTo(to.center)
            size.snapTo(to.size)
            return
        }
        scope.launch { size.animateTo(to.size, if (seen == null) Motion.snappy() else swing(GLIDES)) }
        if (!held) go(to.center)
    }

    private fun go(to: Offset) = scope.launch { centre.animateTo(to, if (seen == null) swing(0.45f, 0.24f) else swing(GLIDES)) }
    private fun lift() = scope.launch { up.animateTo(1f, swing(0.25f, 0.2f)) }

    /** Also after a short tap it is seen as a drop first. */
    private fun lie() = scope.launch {
        if (up.value < 0.9f) up.animateTo(1f, swing(0.2f))
        up.animateTo(0f, swing(0.5f, 0.25f))
    }

    internal fun press(i: Int) {
        waiting?.cancel()
        held = true
        on = i
        lift()
        places[i]?.let { go(it.center) }
    }

    /** Whether it is at another one now. */
    internal fun drag(finger: Offset, possible: (Int) -> Boolean): Boolean {
        val i = nearest(places, finger, possible) ?: return false
        val other = i != on
        if (!held) press(i)
        on = i
        val to = reach(places, i, finger, with(density) { GIVE.toPx() })
        scope.launch { centre.animateTo(to, swing(0.22f, 0.22f)) }
        return other
    }

    /** Lets go of it. What it is over then is chosen with that, if it is another one. */
    internal fun release(): Int? {
        if (!held) return null
        waiting = scope.launch {
            delay(WAIT_MS)
            if (on != chosen) back()
        }
        lie()
        settle()
        return on.takeIf { it != chosen }
    }

    internal fun back() {
        if (!held && on == chosen) return
        on = chosen
        scope.launch { up.animateTo(0f, swing(0.4f)) }
        settle()
    }

    private fun settle() {
        held = false
        places[on]?.let { go(it.center) }
    }
}

/** The one of [places] that [finger] is at. Another line has to be reached, or the drop would jump there too early. */
internal fun nearest(places: Map<Int, Rect>, finger: Offset, possible: (Int) -> Boolean): Int? = places.filterKeys(possible).minByOrNull { (_, it) ->
    hypot(max(abs(finger.x - it.center.x) - it.width / 2, 0f), 2 * max(abs(finger.y - it.center.y) - it.height / 2, 0f))
}?.key

/** Where a drop at [on] is held: along its line and not farther than to the ends of that, except for a little that it can [give]. */
internal fun reach(places: Map<Int, Rect>, on: Int, finger: Offset, give: Float): Offset {
    val line = places.getValue(on).center.y
    val all = places.values.filter { abs(it.center.y - line) < 1 }.map { it.center.x }
    val x = finger.x.coerceIn(all.min(), all.max())
    fun past(far: Float) = give * far / (abs(far) + 4 * give)
    return Offset(x + past(finger.x - x), line + past(finger.y - line))
}

/** [place] pressed together at the sides of a row that is so [wide], where it would be more than [out] beside it. */
internal fun between(place: Rect, wide: Int, out: Float) = Rect(max(place.left, -out), place.top, min(place.right, wide + out), place.bottom)

/** [place] pressed together at the ends of what is [seen], as far as it is [lifted]. What is beyond them stays there, as a small one. */
internal fun within(place: Rect, seen: ClosedFloatingPointRange<Float>, lifted: Float): Rect {
    val least = min(place.width, place.height)
    val left = min(max(place.left, seen.start), place.right - least)
    val right = max(min(place.right, seen.endInclusive), left + least)
    return Rect(place.left + (left - place.left) * lifted, place.top, place.right + (right - place.right) * lifted, place.bottom)
}

/** Only so much that what is written moves half as far out as the drop [grow]s. */
internal fun swell(wide: Float, grow: Float) = min(SWELL, grow / wide)

/** The drop on the [selected] one of so [many]. */
@Composable
internal fun rememberDrop(selected: Int, many: Int, grow: Dp): Drop {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val drop = remember(density) { Drop(scope, selected, density, grow) }
    SideEffect { drop.places.keys.removeAll { it >= many } }
    LaunchedEffect(drop, selected) { drop.choose(selected) }
    val place = drop.places[drop.on]
    LaunchedEffect(drop, drop.on, place) { if (place != null) drop.follow(place) }
    return drop
}

/**
 * On the row that [drop] is in, below what is written there. It can be dragged to all that are [possible]. With [atOnce] it also comes to a finger that only
 * touches, which is nothing for a row that is scrolled. In one that [slides] sideways itself it only goes to what is tapped. [rest] draws it flat, with as much of it as is asked for. A row on a [Glass] has a [Pane] for the
 * glass itself, which bends the picture, and no [body] here. Any other drop also bends the [scene], what the row lies on and what is around it: the glass it is on, if nothing else is said.
 */
@Composable
internal fun Modifier.drop(
    drop: Drop, possible: (Int) -> Boolean, onSelect: (Int) -> Unit, atOnce: Boolean = false, body: Boolean = true, slides: Boolean = false, scene: (DrawScope.() -> Unit)? = null, rest: DrawScope.(Rect, Float) -> Unit,
): Modifier {
    val context = LocalGraphicsContext.current
    val glass = LocalGlass.current
    val haptics = LocalHapticFeedback.current
    val can by rememberUpdatedState(possible)
    val select by rememberUpdatedState(onSelect)
    val shader = remember { RuntimeShader(DROP) }
    val lens = remember(context) { context.createGraphicsLayer() }
    val sight = remember { RuntimeShader(SCENE) }
    val ground = remember(context) { context.createGraphicsLayer() }
    DisposableEffect(lens, ground) {
        onDispose {
            context.releaseGraphicsLayer(lens)
            context.releaseGraphicsLayer(ground)
        }
    }
    return onPlaced { drop.row = it }.onGloballyPositioned { drop.corner = it.place().topLeft }.pointerInput(drop, atOnce, slides) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val touched = nearest(drop.places, down.position) { can(it) }?.takeIf { atOnce || it == drop.on && drop.places[it]?.contains(down.position) == true }
            if (touched != null) drop.press(touched)
            val start = if (slides) waitForUpOrCancellation().let { null } else awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
            if (start == null) {
                // What was tapped chooses itself. When the finger is still there, something else has taken it.
                if (touched != null) if (currentEvent.changes.none { it.pressed }) drop.release() else drop.back()
                return@awaitEachGesture
            }
            fun drag(to: Offset) {
                if (drop.drag(to) { can(it) }) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
            }
            drag(start.position)
            val done = drag(start.id) {
                drag(it.position)
                it.consume()
            }
            if (!done) return@awaitEachGesture drop.back()
            // A quick finger is farther when it leaves than when it was last seen to move.
            currentEvent.changes.find { it.id == start.id }?.let { drag(it.position) }
            drop.release()?.let(select)
        }
    }.drawWithContent {
        val place = drop.place ?: return@drawWithContent drawContent()
        val lifted = drop.lifted
        if (lifted <= 0f) {
            rest(place, 1f)
            return@drawWithContent drawContent()
        }
        val room = ROOM.roundToPx()
        val all = IntSize(ceil(size.width).toInt() + 2 * room, ceil(size.height).toInt() + 2 * room)
        val corner = bend(place.minDimension / 2, place.size)
        val on = scene ?: if (body && !glass.plain) drop.on(glass) else null
        if (on != null) {
            val row = size
            ground.record(all) {
                drawRect(Body)
                translate(room.toFloat(), room.toFloat()) { inset(0f, 0f, size.width - row.width, size.height - row.height) { on() } }
            }
            sight.setFloatUniform("middle", place.center.x + room, place.center.y + room)
            sight.setFloatUniform("extent", place.width / 2, place.height / 2)
            sight.setFloatUniform("corner", corner.wide, corner.high, corner.power)
            sight.setFloatUniform("lifted", min(lifted, 1f))
            sight.setFloatUniform("dp", 1.dp.toPx())
            ground.renderEffect = RenderEffect.createRuntimeShaderEffect(sight, "scene").asComposeRenderEffect()
            ground.topLeft = IntOffset(-room, -room)
            drawLayer(ground)
        }
        rest(place, (1 - lifted).coerceIn(0f, 1f))
        lens.record(all) {
            translate(room.toFloat(), room.toFloat()) { this@drawWithContent.drawContent() }
        }
        shader.setFloatUniform("middle", place.center.x + room, place.center.y + room)
        shader.setFloatUniform("extent", place.width / 2, place.height / 2)
        shader.setFloatUniform("corner", corner.wide, corner.high, corner.power)
        shader.setFloatUniform("lifted", min(lifted, 1f))
        shader.setFloatUniform("swell", drop.swell(place.width))
        shader.setFloatUniform("bends", drop.bezel)
        shader.setFloatUniform("body", if (body) 1f else 0f)
        shader.setFloatUniform("fill", if (body && on == null) 1f else 0f)
        shader.setFloatUniform("dp", 1.dp.toPx())
        shader.setFloatUniform("chosen", Hand.red, Hand.green, Hand.blue)
        lens.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "written").asComposeRenderEffect()
        lens.topLeft = IntOffset(-room, -room)
        drawLayer(lens)
    }
}

/**
 * What the row lies on and the row itself, through the drop. In its middle it is as it was. Towards the edge the drop shows what is farther out, each
 * colour a little farther than the one before, so that what is beside the bar runs around in it as a ring.
 */
private const val SCENE = """
    uniform shader scene;
    uniform float2 middle;
    uniform float2 extent;
    uniform float3 corner;
    uniform float lifted;
    uniform float dp;

    $EDGE
    float rim(float2 p) { return edge(p - middle, extent, corner); }

    half4 main(float2 p) {
        float d = rim(p);
        float cover = clamp(0.5 - d, 0, 1);
        if (cover <= 0) return half4(0);
        float up = clamp(1 + d / (16 * dp), 0, 1);
        float2 away = float2(0);
        if (up > 0) away = normalize(float2(rim(p + float2(1, 0)) - rim(p - float2(1, 0)), rim(p + float2(0, 1)) - rim(p - float2(0, 1))) + 1e-5);
        float2 bend = away * 13 * dp * lifted * up * sqrt(up);
        half3 c = half3(scene.eval(p + bend * 0.78).r, scene.eval(p + bend).g, scene.eval(p + bend * 1.22).b);
        return half4(min(c + 0.03 * lifted, half3(1)), 1) * cover;
    }
"""

/**
 * What is written in the row, and the drop over it: that makes it larger in the middle, bends it at the edge, each colour by a little more than the one
 * before, and gives it the colour of what is chosen. The light on the edge is that of [com.ultracam.ui.rim].
 */
private const val DROP = """
    uniform shader written;
    uniform float2 middle;
    uniform float2 extent; // half of the size
    uniform float3 corner;
    uniform float lifted;
    uniform float swell;
    uniform float bends;
    uniform float body;
    uniform float fill;
    uniform float dp;
    uniform float3 chosen;

    $EDGE
    float rim(float2 p) { return edge(p - middle, extent, corner); }
    half most(half4 c) { return max(c.r, max(c.g, c.b)); }

    half4 main(float2 p) {
        half4 below = written.eval(p);
        float d = rim(p);
        if (d > 14 * dp) return below;
        float shade = 0.28 * body * lifted * exp(-max(rim(p - float2(0, 2 * dp)), 0) / (4 * dp)) * smoothstep(14 * dp, 0, d);
        below += half4(0, 0, 0, shade) * (1 - below.a);
        float cover = clamp(0.5 - d, 0, 1);
        if (cover <= 0) return below;

        float bezel = min(bends, 0.95 * min(extent.x, extent.y));
        float up = clamp(1 + d / bezel, 0, 1);
        float2 away = float2(0);
        if (up > 0) away = normalize(float2(rim(p + float2(1, 0)) - rim(p - float2(1, 0)), rim(p + float2(0, 1)) - rim(p - float2(0, 1))) + 1e-5);
        float steep = up * up * up;
        float2 bend = away * bezel * lifted * steep / sqrt(1.6 - 0.9 * steep * steep);
        float2 at = middle + (p - middle) / (1 + swell * lifted);
        half4 red = written.eval(at - bend * 0.86), green = written.eval(at - bend), blue = written.eval(at - bend * 1.14);
        half4 c = half4(red.r, green.g, blue.b, green.a);
        // The writing that isn't chosen is grey, at 0.78 of white. What glows under a finger is at 0.18 and no writing.
        half3 ink = clamp((half3(most(red), most(green), most(blue)) - 0.18) / 0.6, 0, 1);
        // Where only one colour of it is, that is light and hides nothing. Nothing dark behind it is seen, nor what would be mirrored in the outermost edge.
        c = mix(c, half4(ink * half3(chosen), ink.g), min(2 * lifted, 1)) * mix(1, smoothstep(0, mix(-1.5, -9, away.y * away.y) * dp, d), lifted);

        half4 all = c + half4(0.1 * fill * lifted) * (1 - c.a);
        float line = (d + 0.4 * dp) / (0.42 * dp);
        half light = body * lifted * (0.36 * exp(-line * line) + 0.08 * exp(d / (2.7 * dp))) * (0.25 + 0.75 * away.y * away.y);
        all = all * (1 - light) + half4(light);
        return mix(below, all, cover);
    }
"""
