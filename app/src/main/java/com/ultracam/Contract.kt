package com.ultracam

import android.hardware.camera2.TotalCaptureResult
import android.view.Surface
import com.ultracam.raw.Microphone
import kotlinx.coroutines.flow.StateFlow

// Shared by the camera engine, the recorders and the interface. Change it only together with all three.

/**
 * APV is 10-bit 4:2:2 with every frame complete, like ProRes, in a .mov. RAW is CinemaDNG, UCRAW our own .ucraw file.
 * The ProRes ones are in the order prores.h has.
 */
enum class Codec { H264, HEVC8, HEVC10, APV, PRORES_LT, PRORES, PRORES_HQ, PRORES_4444, PRORES_RAW, RAW, UCRAW }

/** How a UCRAW clip is made smaller. All but LOSSLESS use the phone's APV encoder. In the order they are numbered in the files. */
enum class RawCompression {
    LOSSLESS, FINE, SMALL, DENSE;

    /** Every pixel comes back as it was; [DENSE] takes longer for a smaller file. */
    val exact get() = this == LOSSLESS || this == DENSE
}

/**
 * OPTICAL moves the lens. The levels after it move and straighten the picture, by the gyroscope and, with a long lens, what that leaves over. The
 * steadier, the less of the picture is left: LIGHT shows as much as without, MEDIUM 4 % less each way and STRONG 11 %.
 */
enum class Stabilization { OFF, OPTICAL, LIGHT, MEDIUM, STRONG }

/** How light becomes code values in a 10-bit clip: two with room for grading, and REC709 as it is to look on a screen. */
enum class Curve { OLOG2, LOGC3, REC709 }

/** KELVIN uses [CameraSettings.kelvin] and [CameraSettings.tint]. */
enum class WhiteBalance { AUTO, LOCKED, DAYLIGHT, CLOUDY, TUNGSTEN, FLUORESCENT, KELVIN }

/** Drawn over the viewfinder, never into the clip. */
enum class Aid { PEAKING, FALSE_COLOUR, GRID }

/** The aids that change the picture's own colours; the interface draws the grid on top. */
val SHADED_AIDS = setOf(Aid.PEAKING, Aid.FALSE_COLOUR)

/** Values of [CameraSettings.look] that aren't the name of a LUT the user loaded. */
const val LOOK_NONE = ""
const val LOOK_REC709 = "Rec.709"

/** [equivalentMm] is the 35 mm equivalent focal length. */
data class Lens(val cameraId: String, val equivalentMm: Int, val front: Boolean)

data class FrameSize(val width: Int, val height: Int)

/** What the selected lens can do with the selected codec. */
data class LensCaps(
    val codecs: List<Codec>,
    val sizes: List<FrameSize>,
    val frameRates: List<Int>,
    val isoRange: IntRange,
    /** Those with the least noise for the light they need. */
    val bestIsos: List<Int>,
    val shutterRangeNs: LongRange,
    /** Closest focus in dioptres; 0 means the lens has fixed focus. */
    val nearestFocus: Float,
    /** What can be chosen at the current settings, and which of them is used. */
    val stabilizations: List<Stabilization>,
    val stabilization: Stabilization,
    /** What can be chosen with the selected codec, empty when there is no choice, and which log curve is used, null for Rec.709. */
    val curves: List<Curve>,
    val curve: Curve?,
    /** What can be chosen for UCRAW, empty when there is no choice, and which of them is used. */
    val compressions: List<RawCompression> = emptyList(),
    val compression: RawCompression = RawCompression.LOSSLESS,
    /** Whether the sensor is read with two gains at once (DCG) at the current settings, for cleaner shadows. */
    val dualGain: Boolean = false,
    /** Whether [CameraSettings.dualGain] makes a difference at the current settings. */
    val offersDualGain: Boolean = false,
    /** What can be chosen at the current settings, empty when there is no choice, and which of them is used. 0 leaves all noise in. */
    val noiseReductions: List<Int> = emptyList(),
    val noiseReduction: Int = 0,
    /** What this lens has with any codec, so that a menu can keep the place of what can't be chosen now. */
    val everySize: List<FrameSize> = sizes,
    val everyFrameRate: List<Int> = frameRates,
    val hasTorch: Boolean = false,
    /** Whether [CameraSettings.look] has an effect at the current settings. Otherwise the clip is Rec.709 already. */
    val hasLook: Boolean = false,
    /** The look that goes into the clip, see [CameraSettings.burn]. Null when the clip stays as it is without one. */
    val burnt: String? = null,
    /** The curve of the viewfinder's picture. The interface has to turn a log one into a look; REC709 and null show right by themselves. */
    val viewCurve: Curve? = null,
    /** The value, 0..1, of white in the viewfinder's log picture where the sensor can't tell anything brighter apart; 1 without log. */
    val clipCode: Float = 1f,
    /** Null when the camera can't be told a colour temperature. */
    val kelvinRange: IntRange? = null,
    /** Stops that automatic exposure can be made darker or brighter, none with [CameraSettings.pro]. */
    val evRange: ClosedFloatingPointRange<Float> = 0f..0f,
    /** Whom focus can follow with this lens, empty when it finds nobody, and which of them is used. */
    val follows: List<Follow> = emptyList(),
    val follow: Follow = Follow.OFF,
    /** Where automatic focus looks, [FocusArea.AUTO] when this lens has none. */
    val area: FocusArea = FocusArea.AUTO,
)

