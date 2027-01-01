package com.ultracam.ui

import android.content.Context
import android.view.OrientationEventListener
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.ultracam.R
import com.ultracam.ui.glass.Motion
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Which camera screen the app has: the glass one in the folder glass, or with false the one before it, [CameraScreen]. That one
 * is complete and stays, so this line is all it takes to go back. The gallery takes its colours and corners from here too.
 */
const val GLASS = true

/** True black so the screen edge disappears and nothing tints the eye next to the picture. */
val Body = Color.Black

/** Dark enough that white and [Hand] stay above 4.5:1 with a white picture behind it. */
val Band = Color(0xB8000000)
val Engraved = Color.White

/** What glass looks like over black, for panels with nothing behind them to show. */
val Slab = Color(0xFF1C1C1E)
val Faint = Color(0xFFC6CAD2)

/**
 * The blue of a coated front element, or yellow with [GLASS], where it also marks what is chosen or switched on. Otherwise only for
 * values set by hand; easy to tell from red with any colour vision.
 */
val Hand = Color(if (GLASS) 0xFFFFD60A else 0xFFB7C6FF)

/** Recommended, for the values with the least noise. Unlike [Hand], which says what was chosen. */
val Best = Color(0xFF30D158)

/** Recording, and nothing else. */
val Tally = Color(0xFFE0241B)

/**
 * Every distance between things, on a grid of 4 dp: [xs] ties a value to its name, [s] is from an edge or a neighbour,
 * [m] and [l] are inside plates and panels, [xl] parts groups.
 */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
}

/** The least a finger surely hits, and so the height of keys and lines to choose from. */
val KEY_SIZE = 48.dp

/** The ring's index mark. It sits under whatever is chosen, switched on or open. */
val MARK_SIZE = DpSize(4.dp, 8.dp)

/** Archivo, SIL Open Font License; the licence text is in the font file. Numbers are cut wider, like lens engraving. */
@OptIn(ExperimentalTextApi::class)
private fun archivo(weight: Int, width: Float) = FontFamily(
    Font(
        R.font.archivo,
        FontWeight(weight),
        variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.width(width)),
    ),
)

/** SF Pro Rounded, cut down to Latin letters. */
private val rounded = FontFamily(
    Font(R.font.sf_rounded_regular, FontWeight(400)), Font(R.font.sf_rounded_medium, FontWeight(500)),
    Font(R.font.sf_rounded_semibold, FontWeight(600)), Font(R.font.sf_rounded_bold, FontWeight(700)),
)

/** Android doesn't fit the [spacing] of the letters to their [size] by itself, so it is given here, as the font's own table has it. */
private fun sf(size: Int, line: Int, weight: Int, spacing: Float) = TextStyle(
    fontFamily = rounded, fontWeight = FontWeight(weight), fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.sp, fontFeatureSettings = "tnum",
)

private val numbers = TextStyle(fontFamily = archivo(560, 112f), fontWeight = FontWeight(560), fontFeatureSettings = "tnum")
private val words = numbers.copy(fontFamily = archivo(480, 100f), fontWeight = FontWeight(480), letterSpacing = 0.sp)

object Type {
    /** Of a whole screen on glass. */
    val title = sf(32, 38, 700, 0.38f)
    val timer = if (GLASS) sf(36, 40, 500, 0.39f) else numbers.copy(fontSize = 36.sp, lineHeight = 40.sp)
    val readout = if (GLASS) sf(30, 34, 500, 0.37f) else numbers.copy(fontSize = 30.sp, lineHeight = 34.sp)
    val hero = if (GLASS) sf(18, 22, 500, 0.37f) else numbers.copy(fontSize = 20.sp, lineHeight = 24.sp)
    val value = if (GLASS) sf(17, 21, 600, 0.37f) else numbers.copy(fontSize = 18.sp, lineHeight = 22.sp)
    /** Of values, and in a menu of the names, which come before what there is to choose. */
    val format = if (GLASS) sf(14, 18, 600, 0.48f) else numbers.copy(fontFamily = archivo(560, 96f), fontSize = 15.sp, lineHeight = 20.sp)
    /** What there is to choose. The one that is chosen has the same weight, or the others would move aside. */
    val choice = if (GLASS) sf(14, 18, 500, 0.48f) else value
    /** For the modes, as in the camera of iOS. */
    val mode = if (GLASS) sf(15, 18, 400, 0.7f) else value
    val scale = if (GLASS) sf(12, 14, 500, 0.54f) else words.copy(fontSize = 12.sp, lineHeight = 14.sp)
    val body = if (GLASS) sf(14, 19, 400, 0.48f) else words.copy(fontSize = 15.sp, lineHeight = 20.sp)
    val label = if (GLASS) sf(12, 16, 400, 0.54f) else words.copy(fontFamily = archivo(500, 84f), fontSize = 13.sp, lineHeight = 16.sp)
    val narrow = if (GLASS) sf(12, 16, 500, 0.54f) else words.copy(fontFamily = archivo(500, 80f), fontSize = 12.sp, lineHeight = 16.sp)
    /** For names of values and keys. */
    val small = if (GLASS) sf(11, 13, 500, 0.56f) else words.copy(fontFamily = archivo(560, 92f), fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.5.sp)
    val narrowest = narrow.copy(fontFamily = archivo(500, 66f))
}

@Composable
fun UltraCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Engraved, onPrimary = Body, background = Body, surface = Body)) {
        CompositionLocalProvider(LocalContentColor provides Engraved) {
            if (GLASS) CompositionLocalProvider(LocalIndication provides Glow) { ProvideTextStyle(Type.body, content) }
            else ProvideTextStyle(Type.body, content)
        }
    }
}

/** Quarter turns of the phone from portrait, clockwise: 0, 90, 180 or 270. */
@Composable
fun rememberPhoneRotation(context: Context = LocalContext.current): Int {
    var rotation by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(context) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) rotation = quarterTurn(rotation, degrees)
            }
        }
        listener.enable()
        onStopOrDispose { listener.disable() }
    }
    return rotation
}

/** Animated angle that keeps a label upright, turning the short way round. */
@Composable
fun rememberLabelAngle(rotation: Int): State<Float> {
    val target = remember { floatArrayOf(-rotation.toFloat()) }
    target[0] += turnBetween(target[0], -rotation.toFloat())
    return animateFloatAsState(target[0], Motion.smooth(), label = "label angle")
}

/** How sideways the phone is held: 0 upright, 1 on its side. */
fun sideways(angle: Float): Float = abs(sin(Math.toRadians(angle.toDouble()))).toFloat()

/** Fills the space, turns the content in its centre, and shrinks it only when its turned length doesn't fit. */
fun Modifier.upright(angle: State<Float>) = layout { measurable, constraints ->
    val content = measurable.measure(Constraints())
    layout(constraints.maxWidth, constraints.maxHeight) {
        content.placeWithLayer(
            (constraints.maxWidth - content.width) / 2,
            (constraints.maxHeight - content.height) / 2,
        ) {
            val radians = Math.toRadians(angle.value.toDouble())
            val across = abs(cos(radians)).toFloat()
            val along = abs(sin(radians)).toFloat()
            val scale = min(
                constraints.maxWidth / (content.width * across + content.height * along),
                constraints.maxHeight / (content.width * along + content.height * across),
            ).coerceAtMost(1f)
            rotationZ = angle.value
            scaleX = scale
            scaleY = scale
        }
    }
}
