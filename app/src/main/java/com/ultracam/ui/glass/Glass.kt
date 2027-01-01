package com.ultracam.ui.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector4D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ultracam.ui.Body
import com.ultracam.ui.EDGE
import com.ultracam.ui.bend
import com.ultracam.ui.rim
import com.ultracam.ui.squircle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Around a piece, for its shadow. */
private val MARGIN = 12.dp

/** Around a piece, for what lights its edge. */
private val AROUND = 40.dp

/** The picture behind the glass is drawn this many times smaller, because it gets blurred anyway. */
private const val SMALLER = 4f

/**
 * One piece of glass, in pixels of the window. All of it is read only while drawing, so that a moving piece composes nothing. [touched]
 * swells it and [there] lets it come and go. [lifted] tells how much of it is glass: at 0 it lies flat on the picture and bends nothing,
 * and between that and 1 all that makes it glass grows together. One that something else moves is [where] that says.
 */
@Stable
class Pane(val corner: Dp, val touched: () -> Float = { 0f }, val there: () -> Float = { 1f }, val lifted: () -> Float = { 1f }, private val where: (() -> Rect?)? = null) {
    internal var at by mutableStateOf<Animatable<Rect, AnimationVector4D>?>(null)

    /** How far what is written on it has moved since [at] was set. */
    private var moved by mutableStateOf(Offset.Zero)
    private var window = IntSize.Zero
    val place get() = if (where != null) where() else at?.value?.translate(moved)

    /** Where it will be when it has stopped. */
    val goal get() = at?.targetValue?.translate(moved)

    /** Flows into another size, but stays with what is written on it when that only moves. When the [window] turns, Android moves all of it. */
    internal fun follow(to: Rect, window: IntSize, scope: CoroutineScope) {
        val now = at?.takeIf { this.window == window } ?: return run {
            this.window = window
            moved = Offset.Zero
            at = Animatable(to, Rect.VectorConverter)
        }
        val from = goal ?: return
        if (from == to) return
        val aim = to.translate(-moved)
        if (abs(from.width - to.width) > 0.5f || abs(from.height - to.height) > 0.5f) scope.launch { now.animateTo(aim, liquid) }
        // Apart from the flowing, which would never get on if it began anew with every step.
        else moved += to.topLeft - from.topLeft
    }
}

/** A key that something opens out of. What does has the key's glass for as long as it is there, see [Sheets]. */
@Stable
class Door {
    internal var pane by mutableStateOf<Pane?>(null)

    /** Stays when the key goes. */
    internal var place by mutableStateOf(Rect.Zero)
    internal var given by mutableStateOf(false)
}

/**
 * All the glass of a screen and the picture behind it. Everything is drawn in one place, [GlassLayer], so that the chip works only where
 * there is glass. Pieces never flow into each other: each key keeps its shape next to another one.
 */
@Stable
class Glass(internal val behind: GraphicsLayer) {
    internal val panes = mutableStateListOf<Pane>()
    internal var picture by mutableStateOf(Rect.Zero)

    /** Where glass that is touched lights up. */
    internal var finger by mutableStateOf(Offset.Zero)

    /** Flat translucent pieces that cost next to nothing. */
    var plain by mutableStateOf(false)
}

val LocalGlass = staticCompositionLocalOf<Glass> { error("No glass here") }

/** How much there is of the glass in a part of the screen that comes and goes. */
val LocalThere = compositionLocalOf<State<Float>> { mutableFloatStateOf(1f) }

@Composable
fun rememberGlass(): Glass {
    val context = LocalGraphicsContext.current
    val glass = remember(context) { Glass(context.createGraphicsLayer()) }
    DisposableEffect(glass) { onDispose { context.releaseGraphicsLayer(glass.behind) } }
    return glass
}

/** Also right for what is turned. */
internal fun LayoutCoordinates.place() = findRootCoordinates().localBoundingBoxOf(this, clipBounds = false)

/**
 * This is what the glass shows. The picture of a TextureView in it goes on by itself: Android's renderer draws both places where it is
 * used again with each new one, and nothing has to be composed or recorded for that.
 */
fun Modifier.behind(glass: Glass) = onGloballyPositioned { glass.picture = it.place() }.drawWithContent {
    if (glass.plain) return@drawWithContent drawContent()
    glass.behind.record { this@drawWithContent.drawContent() }
    drawLayer(glass.behind)
}

/** On what fills the window: the light in the glass goes along with the finger. */
fun Modifier.lights(glass: Glass) = pointerInput(glass) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.pressed }?.let { glass.finger = it.position } }
}

