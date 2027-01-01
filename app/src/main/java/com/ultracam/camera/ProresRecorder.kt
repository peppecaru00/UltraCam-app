package com.ultracam.camera

import android.content.Context
import android.hardware.HardwareBuffer
import android.hardware.camera2.TotalCaptureResult
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import com.ultracam.ClipRecorder
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.RecordingStats
import com.ultracam.raw.ClipFolder
import com.ultracam.raw.GapCounter
import com.ultracam.raw.Microphone
import com.ultracam.raw.recordSound
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException

/** Takes what a [RawDeveloper] developed instead of an encoder: which developer, how many pictures back, its time in System.nanoTime, how it is moved. Null, or what went wrong. */
internal typealias Packer = (developer: Long, back: Int, timeNs: Long, warp: FloatArray?) -> String?

/** ProRes 422 and 4444, for which no phone has an encoder: the graphics chip does the cosine transform, the processor packs the result. */
internal class ProresRecorder(
    private val context: Context,
    private val codec: Codec,
    private val size: FrameSize,
    private val fps: Int,
    /** Null for Rec.709. */
    private val curve: Curve?,
    newDeveloper: (Packer) -> RawDeveloper,
) : ClipRecorder {
    private inner class Clip(name: String, rotation: Int, microphone: Microphone) {
        val startedNs = System.nanoTime()
        val movie = ProresMovie(context, name, codec, size, fps, rotation, curve)
        val soundFile = File(context.getExternalFilesDir(null), "$name.wav")
        val sound = recordSound(soundFile, microphone) { loud -> _stats.update { it.copy(sound = loud) } }
        val gaps = GapCounter(fps)
        var started = false
        /** Pictures lost since the last one that was saved. */
        var lost = 0
        var added = 0
    }

    private val lock = Any()
    private var clip: Clip? = null // guarded by lock
    private val _stats = MutableStateFlow(RecordingStats())
    override val stats: StateFlow<RecordingStats> = _stats
    val developer = newDeveloper(::add)
    override val surface: Surface get() = developer.surface

    override fun start(name: String, rotationDegrees: Int, microphone: Microphone) {
        check(clip == null)
        _stats.value = RecordingStats()
        developer.begin()
        val new = Clip(name, rotationDegrees, microphone)
        synchronized(lock) { clip = new }
    }

    override fun onCaptureResult(result: TotalCaptureResult) = developer.onCaptureResult(result)

    /** On the developer's thread. */
    private fun add(developer: Long, back: Int, timeNs: Long, warp: FloatArray?): String? = synchronized(lock) {
        val clip = clip ?: return null
        if (timeNs < clip.startedNs) return null
        val missing = clip.gaps.missingBefore(timeNs)
        val steps = 1 + missing + clip.lost
        val problem = NativeDeveloper.pack(developer, back, clip.movie.clip, steps, warp)
        clip.lost = if (problem == null) 0 else steps
        if (problem == null) clip.added++
        if (problem == null && !clip.started) {
            clip.started = true
            clip.sound?.alignTo(timeNs + SystemClock.elapsedRealtimeNanos() - System.nanoTime())
        }
        count(clip, missing + if (problem == null) 0 else 1)
        return problem
    }

    /** When the storage is full the frames stand still, and the engine stops the clip. */
    private fun count(clip: Clip, lost: Int) =
        _stats.update { it.copy(frames = clip.movie.frames, dropped = it.dropped + lost, bytes = clip.movie.bytes.coerceAtLeast(it.bytes)) }

    override fun stop(): String {
        val clip = clip ?: throw IOException("Nothing was being recorded.")
        developer.finish()
        synchronized(lock) { this.clip = null }
        _stats.update { it.copy(frames = clip.added) } // the last ones are still being packed
        clip.sound?.finish(clip.gaps.stretch())
        try {
            return clip.movie.finish(clip.soundFile)
        } finally {
            clip.soundFile.delete()
            _stats.update { it.copy(sound = emptyList()) }
        }
    }

    override fun close() {
        if (clip != null) runCatching { stop() }
        developer.close()
    }
}

/** A ProRes movie in the clips' folder while it is recorded. One of [finish] and [delete] has to be called, once. */
internal class ProresMovie(private val context: Context, name: String, codec: Codec, size: FrameSize, fps: Int, rotation: Int, curve: Curve?) {
    val place = "${ClipFolder.PATH}/$name.${codec.extension}"
    private val uri = newMovie(context, name, codec, System.currentTimeMillis())
    private val file = context.contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("The clip can't be written.")

    /** For [Prores] and [NativeDeveloper.pack]. */
    val clip = Prores.open(
        file.fd, codec.prores!!, size.width, size.height, fps, rotation,
        // The same labels as in videoFormat. 2 is "not said".
        if (curve == null) intArrayOf(1, 1, 1) else intArrayOf(9, 2, 9), bytesPerSecond(codec, size, fps) / fps,
    )
    val frames get() = Prores.frames(clip)

    /** Negative when they can't be saved any more. */
    val bytes get() = Prores.bytes(clip)

    /** With the WAV file [sound] if it exists. Returns where the user finds the movie. */
    fun finish(sound: File?): String {
        val saved = file.use {
            if (sound?.exists() == true) ParcelFileDescriptor.open(sound, ParcelFileDescriptor.MODE_READ_ONLY).use { Prores.finish(clip, it.fd) } else Prores.finish(clip, -1)
        }
        if (saved) return publish(context, uri)
        context.contentResolver.delete(uri, null, null)
        throw IOException("The clip was too short to save, or the storage is full.")
    }

    fun delete() {
        file.use { Prores.finish(clip, -1) }
        context.contentResolver.delete(uri, null, null)
    }
}

/** clip.cpp */
internal object Prores {
    init {
        System.loadLibrary("ultracam")
    }

    /** [kind] is as [Codec.prores]. [colours]: primaries, transfer and matrix, as they are numbered for video. */
    external fun open(file: Int, kind: Int, width: Int, height: Int, fps: Int, rotation: Int, colours: IntArray, pictureBytes: Long): Long
    external fun frames(clip: Long): Int
    external fun bytes(clip: Long): Long

    /** Writes what is waiting, the sound from the file descriptor [wav] unless it is negative, and the index. False when there is nothing to keep. */
    external fun finish(clip: Long, wav: Int): Boolean

    /** For RAW: does the graphics chip's part. Throws IllegalStateException when the phone can't. */
    external fun newTransformer(width: Int, height: Int): Long
    external fun deleteTransformer(transformer: Long)

    /**
     * [stride] is in pixels, [left] and [top] are the first red one. [values] are the black level, what brings the others to 16 bits, 2 white
     * balance gains, the matrix to XYZ, how much brighter to show it, the light's temperature and 2 numbers for the noise as in RawLook. [map] covers all [rows] of the picture.
     */
    external fun addRaw(
        transformer: Long, clip: Long, raw: HardwareBuffer, stride: Int, rows: Int, left: Int, top: Int, values: FloatArray, map: FloatArray, mapWidth: Int, mapHeight: Int, steps: Int,
    ): String?
}
