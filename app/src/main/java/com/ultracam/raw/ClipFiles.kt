package com.ultracam.raw

import android.content.Context
import android.media.Image
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.ultracam.Codec
import com.ultracam.FrameSize
import com.ultracam.RawCompression
import com.ultracam.camera.Prores
import com.ultracam.camera.ProresMovie
import com.ultracam.camera.SENSOR_WHITE
import com.ultracam.camera.fromForward
import com.ultracam.camera.kelvinOf
import com.ultracam.camera.toBt2020
import com.ultracam.camera.toXyz
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** What a clip is saved as. */
internal interface ClipFiles {
    /** Where the user finds it. */
    val place: String

    /**
     * Saves [image] as one frame for each of [frames], numbered from [first]; the last one is the frame it was taken for.
     * Several pictures are saved at the same time. [myTurn] waits until those before are done, and throws if one failed.
     * Returns how many bytes were written.
     */
    fun save(first: Int, frames: List<FrameInfo>, image: Image, myTurn: () -> Unit): Long

    /** Adds the [sound] and a [motionLog] when all frames are saved. After an error some of the [numbered] ones may be [missing]. */
    fun finish(sound: File?, motion: String?, numbered: Int, missing: Boolean)

    fun delete()
}

/** CinemaDNG: a folder with a DNG file for every frame, a WAV file and how the phone moved. */
internal class DngFolder(private val context: Context, private val name: String, private val info: ClipInfo) : ClipFiles {
    override val place = "${ClipFolder.PATH}/$name"
    private val dir = File(Environment.getExternalStorageDirectory(), place)

    init {
        if (!dir.mkdirs()) throw IOException("Can't create the folder $place")
        try {
            ClipFolder.create(context, ".nomedia", clip = name)
        } catch (e: Exception) {
            Log.w(TAG, "The frames will show up in the gallery", e)
        }
    }

    private fun file(number: Int) = File(dir, "%s_%06d.dng".format(Locale.ROOT, name, number))

    override fun save(first: Int, frames: List<FrameInfo>, image: Image, myTurn: () -> Unit): Long {
        val headers = frames.map { dngHeader(info, it) }
        val plane = image.planes[0]
        headers.forEachIndexed { i, header ->
            check(
                DngWriter.write(
                    file(first + i).path, header, plane.buffer, plane.rowStride,
                    info.width, cropTop(info.sensorRows, info.height), info.height, info.bits,
                ),
            )
        }
        return headers.size * (DNG_HEADER_BYTES + info.width * info.bits.toLong() / 8 * info.height)
    }

    override fun finish(sound: File?, motion: String?, numbered: Int, missing: Boolean) {
        if (missing) closeNumberingGaps(numbered, ::file)
        if (motion != null) writeMotion(context, name, motion)
        if (sound == null) return
        val copy = ClipFolder.create(context, sound.name, clip = name)
        context.contentResolver.openOutputStream(copy)!!.use { out -> sound.inputStream().use { it.copyTo(out, 1 shl 20) } }
    }

    override fun delete() {
        ClipFolder.delete(context, name)
    }
}

