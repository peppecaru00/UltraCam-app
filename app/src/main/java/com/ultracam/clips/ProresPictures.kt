package com.ultracam.clips

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.camera.prores
import com.ultracam.camera.record
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** The pictures of a ProRes clip, large ones at half their size. */
internal class ProresPictures private constructor(private val clip: Clip, private val file: ParcelFileDescriptor, private val native: Long) : Pictures {
    private val facts = ProresReader.facts(native)
    private val sideways = facts[2] % 180 != 0
    /** As it is shown, so already turned. */
    val width = facts[if (sideways) 1 else 0]
    val height = facts[if (sideways) 0 else 1]
    override val fps = facts[3]
    /** As it is in the file. */
    val stored = FrameSize(facts[0], facts[1])
    val rotation = facts[2]
    val codec = Codec.entries.first { it.prores == facts[4] }
    override val frames = facts[5]
    override val durationMs = facts[6].toLong()

    /** RAW is shown as if it had been recorded in O-Log2, so that it takes the same looks. */
    override val curve = if (codec == Codec.PRORES_RAW) Curve.OLOG2 else if (facts[9] == 0) null else if (clip.isLogC3) Curve.LOGC3 else Curve.OLOG2
    // The phone slows its processor down until each picture only just gets ready in time. Skipping the ones that don't would keep it that slow.
    override val late = 2

    override fun frameAt(positionMs: Long) = ProresReader.frameAt(native, positionMs)

    override fun screenPicture(): Pair<HardwareBuffer, Bitmap> {
        val buffer = HardwareBuffer.create(facts[7], facts[8], HardwareBuffer.RGBA_8888, 1, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_WRITE_OFTEN or HardwareBuffer.USAGE_CPU_READ_OFTEN)
        return buffer to checkNotNull(Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)))
    }

    override fun draw(frame: Int, into: HardwareBuffer) = check(ProresReader.draw(native, frame, into)) { "damaged" }

    /** Not for RAW: Player::values in player.h. [into] is a direct buffer with 4 bytes for each pixel. */
    fun values(frame: Int, into: ByteBuffer) {
        if (!ProresReader.values(native, frame, into)) throw IOException("A picture of the clip is damaged.")
    }

    fun timeUs(frame: Int) = ProresReader.timeOf(native, frame)

    val hasSound get() = ProresReader.sound(native)[0] > 0

    /** Fills [into] with sound from sample [first] on, 16-bit stereo at 48 kHz. Returns how many bytes there were. */
    fun readSound(first: Long, into: ByteBuffer): Int {
        val (at, samples) = ProresReader.sound(native)
        into.limit(into.position() + into.remaining().toLong().coerceAtMost(((samples - first) * SAMPLE_BYTES).coerceAtLeast(0)).toInt())
        val before = into.position()
        val channel = FileInputStream(file.fileDescriptor).channel // Closing it would close the file, so it stays open.
        while (into.hasRemaining()) if (channel.read(into, at + first * SAMPLE_BYTES + into.position() - before) < 0) break
        return into.position() - before
    }

    @OptIn(UnstableApi::class)
    override fun sound(context: Context) =
        if (facts[10] == 0) null else ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context)).createMediaSource(MediaItem.fromUri(clip.file))

    override fun close() {
        ProresReader.close(native)
        file.close()
    }

    companion object {
        /** Null when the clip isn't ProRes. */
        fun open(context: Context, clip: Clip): ProresPictures? {
            if (!clip.name.endsWith(".mov", ignoreCase = true)) return null
            val file = context.contentResolver.openFileDescriptor(clip.file, "r") ?: return null
            val native = ProresReader.open(file.fd, CURVE)
            if (native != 0L) return ProresPictures(clip, file, native)
            file.close()
            return null
        }
    }
}

/** What Player::CURVE in player.h describes. */
private val CURVE = FloatArray(11 * 32 + 1) { Curve.OLOG2.record(Float.fromBits(0x3c800000 + (it shl 18)) - 0.0625).toFloat() }

/** player.cpp */
private object ProresReader {
    init {
        System.loadLibrary("ultracam")
    }

    external fun open(file: Int, curve: FloatArray): Long
    external fun facts(player: Long): IntArray
    external fun frameAt(player: Long, ms: Long): Int
    external fun draw(player: Long, frame: Int, into: HardwareBuffer): Boolean
    external fun values(player: Long, frame: Int, into: ByteBuffer): Boolean
    external fun timeOf(player: Long, frame: Int): Long
    external fun sound(player: Long): LongArray
    external fun close(player: Long)
}
