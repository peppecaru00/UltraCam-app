package com.ultracam.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ultracam.ui.glass.Motion
import com.ultracam.ui.glass.swell
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.launch

/** Corners that start to bend early and slowly, where a quarter circle would start at once. */
class Squircle(private val corner: Dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) =
        Outline.Generic(squircle(size.toRect(), with(density) { corner.toPx() }))
}

/** Round at both ends, or a circle where it is as high as wide. */
internal val PILL = Squircle(100.dp)

/** (x / [wide])^[power] + (y / [high])^[power] = 1: the curve of a corner that takes so much of the width and the height. A power of 2 is a circle, or part of an ellipse. */
internal class Bend(val wide: Float, val high: Float, val power: Float)

/**
 * In its middle the curve is where a circle of [corner] would be. The less room there is on the short side, the more it is that circle, but on the long side
 * it always starts earlier: the ends of a pill are those of iOS 27, measured in screenshots of it.
 */
internal fun bend(corner: Float, size: Size): Bend {
    val half = size.minDimension / 2
    val round = min(corner, half).coerceAtLeast(0.01f)
    val short = min(round * MOST, half).coerceAtLeast(round)
    val long = min(short * (1 + 0.12f * (MOST - short / round) / (MOST - 1)), size.maxDimension / 2).coerceAtLeast(short)
    val middle = 1 - 0.5f.pow(0.5f)
    val power = -2 * ln(2f) / (ln(1 - middle * round / short) + ln(1 - middle * round / long))
    return if (size.width > size.height) Bend(long, short, power) else Bend(short, long, power)
}

/** So many times the corner of a circle is what the curve takes where there is room. */
private const val MOST = 1.53f

/** In [path], when that is given. */
internal fun squircle(place: Rect, corner: Float, path: Path = Path()) = path.apply {
    rewind()
    val bend = bend(corner, place.size)
    fun cut(step: Int) = 1 - cos(step * PI / 2 / STEPS).coerceAtLeast(0.0).pow(2.0 / bend.power).toFloat()
    moveTo(place.left + bend.wide, place.top)
    for (quarter in 0 until 4) for (i in 0..STEPS) {
        val a = cut(i)
        val b = cut(STEPS - i)
        when (quarter) {
            0 -> lineTo(place.right - bend.wide * b, place.top + bend.high * a)
            1 -> lineTo(place.right - bend.wide * a, place.bottom - bend.high * b)
            2 -> lineTo(place.left + bend.wide * b, place.bottom - bend.high * a)
            else -> lineTo(place.left + bend.wide * a, place.top + bend.high * b)
        }
    }
    close()
}

/** The same for a shader: how far [p], counted from the middle, is from the edge, negative inside. [corner] has what [Bend] has. */
internal const val EDGE = """
    float edge(float2 p, float2 extent, float3 corner) {
        float2 q = abs(p) - extent, w = max(q / corner.xy + 1, float2(0));
        if (w.x + w.y <= 0) return max(q.x, q.y);
        float2 bulge = pow(w, float2(corner.z));
        float sum = bulge.x + bulge.y, far = pow(sum, 1 / corner.z);
        return (far - 1) * sum / (far * length(bulge / max(w, float2(0.0001)) / corner.xy));
    }
"""

private const val STEPS = 32

/** Light in the shape of a key with round ends, as large as what draws it or in another [place] of that. */
internal fun DrawScope.glow(light: Color, place: Rect = Rect(Offset.Zero, size)) {
    val all = place.deflate(2.dp.toPx())
    drawPath(squircle(all, min(all.minDimension / 2, 24.dp.toPx())), light)
}

/**
 * The light on the edge of glass, as on the chosen mode in the camera of iOS 27: it runs along above and below and ends where the sides begin, and a dark
 * line sets the piece off from what is around it.
 */
internal fun DrawScope.rim(place: Rect, corner: Float, alpha: Float = 1f) {
    val end = bend(corner, place.size).high
    fun light(vararg stops: Pair<Float, Float>) = Brush.verticalGradient(
        *(stops.map { (at, light) -> at / place.height to light } + stops.reversed().map { (at, light) -> 1 - at / place.height to light })
            .map { (at, light) -> at to Color.White.copy(alpha = light) }.toTypedArray(),
        startY = place.top, endY = place.bottom,
    )
    val shape = squircle(place, corner)
    drawPath(shape, Color.Black, 0.5f * alpha, Stroke(1.dp.toPx()))
    drawPath(shape, light(0f to 0.12f, 0.18f * end to 0.03f, 0.4f * end to 0f), alpha)
    val line = 0.8.dp.toPx()
    drawPath(squircle(place.deflate(line / 2), corner - line / 2), light(0f to 0.42f, 0.4f * end to 0.16f, end to 0f), alpha, Stroke(line))
}

/** On the chosen mode while nobody touches it: a dark hollow in the bar, as in those of iOS. */
internal fun DrawScope.thumb(place: Rect, alpha: Float) = drawPath(squircle(place, place.minDimension / 2), Color.Black, 0.45f * alpha)

/** What is touched swells and glows in its own round shape, as glass does. Android's highlight fills the whole rectangle around it. */
internal object Glow : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 1

    private class Node(private val touches: InteractionSource) : Modifier.Node(), DrawModifierNode {
        private val touched = Animatable(0f)
        private val focused = Animatable(0f)

        override fun onAttach() {
            coroutineScope.launch { touches.swell(touched) }
            coroutineScope.launch {
                touches.interactions.collect { if (it is FocusInteraction) launch { focused.animateTo(if (it is FocusInteraction.Focus) 1f else 0f, Motion.smooth()) } }
            }
        }

        override fun ContentDrawScope.draw() {
            val lit = maxOf(touched.value, focused.value).coerceIn(0f, 1f)
            // Something wide would reach out of what it is in.
            scale(1 + min(0.04f, 10.dp.toPx() / size.maxDimension) * touched.value) {
                if (lit > 0) glow(Color.White.copy(alpha = 0.18f * lit))
                this@draw.drawContent()
            }
        }
    }
}
