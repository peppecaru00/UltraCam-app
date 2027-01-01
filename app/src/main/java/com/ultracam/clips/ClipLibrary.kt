package com.ultracam.clips

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.util.Log
import androidx.core.graphics.scale
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LOOK_REC709
import com.ultracam.camera.Layout
import com.ultracam.look.TABLE_POINTS
import com.ultracam.look.lookTable
import com.ultracam.raw.ClipFolder
import com.ultracam.raw.DNG_HEADER_BYTES
import com.ultracam.raw.DngFacts
import com.ultracam.ui.codecName
import com.ultracam.ui.kindName
import com.ultracam.ui.lutsOf
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "ClipLibrary"

/** What the app calls its clips. The gallery offers to delete folders, so none with another name may get into it. */
private val OUR_NAME = Regex("UC_\\d{8}_\\d{6}.*")

fun clipsOf(context: Context): Clips = ClipLibrary(context.applicationContext)

internal fun MediaFormat.number(key: String) = if (containsKey(key)) getInteger(key) else 0

/** The log curve of a movie whose pictures are [track], or null. */
internal fun curveOf(clip: Clip, track: MediaFormat?): Curve? = when {
    clip.isLogC3 -> Curve.LOGC3
    track?.number(MediaFormat.KEY_COLOR_STANDARD) != MediaFormat.COLOR_STANDARD_BT2020 -> null
    track.number(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_HLG -> null // from older versions of this app
    else -> Curve.OLOG2
}

/** When the clip was recorded, which its name says; an export goes next to the clip it is made from. */
internal fun takenMs(name: String): Long? =
    if (OUR_NAME.matches(name)) SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(name, ParsePosition(3))?.time else null

private class ClipLibrary(private val context: Context) : Clips {
    private val resolver = context.contentResolver
    private val luts = lutsOf(context)

    override fun list(): List<Clip> = try {
        (if (ClipFolder.approved(context)) inFolder() else ownMovies()).sortedWith(compareByDescending<Clip> { it.takenMs }.thenBy { it.name })
    } catch (e: Exception) {
        // For example when there is no folder yet, or no longer.
        Log.w(TAG, "The clips can't be listed", e)
        emptyList()
    }

    private fun inFolder(): List<Clip> = children(ClipFolder.tree, DocumentsContract.getTreeDocumentId(ClipFolder.tree)).mapNotNull {
        val kind = when {
            it.type == Document.MIME_TYPE_DIR -> if (OUR_NAME.matches(it.name)) ClipKind.CINEMADNG else return@mapNotNull null
            it.name.endsWith(".ucraw", ignoreCase = true) -> ClipKind.UCRAW
            it.type.startsWith("video/") && !it.name.startsWith('.') -> ClipKind.MOVIE
            else -> return@mapNotNull null
        }
        Clip(it.file, it.name, kind, takenMs(it.name) ?: it.changedMs, if (kind == ClipKind.CINEMADNG) null else it.bytes)
    }

    private class Child(val file: Uri, val name: String, val type: String, val changedMs: Long, val bytes: Long)

    private fun children(tree: Uri, folder: String): List<Child> = resolver.query(
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder),
        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE),
        null, null, null,
    )?.use { rows ->
        List(rows.count) {
            rows.moveToPosition(it)
            Child(DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(0)), rows.getString(1), rows.getString(2).orEmpty(), rows.getLong(3), rows.getLong(4))
        }
    }.orEmpty()

    private fun ownMovies(): List<Clip> = resolver.query(
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_MODIFIED, MediaStore.Video.Media.SIZE),
        "${MediaStore.Video.Media.RELATIVE_PATH} = ?", arrayOf("${ClipFolder.PATH}/"), null,
    )?.use { rows ->
        List(rows.count) {
            rows.moveToPosition(it)
            val name = rows.getString(1)
            Clip(
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rows.getLong(0)), name,
                ClipKind.MOVIE, takenMs(name) ?: (rows.getLong(2) * 1000), rows.getLong(3),
            )
        }
    }.orEmpty()

    override fun details(clip: Clip, widthPx: Int): ClipDetails? = try {
        when (clip.kind) {
            ClipKind.MOVIE -> ProresPictures.open(context, clip)?.use { prores(it, widthPx) } ?: movie(clip, widthPx)
            ClipKind.UCRAW -> RawSource(context, clip).use { source ->
                val pixels = source.newPixels()
                source.read(0, pixels)
                raw(source.first, pixels, "UCRAW", source.reader.frames, widthPx)
            }
            ClipKind.CINEMADNG -> frames(clip, widthPx)
        }
    } catch (e: Exception) {
        Log.w(TAG, "${clip.name} can't be read", e)
        null
    }

    private fun raw(first: DngFacts, pixels: ByteBuffer, format: String, frames: Int, widthPx: Int): ClipDetails {
        val picture = FrameDeveloper(first, ExportSettings(), Layout.RGBA, luts, 2).use {
            val (buffer, bitmap) = it.screenPicture()
            buffer.use { shared ->
                it.develop(pixels, first, shared)
                bitmap.copy(Bitmap.Config.ARGB_8888, false).fitted(widthPx)
            }
        }
        val sideways = first.rotation % 180 != 0
        return ClipDetails(
            if (sideways) first.height else first.width, if (sideways) first.width else first.height,
            first.fps, frames * 1000L / first.fps, "$format ${first.bits}-bit", picture,
        )
    }

    private fun frames(clip: Clip, widthPx: Int): ClipDetails? {
        val dng = children(clip.file, DocumentsContract.getDocumentId(clip.file)).filter { it.name.endsWith(".dng", ignoreCase = true) }
        val file = resolver.openInputStream((dng.minByOrNull { it.name } ?: return null).file)?.use { it.readBytes() } ?: return null
        val first = DngFacts(file.copyOf(DNG_HEADER_BYTES))
        return raw(first, unpacked(file, first), "CinemaDNG", dng.size, widthPx)
    }

    private fun prores(clip: ProresPictures, widthPx: Int): ClipDetails {
        val (buffer, bitmap) = clip.screenPicture()
        val picture = buffer.use {
            clip.draw(0, it)
            bitmap.copy(Bitmap.Config.ARGB_8888, false).fitted(widthPx)
        }
        val name = context.getString(codecName(clip.codec)) + " " + context.getString(kindName(clip.codec)!!)
        return ClipDetails(clip.width, clip.height, clip.fps, clip.durationMs, name + if (clip.codec == Codec.PRORES_RAW) "" else suffix(clip.curve), clip.curve?.let { picture.looked(it) } ?: picture, clip.curve != null && clip.codec != Codec.PRORES_RAW)
    }

    private fun suffix(curve: Curve?) = when (curve) { Curve.OLOG2 -> " O-Log2"; Curve.LOGC3 -> " LogC3"; else -> "" }

    private fun movie(clip: Clip, widthPx: Int): ClipDetails = MediaMetadataRetriever().use { movie ->
        movie.setDataSource(context, clip.file)
        fun number(key: Int) = movie.extractMetadata(key)?.toLongOrNull() ?: 0
        val sideways = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L
        val stored = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt() to number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
        val (width, height) = if (sideways) stored.second to stored.first else stored
        if (width <= 0 || height <= 0) throw IOException("No picture")
        val durationMs = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
        val track = videoTrack(clip.file)
        val codec = when (track?.getString(MediaFormat.KEY_MIME)) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
            "video/apv" -> "APV"
            else -> ""
        }
        val wide = track?.number(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT2020
        val curve = curveOf(clip, track)
        val picture = if (codec == "APV") {
            apvPicture(context, clip.file, wide, widthPx)?.run { if (curve == null) this else looked(curve) }?.fitted(widthPx)
        } else {
            val shown = movie.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, widthPx, widthPx * height / width)
            if (curve == null) shown else shown?.looked(curve)
        }
        // The sound may go on for longer than the pictures.
        val picturesUs = track?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION) ?: (durationMs * 1000)
        ClipDetails(
            width, height, (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) * 1e6f / picturesUs.coerceAtLeast(1)).roundToInt(), durationMs,
            codec + suffix(curve),
            picture, curve != null,
        )
    }

    private fun videoTrack(file: Uri): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, file, null)
            extractor.selectVideo()
        } finally {
            extractor.release()
        }
    }

    /** Log pictures are grey and flat. This is the look the player starts with. */
    private fun Bitmap.looked(curve: Curve): Bitmap {
        val table = lookTable(luts, LOOK_REC709, curve)!!
        val out = copy(Bitmap.Config.ARGB_8888, true)
        val line = IntArray(width)
        fun place(value: Int) = ((value and 0xff) * (TABLE_POINTS - 1) / 255f).roundToInt()
        for (y in 0 until height) {
            out.getPixels(line, 0, width, 0, y, width, 1)
            for (x in line.indices) {
                val at = (place(line[x] shr 16) + TABLE_POINTS * (place(line[x] shr 8) + TABLE_POINTS * place(line[x]))) * 4
                line[x] = (0..2).fold(0xff) { colour, i -> colour shl 8 or (table[at + i] * 255).roundToInt() }
            }
            out.setPixels(line, 0, width, 0, y, width, 1)
        }
        return out
    }

    override fun delete(clips: List<Clip>): List<Clip> = clips.filterNot { clip ->
        try {
            if (DocumentsContract.isDocumentUri(context, clip.file)) DocumentsContract.deleteDocument(resolver, clip.file)
            else resolver.delete(clip.file, null, null) > 0
        } catch (e: Exception) {
            Log.w(TAG, "${clip.name} can't be deleted", e)
            false
        }
    }
}

private fun Bitmap.fitted(widthPx: Int) = if (width <= widthPx) this else scale(widthPx, widthPx * height / width)

/** The pixels of a DNG [file] of ours as RAW16 rows without gaps. In the file each has [DngFacts.bits], highest first. */
internal fun unpacked(file: ByteArray, about: DngFacts): ByteBuffer {
    val pixels = about.width * about.height
    if (file.size < DNG_HEADER_BYTES + pixels.toLong() * about.bits / 8) throw IOException("The frame is cut off")
    val out = ByteBuffer.allocateDirect(pixels * 2).order(ByteOrder.nativeOrder())
    var from = DNG_HEADER_BYTES
    var held = 0
    var bits = 0
    val line = ShortArray(about.width)
    val mask = (1 shl about.bits) - 1
    val into = out.asShortBuffer()
    repeat(about.height) {
        for (x in line.indices) {
            while (bits < about.bits) {
                held = held shl 8 or (file[from++].toInt() and 0xff)
                bits += 8
            }
            bits -= about.bits
            line[x] = (held shr bits and mask).toShort()
        }
        into.put(line)
    }
    return out
}
