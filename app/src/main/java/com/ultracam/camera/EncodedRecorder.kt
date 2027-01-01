package com.ultracam.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.TotalCaptureResult
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.view.Surface
import com.ultracam.ClipRecorder
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.RecordingStats
import com.ultracam.raw.ClipFolder
import com.ultracam.raw.Microphone
import com.ultracam.raw.open
import com.ultracam.raw.peaks
import com.ultracam.raw.place
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.log2
import kotlin.math.roundToInt

private const val TAG = "EncodedRecorder"
private const val SAMPLE_RATE = 48_000
private const val BYTES_PER_SAMPLE_PAIR = 4
private const val AUDIO_BLOCK_BYTES = 1024 * BYTES_PER_SAMPLE_PAIR
private const val DEQUEUE_US = 10_000L

/**
 * How coarsely the HEVC encoder starts a clip whose pictures have this [noise], see [RawDeveloper.noise]. By itself it starts at about 18, which makes the
 * first pictures of a noisy scene ten times too big: it falls behind by eight pictures or more, there is room for four, and the camera loses some. Started
 * too coarsely, whatever moves is smeared for the first 20 pictures. Measured with four levels of noise: with this about as many wait as with 34 always.
 */
internal fun startQp(noise: Double?, fps: Int): Int {
    val finest = if (fps > 30) 22 else 18
    return (finest + 3 * log2((noise ?: 2e-4) / 3.1e-5)).roundToInt().coerceIn(finest, 34)
}

/** No picture for this long means the camera has sent them all. */
private const val NO_MORE_FRAMES_MS = 150L
private const val LATE_FRAMES_MS = 1_500L

/** One AAC-LC stereo frame of silence. */
private val SILENCE = byteArrayOf(0x21, 0x00, 0x49, 0x90.toByte(), 0x02, 0x19, 0x00, 0x23, 0x80.toByte())

private val Codec.mime
    get() = when (this) {
        Codec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        Codec.HEVC8, Codec.HEVC10 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        else -> "video/apv"
    }
private val Codec.profile
    get() = when (this) {
        Codec.H264 -> CodecProfileLevel.AVCProfileHigh
        Codec.HEVC8 -> CodecProfileLevel.HEVCProfileMain
        Codec.HEVC10 -> CodecProfileLevel.HEVCProfileMain10
        else -> 1 // 4:2:2 in 10 bits
    }

// shortcut: Android's MP4 writer under a .mov name. Replace it if an editor refuses the file.
internal val Codec.extension get() = if (this == Codec.APV || prores != null) "mov" else "mp4"
/** How the encoder takes developed pictures. */
internal val Codec.layout get() = when (this) {
    Codec.APV -> Layout.P210
    Codec.HEVC10 -> Layout.P010
    Codec.PRORES_LT, Codec.PRORES, Codec.PRORES_HQ -> Layout.PRORES
    Codec.PRORES_4444 -> Layout.PRORES_FULL
    else -> Layout.NV12
}
private val Codec.fileType get() = if (extension == "mov") "video/quicktime" else "video/mp4"

internal class Encoder(val name: String, val bitrates: Range<Int>, val takes: (FrameSize, Int) -> Boolean)

/** The phone's hardware encoder for [codec], or null. ProRes has a nameless one, see [ProresRecorder]. */
internal fun encoderFor(context: Context, codec: Codec): Encoder? {
    if (codec.prores != null) return Encoder("", Range(0, Int.MAX_VALUE)) { size, fps -> packsInTime(codec, size, fps) }
    val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
        info.isEncoder && info.isHardwareAccelerated &&
            info.supportedTypes.any { it.equals(codec.mime, ignoreCase = true) } &&
            info.getCapabilitiesForType(codec.mime).profileLevels.any { it.profile == codec.profile }
    } ?: return if (codec == Codec.APV) HiddenApv.encoder(context) else null
    val limits = info.getCapabilitiesForType(codec.mime).videoCapabilities!!
    return Encoder(info.name, limits.bitrateRange) { size, fps ->
        limits.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
    }
}

/**
 * [label] says what the colours are; null is Rec.709. Log curves have BT.2020 colours and no name of their own. LogC3 has
 * ARRI's, but no label exists for them. It keeps BT.2020, because our player undoes what Android does with that label;
 * the file name says LogC3.
 */