/** A piece of glass behind this, as large as this. When this grows, the glass flows after it. One that rests [flat] is glass only while it is touched. */
@Composable
fun Modifier.glass(corner: Dp = 100.dp, touched: State<Float>? = null, flat: Boolean = false, door: Door? = null): Modifier {
    val there = LocalThere.current
    val scope = rememberCoroutineScope()
    val pane = remember(corner, touched, there, flat, door) {
        Pane(corner, { touched?.value ?: 0f }, { if (door?.given == true) 0f else there.value }, { if (flat) touched?.value ?: 0f else 1f }).also { door?.pane = it }
    }
    GlassPane(pane)
    return onGloballyPositioned {
        val place = it.place()
        pane.follow(place, it.findRootCoordinates().size, scope)
        door?.place = place
    }
}

@Composable
fun GlassPane(pane: Pane) {
    val glass = LocalGlass.current
    DisposableEffect(glass, pane) {
        glass.panes += pane
        onDispose { glass.panes -= pane }
    }
}

/** Draws all of [glass], above the picture and below what is written on the glass. */
@Composable
fun GlassLayer(glass: Glass) {
    val shader = remember { RuntimeShader(LENS) }
    val bent = animateFloatAsState(if (glass.plain) 0f else 1f, Motion.smooth(), label = "bent")
    val corner = remember { mutableStateOf(Offset.Zero) }
    // Each in a layer of its own, so that one that moves doesn't draw the others again.
    Box(Modifier.fillMaxSize().onGloballyPositioned { corner.value = it.place().topLeft }) { for (pane in glass.panes) key(pane) { Piece(pane, glass, shader, bent, corner) } }
}

@Composable
private fun Piece(pane: Pane, glass: Glass, shader: RuntimeShader, bent: State<Float>, corner: State<Offset>) {
    val context = LocalGraphicsContext.current
    val lens = remember(context) { Lens(context, shader) }
    DisposableEffect(lens) { onDispose(lens::release) }
    Spacer(Modifier.fillMaxSize().graphicsLayer().drawBehind {
        val there = pane.there()
        val rests = pane.place ?: return@drawBehind
        if (there <= 0f || rests.width <= 1f || rests.height <= 1f) return@drawBehind
        val touched = pane.touched()
        val lifted = pane.lifted().coerceIn(0f, 1f)
        val place = if (touched == 0f) rests else rests.inflate(min(rests.minDimension * 0.08f, 5.dp.toPx()) * touched)
        val bends = if (lifted > 0) bent.value else 0f
        // All places are those in the window.
        translate(-corner.value.x, -corner.value.y) {
            if (bends < 1) with(lens) { plain(place, pane.corner.toPx(), lifted, touched.coerceAtLeast(0f), there * (1 - bends)) }
            if (bends > 0) with(lens) { bent(place, pane.corner.toPx(), lifted, touched.coerceAtLeast(0f), there * bends, glass) }
        }
    })
}

/** What one piece keeps from picture to picture. */
private class Lens(private val context: GraphicsContext, private val shader: RuntimeShader) {
    private var small: GraphicsLayer? = null
    private var lens: GraphicsLayer? = null
    private var blur = 0f
    private val shape = Path()
    private var shaped = Rect.Zero

    /**
     * Flat it is dark enough for white writing on a white picture, and still to be seen on black. As glass it looks the same on black as
     * [LENS], and white writing stays readable on a white picture.
     */
    fun DrawScope.plain(place: Rect, corner: Float, lifted: Float, touched: Float, there: Float) {
        if (shaped != place) squircle(place, corner, shape)
        shaped = place
        drawPath(shape, Color.Black, (0.5f + 0.28f * lifted) * there)
        drawPath(shape, Color.White, (0.1f + (0.01f + 0.08f * touched) * lifted) * there)
        if (lifted > 0) rim(place, corner, lifted * there)
    }

    fun DrawScope.bent(place: Rect, round: Float, lifted: Float, touched: Float, there: Float, glass: Glass) {
        val small = small ?: context.createGraphicsLayer().also { small = it }
        val lens = lens ?: context.createGraphicsLayer().also { lens = it }
        val all = place.inflate(AROUND.toPx())
        val corner = IntOffset(floor(all.left).toInt(), floor(all.top).toInt())
        val size = IntSize(ceil(all.right).toInt() - corner.x, ceil(all.bottom).toInt() - corner.y)

        small.record(IntSize(ceil(size.width / SMALLER).toInt(), ceil(size.height / SMALLER).toInt())) {
            drawRect(Body)
            scale(1 / SMALLER, Offset.Zero) {
                translate(glass.picture.left - corner.x, glass.picture.top - corner.y) { drawLayer(glass.behind) }
            }
        }
        // A panel is thicker than a key: what is behind it is a little calmer. As clear as the menu of iOS 27's camera.
        val thick = ((place.minDimension - 60.dp.toPx()) / 120.dp.toPx()).coerceIn(0f, 1f)
        // Never less than what hides that the picture was made smaller.
        val blur = (1.4f + 1f * thick * lifted).dp.toPx() / SMALLER
        if (abs(blur - this@Lens.blur) > 0.02f) {
            this@Lens.blur = blur
            small.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        }

        val half = place.minDimension / 2
        val bend = bend(round, place.size)
        shader.setFloatUniform("middle", place.center.x - corner.x, place.center.y - corner.y)
        shader.setFloatUniform("extent", place.width / 2, place.height / 2)
        shader.setFloatUniform("corner", bend.wide, bend.high, bend.power)
        shader.setFloatUniform("bezel", min(18.dp.toPx(), 0.95f * half))
        shader.setFloatUniform("lifted", lifted)
        shader.setFloatUniform("touched", touched)
        val finger = if (touched > 0) glass.finger else place.center
        shader.setFloatUniform("finger", finger.x - corner.x, finger.y - corner.y)
        shader.setFloatUniform("there", there)
        shader.setFloatUniform("dp", 1.dp.toPx())
        shader.setFloatUniform("window", -corner.x.toFloat(), -corner.y.toFloat(), this.size.width - corner.x, this.size.height - corner.y)
        lens.record(size) { scale(SMALLER, Offset.Zero) { drawLayer(small) } }
        lens.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "behind").asComposeRenderEffect()
        lens.topLeft = corner
        drawLayer(lens)
    }

    fun release() {
        small?.let(context::releaseGraphicsLayer)
        lens?.let(context::releaseGraphicsLayer)
    }
}

