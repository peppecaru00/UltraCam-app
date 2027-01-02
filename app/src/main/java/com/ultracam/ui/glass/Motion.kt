package com.ultracam.ui.glass

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A spring the way Apple describes them: one swing takes [seconds], and it goes past its goal by more the larger [bounce] is, from 0, not at all, to 1. */
internal fun <T> swing(seconds: Float, bounce: Float = 0f, until: T? = null): SpringSpec<T> = (2 * PI.toFloat() / seconds).let { spring(1 - bounce, it * it, until) }

/**
 * Everything on the screen moves on one of these, so that it feels like one material. A spring goes on from where something is and as fast as
 * it is, so whatever moves can turn around halfway.
 */
internal object Motion {
    /** Follows a finger. */
    fun <T> touch(until: T? = null) = swing(0.15f, 0.14f, until)

    /** Slides to another place. */
    fun <T> snappy(until: T? = null) = swing(0.35f, 0.15f, until)

    /** Light, colours and sharpness. */
    fun <T> smooth(until: T? = null) = swing(0.38f, 0f, until)

    /** Let go by a finger. */
    fun <T> bouncy(until: T? = null) = swing(0.5f, 0.3f, until)

    /** Goes far while somebody looks at something else, and should not catch the eye. */
    fun <T> gentle(until: T? = null) = swing(0.6f, 0f, until)

    /** What makes room for something else is quickly gone. */
    fun <T> away(until: T? = null) = swing(0.26f, 0f, until)
}

private val HALF_PIXEL = Rect(0.5f, 0.5f, 0.5f, 0.5f)

/** Glass swings past its goal by a little, as a drop does. */
internal val liquid = swing(0.4f, 0.18f, HALF_PIXEL)

/** What shrinks back to where it came from doesn't, because the size of that is the end. */
internal val closing = swing(0.36f, 0f, HALF_PIXEL)

/** What is on glass comes a little after it and goes a little before it. */
internal fun seen(there: Float) = ((there - 0.15f) / 0.85f).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

