package com.ultracam.raw

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.ultracam.ClipRecorder
import com.ultracam.Codec
import com.ultracam.FrameSize
import com.ultracam.RawCompression
import com.ultracam.RecordingStats
import com.ultracam.camera.SensorMode
import com.ultracam.camera.Encoder
import com.ultracam.camera.Highlights
import com.ultracam.camera.PROBE_EVERY
import com.ultracam.camera.cameraMatrix
import com.ultracam.camera.codedBitrate
import com.ultracam.camera.forwardMatrix
import com.ultracam.camera.greyPoint
import com.ultracam.camera.highlights
import com.ultracam.camera.isMovie
import com.ultracam.camera.lift
import com.ultracam.camera.noise
import com.ultracam.camera.pictureAxes
import com.ultracam.camera.rawSize
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

internal const val TAG = "RawRecorder"
private const val WRITERS = 4

/** Longest wait for a frame's capture result, in frames. Results normally arrive with the picture or a frame later. */
private const val RESULT_WAIT = 8

/** Longest gap filled with copies of the next picture. */
private const val MAX_FILLED = 3

/** Records the sensor's own pictures, as a CinemaDNG folder, in one UCRAW file or in a ProRes RAW movie. Only UCRAW takes a [compression]. */
internal class RawRecorder(
    private val context: Context,
    private val characteristics: CameraCharacteristics,
    private val crop: FrameSize,
    private val fps: Int,
    private val dualGain: SensorMode?,
    /** As [com.ultracam.camera.sensorNoise], by the sensor's gain. */
    private val noiseAt: (Double) -> Pair<Double, Double>?,
    private val codec: Codec,
    private val compression: RawCompression,
    apvEncoder: Encoder?,
    /** Gets them now and then, and always for a picture that comes while nothing is recorded. */
    private val onHighlights: (Highlights) -> Unit,
) : ClipRecorder {
    private val coded = !compression.exact
    /** The graphics chip has to read the pictures. */
    private val shared = coded || codec == Codec.PRORES_RAW
    // Only the 16-bit format has room for the extra shades of two gains, and the graphics chip reads no other.
    private val format = if (dualGain == null && !shared) ImageFormat.RAW10 else ImageFormat.RAW_SENSOR
    private val bits = dualGain?.bits ?: 10
    private val sensor = checkNotNull(rawSize(characteristics, format)) { "This lens has no RAW output" }
    private val rows = dualGain?.rows ?: sensor.height

    /** How many pictures may wait in memory for the disk: up to 1/16 of the phone's RAM, and what a camera queue can hold. */
    private val capacity = ActivityManager.MemoryInfo().let {
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
        (it.totalMem / 16 / (sensor.width.toLong() * sensor.height * ImageFormat.getBitsPerPixel(format) / 8)).coerceIn(8, 40).toInt()
    }

    // One more than we keep, so a picture that has to be dropped can still be taken out of the queue.
    private val reader = ImageReader.newInstance(
        sensor.width, sensor.height, format, capacity + 1,
        if (shared) HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_RARELY else HardwareBuffer.USAGE_CPU_READ_OFTEN,
    )
    private val openImages = AtomicInteger()
    private val imageThread = HandlerThread("raw-images", Process.THREAD_PRIORITY_VIDEO).apply { start() }

    // Another clock can't be compared with the sound or with our own time.
    private val sensorUsesBootClock = characteristics[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    private val staticBlack = IntArray(4).also { characteristics[CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN]?.copyTo(it, 0) }
        .let { levels -> FloatArray(4) { levels[it].toFloat() } }
    private val staticWhite = characteristics[CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL] ?: 1023

    private val cfa = cfaPattern(characteristics[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT])
    private val packer = if (!coded) null else try {
        ApvPacker(checkNotNull(apvEncoder).name, crop, bits, cfa.indexOf(1), codedBitrate(compression, crop, fps, bits).coerceAtMost(apvEncoder.bitrates.upper.toLong()).toInt(), fps)
    } catch (e: Exception) {
        reader.close()
        imageThread.quitSafely()
        throw IOException("This phone can't compress RAW pictures right now. Pick Lossless.", e)
    }

    private val lock = Any()
    private var clip: Clip? = null // guarded by lock

    private val _stats = MutableStateFlow(RecordingStats())
    override val stats: StateFlow<RecordingStats> = _stats
    override val surface: Surface = reader.surface

    init {
        require(crop.width == sensor.width && crop.height in 1..sensor.height) { "Can't crop $sensor to $crop" }
        reader.setOnImageAvailableListener({ takeImages() }, Handler(imageThread.looper))
    }

    /** A picture, and how many lost ones before it it also stands in for. */
    private class Shot(val image: Image, val copies: Int)

    private inner class Clip(val name: String, val files: ClipFiles, val info: ClipInfo, val sound: WavRecorder?, val motion: MotionRecorder?) {
        val startNs = if (sensorUsesBootClock) SystemClock.elapsedRealtimeNanos() else 0
        val gaps = GapCounter(fps)
        val pairs = FrameMatcher<Shot, TotalCaptureResult>(RESULT_WAIT) { shot, result -> queue(this, shot, result) }
        val writers = Executors.newFixedThreadPool(WRITERS) { work ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_VIDEO)
                work.run()
            }, "raw-writer")
        }
        val failure = AtomicReference<IOException>()
        var numbered = 0 // guarded by lock
        var forward: IntArray? = null // of the last picture, guarded by lock
        var saved = CountDownLatch(0) // opens when the last picture is done with, guarded by lock
    }

    override fun start(name: String, rotationDegrees: Int, microphone: Microphone) {
        check(clip == null) { "Already recording" }
        val info = ClipInfo(
            width = crop.width,
            height = crop.height,
            fps = fps,
            orientation = orientation(rotationDegrees),
            cfa = cfa,
            make = Build.MANUFACTURER,
            model = Build.MODEL,
            dateTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")),
            calibrations = calibrations(characteristics),
            bits = bits,
            sensorRows = rows,
        )
        if (!codec.isMovie && !ClipFolder.approved(context)) {
            val format = if (codec == Codec.UCRAW) "UCRAW" else "CinemaDNG"
            throw IOException("$format needs your OK for the folder ${ClipFolder.PATH}. Pick another format, then $format again.")
        }
        val files = when (codec) {
            Codec.PRORES_RAW -> ProresFile(context, name, info, rotationDegrees)
            Codec.UCRAW -> UcrawFile(context, name, info, compression, packer)
            else -> DngFolder(context, name, info)
        }
        _stats.value = RecordingStats()
        val sound = recordSound(soundFile(name), microphone) { loud -> _stats.update { it.copy(sound = loud) } }
        // Without a common clock nobody can tell which picture a turn belongs to, and a movie has no place for it.
        val motion = if (!sensorUsesBootClock || codec.isMovie) null else MotionRecorder(
            context, pictureAxes(characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90, characteristics[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_FRONT),
        )
        synchronized(lock) { clip = Clip(name, files, info, sound, motion) }
    }

    override fun onCaptureResult(result: TotalCaptureResult) {
        val timestamp = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
        synchronized(lock) { clip?.pairs?.result(timestamp, result) }
    }

    /** On the image thread. */
    private fun takeImages() {
        while (true) {
            val image = reader.acquireNextImage() ?: return
            openImages.incrementAndGet()
            synchronized(lock) { accept(image) }
        }
    }

    private fun accept(image: Image) {
        val timestamp = image.timestamp
        val clip = clip
        if (clip == null || clip.numbered % PROBE_EVERY == 0) onHighlights(highlights(image, rows, bits))
        if (clip == null || timestamp < clip.startNs) return close(image)
        val missing = clip.gaps.missingBefore(timestamp)
        val waiting = openImages.get()
        val full = waiting > capacity || clip.failure.get() != null
        if (missing > 0) Log.w(TAG, "The camera skipped $missing before frame ${clip.numbered}, $waiting of $capacity waiting")
        if (missing > 0 || full) _stats.update { it.copy(dropped = it.dropped + missing + if (full) 1 else 0) }
        if (full) close(image) else clip.pairs.image(timestamp, Shot(image, if (codec.isMovie) missing else copiesFor(missing, waiting, capacity))) // a movie just shows the one before for longer
    }

    private fun close(image: Image) {
        image.close()
        openImages.decrementAndGet()
    }

    /** Called in capture order, with the lock held. */
    private fun queue(clip: Clip, shot: Shot, result: TotalCaptureResult?) {
        val number = clip.numbered
        clip.numbered += 1 + shot.copies
        if (number == 0) {
            clip.sound?.alignTo(if (sensorUsesBootClock) shot.image.timestamp else SystemClock.elapsedRealtimeNanos())
            val skew = result?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0
            clip.motion?.alignTo(shot.image.timestamp + ((result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) + skew) / 2, skew / 1e6 * clip.info.height / rows)
        }
        // A picture without a matrix must not have other colours than the rest of the clip.
        val forward = result?.let(::cameraMatrix)?.let(::forwardMatrix) ?: clip.forward
        clip.forward = forward
        val before = clip.saved
        val done = CountDownLatch(1).also { clip.saved = it }
        clip.writers.execute {
            try {
                write(clip, number, shot, result, forward, before)
            } finally {
                done.countDown()
            }
        }
    }

    private fun write(clip: Clip, first: Int, shot: Shot, result: TotalCaptureResult?, forward: IntArray?, before: CountDownLatch) {
        val image = shot.image
        try {
            if (clip.failure.get() != null) {
                _stats.update { it.copy(dropped = it.dropped + 1) }
                return
            }
            val frames = (first..first + shot.copies).map { frameInfo(it, result, forward) }
            val bytes = clip.files.save(first, frames, image) {
                before.await()
                clip.failure.get()?.let { throw it }
            }
            _stats.update { it.copy(frames = it.frames + 1, bytes = it.bytes + bytes) }
        } catch (e: Exception) {
            Log.e(TAG, "Frame $first of ${clip.name} is lost", e)
            clip.failure.compareAndSet(null, e as? IOException ?: IOException("Saving a frame failed", e))
            _stats.update { it.copy(dropped = it.dropped + 1) }
        } finally {
            close(image)
        }
    }

    /** Kept in the app's own folder until the clip ends, because it is rewritten then. */
    private fun soundFile(clip: String) = File(context.getExternalFilesDir(null), "$clip.wav")

    private fun frameInfo(number: Int, result: TotalCaptureResult?, forward: IntArray?) = FrameInfo(
        number = number,
        black = result?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) ?: staticBlack.map { it * (1 shl bits - 10) }.toFloatArray(),
        white = if (dualGain != null) 1023 shl bits - 10 else result?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: staticWhite,
        neutral = result?.let(::greyPoint)?.let { rgb -> IntArray(6) { if (it % 2 == 0) (rgb[it / 2] * 1_000_000).roundToInt() else 1_000_000 } },
        iso = result?.get(CaptureResult.SENSOR_SENSITIVITY),
        lift = result?.let(::lift) ?: 1f,
        exposureNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
        aperture = result?.get(CaptureResult.LENS_APERTURE),
        focalLength = result?.get(CaptureResult.LENS_FOCAL_LENGTH),
        forward = forward,
        // The phone claims its RAW pictures are corrected already (SENSOR_INFO_LENS_SHADING_APPLIED), but they aren't.
        shading = result?.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
            Shading(map.columnCount, map.rowCount, FloatArray(map.gainFactorCount).also { map.copyGainFactors(it, 0) })
        },
        noise = result?.let { noise(it, noiseAt) },
    )

    override fun stop(): String {
        val clip = synchronized(lock) {
            val current = clip ?: throw IOException("Nothing is being recorded")
            // All results have come by now, so what still waits won't get one.
            current.pairs.flush()
            clip = null
            current
        }
        clip.sound?.finish(clip.gaps.stretch())
        val motion = clip.motion?.finish(clip.gaps.stretch())
        clip.writers.shutdown()
        clip.writers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)

        val failure = clip.failure.get()
        val frames = _stats.value.frames
        val sound = soundFile(clip.name)
        if (frames == 0) {
            sound.delete()
            clip.files.delete()
            throw IOException("${failure?.message ?: "No RAW frames arrived from the camera"}, so nothing was saved", failure)
        }
        try {
            clip.files.finish(sound.takeIf { it.exists() }, motion, clip.numbered, missing = failure != null)
        } catch (e: Exception) {
            throw IOException("The frames are safe in ${clip.files.place}, but the sound had to stay in ${sound.path}", e)
        }
        sound.delete()
        if (failure != null) throw IOException("${failure.message}. The first $frames frames are safe in ${clip.files.place}", failure)
        return clip.files.place
    }

    override fun close() {
        if (clip != null) {
            try {
                stop()
            } catch (e: IOException) {
                Log.e(TAG, "The clip ended with a problem", e)
            }
        }
        imageThread.quitSafely()
        imageThread.join()
        packer?.close()
        reader.close()
    }
}

