package com.ultracam.clips

import android.content.Context
import android.hardware.HardwareBuffer
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.camera.HiddenApv
import com.ultracam.camera.NativeDeveloper
import com.ultracam.camera.isEnd
import com.ultracam.camera.isMedia
import com.ultracam.camera.layout
import com.ultracam.look.Luts
import java.io.IOException
import java.nio.ByteBuffer

private const val WAIT_US = 10_000L
private const val PATIENCE_MS = 5_000L
private const val SOUND_BYTES = 1 shl 16

/** Which times of a clip are kept. A picture belongs to the cut that is nearest, and there is always one. */
internal class Cut(trimMs: LongRange?, durationUs: Long, private val fps: Int) {
    val fromUs = (trimMs?.first ?: 0) * 1000
    val toUs = trimMs?.let { it.last * 1000 } ?: Long.MAX_VALUE
    val count = ((minOf(toUs, durationUs) - fromUs) * fps / 1_000_000).toInt().coerceAtLeast(1)

    fun isBefore(timeUs: Long) = timeUs + 500_000 / fps < fromUs
    /** [done] is how many pictures were kept so far. */
    fun isBehind(timeUs: Long, done: Int) = done > 0 && timeUs + 500_000 / fps >= toUs
}

/** The pictures of a movie as its values: 10 bits at the top of 16, see Developer::take. */
private class Values(val timeUs: Long, val pixels: ByteBuffer, val stride: Int, val colours: Int, val halved: Boolean)

private interface LogClip : AutoCloseable {
    val size: FrameSize
    val rotation: Int
    val fps: Int
    val durationUs: Long
    /** Null when it isn't log. */
    val curve: Curve?

    /** Calls [take] with one picture after the other from about [fromUs] on, until it returns false. */
    fun each(fromUs: Long, take: (Values) -> Boolean)
    fun sound(muxer: MediaMuxer, cut: Cut): Sound?
}

/** A recorded movie in a log curve, to which the look of [settings] is given. */
internal class LogFootage(context: Context, clip: Clip, settings: ExportSettings, luts: Luts) : Footage {
    private val movie: LogClip = ProresPictures.open(context, clip)?.let(::ProresClip) ?: CodedClip(context, clip)
    private val scale = if (settings.half) 2 else 1
    private val cut = Cut(settings.trimMs, movie.durationUs, movie.fps)
    override val fps = movie.fps
    override val size = FrameSize(movie.size.width / scale and -2, movie.size.height / scale and -2)
    override val rotation = movie.rotation
    override val count = cut.count
    private val native = try {
        val curve = movie.curve ?: throw IOException("This clip isn't in a log curve, so it can't take a look.")
        NativeDeveloper.create(size, size, scale, 0, 0, curve, settings.codec.layout, table = tableFor(luts, settings.copy(curve = curve)))
    } catch (e: Exception) {
        movie.close()
        throw if (e is IllegalStateException) IOException("This phone can't give clips a look.", e) else e
    }

    override fun pictures(step: (done: Int) -> Unit, take: (timeNs: Long, store: (HardwareBuffer) -> Unit) -> Unit) {
        var done = 0
        movie.each(cut.fromUs) { picture ->
            if (cut.isBefore(picture.timeUs)) return@each true
            if (cut.isBehind(picture.timeUs, done)) return@each false
            step(done.coerceAtMost(count - 1))
            take((picture.timeUs - cut.fromUs).coerceAtLeast(0) * 1000) {
                val problem = NativeDeveloper.take(native, picture.pixels, picture.stride, picture.colours, picture.halved) ?: stored(native, it)
                if (problem != null) throw IOException("A picture couldn't get its look: $problem.")
            }
            done++
            true
        }
        if (done == 0) throw IOException("The clip has no pictures.")
    }

    override fun sound(muxer: MediaMuxer) = movie.sound(muxer, cut)

    override fun close() {
        NativeDeveloper.destroy(native)
        movie.close()
    }
}

private class ProresClip(private val clip: ProresPictures) : LogClip {
    override val size = clip.stored
    override val rotation = clip.rotation
    override val fps = clip.fps
    override val durationUs = clip.durationMs * 1000
    override val curve = clip.curve.takeIf { clip.codec != Codec.PRORES_RAW }

    override fun each(fromUs: Long, take: (Values) -> Boolean) {
        val pixels = ByteBuffer.allocateDirect(size.width * size.height * 4)
        for (frame in clip.frameAt(fromUs / 1000) until clip.frames) {
            clip.values(frame, pixels)
            if (!take(Values(clip.timeUs(frame), pixels, size.width, size.width * size.height, halved = false))) return
        }
    }

    override fun sound(muxer: MediaMuxer, cut: Cut): Sound? {
        if (!clip.hasSound) return null
        val first = cut.fromUs * SAMPLE_RATE / 1_000_000
        return EncodedSound(muxer, minOf(cut.toUs, durationUs) * SAMPLE_RATE / 1_000_000 - first) { at, into -> clip.readSound(first + at, into) }
    }

    override fun close() = clip.close()
}

