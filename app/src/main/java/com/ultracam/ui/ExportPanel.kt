package com.ultracam.ui

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.R
import com.ultracam.clips.ExportSettings
import com.ultracam.look.LOGS
import com.ultracam.look.Luts
import com.ultracam.ui.glass.Passing
import kotlin.math.roundToInt

private val EXPORT_CODECS = listOf(Codec.RAW, Codec.APV, Codec.HEVC10, Codec.H264)
private const val DAYLIGHT = 5600

/** None when the choice would change nothing. A look decides it by itself. */
fun curvesFor(settings: ExportSettings): List<Curve> = when {
    settings.codec == Codec.RAW || settings.look != LOOK_NONE -> emptyList()
    else -> listOf(Curve.LOGC3, Curve.OLOG2)
}

/** The same without what the codec or the look rules out. */
fun ExportSettings.settled() = if (codec == Codec.H264 && look == LOOK_NONE) copy(look = LOOK_REC709) else this

/** The same for a movie in a log curve, which can only take a look: [shown], or else the last one. */
fun ExportSettings.forLog(shown: String?): ExportSettings {
    val usual = ExportSettings()
    return copy(codec = if (codec == Codec.RAW) usual.codec else codec, look = listOfNotNull(shown, look, usual.look).first { it != LOOK_NONE })
}

/** [trim] with another [start] or [end]. An end that would come before the start goes back to that of the clip, and the other way round. */
fun trimmed(trim: LongRange?, durationMs: Long, start: Long? = null, end: Long? = null): LongRange? {
    val from = start ?: trim?.first ?: 0
    val to = end ?: trim?.last ?: durationMs
    val range = if (from < to) from..to else if (start != null) from..durationMs else 0..to
    return range.takeUnless { it == 0..durationMs || it.first >= it.last }
}

private fun SharedPreferences.lastExport() = ExportSettings().let { usual ->
    ExportSettings(
        codec = EXPORT_CODECS.find { it.name == getString("codec", null) } ?: usual.codec,
        curve = Curve.entries.find { it.name == getString("curve", null) } ?: usual.curve,
        look = getString("export_look", null) ?: usual.look,
        half = getBoolean("half", usual.half),
    ).settled()
}

/**
 * How to export [count] clips, in [logs] when they are movies in log curves. [look] is the one a clip is shown with, and [onLook] shows another.
 * [trim] is a line for a single one, whose picture tells where to cut.
 */
@Composable
fun ExportPanel(
    modifier: Modifier, onExport: (ExportSettings) -> Unit, onClose: () -> Unit, count: Int = 1, logs: Set<Curve>? = null, look: String? = null, onLook: (String) -> Unit = {},
    trim: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val choices = remember { galleryChoices(context) }
    val luts = lutsOf(context)
    val log = logs != null
    // No LUT fits movies in different curves, while RAW is developed in the one that its LUT is made for.
    val curves = if (logs == null) LOGS else if (logs.size > 1) emptySet() else logs
    fun ExportSettings.wearing(look: String) = copy(look = look, curve = luts.curves.value[look] ?: curve).settled()
    var settings by remember {
        mutableStateOf(choices.lastExport().let { if (log) it.forLog(look) else it }.let { it.wearing(if (luts.fits(it.look, curves)) it.look else LOOK_REC709) })
    }
    val shelf = rememberLutShelf(luts, settings.look, curves) { settings = settings.wearing(it) }
    if (log) LaunchedEffect(settings.look) { onLook(settings.look) }
    Panel(
        {
            PlateButton(
                pluralStringResource(R.plurals.export_clips, count, count),
                {
                    choices.edit {
                        putString("codec", settings.codec.name)
                        putString("curve", settings.curve.name)
                        putString("export_look", settings.look)
                        putBoolean("half", settings.half)
                    }
                    onExport(settings)
                },
                Modifier.fillMaxWidth().padding(start = Space.s, top = Space.s, bottom = Space.s),
            )
        },
        onClose, modifier, shelf.problem, shelf::forgetProblem, FORMAT_WIDTH,
    ) {
        val codecs = (if (log) EXPORT_CODECS - Codec.RAW else EXPORT_CODECS).associateWith { stringResource(codecName(it)) }
        Choices(stringResource(R.string.codec), codecs.keys.toList(), settings.codec, codecs::getValue) { settings = settings.copy(codec = it).settled() }
        trim()
        Passing(settings.takeIf { it.codec != Codec.RAW }) { Column { Development(it, luts, shelf, log) { settings = it } } }
    }
}

