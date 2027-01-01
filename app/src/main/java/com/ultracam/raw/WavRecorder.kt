package com.ultracam.raw

import android.media.AudioRecord
import android.media.AudioTimestamp
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

private const val SAMPLE_RATE = 48_000
private const val CHANNELS = 2
private const val FRAME_BYTES = CHANNELS * 2
private const val BLOCKS_PER_SECOND = 50
private const val BLOCK_BYTES = SAMPLE_RATE / BLOCKS_PER_SECOND * FRAME_BYTES
private const val WAV_HEADER_BYTES = 44

/** A started recorder, or null for a clip without sound when the microphone can't be used. */
internal fun recordSound(file: File, microphone: Microphone, onSound: (List<Float>) -> Unit): WavRecorder? = try {
    WavRecorder(file, microphone, onSound).apply { start() }
} catch (e: RuntimeException) {
    Log.w(TAG, "The microphone can't start, recording without sound", e)
    null
}

/**
 * Records the [microphone] into [file]; the first sample belongs to the moment given to [alignTo].
 * The microphone is already running when the constructor returns; it throws if the microphone can't start.
 */
internal class WavRecorder(private val file: File, private val microphone: Microphone, private val onSound: (List<Float>) -> Unit) : Thread("raw-sound") {
    private val record = microphone.open(SAMPLE_RATE * FRAME_BYTES * 2) // two seconds, to outlast a stalled disk

    @Volatile private var firstFrameNs = 0L
    @Volatile private var running = true

    /** [timeNs] is when the first picture frame was exposed, in elapsedRealtimeNanos time. */
    fun alignTo(timeNs: Long) {
        firstFrameNs = timeNs
    }

    /** Ends the recording and makes the sound [stretch] times as long, to match the speed the picture plays at. */
    fun finish(stretch: Double) {
        running = false
        join(1000)
        if (isAlive) {
            runCatching { record.stop() } // frees a read that hangs because the microphone went away
            join()
        }
        try {
            stretchFile(stretch)
        } catch (e: IOException) {
            Log.e(TAG, "The sound stays as recorded and may drift from the picture", e)
        }
    }

    private fun stretchFile(stretch: Double) {
        val matched = File(file.path + ".tmp")
        try {
            RandomAccessFile(file, "r").use { recorded ->
                val frames = (recorded.length() - WAV_HEADER_BYTES) / FRAME_BYTES
                if (frames < 1) return
                val sound = recorded.channel.map(FileChannel.MapMode.READ_ONLY, WAV_HEADER_BYTES.toLong(), frames * FRAME_BYTES)
                val wanted = (frames * stretch).toLong()
                val block = ByteBuffer.allocateDirect(SAMPLE_RATE * FRAME_BYTES)
                matched.outputStream().use { out ->
                    out.write(wavHeader(wanted * FRAME_BYTES))
                    for (first in 0 until wanted step SAMPLE_RATE.toLong()) {
                        val count = min(wanted - first, SAMPLE_RATE.toLong()).toInt()
                        Resampler.resample(sound, frames, stretch, first, count, block)
                        block.clear().limit(count * FRAME_BYTES)
                        while (block.hasRemaining()) out.channel.write(block)
                    }
                }
            }
            if (!matched.renameTo(file)) throw IOException("Can't replace ${file.name}")
        } finally {
            matched.delete()
        }
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            RandomAccessFile(file, "rw").use(::copySound)
        } catch (e: IOException) {
            Log.e(TAG, "Sound stopped early", e)
        } finally {
            record.release()
            onSound(emptyList())
        }
    }

    private fun copySound(out: RandomAccessFile) {
        val block = ByteArray(BLOCK_BYTES)
        var held: ByteArrayOutputStream? = ByteArrayOutputStream() // until the time of the first picture frame is known
        var captured = 0L
        var written = 0L
        var blocks = 0
        fun writeHeader() {
            out.seek(0)
            out.write(wavHeader(written))
            out.seek(WAV_HEADER_BYTES + written)
        }
        writeHeader()
        try {
            do {
                val last = !running
                val count = record.read(block, 0, block.size)
                if (count <= 0) {
                    Log.e(TAG, "Sound stopped early: AudioRecord.read returned $count")
                    break
                }
                captured += count / FRAME_BYTES
                val samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                microphone.place(samples, count / 2)
                onSound(peaks(samples, count / 2))
                val waiting = held
                if (waiting == null) {
                    out.write(block, 0, count)
                    written += count
                } else {
                    waiting.write(block, 0, count)
                    val skip = if (firstFrameNs == 0L) Long.MAX_VALUE else leadingFrames(captured)
                    if (skip <= captured) {
                        val sound = align(waiting.toByteArray(), skip)
                        out.write(sound)
                        written += sound.size
                        held = null
                    }
                }
                if (++blocks % BLOCKS_PER_SECOND == 0) writeHeader() // once a second, so a crash leaves a playable file
            } while (!last)
        } finally {
            writeHeader()
        }
    }

    private fun leadingFrames(captured: Long): Long {
        val at = AudioTimestamp()
        return if (record.getTimestamp(at, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
            framesToSkip(firstFrameNs, at.framePosition, at.nanoTime)
        } else {
            framesToSkip(firstFrameNs, captured, SystemClock.elapsedRealtimeNanos())
        }
    }
}

/**
 * Sound frames recorded before the picture starts, negative when the picture starts first.
 * Sound frame [position] was captured at [positionNs]. Never asks for more than a second of silence.
 */
internal fun framesToSkip(firstFrameNs: Long, position: Long, positionNs: Long): Long =
    (position + ((firstFrameNs - positionNs) * (SAMPLE_RATE / 1e9)).roundToLong()).coerceAtLeast(-SAMPLE_RATE.toLong())

/** Drops the first [skip] sound frames, or puts silence in front when it is negative. */
internal fun align(sound: ByteArray, skip: Long): ByteArray {
    val bytes = (skip * FRAME_BYTES).toInt()
    return if (bytes >= 0) sound.copyOfRange(bytes, sound.size) else ByteArray(-bytes) + sound
}

internal object Resampler {
    init {
        System.loadLibrary("ultracam")
    }

    /** Fills [out] with [count] stereo frames from [first] on of [sound], [frames] long, played [stretch] times slower. */
    external fun resample(sound: ByteBuffer, frames: Long, stretch: Double, first: Long, count: Int, out: ByteBuffer)
}

/** The loudest of the first [count] samples of [sound] in each channel, 0..1. */
internal fun peaks(sound: ShortBuffer, count: Int): List<Float> =
    List(CHANNELS) { channel -> (channel until count step CHANNELS).maxOfOrNull { abs(sound[it].toInt()) / 32768f } ?: 0f }

internal fun wavHeader(dataBytes: Long): ByteArray =
    ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt((dataBytes + WAV_HEADER_BYTES - 8).toInt()).put("WAVE".toByteArray())
        put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(CHANNELS.toShort())
        putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * FRAME_BYTES).putShort(FRAME_BYTES.toShort()).putShort(16)
        put("data".toByteArray()).putInt(dataBytes.toInt())
    }.array()
