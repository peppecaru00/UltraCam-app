package com.ultracam.clips

import android.graphics.Bitmap
import android.net.Uri
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LOOK_REC709
import kotlinx.coroutines.flow.StateFlow

// Shared by the gallery and what works behind it.

enum class ClipKind { MOVIE, UCRAW, CINEMADNG }

/** One recording in DCIM/UltraCam. [file] is a folder for CinemaDNG. */
data class Clip(val file: Uri, val name: String, val kind: ClipKind, val takenMs: Long, /** Null when only counting would tell. */ val bytes: Long?) {
    /** Movies have no label for this curve. */
    val isLogC3 get() = name.substringBeforeLast('.').endsWith("_LogC3")
    /** Of a movie that is in one. */
    val log get() = if (isLogC3) Curve.LOGC3 else Curve.OLOG2
}

/** What only opening a clip tells. [width] and [height] are as it is shown, so already turned. */
class ClipDetails(
    val width: Int,
    val height: Int,
    val fps: Int,
    val durationMs: Long,
    /** Such as "APV LogC3". */
    val format: String,
    val picture: Bitmap?,
    /** A movie in a log curve, which can be exported with a look. */
    val log: Boolean = false,
)

/** None of the functions may be called on the main thread. */
interface Clips {
    /** Newest first. Without the folder's approval only the movies this installation recorded. */
    fun list(): List<Clip>

    /** With a picture about [widthPx] wide. Null when the clip can't be read. */
    fun details(clip: Clip, widthPx: Int): ClipDetails?

    /** For good. Returns those that couldn't be deleted. */
    fun delete(clips: List<Clip>): List<Clip>
}

/** Plays a clip Android can't play, UCRAW or ProRes, with its sound and as many pictures as the phone can unpack. Used on the main thread. */
interface RawPlayer : AutoCloseable {
    /** The newest picture, upright. */
    val picture: StateFlow<Bitmap?>
    /** What the picture still needs a look for. Null when it is ready to be seen. */
    val curve: Curve?
    val durationMs: Long
    /** Changes while it plays. */
    val positionMs: Long
    /** Starts over at the end. */
    var playing: Boolean
    var muted: Boolean
    fun seekTo(positionMs: Long)
}

/**
 * [codec] RAW makes a CinemaDNG folder, to which only the first two apply. [look] is burnt into log colours and makes the movie
 * Rec.709; with LOOK_NONE it stays log. H.264 always needs one.
 */
data class ExportSettings(
    val codec: Codec = Codec.HEVC10,
    /** Pictures to keep; null is the whole clip. */
    val trimMs: LongRange? = null,
    val curve: Curve = Curve.LOGC3,
    val look: String = LOOK_REC709,
    /** Half the width and height. */
    val half: Boolean = false,
    /** Stops. */
    val ev: Float = 0f,
    /** Null leaves the white balance as recorded. */
    val kelvin: Int? = null,
    /** -50 (green) to 50 (magenta), only with [kelvin]. */
    val tint: Int = 0,
)

enum class ExportPhase { WAITING, RUNNING, DONE, FAILED, CANCELLED }

data class ExportTask(
    val id: Int,
    val clip: Clip,
    val settings: ExportSettings,
    val phase: ExportPhase = ExportPhase.WAITING,
    /** 0..1 */
    val progress: Float = 0f,
    /** Null until it can be guessed. */
    val secondsLeft: Int? = null,
    /** Where it went when it is done, for example "DCIM/UltraCam/UC_20261224_120000", or what went wrong in a sentence for the user. */
    val result: String? = null,
)

/** One export at a time, in order, also while the app is in the background. They wait while a clip is being recorded. */
interface Exports {
    val tasks: StateFlow<List<ExportTask>>

    /** Only UCRAW clips and movies in a log curve. */
    fun add(clips: List<Clip>, settings: ExportSettings)

    /** Also removes what it had written. */
    fun cancel(id: Int)

    /** The same export again, at the end of the queue. */
    fun repeat(id: Int)

    /** Forgets all that are done, failed or cancelled. Their files stay. */
    fun clearFinished()
}
