package com.ultracam.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RenderEffect
import android.hardware.DataSpace
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.Aid
import com.ultracam.CameraSettings
import com.ultracam.Curve
import com.ultracam.Follow
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.LensCaps
import com.ultracam.R
import com.ultracam.look.Luts
import com.ultracam.look.Shading
import com.ultracam.look.Source
import com.ultracam.ui.glass.Drop
import com.ultracam.ui.glass.Swap
import com.ultracam.ui.glass.drop
import com.ultracam.ui.glass.rememberDrop
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val REMOVE_ASKS_MS = 4_000L

/** LUTs are files, and one after the other is enough. */
private val fileWork = Dispatchers.IO.limitedParallelism(1)

/** Holds the application's context, which is there as long as this. */
@SuppressLint("StaticFieldLeak")
private var shared: Luts? = null

/** The same ones in the viewfinder and in the player, so that each knows what the other added or removed. */
fun lutsOf(context: Context): Luts = shared ?: Luts(context.applicationContext).also { shared = it }

/** The effect for a TextureView. */
@Composable
fun rememberShading(
    luts: Luts, look: String, curve: Curve?, aids: Set<Aid>, source: Source, clipCode: Float = 1f, dataSpace: Int = DataSpace.DATASPACE_UNKNOWN,
): RenderEffect? = remember(luts) { Shading(luts) }.effect(look, curve, aids, source, clipCode, dataSpace)

/**
 * Lets the person add and remove LUTs. It belongs outside of what turns with the phone, because that starts anew with every
 * turn, and the phone may turn while the file picker is open.
 */
class LutShelf(private val luts: Luts, private val scope: CoroutineScope) {
    var adding by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    lateinit var pick: () -> Unit

    fun add(file: Uri, onAdded: (String) -> Unit) {
        problem = null
        adding = true
        scope.launch {
            try {
                onAdded(withContext(fileWork) { luts.add(file) })
            } catch (e: IOException) {
                problem = e.message
            } finally {
                adding = false
            }
        }
    }

    fun remove(name: String) {
        scope.launch(fileWork) { luts.remove(name) }
    }

    fun forgetProblem() {
        problem = null
    }
}

/** A LUT that was just added is chosen right away; when the one that [look] names is gone, Rec.709 takes its place. */
@Composable
fun rememberLutShelf(luts: Luts, look: String?, onLook: (String) -> Unit): LutShelf {
    val scope = rememberCoroutineScope()
    val shelf = remember(luts) { LutShelf(luts, scope) }
    val choose by rememberUpdatedState(onLook)
    val names by luts.names.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file -> file?.let { shelf.add(it, choose) } }
    // Files of this kind have no type of their own that every phone knows.
    shelf.pick = { picker.launch(arrayOf("*/*")) }
    LaunchedEffect(names, look) {
        // Not [names], which may not have a LUT yet that was added and chosen a moment ago.
        if (look != null && look != LOOK_NONE && look != LOOK_REC709 && look !in luts.names.value) choose(LOOK_REC709)
    }
    return shelf
}

/**
 * What the picture on the screen shows: aids, whom the focus follows, and the look. Nothing here changes a clip. While
 * [recording] the file picker can't open, because it would end the clip.
 */
@Composable
fun ViewPanel(
    settings: CameraSettings,
    caps: LensCaps,
    luts: Luts,
    shelf: LutShelf,
    recording: Boolean,
    modifier: Modifier,
    update: ((CameraSettings) -> CameraSettings) -> Unit,
    onClose: () -> Unit,
) {
    Panel(
        { if (caps.hasLook && !recording) AddLut(shelf) },
        onClose, modifier, shelf.problem, shelf::forgetProblem,
    ) {
        Section(stringResource(R.string.aids)) {
            for ((aid, name) in aidNames) {
                val value = aid in settings.aids
                Switch(stringResource(name), value) { on -> update { it.copy(aids = if (on) it.aids + aid else it.aids - aid) } }
            }
        }
        FollowChoices(caps, update)
        if (caps.hasLook) Looks(settings.look, luts, shelf, lutsUsable = true) { look -> update { it.copy(look = look) } }
    }
}

/** Whom automatic focus follows. */
@Composable
fun FollowChoices(caps: LensCaps, update: ((CameraSettings) -> CameraSettings) -> Unit) {
    if (caps.follows.isEmpty()) return
    val names = followNames.associate { (follow, name) -> follow to stringResource(name) }
    Choices(stringResource(R.string.follow), caps.follows, caps.follow, names::getValue) { chosen -> update { it.copy(follow = chosen) } }
}

private val followNames = listOf(Follow.OFF to R.string.off, Follow.EYES to R.string.follow_eyes, Follow.FACE to R.string.follow_face, Follow.HEAD to R.string.follow_head)

/** False colour has a key of its own on the camera screen. */
private val aidNames = listOf(Aid.PEAKING to R.string.peaking, Aid.GRID to R.string.grid)

@Composable
private fun Switch(text: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val value = stringResource(if (on) R.string.on else R.string.off)
    Cell(text, on, Modifier.toggleable(on, enabled, Role.Switch, onValueChange = onChange).semantics { stateDescription = value }, enabled)
}

/** The plain log picture where [none] allows it, Rec.709 and every LUT there is. */
@Composable
fun Looks(look: String, luts: Luts, shelf: LutShelf, lutsUsable: Boolean, none: Boolean = true, onLook: (String) -> Unit) {
    val names by luts.names.collectAsStateWithLifecycle()
    val all = listOfNotNull(LOOK_NONE.takeIf { none }, LOOK_REC709) + names
    val drop = rememberDrop(all.indexOf(look), all.size, CHOICE_GROWS)
    val line = if (GLASS) Modifier.drop(drop, { i -> all.getOrNull(i)?.let { lutsUsable || it !in names } == true }, { onLook(all[it]) }) { place, rests -> if (look in all) chosen(rests, place) } else Modifier
    Section(stringResource(R.string.look), line, list = true) { LookChoices(look, names, all, drop, shelf, lutsUsable, none, onLook) }
}

