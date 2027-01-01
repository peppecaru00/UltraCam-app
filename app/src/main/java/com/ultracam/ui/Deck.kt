package com.ultracam.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LensCaps
import com.ultracam.Phase
import com.ultracam.R
import com.ultracam.Stabilization
import com.ultracam.WhiteBalance

private val RECORD_SIZE = 80.dp

/** The four values, always readable. Tapping one brings its scale onto the ring above. */
@Composable
fun ValuesRow(state: CameraState, open: Open, enabled: Boolean, angle: State<Float>, onToggle: (Open) -> Unit) {
    val settings = state.settings
    val live = state.live
    val none = stringResource(R.string.no_value)
    val fixedFocus = state.caps?.nearestFocus == 0f
    Row(Modifier.fillMaxWidth().height(60.dp).alpha(if (enabled) 1f else 0.4f)) {
        ValueCell(
            stringResource(R.string.shutter), (settings?.shutterNs ?: live?.shutterNs)?.let(::formatShutter) ?: none,
            settings?.shutterNs != null, open == Open.SHUTTER, enabled, angle,
        ) { onToggle(Open.SHUTTER) }
        ValueCell(
            stringResource(R.string.iso), (settings?.iso ?: live?.iso)?.toString() ?: none,
            settings?.iso != null, open == Open.ISO, enabled, angle,
        ) { onToggle(Open.ISO) }
        ValueCell(
            stringResource(R.string.focus),
            if (fixedFocus) stringResource(R.string.focus_fixed)
            else (settings?.focus ?: live?.focus)?.let { formatFocus(it) } ?: none,
            settings?.focus != null, open == Open.FOCUS, enabled && !fixedFocus, angle, dimmed = fixedFocus,
        ) { onToggle(Open.FOCUS) }
        val whiteBalance = settings?.whiteBalance ?: WhiteBalance.AUTO
        val kelvin = settings?.kelvin?.takeIf { whiteBalance == WhiteBalance.KELVIN }
        ValueCell(
            stringResource(R.string.white_balance),
            if (kelvin != null) stringResource(R.string.kelvin_value, kelvin) else stringResource(whiteBalanceName(whiteBalance)),
            whiteBalance != WhiteBalance.AUTO, open == Open.WHITE_BALANCE, enabled, angle,
            icon = whiteBalanceIcon(whiteBalance).takeIf { whiteBalance != WhiteBalance.AUTO && kelvin == null },
            shortName = stringResource(R.string.white_balance_short),
        ) { onToggle(Open.WHITE_BALANCE) }
    }
}

@Composable
private fun RowScope.ValueCell(
    name: String,
    value: String,
    manual: Boolean,
    open: Boolean,
    enabled: Boolean,
    angle: State<Float>,
    icon: Int? = null,
    shortName: String = name,
    dimmed: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (manual) Hand else Engraved
    val spoken = stringResource(if (manual) R.string.state_manual else R.string.state_automatic, value)
    Box(
        Modifier
            .weight(1f)
            .fillMaxHeight()
            .clickable(
                enabled,
                onClickLabel = stringResource(if (open) R.string.close_dial else R.string.open_dial),
                role = Role.Button,
                onClick = onClick,
            )
            .clearAndSetSemantics {
                contentDescription = name
                stateDescription = spoken
            }
            .marked(open)
            // Next to a number on its side the mark must not look like a minus.
            .padding(start = Space.xs, top = Space.xs, end = Space.xs, bottom = MARK_SIZE.height + Space.xs)
            .alpha(if (dimmed) 0.4f else 1f),
    ) {
        Column(Modifier.upright(angle), horizontalAlignment = Alignment.CenterHorizontally) {
            if (icon != null) Icon(painterResource(icon), null, Modifier.size(24.dp), tint = color)
            else Text(value, color = color, style = Type.hero)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(shortName, color = Faint, style = Type.narrow)
                Spacer(Modifier.width(Space.xs))
                if (manual) Box(Modifier.size(4.dp, 12.dp).background(Hand)) else AutoBadge()
            }
        }
    }
}

