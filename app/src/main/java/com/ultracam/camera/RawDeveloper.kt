package com.ultracam.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.LensShadingMap
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.look.TABLE_POINTS
import com.ultracam.look.lookTable
import com.ultracam.look.rec709Table
import com.ultracam.raw.FrameMatcher
import com.ultracam.raw.calibrations
import com.ultracam.raw.cfaPattern
import com.ultracam.raw.cropTop
import com.ultracam.raw.rawWhite
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

private const val TAG = "RawDeveloper"

/** How wide the pictures are that two lenses are compared by. */
private const val SMALL = 240

/** HardwareBuffer.YCBCR_P210: 10-bit 4:2:2. Named by Android from version 15 on. */
internal const val P210 = 60

/** The camera's largest picture straight from the sensor. */
internal fun rawSize(c: CameraCharacteristics, format: Int): FrameSize? =
    c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(format)
        ?.maxByOrNull { it.width.toLong() * it.height }?.let { FrameSize(it.width, it.height) }

/**
 * What a grey surface looks like to the sensor: red, green, blue. When the white balance is set by hand the camera may
 * go on reporting its own guess, so then it comes from the gains it really uses.
 */
internal fun greyPoint(result: CaptureResult): DoubleArray? {
    val gains = result[CaptureResult.COLOR_CORRECTION_GAINS].takeIf { result[CaptureResult.CONTROL_AWB_MODE] == CameraMetadata.CONTROL_AWB_MODE_OFF }
    return if (gains != null) doubleArrayOf((gains.greenEven / gains.red).toDouble(), 1.0, (gains.greenEven / gains.blue).toDouble())
    else result[CaptureResult.SENSOR_NEUTRAL_COLOR_POINT]?.let { grey -> DoubleArray(3) { grey[it].toDouble() } }
}

/** What a request asked for besides what the camera understands. It comes back with the picture. */
internal class Asked(
    val focus: Int,
    val exposure: Exposure,
    /** How much brighter we make the picture than the camera was told. */
    val lift: Float,
    /** The viewfinder's curve. */
    val view: Curve?,
    /** The [cameraLift] that curve is made for. */
    val expected: Float,
    /** Its RAW picture, if it has one, isn't for the clip but only for [Highlights] or the viewfinder. */
    val probe: Boolean,
    /** The viewfinder's picture is developed from RAW, too, see [RawView]. */
    val fromRaw: Boolean = false,
    /** Whether the sensor got more gain than the highlights could need, because there were none, see [LensInfo.sensorIso]. */
    val raised: Boolean = false,
)

internal val CaptureResult.asked get() = request.tag as? Asked

private val DRC_GAIN = CaptureResult.Key("com.qti.stats_control.drc_gain", FloatArray::class.java)

/**
 * How many times brighter a RAW picture has to be made, which is what keeps its highlights. Only a part of it is our own
 * doing, see [cameraLift].
 */
internal fun lift(result: CaptureResult): Float = cameraLift(result) * (result.asked?.lift ?: 1f)

/**
 * With two gains this phone leaves the sensor at its lowest one up to about ISO 800 and only says here what is missing
 * for the ISO that was asked for. Automatic exposure reports a factor too, but its ISO is the one the sensor really has.
 */
internal fun cameraLift(result: CaptureResult): Float =
    if (result[CaptureResult.CONTROL_AE_MODE] != CameraMetadata.CONTROL_AE_MODE_OFF) 1f
    else runCatching { result[DRC_GAIN] }.getOrNull()?.firstOrNull()?.coerceAtLeast(1f) ?: 1f // other makers' phones don't know the name

/** How a picture's values vary, measured by its gain or else as Android says, see [sensorNoise]. */
internal fun noise(result: CaptureResult, at: (Double) -> Pair<Double, Double>?) =
    result[CaptureResult.SENSOR_SENSITIVITY]?.let { at(it / cameraLift(result).toDouble()) } ?: result[CaptureResult.SENSOR_NOISE_PROFILE]?.let { it[it.size / 2] }?.let { it.first to it.second }

private val OPPO_MATRIX = CaptureResult.Key("com.oplus.custom.ccm", ByteArray::class.java)

/** While recording, so many pictures come to one for [Highlights]. */
internal const val PROBE_EVERY = 8

/**
 * What the viewfinder can't tell of a RAW picture, see [viewPeak]: the share of it, 0..1, where the sensor has hardly any room left, and how
 * much of its range the picture uses, 0..1, but for a single place that may be a faulty pixel. [moved] is how far the phone's turning moved the picture while it
 * could have been exposed at most, as a share of its width; null if nobody knows.
 */