@Composable
private fun LookChoices(look: String, names: List<String>, all: List<String>, drop: Drop, shelf: LutShelf, lutsUsable: Boolean, none: Boolean, onLook: (String) -> Unit) {
    var removing by remember { mutableStateOf<String?>(null) }
    val askMs = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(REMOVE_ASKS_MS, containsControls = true) ?: REMOVE_ASKS_MS
    LaunchedEffect(removing) {
        delay(askMs)
        removing = null
    }

    @Composable
    fun Choice(name: String, value: String, modifier: Modifier = Modifier, enabled: Boolean = true, style: TextStyle = Type.choice) =
        Cell(name, if (GLASS) drop.lights(all.indexOf(value)) else look == value, modifier.selectable(look == value, enabled, Role.RadioButton) { onLook(value) }, enabled, style) { drop.put(all.indexOf(value), it, CHOICE_LIES) }
    if (none) Choice(stringResource(R.string.look_none), LOOK_NONE)
    Choice(LOOK_REC709, LOOK_REC709)
    for (name in names) Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Choice(name, name, Modifier.weight(1f, fill = false), lutsUsable, if (GLASS) Type.choice else Type.format)
        val asking = removing == name
        val description = stringResource(if (asking) R.string.remove_lut_now else R.string.remove_lut, name)
        Box(
            Modifier
                .sizeIn(minWidth = KEY_SIZE, minHeight = KEY_SIZE)
                .clickable(role = Role.Button) {
                    if (asking) shelf.remove(name)
                    removing = if (asking) null else name
                }
                .clearAndSetSemantics { contentDescription = description },
            Alignment.Center,
        ) {
            Swap(asking, at = Alignment.Center) {
                if (it) Text(
                    stringResource(R.string.remove),
                    Modifier.background(Engraved, plate).padding(horizontal = Space.s, vertical = Space.xs),
                    color = Body,
                )
                else Icon(painterResource(R.drawable.ic_close), null, Modifier.size(16.dp), tint = Faint)
            }
        }
    }
}

@Composable
fun AddLut(shelf: LutShelf) = Row(
    Modifier.heightIn(min = KEY_SIZE).clickable(!shelf.adding, role = Role.Button, onClick = shelf.pick).padding(horizontal = if (GLASS) INSET else Space.l),
    Arrangement.spacedBy(Space.s), Alignment.CenterVertically,
) {
    Icon(painterResource(R.drawable.ic_add), null, Modifier.size(20.dp), tint = Engraved)
    Text(stringResource(if (shelf.adding) R.string.adding_lut else R.string.add_lut), style = if (GLASS) Type.format else Type.value)
}

/** Two such keys stand over the outer lenses and values. */
val CORNER_KEY_WIDTH = 64.dp

/** From too dark to too bright, as false colour paints the picture. */
internal val FALSE_COLOURS = listOf(0xFF7B3FBF, 0xFF2F6BE0, 0xFF3FAE4A, 0xFFE58AAE, 0xFFF0D030, 0xFFE03A2E).map(::Color)

@Composable
fun FalseColourKey(on: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    val name = stringResource(R.string.false_colour)
    val value = stringResource(if (on) R.string.on else R.string.off)
    Box(
        modifier
            .clip(plate)
            .background(Band)
            .size(CORNER_KEY_WIDTH, KEY_SIZE)
            .toggleable(on, role = Role.Switch, onValueChange = onChange)
            .semantics {
                contentDescription = name
                stateDescription = value
            }
            .marked(on),
        Alignment.Center,
    ) {
        Canvas(Modifier.size(30.dp, 18.dp).alpha(if (on) 1f else 0.55f)) {
            val width = size.width / FALSE_COLOURS.size
            FALSE_COLOURS.forEachIndexed { i, colour -> drawRect(colour, Offset(i * width, 0f), Size(width, size.height)) }
        }
    }
}

/** There only while automatic exposure was told to be brighter or darker. A tap takes that back. */
@Composable
fun EvKey(ev: Float, modifier: Modifier = Modifier, onReset: () -> Unit) {
    val name = stringResource(R.string.ev_reset, formatStops(ev))
    Row(
        modifier
            .clip(plate)
            .background(Band)
            .heightIn(min = KEY_SIZE)
            .clickable(role = Role.Button, onClick = onReset)
            .clearAndSetSemantics { contentDescription = name }
            .padding(horizontal = Space.m),
        Arrangement.spacedBy(Space.s), Alignment.CenterVertically,
    ) {
        Text(formatStops(ev), color = Hand, style = Type.value)
        Icon(painterResource(R.drawable.ic_close), null, Modifier.size(12.dp), tint = Engraved)
    }
}

/** Opens the choice of looks and names the one in use. */
@Composable
fun ViewButton(look: String?, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val name = stringResource(R.string.view)
    val spoken = if (look == LOOK_NONE) stringResource(R.string.look_none) else look.orEmpty()
    Box(
        modifier
            .clip(plate)
            .background(Band)
            .heightIn(min = KEY_SIZE)
            .widthIn(CORNER_KEY_WIDTH, 200.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = name
                if (look != null) stateDescription = spoken
            }
            .marked(active)
            .padding(horizontal = Space.m),
        Alignment.Center,
    ) {
        Text(
            look?.takeIf { it != LOOK_NONE } ?: name,
            color = if (active) Engraved else Faint, style = Type.value, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
        )
    }
}