/** Where automatic focus looks: anywhere and for people, or always in the middle or at [CameraSettings.spot], whatever is there. */
enum class FocusArea { AUTO, CENTRE, SPOT }

/**
 * What the clip hears. STEREO is both microphones an app can have, cleaned by the phone, and RAW the same two untouched, which is a lot quieter.
 * TOP and BOTTOM put one of them on both sides. The phone keeps its other two for apps of its maker.
 */
enum class Microphones { STEREO, RAW, TOP, BOTTOM }

/** While the finer one can't be seen, the next one takes its place. */
enum class Follow { OFF, EYES, FACE, HEAD }

/** A null exposure or focus value means automatic. */
data class CameraSettings(
    val lens: Lens,
    val codec: Codec,
    val size: FrameSize,
    val fps: Int,
    /** Mostly a multiple of the sensor's own number, as a light meter would call it: a log picture is exposed darker. */
    val iso: Int? = null,
    val shutterNs: Long? = null,
    /** Dioptres: 0 is infinity. */
    val focus: Float? = null,
    val whiteBalance: WhiteBalance = WhiteBalance.AUTO,
    /** Remembered while the lens or the codec can't do it, see [LensCaps.stabilization]. */
    val stabilization: Stabilization = Stabilization.OPTICAL,
    /** Remembered while the lens or the codec can't do it, see [LensCaps.curve]. */
    val curve: Curve = Curve.OLOG2,
    /** What a log picture looks like in the viewfinder, where [LensCaps.hasLook]: one of the two above or a LUT's name. In the clip only with [burn]. */
    val look: String = LOOK_REC709,
    /** Without [pro] only: this many stops brighter. */
    val ev: Float = 0f,
    val kelvin: Int = 5600,
    /** -50 (green) to 50 (magenta). */
    val tint: Int = 0,
    /** What automatic focus keeps sharp of the nearest or the touched person. Remembered while the lens can't do it, see [LensCaps.follow]. */
    val follow: Follow = Follow.EYES,
    val aids: Set<Aid> = emptySet(),
    /** Remembered while the codec or the phone can't do it, see [LensCaps.compression]. */
    val compression: RawCompression = RawCompression.LOSSLESS,
    /** Read the sensor with two gains at once (DCG) where that works, see [LensCaps.dualGain]. */
    val dualGain: Boolean = true,
    /** How strongly noise is taken out of the clip, from 0, not at all, to 3. Remembered while it can't be done, see [LensCaps.noiseReduction]. */
    val noiseReduction: Int = 2,
    /** Off, the camera decides everything but size, frame rate and codec, and makes clips that play everywhere. */
    val pro: Boolean = true,
    /** Remembered while focus is set by hand or fixed, see [LensCaps.area]. */
    val area: FocusArea = FocusArea.AUTO,
    val spot: Spot = Spot(0.5f, 0.5f),
    /** The phone's lamp. Never on when the app starts, see [LensCaps.hasTorch]. */
    val torch: Boolean = false,
    /** [noiseReduction] without PRO, where a clean picture counts more than an untouched one. */
    val noiseReductionNormal: Int = 3,
    /** The ISO dial runs smoothly through every value instead of from one classic number to the next. */
    val isoSmooth: Boolean = false,
    /** With [pro] only. */
    val microphones: Microphones = Microphones.STEREO,
    /** The clip gets the [look] too and is in Rec.709 then. Remembered while there is none, see [LensCaps.burnt]. */
    val burn: Boolean = false,
)

/** Values the sensor really used, read from capture results a few times a second. */
data class LiveReadout(val iso: Int, val shutterNs: Long, val focus: Float)

/** A place in the viewfinder as it lies on the screen, 0..1 from its top left corner. */
data class Spot(val x: Float, val y: Float)

