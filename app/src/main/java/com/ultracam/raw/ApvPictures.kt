package com.ultracam.raw

import android.annotation.SuppressLint
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import android.view.Surface
import com.ultracam.FrameSize
import com.ultracam.camera.P210
import com.ultracam.camera.send
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

internal const val APV = "video/apv"

/** The 4:2:2 picture that has all pixels of a RAW one [size] large, see ucraw.h. */
private fun codedSize(size: FrameSize) = FrameSize((size.width / 2 + 15) / 16 * 16, (size.height / 2 + 15) / 16 * 32)

/**
 * Makes RAW16 pictures [size] large small with the phone's APV [encoder]; the graphics chip arranges them for it, the
 * CPU touches no pixel. Lives as long as the recorder, because starting it takes a moment.
 */
internal class ApvPacker(encoder: String, size: FrameSize, bits: Int, firstGreen: Int, bitrate: Int, fps: Int) : AutoCloseable {
    private class Waiting(val timeUs: Long, val done: (ByteBuffer?) -> Unit)

    private val waiting = LinkedBlockingQueue<Waiting>()
    private val coded = codedSize(size)
    private val codec = MediaCodec.createByCodecName(encoder)
    private var spreader = 0L
    private val surface: Surface
    private val writer: ImageWriter
    private val output: Thread
    @Volatile private var closing = false
    @Volatile private var failure: Exception? = null

    init {
        try {
            spreader = Spreader.create(size.width, size.height, bits, firstGreen)
            codec.configure(
                MediaFormat.createVideoFormat(APV, coded.width, coded.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            surface = codec.createInputSurface()
            writer = pictures()
            codec.start()
        } catch (e: Exception) {
            codec.release()
            Spreader.destroy(spreader)
            throw e
        }
        output = thread(name = "apv-pictures") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_VIDEO)
            try {
                while (!closing) takeOutput()
            } catch (e: IllegalStateException) {
                if (!closing) failure = e
            }
        }
    }

    @SuppressLint("WrongConstant") // P210 is missing from the list lint knows
    private fun pictures() = ImageWriter.Builder(surface)
        .setWidthAndHeight(coded.width, coded.height)
        .setHardwareBufferFormat(P210)
        .setDataSpace(DataSpace.DATASPACE_BT2020_HLG)
        // The CPU never writes, but without saying so the pictures would be compressed and unreadable for the graphics chip.
        .setUsage(HardwareBuffer.USAGE_CPU_WRITE_RARELY or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_VIDEO_ENCODE)
        .setMaxImages(4)
        .build()

    /**
     * Takes the rows of [raw] from [top] on; it can be closed afterwards. [done] gets the compressed picture on another
     * thread, in the order of the calls, or null if the encoder lost it. Only one thread at a time may call this.
     */
    fun add(raw: Image, top: Int, done: (ByteBuffer?) -> Unit) {
        failure?.let { throw IOException("The phone's encoder stopped", it) }
        val picture = writer.dequeueInputImage()
        val problem = raw.hardwareBuffer!!.use { from ->
            picture.hardwareBuffer!!.use { to -> Spreader.spread(spreader, from, raw.planes[0].rowStride / 2, top, to) }
        }
        if (problem != null) {
            picture.close()
            throw IOException("The picture can't be compressed: $problem")
        }
        picture.timestamp = raw.timestamp
        waiting += Waiting(raw.timestamp / 1000, done)
        writer.send(picture)
    }

    private fun takeOutput() {
        val info = MediaCodec.BufferInfo()
        val index = codec.dequeueOutputBuffer(info, 10_000)
        if (index < 0) return
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            while (waiting.isNotEmpty() && waiting.peek()!!.timeUs < info.presentationTimeUs) waiting.remove().done(null)
            if (waiting.peek()?.timeUs == info.presentationTimeUs) waiting.remove().done(codec.getOutputBuffer(index))
        }
        codec.releaseOutputBuffer(index, false)
    }

    /** Waits until all pictures are done. */
    fun finish() {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (waiting.isNotEmpty() && failure == null && System.nanoTime() < giveUp) Thread.sleep(5)
        if (waiting.isNotEmpty()) throw IOException("The phone's encoder stopped before the last frames", failure)
    }

    override fun close() {
        closing = true
        output.join()
        writer.close()
        runCatching { codec.stop() }.onFailure { Log.w(TAG, "The encoder was gone already", it) }
        codec.release()
        surface.release()
        Spreader.destroy(spreader)
    }
}

/** How many frames after the wanted one are decoded already. */
private const val AHEAD = 3

/** Decoded pictures that exist at the same time, up to 25 MB each. */
private const val MOST_PICTURES = 8

/**
 * Decodes the APV pictures of a clip with the phone's [decoder]. Any thread may ask for any frame, but only frames in
 * about the right order come fast. [load] puts a compressed picture into a buffer and returns its size, or less than 0
 * when it is damaged.
 */