/** UCRAW: everything in one file, compressed without loss or by a [packer]. Its format is described in ucraw.h. */
internal class UcrawFile(
    private val context: Context, name: String, private val info: ClipInfo, private val compression: RawCompression, private val packer: ApvPacker?,
) : ClipFiles {
    override val place = "${ClipFolder.PATH}/$name.ucraw"
    private val document = ClipFolder.create(context, "$name.ucraw")
    private val file = context.contentResolver.openFileDescriptor(document, "rw") ?: throw IOException("Can't write to $place")
    private val chunks = mutableListOf<Long>() // where they start; only touched by the thread whose turn it is, or the packer's
    private val failure = AtomicReference<IOException>() // on the packer's thread
    private var counted = 0L // bytes of the file that save() has reported

    init {
        added(Ucraw.begin(file.fd))
    }

    override fun save(first: Int, frames: List<FrameInfo>, image: Image, myTurn: () -> Unit): Long {
        val headers = frames.map { dngHeader(info, it) }
        val top = cropTop(info.sensorRows, info.height)
        val times = headers.indices.map { image.timestamp - (headers.lastIndex - it) * 1_000_000_000L / info.fps }
        if (packer != null) {
            myTurn()
            failure.get()?.let { throw it }
            packer.add(image, top) { picture -> saveCoded(first, headers, times, picture) }
            val before = counted
            counted = file.statSize // what was written meanwhile belongs to earlier frames
            return counted - before
        }
        val plane = image.planes[0]
        var start = 0L
        headers.forEachIndexed { i, header ->
            // Frames that stand in for lost ones have no picture of their own.
            check(
                Ucraw.pack(first + i, times[i], header, plane.buffer.takeIf { i == 0 }, plane.rowStride, info.width, top, info.height, info.bits, compression.ordinal, info.pattern),
            )
            if (i == 0) myTurn()
            chunks += added(Ucraw.append(file.fd))
            if (i == 0) start = chunks.last()
        }
        return file.statSize - start
    }

    /** On the packer's thread. Without a [picture] the frames repeat the one before. */
    private fun saveCoded(first: Int, headers: List<ByteArray>, times: List<Long>, picture: ByteBuffer?) = try {
        if (picture == null) Log.w(TAG, "The encoder lost frame $first")
        headers.forEachIndexed { i, header ->
            val coded = picture.takeIf { i == 0 }
            check(
                Ucraw.packCoded(
                    first + i, times[i], header, coded, coded?.position() ?: 0, coded?.remaining() ?: 0,
                    info.width, info.height, info.bits, compression.ordinal, info.firstGreen,
                ),
            )
            chunks += added(Ucraw.append(file.fd))
        }
    } catch (e: IOException) {
        failure.compareAndSet(null, e)
        Unit
    }

    override fun finish(sound: File?, motion: String?, numbered: Int, missing: Boolean) = file.use {
        try {
            packer?.finish()
            failure.get()?.let { throw it }
            if (motion != null) chunks += added(Ucraw.appendMotion(file.fd, motion.toByteArray()))
            if (sound != null) ParcelFileDescriptor.open(sound, ParcelFileDescriptor.MODE_READ_ONLY).use { chunks += added(Ucraw.appendSound(file.fd, it.fd)) }
        } finally {
            if (Ucraw.appendIndex(file.fd, chunks.toLongArray()) < 0) Log.w(TAG, "$place has no index")
        }
    }

    override fun delete() {
        runCatching { packer?.finish() }
        file.close()
        DocumentsContract.deleteDocument(context.contentResolver, document)
    }

    private fun added(result: Long): Long {
        check((-result).coerceAtLeast(0).toInt())
        return result
    }
}

/** ProRes RAW: a movie that others can open. The graphics chip does the first half of the work, and evens out how the lens darkens, which the format can't describe. */
internal class ProresFile(context: Context, name: String, private val info: ClipInfo, rotation: Int) : ClipFiles {
    private val movie = ProresMovie(context, name, Codec.PRORES_RAW, FrameSize(info.width, info.height), info.fps, rotation, null)
    private val transformer = try {
        Prores.newTransformer(info.width, info.height)
    } catch (e: IllegalStateException) {
        movie.delete()
        throw IOException("This phone can't make ProRes RAW right now. Pick another format.", e)
    }
    override var place = movie.place
        private set
    private var counted = 0L // bytes of the file that save() has reported; only touched by the thread whose turn it is

