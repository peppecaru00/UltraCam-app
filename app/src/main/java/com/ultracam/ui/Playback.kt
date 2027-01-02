package com.ultracam.ui

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.ultracam.Curve
import com.ultracam.camera.HiddenApv
import com.ultracam.camera.isOLog2
import com.ultracam.clips.Clip
import com.ultracam.clips.RawPlayer

/** What the controls need of whatever plays a clip. Used on the main thread. */
interface Playback : AutoCloseable {
    val positionMs: Long
    /** 0 while the clip isn't open yet. */
    val durationMs: Long
    var playing: Boolean
    var muted: Boolean
    fun seekTo(positionMs: Long)
    /** Between the first and the last [seekTo] of a finger on the slider. */
    fun scrub(on: Boolean)
}

class RawPlayback(val raw: RawPlayer) : Playback {
    override val positionMs by raw::positionMs
    override val durationMs by raw::durationMs
    override var playing by raw::playing
    override var muted by raw::muted
    private var goesOn = false

    override fun seekTo(positionMs: Long) = raw.seekTo(positionMs)

    override fun scrub(on: Boolean) {
        if (on) goesOn = playing
        playing = !on && goesOn
    }

    override fun close() = raw.close()
}

@OptIn(UnstableApi::class)
class MoviePlayback(context: Context, private val clip: Clip) : Playback {
    val player: ExoPlayer = ExoPlayer.Builder(
        context, DefaultRenderersFactory(context).setMediaCodecSelector { mime, secure, tunneling -> decoders(context, mime, secure, tunneling) }.setEnableDecoderFallback(true),
    ).build()

    /** The clip is open far enough to know its [curve]. */
    var known by mutableStateOf(false)
        private set
    /** Null for a clip that isn't log, which players show right by themselves. */
    var curve by mutableStateOf<Curve?>(null)
        private set
    /** Only a SurfaceView shows it right. */
    var hdr by mutableStateOf(false)
        private set
    var size by mutableStateOf<VideoSize?>(null)
        private set
    /** There is a picture on the screen. */
    var visible by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    init {
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.let { // tracks tell before the decoder does
                    curve = curveOf(it.getTrackFormat(0).colorInfo)
                    hdr = ColorInfo.isTransferHdr(it.getTrackFormat(0).colorInfo)
                    known = true
                }
                size = p.videoSize.takeIf { it.height > 0 } ?: size
                failed = p.playerError != null
            }

            override fun onRenderedFirstFrame() {
                visible = true
            }
        })
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.setMediaItem(MediaItem.fromUri(clip.file))
        player.prepare()
    }

    override val positionMs get() = player.currentPosition
    override val durationMs get() = player.duration.coerceAtLeast(0)
    override var playing
        get() = player.playWhenReady && !failed
        set(on) {
            player.playWhenReady = on
            player.prepare() // after an error it stands still until then
        }

    override var muted
        get() = player.volume == 0f
        set(on) { player.volume = if (on) 0f else 1f }

    override fun seekTo(positionMs: Long) = player.seekTo(positionMs)

    override fun scrub(on: Boolean) {
        player.isScrubbingModeEnabled = on
    }

    override fun close() = player.release()

    private fun curveOf(colours: ColorInfo?) = when {
        clip.isLogC3 -> Curve.LOGC3
        isOLog2(colours) -> Curve.OLOG2
        else -> null
    }
}

/** The phone's hardware APV decoder first: the listed one is software and manages 9 pictures a second. */
@OptIn(UnstableApi::class)
private fun decoders(context: Context, mime: String, secure: Boolean, tunneling: Boolean): List<MediaCodecInfo> {
    val listed = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
    val hidden = (if (mime == MimeTypes.VIDEO_APV) HiddenApv.decoder(context) else null) ?: return listed
    return listOf(MediaCodecInfo.newInstance(hidden, mime, mime, listed.firstOrNull()?.capabilities, true, false, true, false, false)) + listed
}
