package com.ultracam.clips

import android.content.Context
import android.os.Environment
import android.util.Log
import com.ultracam.raw.ClipFolder
import com.ultracam.raw.motionFrom
import com.ultracam.raw.wavHeader
import com.ultracam.raw.writeMotion
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

private const val WRITERS = 4

/**
 * Makes the folder that CinemaDNG recording would have made. Returns where the user finds it. [step] is called before
 * every frame with how many are done, and may wait or throw.
 * shortcut: the frames of a trimmed clip keep their time codes, while its sound starts at 0. Write new ones if an editor minds.
 */
internal fun exportDng(context: Context, source: RawSource, clip: Clip, frames: IntRange, step: (done: Int) -> Unit): String {
    if (!ClipFolder.approved(context)) throw IOException("CinemaDNG needs your OK for the folder ${ClipFolder.PATH}.")
    val storage = Environment.getExternalStorageDirectory()
    val plain = clip.name.substringBeforeLast('.')
    val name = generateSequence(1) { it + 1 }.map { if (it == 1) plain else "${plain}_$it" }.first { !File(storage, "${ClipFolder.PATH}/$it").exists() }
    val folder = File(storage, "${ClipFolder.PATH}/$name")
    if (!folder.mkdirs()) throw IOException("The folder $name can't be created.")
    val writers = Executors.newFixedThreadPool(WRITERS)
    try {
        try {
            ClipFolder.create(context, ".nomedia", clip = name)
        } catch (e: Exception) {
            Log.w("DngExport", "The frames will show up in the gallery", e)
        }
        val busy = ArrayDeque<Future<*>>()
        fun finishOne() = try {
            busy.removeFirst().get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        for (frame in frames) {
            step((frame - frames.first - busy.size).coerceAtLeast(0))
            if (busy.size == WRITERS * 2) finishOne()
            busy += writers.submit { source.reader.writeDng(frame, File(folder, "%s_%06d.dng".format(Locale.ROOT, name, frame - frames.first))) }
        }
        while (busy.isNotEmpty()) finishOne()
        if (source.samples != null) writeSound(context, source, name, frames)
        source.motion()?.let { writeMotion(context, name, motionFrom(it, frames.first.toDouble() / source.first.fps)) }
        return "${ClipFolder.PATH}/$name"
    } catch (e: Throwable) {
        writers.shutdownNow()
        writers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
        ClipFolder.delete(context, name)
        throw e
    } finally {
        writers.shutdown()
    }
}

private fun writeSound(context: Context, source: RawSource, name: String, frames: IntRange) {
    val fps = source.first.fps
    val first = frames.first * SAMPLE_RATE.toLong() / fps
    val recorded = source.samples!!.run { last + 1 - this.first } / SAMPLE_BYTES
    val end = ((frames.last + 1) * SAMPLE_RATE.toLong() / fps).coerceAtMost(recorded)
    if (end <= first) return
    context.contentResolver.openOutputStream(ClipFolder.create(context, "$name.wav", clip = name))!!.use { out ->
        out.write(wavHeader((end - first) * SAMPLE_BYTES))
        val block = ByteBuffer.allocate(1 shl 18)
        var at = first
        while (at < end) {
            block.clear().limit(block.capacity().toLong().coerceAtMost((end - at) * SAMPLE_BYTES).toInt())
            val bytes = source.readSound(at, block)
            if (bytes == 0) throw IOException("The sound is damaged.")
            out.write(block.array(), 0, bytes)
            at += bytes / SAMPLE_BYTES
        }
    }
}
