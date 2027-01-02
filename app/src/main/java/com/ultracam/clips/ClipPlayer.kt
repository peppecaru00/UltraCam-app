package com.ultracam.clips

import android.content.Context
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Process
import android.util.Log
import android.view.Choreographer
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.FileDescriptorDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import com.ultracam.Curve
import com.ultracam.camera.Layout
import com.ultracam.ui.lutsOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

/** One is on the screen, one on its way there and one being filled. */
private const val PICTURES = 3

/** What a [ClipPlayer] shows. [draw] and [close] are for one thread, which doesn't have to be the one that made it. */
internal interface Pictures : AutoCloseable {
    val fps: Int
    val frames: Int
    val durationMs: Long
    /** As in [RawPlayer]. */
    val curve: Curve?
    /** With more pictures than this to catch up on, it goes on where the sound is. */
    val late: Int
    fun frameAt(positionMs: Long): Int
    /** A buffer for [draw] and the bitmap that shows what is in it. */
    fun screenPicture(): Pair<HardwareBuffer, Bitmap>
    fun draw(frame: Int, into: HardwareBuffer)
    fun sound(context: Context): MediaSource?
}

/** Throws an IOException with a sentence for the user. Not on the main thread; what it returns is for the main thread. */
fun openRaw(context: Context, clip: Clip): RawPlayer = ClipPlayer(context.applicationContext, UcrawPictures(context, clip))

/** As [openRaw], but null when the clip isn't ProRes. */
fun openProres(context: Context, clip: Clip): RawPlayer? = ProresPictures.open(context, clip)?.let { ClipPlayer(context.applicationContext, it) }

/** Faster clips leave pictures out, which the phone couldn't unpack in time. */
private const val SHOWN_FPS = 30

private fun strideOf(fps: Int) = (fps + SHOWN_FPS - 1) / SHOWN_FPS

private class UcrawPictures(context: Context, private val clip: Clip) : Pictures {
    private val source = RawSource(context, clip)
    override val fps = source.first.fps
    override val frames = source.reader.frames
    override val durationMs = frames * 1000L / fps
    override val curve = null
    override val late = 12
    private val painter = try {
        FrameDeveloper(source.first, ExportSettings(), Layout.RGBA, lutsOf(context), 2)
    } catch (e: Exception) {
        source.close()
        throw e
    }
    private val reader = ReadAhead(source, frames - 1, strideOf(fps))

    override fun frameAt(positionMs: Long) = (positionMs * fps / 1000).toInt()

    override fun screenPicture() = painter.screenPicture()

    override fun draw(frame: Int, into: HardwareBuffer) {
        val raw = reader.get(frame)
        painter.develop(raw.pixels, raw.about, into)
        reader.done(raw)
    }

    @OptIn(UnstableApi::class)
    override fun sound(context: Context) = source.reader.sound?.let { sound ->
        ProgressiveMediaSource.Factory(DataSource.Factory { FileDescriptorDataSource(source.soundDescriptor, sound.first, sound.last + 1 - sound.first) })
            .createMediaSource(MediaItem.fromUri(clip.file))
    }

    override fun close() {
        reader.close()
        painter.close()
        source.close()
    }
}

/** The sound sets the pace, and a thread of its own draws the pictures that belong to it. */
@OptIn(UnstableApi::class, ExperimentalApi::class)
private class ClipPlayer(private val context: Context, private val source: Pictures) : RawPlayer {
    override val durationMs = source.durationMs
    override val curve = source.curve

    private val _picture = MutableStateFlow<Bitmap?>(null)
    override val picture: StateFlow<Bitmap?> = _picture

    private val lock = Object()
    private var wanted = 0 // guarded by lock, -1 when it is over
    private var running = false // guarded by lock
    private val stride = strideOf(source.fps)

    private val worker = thread(name = "clip player") {
        Process.setThreadPriority(Process.THREAD_PRIORITY_VIDEO)
        val pictures = List(PICTURES) { source.screenPicture() }
        var shown = -1
        var next = 0
        while (true) {
            val frame = synchronized(lock) {
                while (wanted == shown || running && wanted in shown until shown + stride) lock.wait()
                if (running && wanted - shown in stride..source.late * stride) shown + stride else wanted
            }
            if (frame < 0) break
            shown = frame
            val (buffer, bitmap) = pictures[next]
            try {
                source.draw(frame, buffer)
            } catch (e: Exception) {
                Log.e("ClipPlayer", "Frame $frame", e) // The others may be fine.
                continue
            }
            next = (next + 1) % PICTURES
            _picture.value = bitmap
        }
        pictures.forEach { (buffer, _) -> buffer.close() }
        source.close()
    }

    /** Made on first use, because it belongs to the thread that made it. */
    private val clock: ExoPlayer by lazy {
        // Otherwise it only looks at the clock four times a second when there is nothing but sound.
        ExoPlayer.Builder(context).experimentalSetDynamicSchedulingEnabled(false).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setMediaSource(source.sound(context) ?: SilenceMediaSource(durationMs * 1000))
            prepare()
        }
    }

    private val everyRefresh = object : Choreographer.FrameCallback {
        override fun doFrame(timeNs: Long) {
            showNow()
            if (playing) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun showNow() = synchronized(lock) {
        wanted = source.frameAt(positionMs).coerceIn(0, source.frames - 1)
        running = playing
        lock.notify()
    }

    override val positionMs get() = clock.currentPosition.coerceIn(0, durationMs)

    override var playing
        get() = clock.playWhenReady && clock.playbackState != Player.STATE_ENDED
        set(value) {
            if (value && clock.playbackState == Player.STATE_ENDED) clock.seekTo(0)
            clock.playWhenReady = value
            Choreographer.getInstance().removeFrameCallback(everyRefresh)
            if (value) Choreographer.getInstance().postFrameCallback(everyRefresh) else showNow()
        }

    override var muted
        get() = clock.volume == 0f
        set(on) { clock.volume = if (on) 0f else 1f }

    override fun seekTo(positionMs: Long) {
        clock.seekTo(positionMs)
        showNow()
    }

    override fun close() {
        Choreographer.getInstance().removeFrameCallback(everyRefresh)
        clock.release()
        synchronized(lock) {
            wanted = -1
            lock.notify()
        }
    }
}