/** The face of someone in the picture, or their head from behind. Focus is on the [followed] one, [at] what has to be sharp of them, and [eye] if that is an eye. */
data class Face(val topLeft: Spot, val bottomRight: Spot, val at: Spot, val followed: Boolean, val eye: Spot? = null)

enum class Sharpness { SEARCHING, SHARP, BLURRED }

/**
 * The touched spot. On a face it moves along with the face. [sharpness] is null when focus is set by hand, so that only
 * the light is measured there. [locked] keeps focus and exposure as they are, whatever happens at the spot. While nothing is
 * touched it is where focus [stays] by [LensCaps.area], and light is measured in the whole picture.
 */
data class Target(val at: Spot, val sharpness: Sharpness?, val locked: Boolean, val stays: Boolean = false)

data class RecordingStats(
    val frames: Int = 0,
    val dropped: Int = 0,
    val bytes: Long = 0,
    /** The loudest moment of the last bit of sound in each channel, 0..1. */
    val sound: List<Float> = emptyList(),
)

/** How far the picture is zoomed, in the millimetres of [Lens.equivalentMm], and how far it can be. At their own number the [lenses] show all they have. */
data class Zoom(val mm: Float, val range: ClosedFloatingPointRange<Float>, val lenses: List<Lens>)

enum class Phase { STARTING, READY, RECORDING, SAVING, FAILED }

data class CameraState(
    val phase: Phase = Phase.STARTING,
    val lenses: List<Lens> = emptyList(),
    val caps: LensCaps? = null,
    val settings: CameraSettings? = null,
    /** Only without PRO: [CameraSettings.lens] follows it then, also while recording. */
    val zoom: Zoom? = null,
    val live: LiveReadout? = null,
    val faces: List<Face> = emptyList(),
    val target: Target? = null,
    val stats: RecordingStats = RecordingStats(),
    val recordingSinceMs: Long = 0,
    /** Seconds of recording that still fit, at the current settings. */
    val secondsLeft: Long = 0,
    /** Where the last clip went, for example "DCIM/UltraCam/UC_20261223_224501.mp4". */
    val lastClip: String? = null,
    /** Plain-language problem to show the user; null when there is none. */
    val message: String? = null,
)

/** The interface talks to the camera only through this. All calls are made on the main thread and return at once. */
interface CameraController {
    val state: StateFlow<CameraState>

    /** Size the preview surface buffer should have for the current settings, in sensor orientation (landscape). */
    val previewSize: StateFlow<FrameSize?>

    /** It gets a picture in [LensCaps.viewCurve] with Rec.709 colours. A surface can't be swapped while recording. */
    fun attachPreview(surface: Surface)

    /**
     * How many times brighter to show the picture that follows the one of [timestampNs]. The camera only says along with a
     * picture how much of its gain it left out, and until the curve fits again the viewfinder would flicker.
     */
    fun missingGain(timestampNs: Long): Float
    fun detachPreview()

    /** [RecordingStats.sound] at this very moment, which is newer than [state] and can be asked for with every picture of the screen. */
    fun sound(): List<Float>

    /**
     * Ignored while recording for lens, codec, size, frame rate, curve, compression, stabilization, PRO and a look that goes into the clip; the other values apply live.
     * Turning PRO on or off brings back what was set there last.
     */
    fun update(change: (CameraSettings) -> CameraSettings)

    /** Zooms to [mm], see [CameraState.zoom], also while recording. Saying again where it is makes it ready for more, so a touch should do that. */
    fun zoom(mm: Float)

    /**
     * Focuses on [spot], measures the light there and stays with it, also while recording. With [lock], focus and exposure
     * freeze as soon as the picture is sharp there. Null goes back to automatic. Changing the lens does that too, but not by [zoom].
     */
    fun focusAt(spot: Spot?, lock: Boolean = false)

    /** [deviceRotation] is how far the phone is turned from portrait: 0, 90, 180 or 270 degrees clockwise. */
    fun startRecording(deviceRotation: Int)
    fun stopRecording()
    fun dismissMessage()
}

/**
 * Turns camera frames into one clip. Created with the camera session, used for any number of clips, closed with it.
 * start, stop and close are called on the camera thread; start and stop may throw IOException with a readable message.
 */
interface ClipRecorder : AutoCloseable {
    /** Camera output for this recorder; valid from construction until [close]. */
    val surface: Surface
    val stats: StateFlow<RecordingStats>

    /** [name] has no extension. [rotationDegrees] is the clockwise turn that makes the picture upright. */
    fun start(name: String, rotationDegrees: Int, microphone: Microphone)

    /** Metadata of every frame, also of those not sent to [surface]. */
    fun onCaptureResult(result: TotalCaptureResult) {}

    /** Finishes the file and returns where it is, relative to shared storage. */
    fun stop(): String
}
