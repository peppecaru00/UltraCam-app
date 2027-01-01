package com.ultracam.clips

import android.content.Context
import android.hardware.HardwareBuffer
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaMuxer
import android.net.Uri
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.camera.AAC_DELAY_US
import com.ultracam.camera.audioFormat
import com.ultracam.camera.encoderFor
import com.ultracam.camera.isEnd
import com.ultracam.camera.isMedia
import com.ultracam.camera.layout
import com.ultracam.camera.newAudioEncoder
import com.ultracam.camera.newMovie
import com.ultracam.camera.publish
import com.ultracam.camera.send
import com.ultracam.camera.videoFormat
import com.ultracam.camera.pictureWriter
import com.ultracam.look.Luts
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val DEQUEUE_US = 10_000L

/**
 * What the file is called: the clip's name without its curve, and the colours. "_LogC3" is also how the player knows.
 */
internal fun exportName(clip: String, settings: ExportSettings): String {
    val curve = when {
        settings.look == LOOK_REC709 -> "_Rec709"
        settings.look != LOOK_NONE -> "_" + settings.look.replace(Regex("[^\\p{L}\\p{N}._-]+"), "-")
        settings.curve == Curve.OLOG2 -> "_OLog2"
        else -> "_LogC3"
    }
    return clip.substringBeforeLast('.').removeSuffix("_LogC3") + curve
}

/** How a movie's colours are to be labelled; null is Rec.709. */
internal val ExportSettings.label get() = curve.takeIf { look == LOOK_NONE }

/** What a movie is made from: the part of a clip that is kept, with its look. */
internal interface Footage : AutoCloseable {
    val fps: Int
    /** Of the pictures before they are turned clockwise by [rotation] degrees. */
    val size: FrameSize
    val rotation: Int
    /** About how many pictures there are. */
    val count: Int

    /** Hands every picture to [take], with its time and what puts it into a buffer. [step] is called before each with how many are done, and may wait or throw. */
    fun pictures(step: (done: Int) -> Unit, take: (timeNs: Long, store: (HardwareBuffer) -> Unit) -> Unit)

    /** Null when the clip is silent. */
    fun sound(muxer: MediaMuxer): Sound?
}

/** A movie's sound, written along with the picture on one thread. */
internal interface Sound : AutoCloseable {
    fun addTrack()
    fun writeUntil(timeUs: Long)
}

/** The [frames] of a RAW clip. */
internal class RawFootage(private val source: RawSource, settings: ExportSettings, private val frames: IntRange, luts: Luts) : Footage {
    private val developer = FrameDeveloper(source.first, settings, settings.codec.layout, luts, if (settings.half) 2 else 1)
    override val fps = source.first.fps
    override val size = FrameSize(developer.width, developer.height)
    override val rotation = source.first.rotation
    override val count = frames.last - frames.first + 1

    override fun pictures(step: (done: Int) -> Unit, take: (timeNs: Long, store: (HardwareBuffer) -> Unit) -> Unit) = ReadAhead(source, frames.last).use { reader ->
        for (frame in frames) {
            step(frame - frames.first)
            val raw = reader.get(frame)
            take((frame - frames.first) * 1_000_000_000L / fps) { developer.develop(raw.pixels, raw.about, it) }
            reader.done(raw)
        }
    }

    override fun sound(muxer: MediaMuxer): Sound? {
        if (source.samples == null) return null
        val first = frames.first * SAMPLE_RATE.toLong() / fps
        return EncodedSound(muxer, (frames.last + 1) * SAMPLE_RATE.toLong() / fps - first) { at, into -> source.readSound(first + at, into) }
    }

    override fun close() = developer.close()
}