@Composable
private fun AutoBadge() = Box(Modifier.size(15.dp).border(1.2.dp, Faint, CircleShape), Alignment.Center) {
    Text(stringResource(R.string.auto_badge), color = Faint, style = Type.label.copy(fontSize = 9.sp, lineHeight = 9.sp))
}

/** Format on the left, record in the middle, stabilization on the right. While recording, the format gives way to space left. */
@Composable
fun Deck(
    state: CameraState,
    open: Open,
    angle: State<Float>,
    onFormat: () -> Unit,
    update: ((CameraSettings) -> CameraSettings) -> Unit,
    onRecord: () -> Unit,
) {
    val settings = state.settings
    Row(Modifier.fillMaxWidth().padding(bottom = Space.m).height(RECORD_SIZE), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (state.phase == Phase.RECORDING) {
                SpaceLeft(state.secondsLeft, angle)
            } else if (settings != null) {
                FormatReadout(settings, settings.curve.takeIf { state.caps?.curves?.isNotEmpty() == true }, state.caps?.dualGain == true, state.secondsLeft, state.phase == Phase.READY, open == Open.FORMAT, angle, onFormat)
            }
        }
        RecordButton(state.phase, onRecord)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (settings != null) {
                val usable = state.phase == Phase.READY || state.phase == Phase.RECORDING
                StabilizationButton(state.caps, state.phase == Phase.RECORDING, usable, angle) { chosen ->
                    update { it.copy(stabilization = chosen) }
                }
            }
        }
    }
}

@Composable
private fun SpaceLeft(seconds: Long, angle: State<Float>) = Column(
    Modifier.padding(horizontal = Space.s, vertical = Space.xs).upright(angle).semantics(mergeDescendants = true) {},
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(durationText(seconds), style = Type.value)
    Text(stringResource(R.string.left), color = Faint, style = Type.label)
}

@Composable
private fun FormatReadout(
    settings: CameraSettings, curve: Curve?, dualGain: Boolean, secondsLeft: Long, enabled: Boolean, open: Boolean, angle: State<Float>, onClick: () -> Unit,
) {
    val description = stringResource(R.string.format)
    Box(
        Modifier
            .fillMaxSize()
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description }
            .alpha(if (enabled) 1f else 0.4f)
            .padding(horizontal = Space.s, vertical = Space.xs),
    ) {
        Column(Modifier.upright(angle), horizontalAlignment = Alignment.CenterHorizontally) {
            val codec = stringResource(if (settings.codec == Codec.HEVC10) R.string.codec_hevc else if (settings.codec == Codec.APV) R.string.codec_apv_short else codecName(settings.codec))
            Text(if (curve == null) codec else "$codec ${stringResource(curveName(curve))}", style = Type.format)
            val size = shortSize(settings.size, dualGain)
            Text(stringResource(if (dualGain && size != DCG_TALL) R.string.size_and_rate_dcg else R.string.size_and_rate, size, settings.fps), style = Type.label)
            val low = secondsLeft < LOW_STORAGE_SECONDS
            Text(
                stringResource(R.string.time_left, durationText(secondsLeft)),
                if (low) Modifier.background(Engraved).padding(horizontal = Space.xs) else Modifier,
                color = if (low) Body else Faint,
                style = Type.label,
            )
        }
    }
}

fun codecName(codec: Codec) = when (codec) {
    Codec.H264 -> R.string.codec_h264
    Codec.HEVC8 -> R.string.codec_hevc8
    Codec.HEVC10 -> R.string.codec_hevc10
    Codec.APV -> R.string.codec_apv
    Codec.PRORES_LT, Codec.PRORES, Codec.PRORES_HQ, Codec.PRORES_4444, Codec.PRORES_RAW -> R.string.codec_prores
    Codec.RAW -> R.string.codec_raw
    Codec.UCRAW -> R.string.codec_ucraw
}

