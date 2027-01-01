package com.ultracam.look

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Half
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

/**
 * The LUTs the user loaded, kept in the app's own folder. [add] and [remove] read and write files, so not on the main
 * thread. [names] is filled from the start.
 */
class Luts(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val folder = File(context.filesDir, "luts")
    private val _names = MutableStateFlow(stored())
    /** As shown to the user, sorted. */
    val names: StateFlow<List<String>> = _names
    private var loaded: Pair<String, Lut>? = null

    private fun stored() = folder.list().orEmpty().filter { it.endsWith(PREPARED) }.map { it.removeSuffix(PREPARED) }
        .sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** Copies a .cube file and returns its name. Throws an IOException with a sentence for the user when it can't be used. */
    fun add(file: Uri): String {
        val (fileName, text) = try {
            resolver.nameOf(file) to resolver.openInputStream(file)!!.use { it.readNBytes(LARGEST_FILE + 1) }
        } catch (e: Exception) {
            throw IOException("This file can't be read.", e)
        }
        if (text.size > LARGEST_FILE) throw IOException("This file is too big to be a LUT.")
        val prepared = parseCube(text).prepared()
        return synchronized(this) {
            val name = lutName(fileName, _names.value)
            // Under its final name only when complete.
            val part = File(folder, "part")
            try {
                folder.mkdirs()
                part.writeBytes(prepared.array())
                if (!part.renameTo(File(folder, name + PREPARED))) throw IOException()
            } catch (e: IOException) {
                part.delete()
                throw IOException("The LUT couldn't be saved. Is there space left on the phone?", e)
            }
            _names.value = stored()
            name
        }
    }

    @Synchronized
    fun remove(name: String) {
        if (name !in _names.value) return
        File(folder, name + PREPARED).delete()
        _names.value = stored()
        if (loaded?.first == name) loaded = null
    }

    /** Null when there is no such LUT. Only reads numbers that are ready for use, which is quick enough for the main thread. */
    @Synchronized
    internal fun load(name: String): Lut? {
        loaded?.let { if (it.first == name) return it.second }
        if (name !in _names.value) return null
        return try {
            Lut(ByteBuffer.wrap(File(folder, name + PREPARED).readBytes()).order(ByteOrder.nativeOrder()))
        } catch (_: Exception) { // Also a file that lost its contents when the battery died.
            null
        }?.also { loaded = name to it }
    }
}

private fun ContentResolver.nameOf(file: Uri) = query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: file.lastPathSegment.orEmpty()

/** Settings keep names in lists with ';' and ',', and the names of the looks that aren't files are taken. */
internal fun lutName(file: String, taken: List<String>): String {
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
