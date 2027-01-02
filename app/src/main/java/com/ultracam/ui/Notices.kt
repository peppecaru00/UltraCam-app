package com.ultracam.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ultracam.CameraState
import com.ultracam.Phase
import com.ultracam.R
import com.ultracam.ui.glass.swelling
import com.ultracam.ui.glass.swells

const val LOW_STORAGE_SECONDS = 120L
val plate = if (GLASS) Squircle(16.dp) else RoundedCornerShape(3.dp)

/**
 * Everything the person must not miss, along the top edge as they see it. Black on white always means a problem; the
 * black rim keeps those plates visible over a white sky.
 */
@Composable
fun BoxScope.Notices(state: CameraState, freshClip: String?, onDismiss: () -> Unit, onRetry: () -> Unit) {
    if (state.phase == Phase.FAILED) {
        Failure(state.message ?: stringResource(R.string.failed), onRetry)
        return
    }
    // Narrow enough to stay clear of an open dial, which sits at one end when the phone is on its side.
    Column(
        Modifier.align(Alignment.TopCenter).widthIn(max = 300.dp),
        Arrangement.spacedBy(Space.s),
        Alignment.CenterHorizontally,
    ) {
        when (state.phase) {
            Phase.STARTING -> Plate(Body) { Text(stringResource(R.string.starting)) }
            Phase.SAVING -> Plate(Body) { Text(stringResource(R.string.saving)) }
            Phase.RECORDING -> {
                Timer(state.recordingSinceMs)
                if (state.stats.dropped > 0) Warning(
                    pluralStringResource(R.plurals.dropped, state.stats.dropped, state.stats.dropped), large = true,
                )
                if (state.secondsLeft < LOW_STORAGE_SECONDS) Warning(
                    stringResource(R.string.time_left, durationText(state.secondsLeft)),
                )
            }
            else -> if (freshClip != null) Plate(Body) {
                Column {
                    Text(stringResource(R.string.clip_saved))
                    Text(freshClip, color = Faint, style = Type.label, overflow = TextOverflow.MiddleEllipsis, maxLines = 1)
                }
            }
        }
        state.message?.let { Message(it, onDismiss) }
    }
}

@Composable
private fun Plate(color: Color, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier
        .clip(plate)
        .background(color)
        .padding(horizontal = Space.m, vertical = Space.s)
        .semantics { liveRegion = LiveRegionMode.Polite },
    Arrangement.spacedBy(Space.s),
    Alignment.CenterVertically,
    content,
)

@Composable
private fun Timer(sinceMs: Long) {
    val time = formatTimer(rememberElapsed(sinceMs))
    val description = stringResource(R.string.recorded_time, time)
    Text(
        time,
        Modifier
            .clip(plate)
            .background(Tally)
            .padding(horizontal = Space.m, vertical = Space.xs)
            .semantics { contentDescription = description },
        style = Type.timer,
    )
}

@Composable
internal fun Warning(text: String, large: Boolean = false) = Plate(Engraved) {
    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(if (large) 24.dp else 20.dp), tint = Body)
    Text(text, color = Body, style = if (large) Type.value else Type.body)
}

@Composable
fun Message(text: String, onDismiss: () -> Unit) = Row(
    Modifier.clip(plate).background(Engraved).semantics { liveRegion = LiveRegionMode.Assertive },
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(text, Modifier.weight(1f, fill = false).padding(start = Space.m, top = Space.s, bottom = Space.s), color = Body)
    val dismiss = stringResource(R.string.dismiss)
    Box(
        Modifier.size(KEY_SIZE).clickable(role = Role.Button, onClick = onDismiss).semantics { contentDescription = dismiss },
        Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_close), null, Modifier.size(20.dp), tint = Body)
    }
}

@Composable
private fun BoxScope.Failure(text: String, onRetry: () -> Unit) = Column(
    Modifier.align(Alignment.Center).clip(plate).background(Band).padding(Space.l).widthIn(max = 320.dp).semantics { liveRegion = LiveRegionMode.Assertive },
    Arrangement.spacedBy(Space.l),
    Alignment.CenterHorizontally,
) {
    Text(text, textAlign = TextAlign.Center)
    PlateButton(stringResource(R.string.try_again), onRetry)
}

@Composable
fun PlateButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val touches = remember { MutableInteractionSource() }
    val touched = touches.swelling()
    Box(
        modifier
            .heightIn(min = KEY_SIZE)
            .then(if (GLASS) Modifier.swells(touched) else Modifier)
            .clip(if (GLASS) PILL else plate)
            .background(Engraved)
            // Light in it would not be seen on white.
            .clickable(touches, if (GLASS) null else LocalIndication.current, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.xl, vertical = Space.m),
        Alignment.Center,
    ) {
        Text(text, color = Body, style = Type.value)
    }
}

/** One of the equal answers to a question on glass. */
@Composable
internal fun GreyKey(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick).drawBehind { drawPath(squircle(size.toRect(), size.height / 2), Color.White, 0.13f) }.padding(horizontal = Space.m, vertical = Space.s),
    Alignment.Center,
) { Text(text, style = Type.value, textAlign = TextAlign.Center) }

@Composable
fun TextKey(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.heightIn(min = KEY_SIZE).clickable(role = Role.Button, onClick = onClick).padding(horizontal = Space.m), Alignment.Center,
) { Text(text, style = Type.value) }

/** Recording time in words; seconds only once it gets short. */
@Composable
fun durationText(seconds: Long): String = when {
    seconds >= 3600 -> stringResource(R.string.time_hours, seconds / 3600, seconds / 60 % 60)
    seconds >= 600 -> stringResource(R.string.time_minutes, seconds / 60)
    seconds >= 60 -> stringResource(R.string.time_minutes_seconds, seconds / 60, seconds % 60)
    else -> stringResource(R.string.time_seconds, seconds)
}