/** What the maker measured about this lens's colours, for one or two kinds of light. */
internal fun calibrations(characteristics: CameraCharacteristics): List<Calibration> {
    fun matrix(key: CameraCharacteristics.Key<ColorSpaceTransform>) =
        characteristics[key]?.let { transform -> IntArray(18).also { transform.copyElements(it, 0) } }

    fun calibration(
        illuminant: Int?,
        color: CameraCharacteristics.Key<ColorSpaceTransform>,
        camera: CameraCharacteristics.Key<ColorSpaceTransform>,
    ) = matrix(color)?.let { Calibration(illuminant ?: return null, it, matrix(camera)) }

    // The forward matrices are left out, because this phone gives the same made-up one for every lens and light.
    return listOfNotNull(
        calibration(
            characteristics[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1],
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM1,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1,
        ),
        calibration(
            characteristics[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2]?.toInt(),
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM2,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2,
        ),
    )
}

/** The camera always reports the white level of its 10-bit pictures. Black is at 64 in those and grows with the bits. */
internal fun rawWhite(black: FloatArray) = 1023 * (black.average() / 64).roundToInt()

/** Copies that keep picture and sound together after a gap, unless writing them would cost more frames. */
internal fun copiesFor(missing: Int, waiting: Int, capacity: Int) =
    if (missing <= MAX_FILLED && waiting * 2 <= capacity) missing else 0