internal fun videoFormat(encoder: Encoder, codec: Codec, size: FrameSize, fps: Int, label: Curve?, noise: Double? = null) =
    MediaFormat.createVideoFormat(codec.mime, size.width, size.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_PROFILE, codec.profile)
        setInteger(MediaFormat.KEY_BIT_RATE, encoder.bitrates.clamp(videoBitrate(codec, size, fps)))
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_OPERATING_RATE, if (codec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC && fps > 30) fps * 8 else fps)
        if (codec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) for (kind in listOf("i", "p")) {
            setInteger("vendor.qti-ext-enc-initial-qp.qp-$kind-enable", 1)
            setInteger("vendor.qti-ext-enc-initial-qp.qp-$kind", startQp(noise, fps))
        }
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        // Up to 30 fps every HEVC picture stands alone. In files of the same size that halves how far the worst blocks are off, most of all where movement is
        // blurred and there is nothing to follow. At 60 there are too few bits for each: the worst blocks would be a quarter worse.
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (codec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC && fps <= 30) 0 else 1)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, if (label == null) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT2020)
        // A named curve would make players and editors convert the picture.
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, if (label == null) MediaFormat.COLOR_TRANSFER_SDR_VIDEO else 0)
    }

/** Android's encoder puts this much silence in front of the sound but doesn't count it in the times it gives. */
internal const val AAC_DELAY_US = 2048 * 1_000_000L / SAMPLE_RATE

/** Started, for 16-bit stereo sound. */
internal fun newAudioEncoder(): MediaCodec {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BLOCK_BYTES)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    try {
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
    } catch (e: RuntimeException) {
        encoder.release()
        throw e
    }
    return encoder
}

/** What [newAudioEncoder] makes, as a file has to describe it: AAC-LC, 48 kHz, stereo. */
internal fun audioFormat() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
    setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
    setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte())))
}

/** An empty movie in the clips' folder that others see only after [publish]. */
internal fun newMovie(context: Context, name: String, codec: Codec, takenMs: Long): Uri = context.contentResolver.insert(
    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
    ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "$name.${codec.extension}")
        put(MediaStore.Video.Media.MIME_TYPE, codec.fileType)
        put(MediaStore.Video.Media.RELATIVE_PATH, ClipFolder.PATH)
        put(MediaStore.Video.Media.DATE_TAKEN, takenMs)
        put(MediaStore.Video.Media.IS_PENDING, 1)
    },
) ?: throw IOException("The clip can't be created in ${ClipFolder.PATH}.")

