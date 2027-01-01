package com.ultracam.look

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Half
import com.ultracam.Curve
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where a picture comes from, which decides what its colours have been through before a shader sees them. */
enum class Source { VIEWFINDER, /** A TextureView that Android's decoder fills. */ CLIP, /** A bitmap with a clip's own values. */ BITMAP }

/** The largest LUTs have 270,000 lines. */
private const val LARGEST_FILE = 32 shl 20

/** The files in the app's folder aren't .cube text but what the shader needs, see [Cube.prepared]. */
private const val PREPARED = ".lut"

/** The log curves that clips are recorded in, and that a LUT can be made for. */
val LOGS = setOf(Curve.LOGC3, Curve.OLOG2)

/**
 * The LUTs the user loaded, kept in the app's own folder. [add], [tell] and [remove] read and write files, so not on the main
 * thread. [curves] is filled from the start.
 */
class Luts(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val folder = File(context.filesDir, "luts")
    private val _curves = MutableStateFlow(stored())
    /** The names as shown to the user, sorted, with the curve that each LUT is made for, see [curveNamed]. Null until [tell] is told. */
    val curves: StateFlow<Map<String, Curve?>> = _curves
    private var loaded: Pair<String, Lut>? = null

    private fun stored() = lutsIn(folder.list().orEmpty())

    private fun fileOf(name: String) = folder.listFiles().orEmpty().find { it.name == name + PREPARED || it.name.startsWith("$name;") }

    /** Whether clips in one of these [curves] can take [look]. One LUT is never put on the other curve. */
    fun fits(look: String, curves: Set<Curve>) = look == LOOK_NONE || look == LOOK_REC709 || _curves.value[look] in curves

    /** Whether only the user knows what curve this LUT is made for. */
    fun asks(name: String) = _curves.value.let { name in it && it[name] == null }

    /** Copies a .cube file and returns its name. Throws an IOException with a sentence for the user when it can't be used. */
    fun add(file: Uri): String {
        val (fileName, text) = try {
            resolver.nameOf(file) to resolver.openInputStream(file)!!.use { it.readNBytes(LARGEST_FILE + 1) }
        } catch (e: Exception) {
            throw IOException("This file can't be read.", e)
        }
        if (text.size > LARGEST_FILE) throw IOException("This file is too big to be a LUT.")
        val prepared = parseCube(text).prepared()
        val curve = curveNamed(listOf(fileName) + notes(text))
        if (curve == Curve.REC709) throw IOException("This LUT is made for the log of another camera.")
        return synchronized(this) {
            val name = lutName(fileName, _curves.value.keys)
            // Under its final name only when complete.
            val part = File(folder, "part")
            try {
                folder.mkdirs()
                part.writeBytes(prepared.array())
                if (!part.renameTo(File(folder, lutFile(name, curve)))) throw IOException()
            } catch (e: IOException) {
                part.delete()
                throw IOException("The LUT couldn't be saved. Is there space left on the phone?", e)
            }
            _curves.value = stored()
            name
        }
    }

    /** What the file didn't say. */
    @Synchronized
    fun tell(name: String, curve: Curve) {
        fileOf(name)?.renameTo(File(folder, lutFile(name, curve)))
        _curves.value = stored()
    }

    @Synchronized
    fun remove(name: String) {
        if (name !in _curves.value) return
        fileOf(name)?.delete()
        _curves.value = stored()
        if (loaded?.first == name) loaded = null
    }

    /** Null when there is no such LUT or it isn't made for [curve]. Only reads numbers that are ready for use, which is quick enough for the main thread. */
    @Synchronized
    internal fun load(name: String, curve: Curve): Lut? {
        if (_curves.value[name] != curve) return null
        loaded?.let { if (it.first == name) return it.second }
        return try {
            Lut(ByteBuffer.wrap(fileOf(name)!!.readBytes()).order(ByteOrder.nativeOrder()))
        } catch (_: Exception) { // Also a file that lost its contents when the battery died.
            null
        }?.also { loaded = name to it }
    }
}

private fun ContentResolver.nameOf(file: Uri) = query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: file.lastPathSegment.orEmpty()

/** A name has no ';', so the curve can stand behind one. */
internal fun lutFile(name: String, curve: Curve?) = name + (if (curve == null) "" else ";$curve") + PREPARED

/** See [Luts.curves]. Files from before the curve was kept have only their name to tell it. */
internal fun lutsIn(files: Array<out String>): Map<String, Curve?> = files.filter { it.endsWith(PREPARED) }.map { it.removeSuffix(PREPARED) }
    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.substringBefore(';') })
    .associate { file ->
        val name = file.substringBefore(';')
        name to (Curve.entries.find { it.name == file.substringAfter(';', "") } ?: curveNamed(listOf(name)))
    }

/** Settings keep names in lists with ';' and ',', and the names of the looks that aren't files are taken. */
internal fun lutName(file: String, taken: Collection<String>): String {
    val plain = file.replace(Regex("\\.cube$", RegexOption.IGNORE_CASE), "").replace(Regex("[\\s;,/\\p{Cntrl}\\u2028\\u2029]+"), " ")
        .take(60).trimEnd { it.isWhitespace() || it.isHighSurrogate() }.trimStart().ifEmpty { "LUT" }
    val used = taken + LOOK_NONE + LOOK_REC709
    return generateSequence(1) { it + 1 }.map { if (it == 1) plain else "$plain $it" }
        .first { name -> used.none { it.equals(name, ignoreCase = true) } }
}

/** Points on each line of a LUT's bitmap. */
internal const val LUT_WIDTH = 512
private const val HEADER = 2 * (4 + 6 * 4)
private const val LINE = LUT_WIDTH * 8

/** The largest number a Half can hold. */
private const val LARGEST = 65504f

/** The scales and then the bitmap of [Lut.entries], so that opening a LUT needs no calculation. */
@SuppressLint("HalfFloat") // Lint takes the Shorts that Half makes for plain numbers.
private fun Cube.prepared(): ByteBuffer {
    val lines = (entries.size / 3 + LUT_WIDTH - 1) / LUT_WIDTH
    val file = ByteBuffer.allocate(HEADER + lines * LINE).order(ByteOrder.nativeOrder())
    for (scale in listOf(shaper, grid)) {
        file.putInt(scale.size)
        (scale.from + scale.to).forEach(file::putFloat)
    }
    val opaque = Half.toHalf(1f)
    entries.forEachIndexed { i, value ->
        // What a Half can't hold would turn into infinity, and that into black or white specks.
        file.putShort(Half.toHalf(value.coerceIn(-LARGEST, LARGEST)))
        if (i % 3 == 2) file.putShort(opaque)
    }
    return file
}

/** A LUT as [prepared] left it. */
internal class Lut(file: ByteBuffer) {
    val shaper = scale(file)
    val grid = scale(file)
    /** All points in the file's order, as many as fit on each line. */
    val entries: Bitmap = Bitmap.createBitmap(LUT_WIDTH, file.remaining() / LINE, Bitmap.Config.RGBA_F16).apply { copyPixelsFromBuffer(file) }

    private fun scale(file: ByteBuffer) = Scale(file.getInt(), FloatArray(3) { file.getFloat() }, FloatArray(3) { file.getFloat() })
}
