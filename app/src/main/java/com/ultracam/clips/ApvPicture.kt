package com.ultracam.clips

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.ultracam.camera.HiddenApv
import com.ultracam.camera.isMedia
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

private const val PATIENCE_US = 2_000_000L

/** Selects the pictures and returns what they are. */
internal fun MediaExtractor.selectVideo(): MediaFormat? {
    val track = (0 until trackCount).firstOrNull { getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
    selectTrack(track)
    return getTrackFormat(track)
}

/**
 * The first picture of an APV clip, at least [size] wide and still in its code values, or null. Android's own way to get
 * one doesn't know APV. [wide] is for BT.2020 colours.
 */
internal fun apvPicture(context: Context, file: Uri, wide: Boolean, size: Int): Bitmap? {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    return try {
        extractor.setDataSource(context, file, null)
        val format = extractor.selectVideo()!!
        decoder = HiddenApv.decoder(context)?.let(MediaCodec::createByCodecName) ?: MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP210)
        decoder.configure(format, null, null, 0)
        decoder.start()
        val turn = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        decoder.firstPicture(extractor, wide, sideways = turn % 180 != 0, size)?.let {
            Bitmap.createBitmap(it, 0, 0, it.width, it.height, Matrix().apply { postRotate(turn.toFloat()) }, false)
        }
    } catch (e: Exception) {
        Log.w("ApvPicture", "$file has no picture", e)
        null
    } finally {
        decoder?.release()
        extractor.release()
    }
}

private fun MediaCodec.firstPicture(extractor: MediaExtractor, wide: Boolean, sideways: Boolean, size: Int): Bitmap? {
    val info = MediaCodec.BufferInfo()
    val end = System.nanoTime() / 1000 + PATIENCE_US
    var fed = 0
    while (System.nanoTime() / 1000 < end) {
        // Every APV picture stands for itself, but a decoder may keep the first one until it knows that no more follow.
        val input = if (fed < 2) dequeueInputBuffer(0) else -1
        if (input >= 0) {
            if (fed++ == 0) queueInputBuffer(input, 0, extractor.readSampleData(getInputBuffer(input)!!, 0), 0, 0)
            else queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        val output = dequeueOutputBuffer(info, 10_000)
        if (output >= 0 && info.isMedia) {
            val across = outputFormat.getInteger(if (sideways) MediaFormat.KEY_HEIGHT else MediaFormat.KEY_WIDTH)
            return p210ToBitmap(getOutputBuffer(output)!!, outputFormat, wide, (across / size).coerceAtLeast(1))
        }
    }
    return null
}

/** Every [step]th pixel. */
private fun p210ToBitmap(buffer: ByteBuffer, format: MediaFormat, wide: Boolean, step: Int): Bitmap {
    val pixels = buffer.duplicate().order(ByteOrder.nativeOrder())
    val layout = format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
    if (layout != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP210) throw IOException("Unknown layout $layout")
    val stride = format.getInteger(MediaFormat.KEY_STRIDE)
    val colours = stride * format.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
    // Whole rows, because the memory of a decoder is slow to read pixel by pixel.
    val luma = ShortArray(format.getInteger(MediaFormat.KEY_WIDTH))
    val chroma = ShortArray(luma.size)
    // The 10 bits are the highest ones of 16.
    fun Short.code() = (toInt() and 0xffff) / 64f
    val out = Bitmap.createBitmap(luma.size / step, format.getInteger(MediaFormat.KEY_HEIGHT) / step, Bitmap.Config.ARGB_8888)
    val line = IntArray(out.width)
    val redShare = if (wide) 0.2627f else 0.2126f
    val blueShare = if (wide) 0.0593f else 0.0722f
    for (row in 0 until out.height) {
        pixels.position(row * step * stride)
        pixels.asShortBuffer().get(luma)
        pixels.position(colours + row * step * stride)
        pixels.asShortBuffer().get(chroma)
        for (i in line.indices) {
            val x = i * step
            val light = (luma[x].code() - 64) / 876
            val r = light + 2 * (1 - redShare) * (chroma[x / 2 * 2 + 1].code() - 512) / 896
            val b = light + 2 * (1 - blueShare) * (chroma[x / 2 * 2].code() - 512) / 896
            val g = (light - redShare * r - blueShare * b) / (1 - redShare - blueShare)
            line[i] = (0xff shl 24) or (r.to8() shl 16) or (g.to8() shl 8) or b.to8()
        }
        out.setPixels(line, 0, line.size, 0, row, line.size, 1)
    }
    return out
}

private fun Float.to8() = (coerceIn(0f, 1f) * 255).roundToInt()