internal class ApvUnpacker(
    decoder: String, size: FrameSize, private val frames: Int, private val load: (frame: Int, into: ByteBuffer) -> Int,
) : AutoCloseable {
    private val codec = MediaCodec.createByCodecName(decoder)
    private val output: ImageReader
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // All of these are guarded by the lock.
    private var next = 0 // the first frame the decoder hasn't got yet
    private var input = -1 // an input buffer that is still empty
    private val inside = mutableSetOf<Int>() // the decoder
    private val ready = sortedMapOf<Int, Image>()
    private val damaged = mutableSetOf<Int>()
    private val wanted = mutableListOf<Int>() // by the threads that wait or read
    private var reading = 0

    init {
        val coded = codedSize(size)
        output = ImageReader.newInstance(coded.width, coded.height, P210, MOST_PICTURES, HardwareBuffer.USAGE_CPU_READ_OFTEN)
        val format = MediaFormat.createVideoFormat(APV, coded.width, coded.height).apply {
            // Otherwise this phone puts its own compressed kind of picture into the reader, still calling it P210.
            setInteger(MediaFormat.KEY_COLOR_FORMAT, P210)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, size.width * size.height) // 8 bits per pixel, far more than we ever record
            setInteger(MediaFormat.KEY_OPERATING_RATE, 240) // as fast as it can
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
        }
        try {
            codec.configure(format, output.surface, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            close()
            throw e
        }
    }

    /** Lets [read] see the decoded picture of a frame. Throws IOException when it can't be decoded. */
    fun use(frame: Int, read: (Image) -> Unit) {
        val picture = lock.withLock {
            var found: Image? = null
            while (found == null) {
                // Starting somewhere else takes the pictures away from the others.
                while (isFar(frame) && wanted.isNotEmpty()) changed.await()
                if (isFar(frame)) restart(frame)
                wanted += frame
                try {
                    found = decoded(frame)
                } finally {
                    if (found == null) done(frame)
                }
            }
            reading++
            found
        }
        try {
            read(picture)
        } finally {
            lock.withLock {
                picture.close()
                reading--
                done(frame)
            }
        }
    }

    private fun done(frame: Int) {
        wanted -= frame
        changed.signalAll()
    }

    private fun isFar(frame: Int) = frame !in ready && frame !in inside && frame !in damaged && frame !in next..next + AHEAD

    private fun restart(frame: Int) {
        codec.flush()
        input = -1
        inside.clear()
        ready.values.forEach(Image::close)
        ready.clear()
        damaged.clear()
        next = frame
    }

    /** Null when another thread that wanted the same frame was faster. */
    private fun decoded(frame: Int): Image? {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < giveUp) {
            ready.remove(frame)?.let { return it }
            if (frame in damaged) throw IOException("Frame ${frame + 1} is damaged")
            if (isFar(frame)) return null
            try {
                fill(frame + AHEAD)
                if (takeOutput()) continue
            } catch (e: IllegalStateException) {
                throw IOException("The phone's decoder stopped", e)
            }
            // Nobody came for these, and the decoder may be waiting for their place.
            ready.keys.firstOrNull { it !in wanted && it < frame }?.let { ready.remove(it)!!.close() }
            changed.await(1, TimeUnit.MILLISECONDS)
        }
        throw IOException("The phone's decoder doesn't answer")
    }

    private fun fill(last: Int) {
        while (next <= last && next <= frames) {
            if (input < 0) input = codec.dequeueInputBuffer(0)
            if (input < 0) return
            // Behind the last frame, so that the decoder keeps none back.
            val bytes = if (next == frames) 0 else load(next, codec.getInputBuffer(input)!!)
            if (bytes < 0) damaged += next
            else {
                codec.queueInputBuffer(input, 0, bytes, next.toLong(), if (next == frames) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                input = -1
                if (next < frames) inside += next
            }
            next++
        }
    }

    /** Whether there was any. A picture arrives a moment after the decoder let go of it. */
    private fun takeOutput(): Boolean {
        val info = MediaCodec.BufferInfo()
        val buffer = codec.dequeueOutputBuffer(info, 0)
        if (buffer >= 0) {
            if (info.presentationTimeUs.toInt() in inside && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) codec.releaseOutputBuffer(buffer, info.presentationTimeUs * 1000)
            else codec.releaseOutputBuffer(buffer, false)
        }
        val picture = if (ready.size + reading < MOST_PICTURES) output.acquireNextImage() else null
        val frame = picture?.let { (it.timestamp / 1000).toInt() } ?: return buffer >= 0
        // One from before a restart is as good as any, unless nobody needs it now.
        if (inside.remove(frame)) ready[frame] = picture else picture.close()
        return true
    }

    /** Only when no thread reads any more. */
    override fun close() {
        codec.release()
        ready.values.forEach(Image::close)
        output.close()
    }
}

/** spreader.cpp: puts RAW pictures into the encoder's on the graphics chip. */
internal object Spreader {
    init {
        System.loadLibrary("ultracam")
    }

    /** Throws IllegalStateException when the phone can't do this. */
    external fun create(width: Int, height: Int, bits: Int, firstGreen: Int): Long

    external fun destroy(spreader: Long)

    /** Takes RAW16 rows from [top] on, [stride] pixels apart. Null, or what went wrong. */
    external fun spread(spreader: Long, raw: HardwareBuffer, stride: Int, top: Int, picture: HardwareBuffer): String?
}
