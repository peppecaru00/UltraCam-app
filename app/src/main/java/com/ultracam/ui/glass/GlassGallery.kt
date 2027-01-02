package com.ultracam.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ultracam.ui.Body
import com.ultracam.ui.KEY_SIZE
import com.ultracam.ui.Space
import com.ultracam.ui.Type

/** [content] on [glass] over [picture], both in the whole space. [plain] is for what the glass can't show, as on a camera screen. */
@Composable
fun OnGlass(picture: @Composable BoxScope.() -> Unit, plain: Boolean = false, glass: Glass = rememberGlass(), content: @Composable BoxScope.() -> Unit) {
    SideEffect { glass.plain = plain }
    CompositionLocalProvider(LocalGlass provides glass) {
        Box(Modifier.fillMaxSize().lights(glass)) {
            Box(Modifier.fillMaxSize().behind(glass), content = picture)
            GlassLayer(glass)
            content()
        }
    }
}

/**
 * What the front camera takes of a phone on its side, for both sides: so everything stays in the middle, and in its place when the phone is turned around. Not
 * from the [right] when something else is there.
 */
@Composable
fun besideCamera(right: Boolean = true) =
    WindowInsets.displayCutout.asPaddingValues().run { maxOf(calculateLeftPadding(LayoutDirection.Ltr), if (right) calculateRightPadding(LayoutDirection.Ltr) else 0.dp) }

@Composable
private fun belowCamera() = maxOf(WindowInsets.displayCutout.asPaddingValues().calculateTopPadding(), Space.s)

@Composable
fun Modifier.clearOfCamera(right: Boolean = true) =
    padding(besideCamera(right), belowCamera(), besideCamera(right), WindowInsets.displayCutout.asPaddingValues().calculateBottomPadding())

/** Where a list under a [Header] begins. */
@Composable
fun belowHeader() = belowCamera() + 72.dp

/** Makes what runs through below a [Header] darker. It belongs to the picture, or it would lie on the glass of the keys. */
@Composable
fun HeaderShade() = Spacer(Modifier.fillMaxWidth().height(belowHeader()).background(Brush.verticalGradient(listOf(Body.copy(alpha = 0.75f), Color.Transparent))))

/** A large title with its keys on glass, over whatever runs through below. */
@Composable
fun BoxScope.Header(title: String, keys: @Composable RowScope.() -> Unit) = Row(
    Modifier.align(Alignment.TopCenter).fillMaxWidth()
        .clearOfCamera().padding(start = Space.l, top = Space.s, end = Space.l, bottom = Space.l),
    Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
) {
    // Only the number rolls when nothing else is new.
    Swap(title, Modifier.weight(1f).clearAndSetSemantics {
        heading()
        contentDescription = title
    }, key = { it.filterNot(Char::isDigit) }) { Rolling(it, Type.title) }
    keys()
}

/** One icon on a drop of glass, which may be the [door] of something. */
@Composable
fun RoundKey(icon: Int, name: String, enabled: Boolean = true, door: Door? = null, onClick: () -> Unit) = Round(name, enabled, onClick, door) {
    Icon(painterResource(icon), null, Modifier.size(24.dp).dimmed(!enabled, 0.4f))
}

/** Where the keys on a [Pill] tell it that they are touched. */
internal val LocalTouches = staticCompositionLocalOf<MutableInteractionSource?> { null }

/** Keys that belong together share a piece of glass, which swells and lights up with each of them. For a single one it is round. */
@Composable
fun Pill(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    CompositionLocalProvider(LocalTouches provides touches) {
        Row(modifier.defaultMinSize(KEY_SIZE, KEY_SIZE).glass(touched = touched).swells(touched), Arrangement.Center, Alignment.CenterVertically, content)
    }
}