/** What the phone's own decoders can read. */
private class CodedClip(private val context: Context, private val clip: Clip) : LogClip {
    private val extractor = MediaExtractor()
    private val track = try {
        extractor.setDataSource(context, clip.file, null)
        extractor.selectVideo() ?: throw IOException("The clip has no pictures.")
    } catch (e: IOException) {
        extractor.release()
        throw e
    }
    private val mime = track.getString(MediaFormat.KEY_MIME)!!
    private val apv = mime == "video/apv"
    override val size = FrameSize(track.getInteger(MediaFormat.KEY_WIDTH), track.getInteger(MediaFormat.KEY_HEIGHT))
    override val rotation = track.number(MediaFormat.KEY_ROTATION)
    override val fps = track.number(MediaFormat.KEY_FRAME_RATE).takeIf { it > 0 } ?: 30
    override val durationUs = if (track.containsKey(MediaFormat.KEY_DURATION)) track.getLong(MediaFormat.KEY_DURATION) else 0
    override val curve = curveOf(clip, track)

    override fun each(fromUs: Long, take: (Values) -> Boolean) {
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val hidden = if (apv) HiddenApv.decoder(context) else null
        val decoder = decoding { if (hidden != null) MediaCodec.createByCodecName(hidden) else MediaCodec.createDecoderByType(mime) }
        try {
            decoding {
                track.setInteger(MediaFormat.KEY_COLOR_FORMAT, layout)
                decoder.configure(track, null, null, 0)
                decoder.start()
            }
            decoder.read(take)
        } finally {
            decoder.release()
        }
    }

    private val layout get() = if (apv) CodecCapabilities.COLOR_FormatYUVP210 else CodecCapabilities.COLOR_FormatYUVP010

    private fun MediaCodec.read(take: (Values) -> Boolean) {
        val info = MediaCodec.BufferInfo()
        var fed = false
        var sinceMs = SystemClock.elapsedRealtime()
        while (true) {
            val input = if (fed) -1 else decoding { dequeueInputBuffer(0) }
            if (input >= 0) decoding {
                val bytes = extractor.readSampleData(getInputBuffer(input)!!, 0)
                fed = bytes < 0
                queueInputBuffer(input, 0, bytes.coerceAtLeast(0), if (fed) 0 else extractor.sampleTime, if (fed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                extractor.advance()
            }
            val output = decoding { dequeueOutputBuffer(info, if (input >= 0) 0 else WAIT_US) }
            if (output < 0) {
                if (SystemClock.elapsedRealtime() - sinceMs > PATIENCE_MS) throw IOException("The phone's decoder stopped working.")
                continue
            }
            val more = !info.isMedia || take(decoding { values(output, info) })
            decoding { releaseOutputBuffer(output, false) }
            if (!more || info.isEnd) return
            sinceMs = SystemClock.elapsedRealtime() // An export can be held for long.
        }
    }

    private fun MediaCodec.values(output: Int, info: MediaCodec.BufferInfo): Values {
        val format = getOutputFormat(output)
        if (format.number(MediaFormat.KEY_COLOR_FORMAT) != layout) throw IOException("The phone's decoder gives this clip's pictures in an unknown form.")
        val stride = format.number(MediaFormat.KEY_STRIDE)
        val buffer = getOutputBuffer(output)!!
        buffer.limit(buffer.capacity()).position(info.offset)
        return Values(info.presentationTimeUs, buffer.slice(), stride / 2, stride / 2 * format.number(MediaFormat.KEY_SLICE_HEIGHT), halved = !apv)
    }

    /** What goes wrong here isn't the encoder's fault, about which the same exceptions tell. */
    private inline fun <T> decoding(work: () -> T): T = try {
        work()
    } catch (e: IllegalStateException) {
        throw IOException("The phone's decoder can't read this clip.", e)
    }

    override fun sound(muxer: MediaMuxer, cut: Cut): Sound? {
        val own = MediaExtractor()
        try {
            own.setDataSource(context, clip.file, null)
            val at = (0 until own.trackCount).firstOrNull { own.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC }
            if (at != null) return CopiedSound(muxer, own, at, cut)
        } catch (e: IOException) {
            own.release()
            throw e
        }
        own.release()
        return null
    }

    override fun close() = extractor.release()
}

/** The sound as it is in the clip. */
private class CopiedSound(private val muxer: MediaMuxer, private val from: MediaExtractor, private val at: Int, private val cut: Cut) : Sound {
    private val block = ByteBuffer.allocateDirect(SOUND_BYTES)
    private val info = MediaCodec.BufferInfo()
    private var track = -1

    init {
        from.selectTrack(at)
        from.seekTo(cut.fromUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    }

    override fun addTrack() {
        track = muxer.addTrack(from.getTrackFormat(at))
    }

    override fun writeUntil(timeUs: Long) {
        while (from.sampleTime in 0..<cut.toUs && from.sampleTime - cut.fromUs <= timeUs) {
            val bytes = from.readSampleData(block, 0)
            info.set(0, bytes, from.sampleTime - cut.fromUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            if (info.presentationTimeUs >= 0) muxer.writeSampleData(track, block, info)
            from.advance()
        }
    }

    override fun close() = from.release()
}