/** How a clip becomes a film. One that is [log] already has its light and its curve. */
@Composable
private fun Development(settings: ExportSettings, luts: Luts, shelf: LutShelf, log: Boolean, onSettings: (ExportSettings) -> Unit) {
    Looks(settings.look, luts, shelf, settings.codec != Codec.H264 && !log)
    AddLut(shelf)
    val curves = (if (log) emptyList() else curvesFor(settings)).associateWith { stringResource(curveName(it)) }
    Passing(curves.takeIf { it.isNotEmpty() }) {
        Choices(stringResource(R.string.curve), it.keys.toList(), settings.curve, it::getValue) { curve -> onSettings(settings.copy(curve = curve)) }
    }
    val full = stringResource(R.string.full)
    val half = stringResource(R.string.half)
    Choices(stringResource(R.string.size), listOf(false, true), settings.half, { if (it) half else full }) { onSettings(settings.copy(half = it)) }
    if (log) return
    Amount(stringResource(R.string.ev), settings.ev, -3f..3f, formatStops(settings.ev)) { onSettings(settings.copy(ev = (it * 10).roundToInt() / 10f)) }
    val recorded = stringResource(R.string.as_recorded)
    val kelvin = stringResource(R.string.wb_kelvin)
    Choices(stringResource(R.string.white_balance), listOf(false, true), settings.kelvin != null, { if (it) kelvin else recorded }) {
        onSettings(settings.copy(kelvin = if (it) settings.kelvin ?: DAYLIGHT else null, tint = 0))
    }
    Passing(settings.kelvin) { value ->
        Column {
            Amount(stringResource(R.string.wb_kelvin), value.toFloat(), 2000f..10_000f, stringResource(R.string.kelvin_value, value)) {
                onSettings(settings.copy(kelvin = (it / 100).roundToInt() * 100))
            }
            Amount(stringResource(R.string.tint), settings.tint.toFloat(), -50f..50f, signed(settings.tint)) { onSettings(settings.copy(tint = it.roundToInt())) }
        }
    }
}

@Composable
private fun Amount(name: String, value: Float, range: ClosedFloatingPointRange<Float>, text: String, onValue: (Float) -> Unit) = Section(name) {
    Row(Modifier.fillMaxWidth().height(LINE).padding(start = Space.s), verticalAlignment = Alignment.CenterVertically) {
        PlainSlider(value, range, onValue, Modifier.weight(1f).semantics {
            contentDescription = name
            stateDescription = text
        })
        Text(text, Modifier.widthIn(min = 72.dp).padding(horizontal = Space.s), color = Hand, style = Type.choice, textAlign = TextAlign.End)
    }
}

/** Takes the place where the clip stands as the first or the last picture. */
@Composable
fun Trim(trimMs: LongRange?, positionMs: () -> Long, durationMs: Long, onTrim: (LongRange?) -> Unit) = Section(stringResource(R.string.trim)) {
    val from = trimMs?.first ?: 0
    val to = trimMs?.last ?: durationMs
    Cell(stringResource(R.string.whole_clip), trimMs == null, Modifier.selectable(trimMs == null, role = Role.RadioButton) { onTrim(null) })
    Cell(
        if (from > 0) stringResource(R.string.start_at, formatTimer(from)) else stringResource(R.string.start_here), from > 0,
        Modifier.clickable(durationMs > 0, role = Role.Button) { onTrim(trimmed(trimMs, durationMs, start = positionMs())) },
    )
    Cell(
        if (to < durationMs) stringResource(R.string.end_at, formatTimer(to)) else stringResource(R.string.end_here), to < durationMs,
        Modifier.clickable(durationMs > 0, role = Role.Button) { onTrim(trimmed(trimMs, durationMs, end = positionMs())) },
    )
}