/** First row of a centred crop; even, so the colour pattern stays the same. */
internal fun cropTop(fullHeight: Int, height: Int) = (fullHeight - height) / 2 and -2

/** Counts frames that never arrived, from the distance between sensor timestamps. */
internal class GapCounter(private val fps: Int) {
    private var first = 0L
    private var last = 0L
    private var periods = 0L

    fun missingBefore(timestamp: Long): Int {
        val steps = if (last == 0L) 1 else ((timestamp - last) * (fps / 1e9)).roundToInt()
        if (last == 0L) first = timestamp else periods += steps
        last = timestamp
        return (steps - 1).coerceAtLeast(0)
    }

    /**
     * How much longer the clip plays than it took to film. Sensors run up to half a percent off the rate they are asked
     * for, while the numbered files play at exactly [fps].
     */
    fun stretch(): Double {
        if (periods == 0L) return 1.0
        return (periods / fps.toDouble() / ((last - first) / 1e9)).takeIf { it in 0.98..1.02 } ?: 1.0
    }
}

/**
 * Pairs pictures with their capture results by sensor timestamp, whichever comes first, and hands them to [emit] in
 * capture order. A picture whose own result is lost, or more than [maxWaiting] pictures late, gets the closest one
 * before it: slightly old colour data is better than a missing frame.
 */
internal class FrameMatcher<I, R : Any>(private val maxWaiting: Int, private val emit: (I, R?) -> Unit) {
    private val images = ArrayDeque<Pair<Long, I>>()
    private val results = ArrayDeque<Pair<Long, R>>()
    private var latest: Pair<Long, R>? = null

    fun image(timestamp: Long, image: I) {
        images += timestamp to image
        emitReady(maxWaiting)
    }

    fun result(timestamp: Long, result: R) {
        results += timestamp to result
        if (results.size > MAX_RESULTS) results.removeFirst() // the camera sends results but no pictures
        emitReady(maxWaiting)
    }

    /** Hands out every waiting picture without waiting for its result. */
    fun flush() = emitReady(0)

    private fun emitReady(mayWait: Int) {
        while (images.isNotEmpty()) {
            val (timestamp, image) = images.first()
            while (results.isNotEmpty() && results.first().first <= timestamp) latest = results.removeFirst()
            // Results arrive in capture order, so a later one means this picture's own will not come.
            if (latest?.first != timestamp && results.isEmpty() && images.size <= mayWait) return
            images.removeFirst()
            emit(image, (latest ?: results.firstOrNull())?.second)
        }
    }

    private companion object {
        const val MAX_RESULTS = 64
    }
}