/** Makes a movie from [footage]. [step] is called before every frame with how many are done, and may wait or throw. */
internal class MovieExport(
    private val context: Context, private val footage: Footage, private val clip: Clip, private val settings: ExportSettings, private val step: (done: Int) -> Unit,
) {
    private val fps = footage.fps

    @Volatile private var failure: Throwable? = null

    /** Returns where the user finds it. */
    fun run(): String {
        val file = newMovie(context, exportName(clip.name, settings), settings.codec, clip.takenMs)
        try {
            write(file)
            return publish(context, file)
        } catch (e: Throwable) {
            context.contentResolver.delete(file, null, null)
            throw e
        }
    }

    private fun write(file: Uri) {
        val size = footage.size
        val encoder = encoderFor(context, settings.codec) ?: throw IOException("This phone has no hardware encoder for this format.")
        val video = MediaCodec.createByCodecName(encoder.name)
        try {
            val input = try {
                video.configure(videoFormat(encoder, settings.codec, size, fps, settings.label), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                video.createInputSurface().also { video.start() }
            } catch (e: IllegalStateException) { // which includes MediaCodec's own
                throw IOException("The phone's encoder doesn't take pictures of this size.", e)
            }
            try {
                pictureWriter(input, size, settings.codec.layout, settings.label, 3).use { writer ->
                    (context.contentResolver.openFileDescriptor(file, "rw") ?: throw IOException("The movie can't be written.")).use { out ->
                        val muxer = MediaMuxer(out.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        try {
                            muxer.setOrientationHint(footage.rotation)
                            val sound = footage.sound(muxer)
                            val drain = thread(name = "export file") {
                                try {
                                    sound.use { drain(video, muxer, it) }
                                } catch (e: Throwable) {
                                    failure = e
                                    runCatching { video.stop() } // ends the wait for a free picture below
                                }
                            }
                            try {
                                develop(writer)
                                video.signalEndOfInputStream()
                                drain.join()
                            } catch (e: Throwable) {
                                if (drain.isAlive) {
                                    failure = failure ?: e
                                    drain.join()
                                }
                                // When the encoder is gone, the reason is more useful than what came of it here.
                                throw if (e is IllegalStateException) failure ?: e else e
                            }
                            failure?.let { e -> throw e }
                            muxer.stop()
                        } finally {
                            runCatching { muxer.release() } // which complains about a movie that isn't complete
                        }
                    }
                }
            } finally {
                input.release()
            }
        } catch (e: IllegalStateException) {
            throw IOException("The phone's encoder stopped working.", e)
        } finally {
            video.release()
        }
    }

    private fun develop(writer: ImageWriter) = footage.pictures(step) { timeNs, store ->
        val picture = writer.dequeueInputImage()
        try {
            picture.hardwareBuffer!!.use(store)
        } catch (e: Exception) {
            picture.close()
            throw e
        }
        picture.timestamp = timeNs
        writer.send(picture)
    }

    private fun drain(video: MediaCodec, muxer: MediaMuxer, sound: Sound?) {
        val info = MediaCodec.BufferInfo()
        var track = -1
        while (failure == null) {
            val index = video.dequeueOutputBuffer(info, DEQUEUE_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && track < 0) {
                track = muxer.addTrack(video.outputFormat)
                sound?.addTrack()
                muxer.start()
            }
            if (index < 0) continue
            if (info.isMedia) {
                muxer.writeSampleData(track, video.getOutputBuffer(index)!!, info)
                sound?.writeUntil(info.presentationTimeUs)
            }
            video.releaseOutputBuffer(index, false)
            if (info.isEnd) break
        }
        if (failure == null) sound?.writeUntil(Long.MAX_VALUE)
    }
}

/** As AAC: at most [samples] of 16-bit stereo at 48 kHz, of which [read] fills a buffer from one on and returns the number of bytes. */
internal class EncodedSound(private val muxer: MediaMuxer, private val samples: Long, private val read: (first: Long, into: ByteBuffer) -> Int) : Sound {
    private val encoder = newAudioEncoder()
    private val info = MediaCodec.BufferInfo()
    private var at = 0L
    private var ended = false
    private var writtenUs = -1L
    private var track = -1

    override fun addTrack() {
        track = muxer.addTrack(audioFormat())
    }

    override fun writeUntil(timeUs: Long) {
        while (writtenUs < timeUs) {
            val input = if (ended) -1 else encoder.dequeueInputBuffer(DEQUEUE_US)
            if (input >= 0) {
                val block = encoder.getInputBuffer(input)!!
                block.limit(block.capacity().toLong().coerceAtMost((samples - at) * SAMPLE_BYTES).toInt() / SAMPLE_BYTES * SAMPLE_BYTES)
                val bytes = read(at, block)
                ended = bytes == 0
                encoder.queueInputBuffer(input, 0, bytes, at * 1_000_000 / SAMPLE_RATE, if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                at += bytes / SAMPLE_BYTES
            }
            val output = encoder.dequeueOutputBuffer(info, if (ended) DEQUEUE_US else 0)
            if (output < 0) continue
            info.presentationTimeUs -= AAC_DELAY_US
            if (info.isMedia && info.presentationTimeUs >= 0) {
                muxer.writeSampleData(track, encoder.getOutputBuffer(output)!!, info)
                writtenUs = info.presentationTimeUs
            }
            encoder.releaseOutputBuffer(output, false)
            if (info.isEnd) writtenUs = Long.MAX_VALUE
        }
    }

    override fun close() = encoder.release()
}
