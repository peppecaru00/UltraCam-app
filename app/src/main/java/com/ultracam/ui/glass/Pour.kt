package com.ultracam.ui.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector4D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.ultracam.ui.EDGE
import com.ultracam.ui.bend
import com.ultracam.ui.squircle
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// How things open, as in iOS 27 and measured on recordings of it: out of their key as one drop and back into it. From Spektrafilm for Android, by the same author.

/** So fast what opens takes the place of its key. They have to look the same while it does, or both are seen. */
internal const val TAKEN = 30f

/** A spring that moves something large stops only this near to its goal, or its last step is seen as a jump. */
private const val FINE = 0.0004f

/** [t] of the way from [from] to [to], the more [ahead] of its time the larger that is, but for the start and the end. */
private fun way(from: Float, to: Float, t: Float, ahead: Float) = lerp(from, to, if (t < 1) t + ahead * t * (1 - t) else t)

/**
 * Where the drop is that runs from [key] to [goal], [t] of the way: it begins smaller than the key, falls out of it before it is large and then rises into
 * its place. [part] is how much of the key it begins with.
 */
internal fun pour(key: Rect, goal: Rect, t: Float, part: Float = 0.5f): Rect {
    val centre = Offset(way(key.center.x, goal.center.x, t, 0.4f), way(key.center.y, goal.center.y, t, 1.1f))
    val big = t.coerceAtLeast(0f)
    val half = Offset(lerp(key.width * part, goal.width, big) / 2, lerp(key.height * part, goal.height, big) / 2)
    return Rect(centre - half, centre + half)
}

/**
 * What is left then of the [key]. It shrinks to a tip on the [drop] and is drawn into it, twice as fast while that is [opening], from 0 to 1. On the way back
 * it grows out of that tip and hangs on the drop by a neck.
 */
internal fun left(key: Rect, drop: Rect, t: Float, opening: Float): Rect? {
    // Whole and in its place while it takes that of the glass that was there, or both are seen.
    val since = (t - 1 / TAKEN).coerceAtLeast(0f)
    val part = (1 - since / 0.7f).coerceAtLeast(0f).pow(2.2f * (1 + opening))
    if (t <= 0 || part < 0.02f) return null
    // It gets shorter before it gets thinner.
    val long = key.maxDimension * part
    val thin = min(key.minDimension * part.pow(0.3f), long)
    val size = if (key.width >= key.height) Size(long, thin) else Size(thin, long)
    val home = key.center
    val off = home - drop.center
    val out = hypot(off.x / (drop.width / 2), off.y / (drop.height / 2))
    val tip = if (out > 1) drop.center + off * (0.95f / out) else home
    val at = androidx.compose.ui.geometry.lerp(home, tip, (since / lerp(0.4f, 0.2f, opening)).coerceAtMost(1f).let { it * it })
    // The drop gives it a push when it is back.
    val late = ((part - 0.6f) / 0.4f).coerceAtLeast(0f)
    val push = if (drop.center.y > key.center.y) -0.5f else 0.5f
    return Rect(at + Offset(0f, push * (1 - opening) * late * (1 - late) * key.minDimension) - Offset(size.width, size.height) / 2f, size)
}

/**
 * [place] while a finger pulls at it, [pull] of the way in each direction. Away from the key it gets longer and narrower, towards it shorter and wider, and the
 * side it hangs by stays: [hangs] is where that is, from 0 at the left to 1 at the right.
 */
internal fun stretch(place: Rect, pull: Offset, hangs: Float, fromBottom: Boolean): Rect {
    val down = if (fromBottom) -1 else 1
    val away = pull.y * down
    val wide = place.width * (1 - 0.06f * away) * (1 + 0.05f * abs(pull.x))
    val high = place.height * (1 + 0.045f * away) * (1 - 0.03f * abs(pull.x))
    val x = place.left + (place.width - wide) * hangs + place.width * 0.04f * pull.x
    val y = place.center.y + place.height * (if (away > 0) 0.08f else 0.03f) * away * down - high / 2
    return Rect(Offset(x, y), Size(wide, high))
}