/** Returns where the user finds it; the name can have a number added when it was taken. */
internal fun publish(context: Context, movie: Uri): String {
    val resolver = context.contentResolver
    if (resolver.update(movie, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) < 1) throw IOException("The clip couldn't be saved.")
    val name = resolver.query(movie, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    return "${ClipFolder.PATH}/${name.orEmpty()}"
}

/** Some camera modes deliver pictures half a second late, so a clip stays open until their number stands still. */
internal fun awaitLastFrames(frames: () -> Int) {
    val limit = SystemClock.elapsedRealtime() + LATE_FRAMES_MS
    var seen = -1
    while (SystemClock.elapsedRealtime() < limit) {
        val now = frames()
        if (now == seen) return
        seen = now
        Thread.sleep(NO_MORE_FRAMES_MS)
    }
}

/**
 * H.264, HEVC or APV with stereo AAC in an MP4 or MOV.
 * With a [RawDeveloper], which makes the encoder's pictures from RAW, the camera sends its pictures there.
 */
internal class EncodedRecorder(
    private val context: Context,
    private val codec: Codec,
    private val size: FrameSize,
    private val fps: Int,
    /** Null for Rec.709. */
    private val curve: Curve?,
    newDeveloper: ((encoder: Surface) -> RawDeveloper)?,
) : ClipRecorder {
    private val resolver = context.contentResolver
    private val encoder = encoderFor(context, codec) ?: throw IOException("This phone has no hardware encoder for this format.")
    private val _stats = MutableStateFlow(RecordingStats())
    private var clip: Clip? = null

    /** What to undo when a clip ends or fails to start, newest first. */
    private val cleanup = ArrayDeque<() -> Unit>()

    override val stats: StateFlow<RecordingStats> = _stats
    private val input: Surface = MediaCodec.createPersistentInputSurface()
    /** That of the lens in charge, see [Stage]. */
    @Volatile var developer: RawDeveloper? = null
    override val surface: Surface get() = developer?.surface ?: input

    init {
        // The camera reads size and colour space off the surface when its session is set up; only an encoder sets them.
        try {
            openVideoEncoder()
            developer = newDeveloper?.invoke(input)
        } catch (e: Exception) {
            input.release()
            throw IOException("The video encoder doesn't accept these settings.", e)
        } finally {
            undo()
        }
    }

    override fun start(name: String, rotationDegrees: Int, microphone: Microphone) {
        check(clip == null)
        _stats.value = RecordingStats()
        try {
            developer?.begin()
            clip = Clip(name, rotationDegrees, microphone)
        } catch (e: Exception) {
            undo()
            throw e as? IOException ?: IOException("Recording couldn't start.", e)
        }
    }

    override fun onCaptureResult(result: TotalCaptureResult) {
        developer?.onCaptureResult(result)
    }

    override fun stop(): String {
        val finished = clip ?: throw IOException("Nothing was being recorded.")
        clip = null
        developer?.finish()
        return finished.finish()
    }

    override fun close() {
        if (clip != null) runCatching { stop() }
        // In this order, because the developer may be waiting for an encoder that is gone; this ends the wait.
        input.release()
        developer?.close()
    }

    private fun <T> T.undoneBy(release: (T) -> Unit): T = also { cleanup.addFirst { release(it) } }

    private fun undo() {
        while (cleanup.isNotEmpty()) {
            runCatching(cleanup.removeFirst()).onFailure { Log.w(TAG, "cleanup", it) }
        }
    }

    private fun openVideoEncoder(): MediaCodec {
        val format = videoFormat(encoder, codec, size, fps, curve, developer?.noise)
        return MediaCodec.createByCodecName(encoder.name).undoneBy { it.release() }.apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            setInputSurface(input)
            start()
            undoneBy { it.stop() }
        }
    }

    private fun open(microphone: Microphone): AudioRecord = try {
        microphone.open(SAMPLE_RATE * BYTES_PER_SAMPLE_PAIR).undoneBy { it.release() } // One second, so a busy moment loses nothing.
    } catch (e: Exception) {
        throw IOException("The microphone can't be used. Check its permission, or close the app that is using it.", e)
    }

    private inner class Clip(private val name: String, rotationDegrees: Int, private val microphone: Microphone) {
        /** Camera, microphone and this clock all count in System.nanoTime. */
        private val startedUs = System.nanoTime() / 1000

        @Volatile private var endUs = Long.MAX_VALUE
        @Volatile private var giveUpNs = Long.MAX_VALUE

        // Guarded by this clip, because both threads write to the file.
        private var saved = false
        private var videoTrack = -1
        private var audioTrack = -1
        private var firstVideoUs = -1L
        private var lastVideoUs = -1L
        private var hasAudio = false
        private val earlyAudio = mutableListOf<Pair<ByteBuffer, MediaCodec.BufferInfo>>()

        private val mic = open(microphone)
        private val audio = newAudioEncoder().undoneBy { it.release() }
        private val video = openVideoEncoder()

        private val uri = newMovie(context, name, codec, System.currentTimeMillis()).undoneBy {
            if (saved) {
                saved = false // Until the gallery has really taken it over.
                saved = runCatching { publish(context, it) }.isSuccess
            } else {
                resolver.delete(it, null, null)
            }
        }

        private val file = (resolver.openFileDescriptor(uri, "rw") ?: throw IOException("The clip can't be written."))
            .undoneBy { it.close() }
        private val muxer = MediaMuxer(file.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            .undoneBy { it.release() }.apply { setOrientationHint(rotationDegrees) }

        private val videoThread = worker("clip video", ::drainVideo)
        private val audioThread = worker("clip audio", ::recordAudio)

        /** A failed thread just ends: the engine sees the frame count stand still and stops the clip, which saves the rest. */
        private fun worker(name: String, work: () -> Unit) = thread(name = name) {
            try {
                work()
            } catch (e: Exception) {
                Log.e(TAG, "$name failed", e)
            }
        }

        fun finish(): String {
            if (developer == null) awaitLastFrames { _stats.value.frames }
            runCatching { video.signalEndOfInputStream() }
            giveUpNs = System.nanoTime() + 3 * NS_PER_SECOND
            videoThread.join()
            // The microphone runs behind the picture, so let it reach the last frame.
            endUs = synchronized(this) { lastVideoUs }
            audioThread.join(2_000)
            synchronized(this) {
                if (firstVideoUs >= 0) {
                    // The muxer refuses to finish a file with an empty track.
                    if (!hasAudio) {
                        val info = MediaCodec.BufferInfo().apply { set(0, SILENCE.size, firstVideoUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) }
                        runCatching { muxer.writeSampleData(audioTrack, ByteBuffer.wrap(SILENCE), info) }
                    }
                    saved = runCatching { muxer.stop() }.onFailure { Log.e(TAG, "muxer", it) }.isSuccess
                }
            }
            undo()
            _stats.update { it.copy(sound = emptyList()) }
            if (firstVideoUs < 0) throw IOException("The clip was too short to save.")
            if (!saved) throw IOException("The clip couldn't be saved.")
            return "${ClipFolder.PATH}/$name.${codec.extension}"
        }

        private fun drainVideo() {
            val info = MediaCodec.BufferInfo()
            while (System.nanoTime() < giveUpNs) {
                val index = video.dequeueOutputBuffer(info, DEQUEUE_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) openTracks(video.outputFormat)
                if (index < 0) continue
                if (info.isMedia) writeVideo(video.getOutputBuffer(index)!!, info)
                video.releaseOutputBuffer(index, false)
                if (info.isEnd) break
            }
        }

        @Synchronized
        private fun openTracks(videoFormat: MediaFormat) {
            if (videoTrack >= 0) return
            videoTrack = muxer.addTrack(videoFormat)
            // Written by hand so the video doesn't have to wait for the audio encoder.
            audioTrack = muxer.addTrack(audioFormat())
            muxer.start()
        }

        @Synchronized
        private fun writeVideo(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            val timeUs = info.presentationTimeUs
            if (firstVideoUs < 0) {
                // The surface outlives the encoder, so a frame left over from the previous clip can come first.
                if (timeUs < startedUs || info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) {
                    video.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    return
                }
                firstVideoUs = timeUs
                lastVideoUs = timeUs
            }
            muxer.writeSampleData(videoTrack, data, info)
            val dropped = droppedBetween(lastVideoUs, timeUs, fps)
            lastVideoUs = timeUs
            _stats.update { it.copy(frames = it.frames + 1, dropped = it.dropped + dropped, bytes = it.bytes + info.size) }
            earlyAudio.forEach { (sound, soundInfo) -> writeAudio(sound, soundInfo) }
            earlyAudio.clear()
        }

        @Synchronized
        private fun writeAudio(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (firstVideoUs < 0) {
                val copy = ByteBuffer.allocate(info.size).put(data).apply { flip() }
                earlyAudio += copy to MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
            } else if (info.presentationTimeUs >= firstVideoUs) {
                muxer.writeSampleData(audioTrack, data, info)
                hasAudio = true
                _stats.update { it.copy(bytes = it.bytes + info.size) }
            }
        }

        private fun recordAudio() {
            var framesRead = 0L
            fun read(into: ByteBuffer): Int {
                val bytes = mic.read(into, AUDIO_BLOCK_BYTES)
                if (bytes <= 0) throw IOException("Microphone read returned $bytes")
                framesRead += bytes / BYTES_PER_SAMPLE_PAIR
                return bytes
            }

            // The first blocks come before the hardware can tell when they were heard, and before the first picture.
            val scratch = ByteBuffer.allocateDirect(AUDIO_BLOCK_BYTES)
            val stamp = AudioTimestamp()
            do read(scratch) while (
                mic.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS && framesRead < SAMPLE_RATE / 4
            )
            // Without a time from the hardware, take the block just read as heard right now.
            if (stamp.nanoTime == 0L) stamp.apply { nanoTime = System.nanoTime(); framePosition = framesRead }
            // shortcut: timed from one stamp, so the audio clock may drift tens of ms per hour, resample if long takes need it.
            val zeroUs = stamp.nanoTime / 1000 - stamp.framePosition * 1_000_000 / SAMPLE_RATE

            val info = MediaCodec.BufferInfo()
            var ended = false
            var drained = false
            while (!drained) {
                val input = if (ended) -1 else audio.dequeueInputBuffer(DEQUEUE_US)
                if (input >= 0) {
                    val timeUs = zeroUs + framesRead * 1_000_000 / SAMPLE_RATE
                    ended = timeUs >= endUs
                    if (ended) {
                        audio.queueInputBuffer(input, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        val block = audio.getInputBuffer(input)!!
                        val bytes = read(block)
                        val samples = block.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                        microphone.place(samples, bytes / 2)
                        val sound = peaks(samples, bytes / 2)
                        _stats.update { it.copy(sound = sound) }
                        audio.queueInputBuffer(input, 0, bytes, timeUs, 0)
                    }
                }
                while (!drained) {
                    val output = audio.dequeueOutputBuffer(info, if (ended) DEQUEUE_US else 0)
                    if (output == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (output < 0) continue
                    info.presentationTimeUs -= AAC_DELAY_US
                    if (info.isMedia) writeAudio(audio.getOutputBuffer(output)!!, info)
                    audio.releaseOutputBuffer(output, false)
                    drained = info.isEnd
                }
            }
        }
    }
}

internal val MediaCodec.BufferInfo.isMedia get() = size > 0 && flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
internal val MediaCodec.BufferInfo.isEnd get() = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