/** Comes into focus as [there] goes from 0 to 1. */
internal fun Modifier.appearing(there: State<Float>, soft: Boolean = true) = graphicsLayer {
    val seen = seen(there.value)
    alpha = seen
    val blur = 8.dp.toPx() * (1 - seen)
    renderEffect = if (soft && seen > 0 && blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
}

/** Comes and goes with its glass. One that [stays] keeps its place meanwhile. */
@Composable
internal fun Shown(visible: Boolean, modifier: Modifier = Modifier, soft: Boolean = true, stays: Boolean = false, leaves: SpringSpec<Float> = Motion.away(), comes: SpringSpec<Float> = Motion.smooth(), content: @Composable () -> Unit) {
    val there = animateFloatAsState(if (visible) 1f else 0f, if (visible) comes else leaves, label = "shown")
    val any by remember { derivedStateOf { there.value > 0f } }
    if (visible || any || stays) CompositionLocalProvider(LocalThere provides within(there)) { Box(modifier.appearing(there, soft = soft)) { content() } }
}

/** What comes and goes inside of something that does so too. */
@Composable
private fun within(there: State<Float>): State<Float> {
    val around = LocalThere.current
    return remember(there, around) { derivedStateOf { there.value * around.value } }
}

/** What the [glass] in it pours out of. */
internal val LocalPour = compositionLocalOf<Pour?> { null }

/** Its [glass], of [corner], pours out of the key [from] and back into it, and what is written on it goes along. The key stays what it is below it. */
@Composable
internal fun Grown(visible: Boolean, from: Door, corner: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val pour = remember(from, density) { Pour(corner, density, melts = false) { from.place } }
    val scope = rememberCoroutineScope()
    // As in [Sheets] not in the effect's own scope, where it would lose its speed.
    LaunchedEffect(pour, visible) { scope.launch { pour.run(visible, bounce = 0.12f) } }
    val any by remember(pour) { derivedStateOf { pour.there.value > 0f } }
    if (visible || any) CompositionLocalProvider(LocalPour provides pour) { Box(modifier) { content() } }
}

/** One thing after the other in the same place. [content] gets how much of it is there. What stands around it makes [room] at once and not only when the old one is gone. */
@Composable
internal fun <T> Changing(
    shown: T, modifier: Modifier = Modifier, at: Alignment = Alignment.TopStart, room: FiniteAnimationSpec<IntSize> = snap(), key: (T) -> Any? = { it },
    content: @Composable (T, State<Float>) -> Unit,
) = AnimatedContent(
    shown, modifier, { EnterTransition.None togetherWith ExitTransition.None using SizeTransform(clip = false) { _, _ -> room } }, at, "changing", key,
) { one ->
    val there = transition.animateFloat({ if (targetState == EnterExitState.Visible) Motion.smooth() else Motion.away() }, "there") { if (it == EnterExitState.Visible) 1f else 0f }
    CompositionLocalProvider(LocalThere provides within(there)) { content(one, there) }
}

/** The old one goes out of focus and the new one comes into it, each with its glass. */
@Composable
internal fun <T> Swap(
    shown: T, modifier: Modifier = Modifier, at: Alignment = Alignment.TopStart, room: FiniteAnimationSpec<IntSize> = snap(), key: (T) -> Any? = { it }, content: @Composable BoxScope.(T) -> Unit,
) = Changing(shown, modifier, at, room, key) { one, there -> Box(Modifier.appearing(there)) { content(one) } }

/** Makes room for itself among what is around it and gives it back. What it shows stays while it goes. */
@Composable
internal fun <T : Any> Passing(what: T?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) = AnimatedContent(what, modifier, {
    (fadeIn(Motion.smooth()) + scaleIn(Motion.snappy(), 0.95f)) togetherWith (fadeOut(Motion.away()) + scaleOut(Motion.smooth(), 0.95f)) using
        SizeTransform(clip = false) { _, _ -> Motion.smooth() }
}, Alignment.TopCenter, "passing", { it != null }) { if (it != null) content(it) }

/** Each digit rolls up to the next one by itself. */
@Composable
internal fun Rolling(text: String, style: TextStyle) = Row {
    text.forEachIndexed { i, digit ->
        key(text.length - i) {
            AnimatedContent(digit, transitionSpec = {
                (slideInVertically(Motion.snappy(IntOffset.VisibilityThreshold)) { it / 2 } + fadeIn(Motion.smooth())) togetherWith
                    (slideOutVertically(Motion.snappy(IntOffset.VisibilityThreshold)) { -it / 2 } + fadeOut(Motion.away())) using null
            }, label = "digit") { Text("$it", style = style) }
        }
    }
}

/** Goes from colour to colour without composing anything. */
@Composable
internal fun fading(goal: Color): ColorProducer {
    val now = animateColorAsState(goal, Motion.smooth(), label = "colour")
    return remember(now) { ColorProducer { now.value } }
}

/** Fades [to] a part of itself while it can't be used or isn't the one that is meant. */
@Composable
internal fun Modifier.dimmed(on: Boolean, to: Float): Modifier {
    val alpha = animateFloatAsState(if (on) to else 1f, Motion.smooth(), label = "dimmed")
    return graphicsLayer { this.alpha = alpha.value }
}

/** 1 under the finger and then back to 0, a little past it. Whatever is touched swells and lights up with it, together with its glass. */
@Composable
internal fun MutableInteractionSource.swelling(): State<Float> {
    val swelling = remember { Animatable(0f) }
    LaunchedEffect(this) { swell(swelling) }
    return swelling.asState()
}

/** The same for what has no composition. Never ends. */
internal suspend fun InteractionSource.swell(swelling: Animatable<Float, AnimationVector1D>) = coroutineScope {
    var dragged = false
    interactions.collect {
        if (it is DragInteraction) dragged = it is DragInteraction.Start
        when (it) {
            is PressInteraction.Press, is DragInteraction.Start -> launch { swelling.animateTo(1f, Motion.touch()) }
            is PressInteraction.Release, is DragInteraction.Stop -> launch {
                // A short tap is seen as well.
                if (swelling.value < 0.8f) swelling.animateTo(1f, Motion.touch())
                swelling.animateTo(0f, Motion.bouncy())
            }
            // A touch that becomes a drag is cancelled, but the finger is still there.
            is PressInteraction.Cancel, is DragInteraction.Cancel -> if (!dragged) launch { swelling.animateTo(0f, Motion.bouncy()) }
        }
    }
}

/** What is written on glass that is [touched] swells with it. On long glass [by] less, or it would come too near to the ends. */
internal fun Modifier.swells(touched: State<Float>, by: Float = 0.04f) = graphicsLayer {
    scaleX = 1 + by * touched.value
    scaleY = scaleX
}

/** What this shows at the moment, [scale] times as large. */
internal suspend fun GraphicsLayer.taken(context: GraphicsContext, density: Density, scale: Float): ImageBitmap? {
    val room = IntSize((size.width * scale).toInt(), (size.height * scale).toInt())
    if (room.width == 0 || room.height == 0) return null
    val small = context.createGraphicsLayer()
    return try {
        small.record(density, LayoutDirection.Ltr, room) { scale(scale, Offset.Zero) { drawLayer(this@taken) } }
        small.toImageBitmap()
    } finally {
        context.releaseGraphicsLayer(small)
    }
}