/**
 * Something that pours out of the place [from] and back into it: a menu out of its key, a panel or a question out of what was touched. What is left of the key
 * melts into it, unless it is not one that [melts]: then it is at first all of that place. Its glass is [pane], and [Modifier.poured] is for what is written on it.
 */
@Stable
internal class Pour(private val corner: Dp, private val density: Density, private val melts: Boolean = true, internal val from: () -> Rect?) {
    val there = Animatable(0f)

    /** What is written gets sharp while the drop grows and is gone at once, so that it is an empty drop that flows back. */
    val written = Animatable(0f)

    /** 1 while it opens: it is rounder then, as an egg. */
    private val opening = Animatable(1f)

    /** How far a finger pulls at it, see [stretch]. */
    private val pull = Animatable(Offset.Zero, Offset.VectorConverter)

    /** Where it is when it is open, in the window. */
    var goal by mutableStateOf<Rect?>(null)
        private set

    /** The glass flows after [goal] when that changes its size. */
    private var flow by mutableStateOf<Animatable<Rect, AnimationVector4D>?>(null)

    fun put(to: Rect, scope: CoroutineScope) {
        val before = goal
        if (before == to) return
        goal = to
        if (before == null || there.value < 0.9f || before.size == to.size) flow = Animatable(to, Rect.VectorConverter) else flow?.let { scope.launch { it.animateTo(to, liquid) } }
    }

    private fun pulled(place: Rect): Rect {
        val goal = goal ?: return place
        val key = from()?.center ?: return place
        if (pull.value == Offset.Zero) return place
        val side = (key.x - goal.left) / goal.width
        return stretch(place, pull.value, if (side < 0.35f) 0f else if (side > 0.65f) 1f else 0.5f, key.y > goal.center.y)
    }

    /** Something that is hardly larger than the key only grows out of it. */
    private fun melting(): Boolean {
        val goal = goal ?: return false
        return melts && from()?.let { goal.height > 4 * it.height || goal.width > 2 * it.width } == true
    }

    fun now(): Rect? = (flow?.value ?: goal)?.let { pulled(pour(from() ?: it, it, there.value, if (melting()) 0.5f else 1f)) }

    /** Where what is written [at] a place would be. It stays there while only the glass flows, and is ahead of the glass. */
    fun inked(at: Rect): Rect {
        val key = (from() ?: at).center
        // What comes from far away would leave its glass.
        val y = way(key.y, at.center.y, there.value, if (melts) 1.7f else 1.1f)
        return pulled(at.translate(way(key.x, at.center.x, there.value, 0.4f) - at.center.x, y - at.center.y))
    }

    /** What is left of the key. */
    fun rest(): Rect? = if (melting()) left(from() ?: return null, now() ?: return null, there.value, opening.value) else null

    /** How much of the key's place it has taken. */
    fun taken() = (there.value * TAKEN).coerceIn(0f, 1f)

    fun round(): Float {
        val now = now() ?: return 0f
        return lerp(now.minDimension / 2, with(density) { corner.toPx() }, there.value.coerceIn(0f, 1f).pow(1 + 2 * opening.value))
    }

    /** [touched] and [lifted] are those of the key, which it still is at first. */
    fun pane(touched: () -> Float = { 0f }, lifted: () -> Float = { 1f }, seen: () -> Float = { 1f }) = Pane(
        corner, { touched() * (1 - there.value).coerceIn(0f, 1f) }, { taken() * seen() }, { max((4 * there.value).coerceIn(0f, 1f), lifted()) }, ::now,
        joined = ::rest, round = ::round,
    )

    /** Until it is there or gone. */
    suspend fun run(open: Boolean, bounce: Float = 0.28f) = coroutineScope {
        launch { opening.animateTo(if (open) 1f else 0f, tween(60)) }
        launch { written.animateTo(if (open) 1f else 0f, if (open) tween(185, easing = CubicBezierEasing(0.4f, 0f, 0.6f, 1f)) else tween(55, easing = LinearEasing)) }
        there.animateTo(if (open) 1f else 0f, if (open) swing(0.33f, bounce, FINE) else swing(0.285f, 0f, FINE))
    }

