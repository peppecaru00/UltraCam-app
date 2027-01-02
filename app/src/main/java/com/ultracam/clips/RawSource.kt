package com.ultracam.clips

import android.content.Context
import android.os.ParcelFileDescriptor
import com.ultracam.raw.DngFacts
import com.ultracam.raw.UcrawReader
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Of the sound in RAW clips, which WavRecorder makes. */
internal const val SAMPLE_RATE = 48_000
internal const val SAMPLE_BYTES = 4
private const val WAV_HEADER_BYTES = 44

/** An open UCRAW clip with its sound. */
internal class RawSource(context: Context, clip: Clip) : AutoCloseable {
    private val soundFile = open(context, clip)
    val reader = try {
        UcrawReader(context, open(context, clip))
    } catch (e: IOException) {
        soundFile.close()
        throw e
    }
    val first = try {
        about(0)
    } catch (e: IOException) {
        close()
        throw e
    }

    /** Where the bare samples are in the file, or null. */
    val samples: LongRange? = reader.sound?.let { it.first + WAV_HEADER_BYTES..it.last }?.takeIf { it.last > it.first }
    val soundDescriptor get() = soundFile.fileDescriptor!!

    fun about(frame: Int) = DngFacts(reader.header(frame))

    fun newPixels(): ByteBuffer = ByteBuffer.allocateDirect(reader.width * reader.height * 2)

    fun read(frame: Int, pixels: ByteBuffer) = reader.read(frame, pixels, reader.width * 2)

    /** Fills [into] with sound from sample [first] of [samples] on. Returns how many bytes there were. */
    fun readSound(first: Long, into: ByteBuffer): Int {
        val range = samples ?: return 0
        val start = range.first + first * SAMPLE_BYTES
        into.limit(into.position() + into.remaining().toLong().coerceAtMost((range.last + 1 - start).coerceAtLeast(0)).toInt())
        val before = into.position()
        val channel = FileInputStream(soundFile.fileDescriptor).channel // Closing it would close the file, so it stays open.
        while (into.hasRemaining()) if (channel.read(into, start + into.position() - before) < 0) break
        return into.position() - before
    }

    /** How the phone moved, see [com.ultracam.raw.motionLog]. Null when the clip doesn't say. */
    fun motion(): String? = reader.motion?.let { range ->
        val log = ByteBuffer.allocate((range.last + 1 - range.first).toInt())
        val channel = FileInputStream(soundFile.fileDescriptor).channel // as above
        while (log.hasRemaining()) if (channel.read(log, range.first + log.position()) < 0) break
        String(log.array(), 0, log.position())
    }

    override fun close() {
        reader.close()
        soundFile.close()
    }

    private fun open(context: Context, clip: Clip): ParcelFileDescriptor = try {
        context.contentResolver.openFileDescriptor(clip.file, "r")
    } catch (e: Exception) {
        throw IOException("The clip can't be opened.", e)
    } ?: throw IOException("The clip can't be opened.")
}

/** Unpacking a picture takes longer than developing it, so several are on their way at the same time. */
private const val READERS = 4

/** One more than the readers fill is with the graphics chip. */
private const val BUFFERS = READERS + 1

/** Reads frames of [source] ahead of what is asked for, every [stride]th up to [last]. For one thread. */
internal class ReadAhead(private val source: RawSource, private val last: Int, private val stride: Int = 1) : AutoCloseable {
    class Raw(val pixels: ByteBuffer, val about: DngFacts)

    private val readers = Executors.newFixedThreadPool(READERS)
    private val free = ArrayBlockingQueue<ByteBuffer>(BUFFERS).apply { repeat(BUFFERS) { add(source.newPixels()) } }
    private val coming = ArrayDeque<Pair<Int, Future<Raw>>>()

    /** Give it back with [done] before asking for the next one. */
    fun get(frame: Int): Raw {
        while (coming.isNotEmpty() && coming.first().first != frame) runCatching { coming.removeFirst().second.get() }.onSuccess(::done)
        if (coming.isEmpty()) read(frame)
        while (coming.size < READERS && coming.last().first + stride <= last && free.isNotEmpty()) read(coming.last().first + stride)
        try {
            return coming.removeFirst().second.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    fun done(raw: Raw) {
        free += raw.pixels
    }

    private fun read(frame: Int) {
        val pixels = free.remove()
        coming += frame to readers.submit(Callable {
            try {
                source.read(frame, pixels)
                Raw(pixels, source.about(frame))
            } catch (e: Exception) {
                free += pixels
                throw e
            }
        })
    }

    /** Waits, because nothing may be reading a clip when it is closed. */
    override fun close() {
        readers.shutdownNow()
        readers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
    }
}

/** The frames that [trimMs] keeps, at least one. */
internal fun framesOf(trimMs: LongRange?, frames: Int, fps: Int): IntRange {
    if (trimMs == null) return 0 until frames
    val first = (trimMs.first * fps / 1000f).roundToInt().coerceIn(0, frames - 1)
    return first..(trimMs.last * fps / 1000f).roundToInt().minus(1).coerceIn(first, frames - 1)
}