internal class Highlights(val full: Float, val top: Float, val moved: Float? = null)

/** Only the first [rows] are filled, with values of [bits] bits. */
internal fun highlights(raw: Image, rows: Int, bits: Int, moved: Float? = null) =
    raw.planes[0].run { highlights(buffer.order(ByteOrder.nativeOrder()), rowStride, raw.format == ImageFormat.RAW10, raw.width, rows, bits, moved) }

/** Of every 64th place it takes the brightest of the 2 x 2 colours there. [packed]: four pixels in five bytes, their upper eight bits first. */
internal fun highlights(bytes: ByteBuffer, rowStride: Int, packed: Boolean, width: Int, rows: Int, bits: Int, moved: Float? = null): Highlights {
    val limit = (64 + 0.85 * (1023 - 64)).toInt()
    val places = IntArray(1024)
    var all = 0
    for (y in 0 until rows - 1 step 64) for (x in 0 until width - 1 step 64) {
        val brightest = (0..3).maxOf { i ->
            val row = (y + i / 2) * rowStride
            val column = x + i % 2
            if (packed) (bytes[row + column / 4 * 5 + column % 4].toInt() and 0xff) shl 2 else (bytes.getShort(row + column * 2).toInt() and 0xffff) shr bits - 10
        }
        places[brightest.coerceAtMost(1023)]++
        all++
    }
    var above = 0
    val top = (1023 downTo 0).firstOrNull { above += places[it]; above > 1 } ?: 1023
    return Highlights((limit..1023).sumOf { places[it] } / all.toFloat(), ((top - 64) / (1023f - 64)).coerceIn(0f, 1f), moved)
}

/**
 * The matrix to sRGB that the camera uses itself, as numerator and denominator pairs; null when it doesn't tell.
 * While the sensor merges two gains the standard one is empty, but OPPO keeps a copy of its own.
 * Better than the maker's calibration, with which a blue toy came out stronger than BT.2020 can hold.
 */
internal fun cameraMatrix(result: CaptureResult): IntArray? =
    result[CaptureResult.COLOR_CORRECTION_TRANSFORM]?.let { given -> IntArray(18).also { given.copyElements(it, 0) } }?.takeIf { toBt2020(it) != null }
        ?: runCatching { result[OPPO_MATRIX] }.getOrNull()?.let(::oppoMatrix) // other makers' phones don't know the name

/** Gives developed pictures to [encoder]. [label] as in videoFormat. */
@SuppressLint("WrongConstant") // P210 is missing from the list lint knows
internal fun pictureWriter(encoder: Surface, size: FrameSize, layout: Layout, label: Curve?, images: Int): ImageWriter = ImageWriter.Builder(encoder)
    .setWidthAndHeight(size.width, size.height)
    .setHardwareBufferFormat(layout.format)
    .setDataSpace(
        if (label == null) DataSpace.DATASPACE_BT709
        else DataSpace.pack(DataSpace.STANDARD_BT2020, DataSpace.TRANSFER_UNSPECIFIED, DataSpace.RANGE_LIMITED),
    )
    // The CPU never writes, but without saying so the pictures would be compressed and unreadable for the developer.
    .setUsage(HardwareBuffer.USAGE_CPU_WRITE_RARELY or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_VIDEO_ENCODE)
    .setMaxImages(images)
    .build()

/** The viewfinder where it shows what we develop, in pictures of [size] before they are turned clockwise [turn] times by 90 degrees and [mirrored]. [scale] is as in [LensInfo.viewScale]. */
internal class RawView(val surface: Surface, val size: FrameSize, val turn: Int, val mirrored: Boolean, val scale: Int)

/** In pixels, as it was measured for this very phone if it says so: the other is 4.5 % off on the CPH2841's main lens. */
internal fun focalPixels(c: CameraCharacteristics): Float = c[CameraCharacteristics.LENS_INTRINSIC_CALIBRATION]?.get(0)?.takeIf { it > 0 }
    ?: (c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]!![0] / c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]!!.width * rawSize(c, ImageFormat.RAW_SENSOR)!!.width)