    override fun save(first: Int, frames: List<FrameInfo>, image: Image, myTurn: () -> Unit): Long {
        myTurn()
        val frame = frames.last()
        val red = info.cfa.indexOf(0)
        val shading = frame.shading ?: Shading(2, 2, FloatArray(16) { 1f })
        val black = frame.black.average().toFloat()
        val neutral = DoubleArray(3) { (frame.neutral?.get(2 * it) ?: 1_000_000) / 1e6 }
        val matrix = toXyz(frame.forward?.let(::fromForward) ?: toBt2020(info.calibrations, neutral))
        // Black is at 256 of 65535.
        val values = floatArrayOf(
            black, (65535 - 256) / (frame.white - black), (neutral[1] / neutral[0]).toFloat(), (neutral[1] / neutral[2]).toFloat(), *matrix,
            // Resolve shows light up to 10.8 times white, which is more than this reaches at any but the highest ISOs.
            SENSOR_WHITE.toFloat() * frame.lift, kelvinOf(info.calibrations, neutral).toFloat(), frame.noise?.first?.toFloat() ?: 1e-4f, frame.noise?.second?.toFloat() ?: 1e-6f,
        )
        val problem = image.hardwareBuffer!!.use {
            Prores.addRaw(
                transformer, movie.clip, it, image.planes[0].rowStride / 2, info.sensorRows, red % 2, cropTop(info.sensorRows, info.height) + red / 2,
                values, shading.gains, shading.columns, shading.rows, frames.size,
            )
        }
        if (problem != null) throw IOException("Saving a frame failed: $problem")
        val before = counted
        counted = movie.bytes // what was written meanwhile belongs to earlier frames
        if (counted < 0) throw IOException("The storage is full")
        return counted - before
    }

    override fun finish(sound: File?, motion: String?, numbered: Int, missing: Boolean) {
        Prores.deleteTransformer(transformer)
        place = movie.finish(sound)
    }

    override fun delete() {
        Prores.deleteTransformer(transformer)
        movie.delete()
    }
}

internal fun check(error: Int) {
    if (error == 0) return
    val full = error == OsConstants.ENOSPC || error == OsConstants.EDQUOT
    throw IOException(if (full) "The storage is full" else "Saving a frame failed: ${Os.strerror(error)}")
}

private object DngWriter {
    init {
        System.loadLibrary("ultracam")
    }

    /** Writes [height] rows of [pixels], RAW10 or for more [bits] RAW16, starting at row [top] behind [header]. Returns 0 or an errno value. */
    external fun write(
        path: String, header: ByteArray, pixels: ByteBuffer, rowStride: Int, width: Int, top: Int, height: Int, bits: Int,
    ): Int
}

/** [file] is a file descriptor. What adds something to it returns where that starts, or a negative errno value. */
internal object Ucraw {
    init {
        System.loadLibrary("ultracam")
    }

    external fun begin(file: Int): Long

    /** Compresses a frame into memory of the calling thread, for [append]. Without [pixels] it has the same picture as the one before. Returns 0 or an errno value. */
    external fun pack(
        number: Int, timeNs: Long, header: ByteArray, pixels: ByteBuffer?, rowStride: Int, width: Int, top: Int, height: Int, bits: Int, compression: Int, pattern: Int,
    ): Int

    /** The same with a [picture] from [ApvPacker]. */
    external fun packCoded(
        number: Int, timeNs: Long, header: ByteArray, picture: ByteBuffer?, position: Int, bytes: Int, width: Int, height: Int, bits: Int, compression: Int, firstGreen: Int,
    ): Int

    external fun append(file: Int): Long
    external fun appendSound(file: Int, wav: Int): Long
    external fun appendMotion(file: Int, log: ByteArray): Long
    external fun appendIndex(file: Int, chunks: LongArray): Long

    // For UcrawReader. What these return is explained in ucraw.cpp.
    external fun open(file: Int): LongArray
    external fun header(file: Int, place: Long, about: IntArray): ByteArray?
    external fun read(file: Int, places: LongArray, frame: Int, pixels: ByteBuffer, stride: Int, width: Int, height: Int): Int
    external fun writeDng(file: Int, places: LongArray, frame: Int, path: String): Int
    external fun coded(file: Int, places: LongArray, frame: Int, about: IntArray, into: ByteBuffer): Int
    external fun gather(luma: ByteBuffer, lumaStride: Int, colours: ByteBuffer, colourStride: Int, about: IntArray, into: ByteBuffer, stride: Int): Int
    external fun saveDng(path: String, header: ByteArray, pixels: ByteBuffer, about: IntArray): Int
}

/** After a write error the other writers may have finished later frames: moves them down so the sequence has no hole. */
internal fun closeNumberingGaps(numbered: Int, file: (Int) -> File) {
    var next = 0
    for (number in 0 until numbered) {
        if (file(number).exists() && (number == next || file(number).renameTo(file(next)))) next++
    }
}