/** Which ProRes, null for everything else. */
fun kindName(codec: Codec) = when (codec) {
    Codec.PRORES_LT -> R.string.prores_lt
    Codec.PRORES -> R.string.prores_422
    Codec.PRORES_HQ -> R.string.prores_hq
    Codec.PRORES_4444 -> R.string.prores_4444
    Codec.PRORES_RAW -> R.string.prores_raw
    else -> null
}

fun stabilizationName(stabilization: Stabilization) = when (stabilization) {
    Stabilization.OFF -> R.string.off
    Stabilization.OPTICAL -> R.string.stabilization_optical
    Stabilization.LIGHT -> R.string.stabilization_low
    Stabilization.MEDIUM -> R.string.stabilization_mid
    Stabilization.STRONG -> R.string.stabilization_high
}

/** Every tap goes one step further. */
@Composable
private fun StabilizationButton(caps: LensCaps?, recording: Boolean, enabled: Boolean, angle: State<Float>, onChange: (Stabilization) -> Unit) {
    val current = caps?.stabilization ?: Stabilization.OFF
    val options = caps?.stabilizations.orEmpty()
    val available = options.size > 1 && !recording
    val name = stringResource(R.string.stabilization)
    val value = stringResource(if (options.size > 1) stabilizationName(current) else R.string.not_available)
    Box(
        Modifier
            .fillMaxSize()
            .clickable(enabled && available, role = Role.Button) { onChange(options[(options.indexOf(current) + 1) % options.size]) }
            .clearAndSetSemantics {
                contentDescription = name
                stateDescription = value
            }
            .alpha(if (enabled && available) 1f else 0.4f)
            .padding(horizontal = Space.s, vertical = Space.xs),
    ) {
        Column(Modifier.upright(angle), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = Type.value)
            Text(name, color = Faint, style = Type.label)
        }
    }
}

@Composable
private fun RecordButton(phase: Phase, onClick: () -> Unit) {
    val recording = phase == Phase.RECORDING
    val enabled = recording || phase == Phase.READY
    val haptics = LocalHapticFeedback.current
    val name = stringResource(if (recording) R.string.record_stop else R.string.record_start)
    val stateName = stringResource(
        when (phase) {
            Phase.STARTING -> R.string.starting
            Phase.READY -> R.string.state_ready
            Phase.RECORDING -> R.string.state_recording
            Phase.SAVING -> R.string.saving
            Phase.FAILED -> R.string.failed
        },
    )
    val on by animateFloatAsState(if (recording) 1f else 0f, tween(180), label = "record")
    val busy = phase == Phase.STARTING || phase == Phase.SAVING
    val spin by if (busy) rememberInfiniteTransition(label = "busy")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "busy")
    else remember { mutableFloatStateOf(0f) }

    Box(
        Modifier
            .size(RECORD_SIZE)
            .clip(CircleShape)
            .clickable(enabled, role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                onClick()
            }
            .semantics {
                contentDescription = name
                stateDescription = stateName
            },
    ) {
        Canvas(Modifier.fillMaxSize().alpha(if (phase == Phase.FAILED) 0.4f else 1f)) {
            val line = 3.5.dp.toPx()
            val rim = size.minDimension / 2 - line
            if (busy) {
                drawCircle(Faint, rim, alpha = 0.35f, style = Stroke(line))
                drawArc(
                    Engraved, spin - 90, 80f, false, Offset(center.x - rim, center.y - rim), Size(rim * 2, rim * 2),
                    style = Stroke(line),
                )
                return@Canvas
            }
            drawCircle(Engraved, rim, style = Stroke(line), alpha = 1 - on)
            drawCircle(Tally, rim - 6.dp.toPx() * (1 - on))
            val stop = 26.dp.toPx() * on
            drawRoundRect(
                Engraved, Offset(center.x - stop / 2, center.y - stop / 2), Size(stop, stop), CornerRadius(3.dp.toPx()),
            )
        }
    }
}