/**
 * The glass is flat in the middle and falls off steeply at the edge, where it bends the picture inwards, each colour by a little more
 * than the one before. The light on its edge is that of [rim], but it follows the picture: it gets brighter next to something bright, takes its colour, and
 * then also reaches the sides. White writing has to be readable on it, so it darkens a bright picture and lights up a dark one. What isn't lifted
 * yet looks like the flat key it was, and the light of a touch spreads from the finger.
 */
private val LENS = """
    uniform shader behind;
    uniform float2 middle;
    uniform float2 extent; // half of the size
    uniform float3 corner;
    uniform float bezel;
    uniform float lifted;
    uniform float touched;
    uniform float2 finger;
    uniform float there;
    uniform float dp;
    uniform float4 window;

    $EDGE
    float rim(float2 p) { return edge(p - middle, extent, corner); }

    // Beyond the screen it goes on as at its edge.
    half3 seen(float2 p) { return behind.eval(clamp(p, window.xy, window.zw)).rgb; }

    half4 main(float2 p) {
        float d = rim(p);
        if (d > ${MARGIN.value} * dp) return half4(0);
        float shade = 0.15 * lifted * exp(-max(rim(p - float2(0, 2 * dp)), 0) / (5 * dp)) * smoothstep(${MARGIN.value} * dp, 0, d);
        shade = max(shade, 0.5 * lifted * clamp(0.5 * dp + 0.5 - d, 0, 1));
        float cover = clamp(0.5 - d, 0, 1);
        if (cover <= 0) return half4(0, 0, 0, shade) * there;

        float up = clamp(1 + d / bezel, 0, 1);
        float2 away = float2(0);
        if (up > 0) away = normalize(float2(rim(p + float2(1, 0)) - rim(p - float2(1, 0)), rim(p + float2(0, 1)) - rim(p - float2(0, 1))) + 1e-5);
        float steep = up * up * up;
        float2 bend = away * bezel * 1.7 * lifted * steep / sqrt(1.6 - 0.9 * steep * steep);
        half3 c = behind.eval(p - bend).rgb;
        if (up > 0) c.rb = half2(behind.eval(p - bend * 0.92).r, behind.eval(p - bend * 1.08).b);
        half light = dot(c, half3(0.2126, 0.7152, 0.0722));
        // Measured on that menu. A little darker on a bright picture, because here some of the writing is grey.
        c = c * (0.41 - 0.1 * light) + 0.12;
        float2 far = (p - finger) / ((26 + 44 * touched) * dp);
        c += touched * (0.05 + 0.17 * exp(-dot(far, far)));

        // White at 0.1 on black at 0.5, as Lens.plain has it.
        half4 all = half4(mix(half3(0.1), min(c, half3(1)), lifted), mix(0.55, 1, lifted));
        if (up > 0) {
            half3 near = 0.45 * seen(p + away * 8 * dp) + 0.33 * seen(p + away * 20 * dp) + 0.22 * seen(p + away * 36 * dp);
            half bright = dot(near, half3(0.2126, 0.7152, 0.0722));
            half3 colour = mix(half3(1), near / max(max(near.r, max(near.g, near.b)), 0.05), min(3 * bright, 0.7)) * (1 + bright);
            float line = (d + 0.4 * dp) / (0.42 * dp);
            float lit = lifted * (0.42 * exp(-line * line) + 0.12 * exp(d / (2.7 * dp))) * (away.y * away.y + 0.5 * bright * bright);
            half3 light = min(colour * lit, half3(1));
            half most = max(light.r, max(light.g, light.b));
            all = all * (1 - most) + half4(light, most);
        }
        return (all * cover + half4(0, 0, 0, shade) * (1 - cover)) * there;
    }
"""