    /** A [finger] in the window that came from in here pulls at it once it is outside. Null is none any more. */
    fun pull(finger: Offset?, scope: CoroutineScope) {
        val goal = goal ?: return
        val slack = with(density) { 80.dp.toPx() }
        fun out(at: Float, from: Float, to: Float) = (at - at.coerceIn(from, to)).let { it / (abs(it) + slack) }
        val to = if (finger == null) Offset.Zero else Offset(out(finger.x, goal.left, goal.right), out(finger.y, goal.top, goal.bottom))
        if (to != pull.targetValue) scope.launch { pull.animateTo(to, if (finger == null) Motion.bouncy() else Motion.snappy()) }
    }
}

/** Pulls at [drop] with a finger that leaves it. Whatever it does in there goes on. */
@Composable
internal fun Modifier.pulls(drop: Pour): Modifier {
    val glass = LocalGlass.current
    val scope = rememberCoroutineScope()
    return pointerInput(drop, glass) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            try {
                // What is measured in here moves along with it, so it is the finger in the window that counts.
                while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) drop.pull(glass.finger, scope)
            } finally {
                drop.pull(null, scope)
            }
        }
    }
}

/**
 * What is written at [place] on a drop that pours: it grows and moves along, is blurred at first, is seen only in the drop and is bent at its edge. [seen] is
 * how much there is of it besides.
 */
@Composable
internal fun Modifier.poured(drop: Pour, place: () -> Rect?, seen: () -> Float = { 1f }): Modifier {
    val ink = remember { RuntimeShader(INK) }
    return drawWithContent {
        val to = place() ?: return@drawWithContent
        val at = drop.now() ?: return@drawWithContent
        // A tip over what is open may stick out of it.
        if (drop.there.value == 1f && abs(at.width - to.width) < 1 && abs(at.height - to.height) < 1) return@drawWithContent drawContent()
        clipPath(squircle(at.translate(-to.topLeft), drop.round())) { this@drawWithContent.drawContent() }
    }.graphicsLayer {
        val to = place() ?: return@graphicsLayer
        val at = drop.now()?.translate(-to.topLeft) ?: return@graphicsLayer
        val moving = (4 * abs(1 - drop.there.value)).coerceIn(0f, 1f)
        val blur = max(5.dp.toPx() * (1 - drop.written.value), 8.dp.toPx() * (1 - seen()))
        val soft = if (blur < 0.5f) null else RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL)
        if (moving < 0.02f || at.isEmpty) {
            renderEffect = soft?.asComposeRenderEffect()
            return@graphicsLayer
        }
        val bend = bend(drop.round(), at.size)
        ink.setFloatUniform("middle", at.center.x, at.center.y)
        ink.setFloatUniform("extent", at.width / 2, at.height / 2)
        ink.setFloatUniform("corner", bend.wide, bend.high, bend.power)
        ink.setFloatUniform("bezel", min(22.dp.toPx(), at.minDimension * 0.45f))
        ink.setFloatUniform("much", moving)
        val bent = RenderEffect.createRuntimeShaderEffect(ink, "written")
        renderEffect = (if (soft == null) bent else RenderEffect.createChainEffect(bent, soft)).asComposeRenderEffect()
    }.graphicsLayer {
        val to = place() ?: return@graphicsLayer
        val at = drop.inked(to)
        translationX = at.center.x - to.center.x
        translationY = at.center.y - to.center.y
        val scale = way(0.35f, 1f, drop.there.value, 0.5f)
        scaleX = scale * at.width / to.width.coerceAtLeast(1f)
        scaleY = scale * at.height / to.height.coerceAtLeast(1f)
        alpha = drop.written.value * seen()
    }
}

