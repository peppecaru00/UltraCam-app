package com.ultracam.raw

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import com.ultracam.FrameSize
import com.ultracam.RawCompression
import com.ultracam.camera.HiddenApv
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Reads a .ucraw clip and closes [file] with it. Any thread may read any frame, also several at once. Everything throws
 * IOException when the clip is damaged there.
 */
internal class UcrawReader(private val context: Context, private val file: ParcelFileDescriptor) : AutoCloseable {
    val width: Int
    val height: Int
    val bits: Int
    val frames: Int
    val compression: RawCompression

    /** False when the recording was cut off. All frames up to there are good, but the sound is missing. */
    val complete: Boolean

    /** Which bytes of the file are a WAV file, or null. */
    val sound: LongRange?

    /** Which are a [motionLog], or null. */
    val motion: LongRange?

    private val places: LongArray
    private val times: LongArray
    private val about = IntArray(5)

    init {
        try {
            val contents = Ucraw.open(file.fd)
            complete = contents[0] != 0L
            sound = (contents[1] until contents[1] + contents[2]).takeIf { contents[1] != 0L }
            motion = (contents[3] until contents[3] + contents[4]).takeIf { contents[3] != 0L }
            frames = (contents.size - 5) / 2
            places = LongArray(frames) { contents[5 + it * 2] }
            times = LongArray(frames) { contents[6 + it * 2] }
            // The first frame that isn't damaged speaks for all.
            if (places.none { Ucraw.header(file.fd, it, about) != null }) throw IOException("The clip is damaged")
            width = about[0]
            height = about[1]
            bits = about[2]
            compression = RawCompression.entries.getOrNull(about[3]) ?: throw IOException("The clip was made by a newer version of UltraCam")
        } catch (e: IOException) {
            file.close()
            throw e
        }
    }

    private val unpacker = lazy {
        try {
            val decoder = HiddenApv.decoder(context) ?: MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(MediaFormat.createVideoFormat(APV, width, height))
            ApvUnpacker(checkNotNull(decoder), FrameSize(width, height), frames) { frame, into -> Ucraw.coded(file.fd, places, frame, about, into) }
        } catch (e: RuntimeException) {
            throw IOException("This phone can't read compressed UCRAW clips", e)
        }
    }

    /** The whole DNG header of a frame as it was recorded, [DNG_HEADER_BYTES] long. */
    fun header(frame: Int): ByteArray = Ucraw.header(file.fd, places[frame], IntArray(5)) ?: throw damaged(frame)

    /** When the sensor started the frame, on its own clock. */
    fun timeNs(frame: Int) = times[frame]

    /** Puts RAW16 rows, [stride] bytes apart, into a direct buffer from its start on. */
    fun read(frame: Int, into: ByteBuffer, stride: Int) {
        if (compression.exact) return finish(frame, Ucraw.read(file.fd, places, frame, into, stride, width, height))
        unpacker.value.use(frame) { picture ->
            val (luma, colours) = picture.planes
            check(Ucraw.gather(luma.buffer, luma.rowStride, colours.buffer, colours.rowStride, about, into, stride))
        }
    }

    /** Saves a frame as a DNG file; without loss it is the one that CinemaDNG recording would have made. Never replaces a file. */
    fun writeDng(frame: Int, file: File) {
        if (compression.exact) return finish(frame, Ucraw.writeDng(this.file.fd, places, frame, file.path))
        val pixels = ByteBuffer.allocateDirect(width * height * 2)
        read(frame, pixels, width * 2)
        check(Ucraw.saveDng(file.path, header(frame), pixels, about))
    }

    private fun finish(frame: Int, result: Int) = if (result < 0) throw damaged(frame) else check(result)

    private fun damaged(frame: Int) = IOException("Frame ${frame + 1} is damaged")

    /** Only when no thread reads any more. */
    override fun close() {
        if (unpacker.isInitialized()) unpacker.value.close()
        file.close()
    }
}