/**
 * Takes the sensor's RAW pictures and makes the encoder's pictures from them on the graphics chip: in O-Log2 with BT.2020
 * colours, in LogC3 with ARRI's, or without a [label] in Rec.709 with a [look]. The camera's own processing can't handle two gains, and
 * only gives most lenses 4:2:0, with half the colour lines.
 * Noise is taken out with the help of the pictures before, as strongly as [noiseReduction] says. With a [gyro], which is closed with this, the clip is
 * steadied too, and with a lens that stands still so is the viewfinder. A [packer] can take the pictures instead of an encoder.
 * With [zoomed] it can be magnified, and take turns with other lenses that are given its [stage] as [beside].
 * [mode] is how the sensor is read, null for the normal way, and [uneven] what [unevenRows] says. Pictures go to [encoder] with their time on the clock the microphone has, System.nanoTime.
 */
internal class RawDeveloper(
    characteristics: CameraCharacteristics,
    private val size: FrameSize,
    private val fps: Int,
    mode: SensorMode?,
    private val uneven: Float,
    /** As [sensorNoise], by the sensor's gain. */
    private val noiseAt: (Double) -> Pair<Double, Double>?,
    noiseReduction: Int,
    private val curve: Curve,
    label: Curve?,
    /** A [lookTable] for clips without a [label]. */
    look: FloatArray?,
    layout: Layout,
    /** One of them is null. */
    encoder: Surface?,
    packer: Packer?,
    private val gyro: Gyro?,
    view: RawView?,
    /** Gets them now and then. */
    private val onHighlights: (Highlights, TotalCaptureResult) -> Unit,
    /** Null for a lens that looks the other way. */
    colours: ColourSensor?,
    val zoomed: Zoomed? = null,
    beside: Stage? = null,
) : AutoCloseable {
    private val sensor = checkNotNull(rawSize(characteristics, ImageFormat.RAW_SENSOR))
    private val rows = mode?.rows ?: sensor.height
    private val bits = mode?.bits ?: 10
    private val scale = developedScale(sensor, size)
    private val whole = developedSize(sensor, rows, size, moves = gyro != null, fps)
    private val left = (sensor.width - whole.width * scale) / 2 and -2
    private val top = cropTop(rows, whole.height * scale)
    private val lights = calibrations(characteristics)
    private val red = cfaPattern(characteristics[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]).indexOf(0)
    private val ahead = if (gyro == null) zoomed?.ahead ?: 0 else picturesAhead(fps)
    internal val native = NativeDeveloper.create(
        whole, size, scale, red % 2, red / 2, curve, layout, clean = if (noiseReduction == 0) 0 else effort(whole, fps), strength = noiseReduction, ahead = ahead, patient = fps <= 30,
        table = look, later = zoomed != null,
    )
    private val viewSize = view?.size ?: FrameSize(0, 0)
    private val viewScale = view?.scale ?: 1
    /** What is developed for the viewfinder: all that it can be moved over, if it is. */
    private val viewWhole = when {
        gyro != null && !gyro.moves -> FrameSize(whole.width * scale / viewScale and -2, whole.height * scale / viewScale and -2)
        zoomed != null && view != null -> (zoomed.covered / viewScale).let { FrameSize(it.toInt() and -2, (it * viewSize.height / viewSize.width).toInt() and -2) }
        else -> viewSize
    }
    internal val viewer = view?.let { NativeDeveloper.create(viewWhole, it.size, it.scale, red % 2, red / 2, curve, Layout.RGBA, it.turn, it.mirrored, clean = if (noiseReduction == 0) 0 else viewEffort(size, fps), strength = noiseReduction, patient = fps <= 30, table = rec709Table(curve), glance = true) } ?: 0
    private var seenPlain = false
    /** Pictures since the last one in the viewfinder. */
    private var unseen = 0
    /** When the middle of the last picture was exposed, or 0 if there was none. */
    private var beforeNs = 0L
    private var probes = 0
    private val focal = focalPixels(characteristics)
    private val newSteady = { gyro?.let { Steady(whole.width, whole.height, size, focal.toDouble() / scale, fps, it.turns, ahead - 1, it.level) } }
    /** Is at work on the newest picture still when the warp of the oldest is needed, so the viewfinder has its own. */
    private var steady = newSteady()
    private val viewSteady = gyro?.takeIf { !it.moves && view != null }?.let { Steady(viewWhole.width, viewWhole.height, viewSize, focal.toDouble() / viewScale, fps, it.turns, 0, it.level) }
    /** Runs while the graphics chip works, because together they would take longer than a picture at 60 fps. Gives the warp that is needed next, once one is. */
    private val steadying = Executors.newSingleThreadExecutor()
    private var steadied: Future<FloatArray?>? = null
    private val moves = FloatArray(if (steady == null) 0 else blocks(whole.width) * blocks(whole.height) * 4)
    /** The pictures that aren't with the encoder yet. */
    private val held = ArrayDeque<Taken>()

    val stage = beside ?: Stage(encoder, packer, view, size, fps, curve, layout, label, zoomed?.path, colours).also { it.lead = this }
    private val reader = ImageReader.newInstance(
        sensor.width, sensor.height, ImageFormat.RAW_SENSOR, 10, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_RARELY,
    )

    /** Every picture with its own metadata: a change of the ISO would flash for one picture otherwise. */
    private val pairs = FrameMatcher<Image, TotalCaptureResult>(maxWaiting = 2) { raw, result ->
        try {
            if (result != null) develop(raw, result)
        } finally {
            stage.pass(native, viewer) { raw.close() }
        }
    }
    /** The least time from when a picture was exposed until it was here. */
    private var soonestNs = Long.MAX_VALUE
    internal val clockDifference =
        if (characteristics[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) {
            SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        } else 0
    /** Pixels from one RAW row to the next. */
    private var stride = 0
    private var neutral = DoubleArray(0)
    /** See the function of that name. */
    @Volatile var room = 1f
        private set
    private var toSrgb: IntArray? = null
    private var matrix = FloatArray(9)
    /** To the Rec.709 colours that the viewfinder's shader takes for other looks than ours. */
    private var viewMatrix = FloatArray(9)
    private var map = FloatArray(0)

    val surface: Surface = reader.surface

    private val handler = stage.handler

    // region What the stage asks

    /** Closed, but something may still be on its way here. */
    var gone = false
    val steadies get() = gyro != null
    /** How much this lens magnifies now, as in [ZoomLens]: it changes a little with the distance that is sharp. */
    var own = zoomed?.let { log2(focal / it.covered) } ?: 0.0
        private set
    var sharp = false
        private set
    /** How bright the newest picture was taken, and how many stops brighter it was made to look like another lens' in red, green and blue. */
    var light = Double.NaN
        private set
    var stops = FloatArray(3)
        private set
    /** The newest picture of the clip that is ready, to be laid over the other lens'. */
    var due: Due? = null

    /** The newest picture that was developed for the viewfinder, its warp, and [light], [stops] and the focal length then. */
    var viewedNs = 0L
        private set
    private var viewWarp: FloatArray? = null
    private var viewFocal = focal.toDouble()
    var viewLight = 0.0
        private set
    var viewStops = FloatArray(3)
        private set
    private val viewCovered = if (viewSteady != null) viewSize.width * steadyScale(viewWhole, viewSize, gyro!!.level) * viewScale else viewWhole.width.toDouble() * viewScale

    /** Whether there is a picture from just before [timeNs]. In a hurry only every fourth is developed. */
    fun viewed(timeNs: Long) = viewedNs != 0L && timeNs - viewedNs < NS_PER_SECOND * 8 / fps
    fun own(taken: Taken) = log2(taken.focal / zoomed!!.covered)

    private fun viewWarp(zoom: Double?, like: Likeness) = if (zoom == null) viewWarp else zoomed(viewWarp, viewSize, viewWhole, 2.0.pow(zoom) * viewCovered / viewFocal, like)
    private fun clipWarp(due: Due, zoom: Double?, like: Likeness) = if (zoom == null) due.warp else zoomed(due.warp, size, whole, 2.0.pow(zoom) * zoomed!!.covered / due.taken.focal, like)

    /** Until [developer] is done with what it stored, for whoever lays something over it. Null, or what went wrong. */
    fun finish(developer: Long) = if (NativeDeveloper.reached(developer, NativeDeveloper.mark(developer))) null else "the graphics chip refused a picture"

    /** Null, or what went wrong. */
    fun showView(into: HardwareBuffer, zoom: Double?, like: Likeness, share: Float, plain: Boolean) = NativeDeveloper.store(viewer, 0, into, viewWarp(zoom, like), plain, share)
    fun showClip(due: Due, into: HardwareBuffer, zoom: Double?, like: Likeness, share: Float) = NativeDeveloper.store(native, due.back, into, clipWarp(due, zoom, like), share = share)
    fun peekView(zoom: Double, like: Likeness) = peek(viewer, 0, viewWarp(zoom, like), viewSize)
    fun peekClip(due: Due, zoom: Double, like: Likeness) = peek(native, due.back, clipWarp(due, zoom, like), size)

    private fun peek(from: Long, back: Int, warp: FloatArray?, of: FrameSize): Small? {
        val into = ByteArray(SMALL * (SMALL * of.height / of.width + 7 and -8) * 4)
        return NativeDeveloper.peek(from, back, warp, SMALL, into.size / 4 / SMALL, into)?.let { Log.e(TAG, it); null } ?: Small(into, SMALL)
    }

    /** Begins anew: the last picture is long out of date, and compared with it the next one would jump. */
    fun restart() {
        held.clear()
        due = null
        steadied?.get()
        steadied = null
        steady = newSteady()
        beforeNs = 0
        runs = true
        NativeDeveloper.forget(native)
    }

    /** Gives away what is held back and was taken before [untilNs], as if nothing came after it. */
    fun drain(untilNs: Long = Long.MAX_VALUE, most: Int = Int.MAX_VALUE) {
        var left = most
        while (held.isNotEmpty() && held.first().timeNs < untilNs && left-- > 0) {
            val warp = steadied?.get() ?: steady?.warp(ends = true)
            steadied = null
            orLost { give(warp) }
        }
    }

    // endregion

    /** Whether the clip needed the last picture. */
    private var runs = false

    init {
        reader.setOnImageAvailableListener({
            while (!gone) {
                val raw = it.acquireNextImage() ?: break
                orLost { pairs.image(raw.timestamp, raw) }
            }
        }, handler)
    }

    private fun orLost(develop: () -> Unit) = try {
        if (!gone) develop() else Unit
    } catch (e: IllegalStateException) {
        Log.e(TAG, "A picture is lost", e) // the encoder is gone; its recorder reports that
        Unit
    }

    /** The next clip gets another [look]. Only for one that was made with one. */
    fun wear(look: FloatArray) = handler.post { if (!gone) NativeDeveloper.wear(native, look)?.let { Log.e(TAG, it) } }

    /** Gets memory ready for a clip, on any thread. */
    fun reserve() = NativeDeveloper.reserve(native)

    /** A clip begins. */
    fun begin() = stage.begins()

    /** Waits until all pictures that have arrived are with the encoder. */
    fun finish() {
        handler.post { orLost(pairs::flush) }
        stage.ends()
    }

    /** How much the newest picture's noise varies in the shadows, at a twentieth of the brightest value; null while nobody knows. */
    @Volatile var noise: Double? = null
        private set

    fun onCaptureResult(result: TotalCaptureResult) {
        result[CaptureResult.SENSOR_NOISE_PROFILE]?.let { noise = it[it.size / 2].run { first * 0.05 + second } }
        val timestamp = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
        handler.post { orLost { pairs.result(timestamp, result) } }
    }

    private fun develop(raw: Image, result: TotalCaptureResult) {
        val probe = result.asked?.probe == true
        val leads = stage.lead === this
        if (leads && (probe && viewer == 0L || probes++ % (if (fps > 30) PROBE_EVERY else PROBE_EVERY / 2) == 0)) {
            val moved = gyro?.turns?.moved(raw.timestamp - NS_PER_SECOND / fps, raw.timestamp, focal.toDouble() / sensor.width)
            onHighlights(highlights(raw, rows, bits, moved?.let { hypot(it[0], it[1]) }), result)
        }
        if (probe && viewer == 0L) return
        val shading = result[CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP] ?: return
        val black = result[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL] ?: return
        val told = greyPoint(result) ?: return
        val now = if (result[CaptureResult.CONTROL_AWB_MODE] != CameraMetadata.CONTROL_AWB_MODE_AUTO) told
        else stage.grey(this, lights, told, raw.timestamp, judges = result[CaptureResult.CONTROL_AWB_LOCK] != true)
        val camera = cameraMatrix(result) ?: toSrgb // a picture without it must not change the colours of the clip
        if (!now.contentEquals(neutral) || !camera.contentEquals(toSrgb)) {
            if (neutral.isEmpty() || (camera == null) != (toSrgb == null)) Log.i(TAG, "colours from the ${if (camera == null) "calibration" else "camera's own matrix"}")
            neutral = now
            room = room(now)
            toSrgb = camera
            matrix = camera?.let(::toBt2020) ?: toBt2020(lights, now)
            viewMatrix = toSrgb(matrix)
            if (curve == Curve.LOGC3) matrix = toWideGamut(matrix)
        }
        val exposure = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return
        light = log2((result[CaptureResult.SENSOR_SENSITIVITY] ?: return).toDouble() * exposure * (result.asked?.lift ?: 1f))
        val noise = noise(result, noiseAt)
        stops = stage.stops(this, light) ?: FloatArray(3)
        val values = developerValues(
            black.average().toFloat(), rawWhite(black).toFloat(), neutral, if (stops.all { it == 0f }) matrix else FloatArray(9) { matrix[it] * 2f.pow(stops[it / 3]) }, SENSOR_WHITE.toFloat() * lift(result),
            noise?.first?.toFloat() ?: 1e-4f, noise?.second?.toFloat() ?: 1e-6f, light.toFloat() + stops[1], uneven * (1 shl bits - 10),
        )
        if (map.size != shading.gainFactorCount) map = FloatArray(shading.gainFactorCount)
        shading.copyGainFactors(map, 0)

        if (stride == 0) stride = raw.planes[0].rowStride / 2
        // How much later the last line is exposed than the first, and when the middle one is.
        val skew = result[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW] ?: 0
        val middle = raw.timestamp + (exposure + skew) / 2
        val warpNow = viewSteady?.run { add(middle, skew); warp() }
        // It changes with focus, and what is magnified must not.
        val focalNow = result[CaptureResult.LENS_INTRINSIC_CALIBRATION]?.get(0)?.takeIf { it > 0 && zoomed != null }?.toDouble() ?: focal.toDouble()
        if (zoomed != null) own = log2(focalNow / zoomed.covered)
        sharp = result[CaptureResult.CONTROL_AF_STATE].let { it != CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN && it != CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED }
        if (leads && zoomed != null) stage.next(raw.timestamp)
        // At 120 fps, and when pictures have to wait longer than one takes, as on a hot phone, the clip comes first. Every second one at 60 fps looks
        // smoother than as many as there is time for, now one, now two.
        // One that only waits for its turn has to be compared with the other now and then.
        val lateNs = System.nanoTime() + clockDifference - raw.timestamp - exposure
        soonestNs = min(soonestNs, lateNs)
        val hurry = fps > 60 || lateNs - soonestNs > NS_PER_SECOND / fps
        if (viewer != 0L && ++unseen >= if (hurry || !leads && !stage.expects) 4 else if (fps > 30 && !probe) 2 else 1) runCatching {
            if (stage.shows) {
                val plain = result.asked?.view != Curve.REC709
                glance(raw, values, shading, plain)
                viewWarp = warpNow
                viewFocal = focalNow
                viewLight = light
                viewStops = stops
                viewedNs = raw.timestamp
                if (leads) stage.show(raw.timestamp, plain)
            }
        }.onFailure { Log.w(TAG, "viewfinder", it) }.also { unseen = 0 } // it may be gone, and the clip goes on
        if (probe) return
        if (!stage.needs(this, raw.timestamp)) {
            // Another lens makes the clip now. What is left for it goes one by one, or the encoder would get it all at once.
            drain(most = 1)
            runs = false
            return
        }
        if (!runs) {
            drain()
            restart()
        }
        if (gyro != null && beforeNs != 0L) gyro.turns.moved(beforeNs, middle, focal.toDouble() / scale).copyInto(values, values.size - 2)
        beforeNs = middle
        val problem = (raw.hardwareBuffer ?: return).use {
            NativeDeveloper.develop(native, it, null, stride, left, top, values, shading.columnCount, shading.rowCount, map, 0, rows, sensor.width, rows)
        }
        if (problem != null) {
            Log.e(TAG, problem)
            return
        }
        due?.let { it.back++ }
        held.addLast(Taken(raw.timestamp, focalNow))
        val steady = steady
        if (steady != null) {
            val warp = steadied?.get()
            if (warp != null) give(warp)
            NativeDeveloper.motion(native, moves) // the only thing that has to be waited for, so it comes last
            val enough = held.size >= ahead // for the next picture to push one out
            steadied = steadying.submit<FloatArray?> { steady.add(middle, skew, moves.takeIf { gyro?.looks == true }); if (enough) steady.warp() else null }
        } else if (held.size > ahead) give(null)
    }

    /** Develops it for the viewfinder. */
    private fun glance(raw: Image, values: FloatArray, shading: LensShadingMap, plain: Boolean) {
        if (plain != seenPlain) NativeDeveloper.forget(viewer) // its colours are others
        seenPlain = plain
        val x = (sensor.width - viewWhole.width * viewScale) / 2 and -2
        val y = cropTop(rows, viewWhole.height * viewScale)
        raw.hardwareBuffer!!.use {
            NativeDeveloper.develop(viewer, it, null, stride, x, y, if (plain) values.copyOf().also { v -> viewMatrix.copyInto(v, 5) } else values, shading.columnCount, shading.rowCount, map, 0, rows, sensor.width, rows)
        }?.let { Log.e(TAG, it) }
    }

    /** The oldest picture that is held back. */
    private fun give(warp: FloatArray?) {
        val back = held.size - 1
        stage.give(this, back, held.removeFirst(), warp)
    }

    /** Closes the stage as well when it is this one's turn there, so the others go first. */
    override fun close() {
        reader.setOnImageAvailableListener(null, null)
        if (stage.lead === this) stage.close() else stage.leaves(this)
        stage.settle()
        steadying.shutdown()
        gyro?.close()
        reader.close()
        NativeDeveloper.destroy(native)
        if (viewer != 0L) NativeDeveloper.destroy(viewer)
    }

    companion object {
        /** Whether this phone's graphics chip can do it, and this lens gives what is needed. */
        fun fits(c: CameraCharacteristics): Boolean {
            val sensor = rawSize(c, ImageFormat.RAW_SENSOR) ?: return false
            return sensor.width >= 3840 && sensor.height >= 2160 && calibrations(c).isNotEmpty() && NativeDeveloper.works
        }
    }
}

/**
 * How many times brighter than what fills the sensor's green a white surface can still get: red and blue have some room left then and tell how
 * bright green would have been, see most in developer.cpp.
 */
internal fun room(neutral: DoubleArray) = (neutral.max() / max(neutral[0], neutral[2])).toFloat()

/**
 * For [NativeDeveloper.develop]. [neutral] is what a grey surface looks like to the sensor, [peak] the light of its brightest
 * value. Only taking out noise needs the next three: its variance is [noise] times a value between 0 and 1 plus [floor], and
 * [light] is how bright the picture was made, in stops from anywhere. [uneven] is as in [unevenRows], in the picture's own steps.
 * The last two are for [Turns.moved], as long as nobody knows.
 */
internal fun developerValues(black: Float, white: Float, neutral: DoubleArray, matrix: FloatArray, peak: Float, noise: Float = 0f, floor: Float = 0f, light: Float = 0f, uneven: Float = 0f): FloatArray {
    // The smallest gain is 1, so a spot too bright for the sensor is white and not coloured.
    val strongest = neutral.max()
    return floatArrayOf(black, white, *FloatArray(3) { (strongest / neutral[it]).toFloat() }, *matrix, peak, noise, floor, light, uneven, Float.NaN, Float.NaN)
}

/**
 * How thoroughly noise can be taken out of pictures of [size]: 2 well, 1 fast, 0 not at all. Measured while the phone was
 * hot, when its graphics chip is a third slower: a lost picture would be worse than noise.
 */
internal fun effort(size: FrameSize, fps: Int): Int {
    val perSecond = size.width.toLong() * size.height * fps
    return if (perSecond <= 4096L * 3072 * 30) 2 else if (perSecond <= 4096L * 2592 * 60) 1 else 0
}

/**
 * The same for the viewfinder: with the clip's own filter up to 4K at 30 fps. That takes several times as long as its quick one, which is for everything
 * that leaves less time, because the clip comes first.
 */
internal fun viewEffort(clip: FrameSize, fps: Int) = if (fps <= 30 && clip.width.toLong() * clip.height <= 4096L * 2160) 2 else 0

/**
 * Android closes the picture's fence when the screen or the encoder has just gone away, and once more when the writer closes,
 * which ends the whole app. So a picture that wasn't taken is left without one.
 */
internal fun ImageWriter.send(picture: Image) {
    val none = picture.fence.apply { close() }
    try {
        queueInputImage(picture)
    } catch (e: IllegalStateException) {
        picture.setFence(none)
        throw e
    }
}

/** How a developed picture is stored, in the order developer.h has. */
internal enum class Layout(val format: Int) {
    P210(com.ultracam.camera.P210), P010(HardwareBuffer.YCBCR_P010), NV12(HardwareBuffer.YCBCR_420_888), RGBA(HardwareBuffer.RGBA_8888),
    // Only in our own memory.
    PRORES(0), PRORES_FULL(0),
}

/** developer.cpp */
internal object NativeDeveloper {
    init {
        System.loadLibrary("ultracam")
    }

    val works by lazy {
        runCatching {
            FrameSize(1920, 1080).let { destroy(create(it, it, 2, 0, 0, Curve.OLOG2, clean = 2)) }
        }.onFailure { Log.w(TAG, "RAW can't be developed on this phone", it) }.isSuccess
    }

    /**
     * Develops pictures of [size] and stores them as [out], which is smaller when they are moved. [clean] is how thoroughly
     * noise is taken out and [strength] how strongly, see developer.h; the last [ahead] pictures can be stored later. With either of them all pictures
     * of a clip have to come in turn. Their memory is there from the start, or [later] only once they come. [patient] lets everyone else use the chip first.
     * [turn] is in quarter turns clockwise and [mirrored] swaps left and right after that, both only for the screen. [table] is a [lookTable], for clips in Rec.709.
     * Throws IllegalStateException when the phone can't do this.
     */
    fun create(
        size: FrameSize, out: FrameSize, scale: Int, redX: Int, redY: Int, curve: Curve, layout: Layout = Layout.P210, turn: Int = 0, mirrored: Boolean = false,
        clean: Int = 0, strength: Int = 2, ahead: Int = 0, patient: Boolean = true, table: FloatArray? = null, glance: Boolean = false, later: Boolean = false,
    ) = create(size.width, size.height, out.width, out.height, scale, glance, redX, redY, curve.ordinal, layout.ordinal, turn, mirrored, clean, strength, ahead, later, patient, table, TABLE_POINTS)

    private external fun create(
        width: Int, height: Int, outWidth: Int, outHeight: Int, scale: Int, glance: Boolean, redX: Int, redY: Int, curve: Int, layout: Int, turn: Int, mirrored: Boolean,
        clean: Int, strength: Int, ahead: Int, later: Boolean, patient: Boolean, table: FloatArray?, tablePoints: Int,
    ): Long

    external fun destroy(developer: Long)

    /**
     * From [raw], or else from the direct buffer [pixels]. [stride] is in pixels. [values] are the black level, the white
     * level, 3 gains, the matrix, the brightest value's light, 2 numbers for the noise, the light and how uneven the rows are. [map] covers [mapRows] rows of the sensor, [mapTop] of
     * them above the picture. Null, or what went wrong.
     */
    external fun develop(
        developer: Long, raw: HardwareBuffer?, pixels: ByteBuffer?, stride: Int, left: Int, top: Int, values: FloatArray,
        mapWidth: Int, mapHeight: Int, map: FloatArray, mapTop: Int, mapRows: Int, rawWidth: Int, rawHeight: Int,
    ): String?

    /** For [reached]: all that the chip was given so far. The pictures of [develop] and [store] are in use until then. */
    external fun mark(developer: Long): Long

    /** Waits for a [mark], on any thread and once for each. False when the chip refused something. */
    external fun reached(developer: Long, mark: Long): Boolean

    /**
     * Instead of [develop] a picture that a decoder gave, in the curve already. The direct buffer [pixels] has 10 bits at the top of 16: the brightness and, [colours] values further, the colours
     * of every line or, when [halved], of two. [stride] is in values. It is done with [pixels] when it returns null, or what went wrong.
     */
    external fun take(developer: Long, pixels: ByteBuffer, stride: Int, colours: Int, halved: Boolean): String?

    /** The next picture begins a new clip. */
    external fun forget(developer: Long)

    /** Another [table] of the same size, for one that was made with one. Null, or what went wrong. */
    external fun wear(developer: Long, table: FloatArray): String?

    /** Gets the memory of one that was made to get it [later], on any thread. */
    external fun reserve(developer: Long)

    /** Gives back what the last clip needed and nobody uses now. */
    external fun tidy()

    /** Programs for the graphics chip are kept in this [folder], because building one stops all other work there for a sixth of a second. */
    external fun keepIn(folder: String)

    /** Four numbers for every block of 16 pixels, see developer.h. */
    external fun motion(developer: Long, into: FloatArray)

    /**
     * Stores the developed picture [back] before the newest, when [plain] without the look that the developer has. [warp] is null or as [Steady.warp].
     * With a [share] below 1 what is in [picture] already shines through. Null, or what went wrong.
     */
    external fun store(developer: Long, back: Int, picture: HardwareBuffer, warp: FloatArray?, plain: Boolean = false, share: Float = 1f): String?

    /** What [store] would show, as a [Small] picture of [width] x [height]. */
    external fun peek(developer: Long, back: Int, warp: FloatArray?, width: Int, height: Int, into: ByteArray): String?

    /** The same, but adds it to the ProRes [clip], [steps] pictures after the one before it. */
    external fun pack(developer: Long, back: Int, clip: Long, steps: Int, warp: FloatArray?): String?
}