/** What is written in a drop, bent at its edge as its glass bends the picture, each colour by a little more than the one before. */
private const val INK = """
    uniform shader written;
    uniform float2 middle;
    uniform float2 extent;
    uniform float3 corner;
    uniform float bezel;
    uniform float much;

    $EDGE
    float rim(float2 p) { return edge(p - middle, extent, corner); }

    half4 main(float2 p) {
        float d = rim(p);
        if (d > 0.5) return half4(0);
        float up = clamp(1 + d / bezel, 0, 1);
        if (up <= 0) return written.eval(p);
        float2 away = normalize(float2(rim(p + float2(1, 0)) - rim(p - float2(1, 0)), rim(p + float2(0, 1)) - rim(p - float2(0, 1))) + 1e-5);
        float steep = up * up * up;
        float2 bend = away * bezel * 1.7 * much * steep / sqrt(1.6 - 0.9 * steep * steep);
        half4 red = written.eval(p - bend * 0.86), green = written.eval(p - bend), blue = written.eval(p - bend * 1.14);
        return half4(red.r, green.g, blue.b, max(red.a, max(green.a, blue.a)));
    }
"""

/** The light under a finger that slides over things to tap: it glides from one to the next, and the one it is let go on is tapped. Not [free], it leaves them alone. */
@Stable
internal class Gliding(private val scope: CoroutineScope, internal val free: () -> Boolean) {
    private class Item(val place: Rect, val light: Rect, val onClick: () -> Unit)

    private val items = mutableMapOf<Any, Item>()
    internal var all: LayoutCoordinates? = null
    internal val light = Animatable(Rect.Zero, Rect.VectorConverter)
    internal val shown = Animatable(0f)

    internal fun put(key: Any, at: LayoutCoordinates, light: LayoutCoordinates, inset: Float, onClick: () -> Unit) {
        val all = all?.takeIf { it.isAttached } ?: return
        items[key] = Item(all.localBoundingBoxOf(at, clipBounds = false), all.localBoundingBoxOf(light, clipBounds = false).deflate(inset), onClick)
    }

    internal fun remove(key: Any) { items.remove(key) }
    internal fun at(finger: Offset) = items.entries.firstOrNull { it.value.place.contains(finger) }?.key
    internal fun tap(key: Any) = items[key]?.onClick?.invoke()

    internal fun show(key: Any?) {
        val place = items[key]?.light
        if (place != null) scope.launch { if (shown.value < 0.05f) light.snapTo(place) else light.animateTo(place, Motion.snappy()) }
        // A short tap is seen as well.
        scope.launch {
            if (place == null && shown.value < 0.8f) shown.animateTo(1f, Motion.touch())
            shown.animateTo(if (place != null) 1f else 0f, if (place != null) Motion.touch() else Motion.smooth())
        }
    }
}

@Composable
internal fun rememberGliding(free: () -> Boolean = { true }): Gliding {
    val scope = rememberCoroutineScope()
    return remember { Gliding(scope, free) }
}

/** One of those that [gliding] goes over. The light is [inset] smaller than it, or than the part of it that [disc] is. */
@Composable
internal fun Modifier.glide(gliding: Gliding, key: Any, inset: Dp, onClick: () -> Unit, disc: Array<LayoutCoordinates?> = arrayOf(null)): Modifier {
    val click by rememberUpdatedState(onClick)
    val density = LocalDensity.current
    DisposableEffect(gliding, key) { onDispose { gliding.remove(key) } }
    return onGloballyPositioned { gliding.put(key, it, disc[0] ?: it, with(density) { inset.toPx() }) { click() } }
}

/** Around all that [gliding] goes over. */
@Composable
internal fun Modifier.glides(gliding: Gliding): Modifier {
    val haptics = LocalHapticFeedback.current
    return onPlaced { gliding.all = it }.pointerInput(gliding) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var on = gliding.at(down.position)
            if (on == null || !gliding.free()) return@awaitEachGesture
            down.consume()
            gliding.show(on)
            var up = false
            try {
                while (!up) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    // Something around it has taken the finger.
                    if (change.isConsumed) break
                    change.consume()
                    up = !change.pressed
                    val next = gliding.at(change.position)
                    if (next == on || up) continue
                    on = next
                    gliding.show(next)
                    if (next != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }
            } finally {
                gliding.show(null)
            }
            if (up) on?.let(gliding::tap)
        }
    }.drawWithContent {
        drawContent()
        val lit = gliding.shown.value.coerceIn(0f, 1f)
        val place = gliding.light.value
        if (lit > 0.01f) drawPath(squircle(place, place.minDimension / 2), Color.White, 0.16f * lit)
    }
}
