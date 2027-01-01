package com.ultracam.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaCodec
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import androidx.core.content.edit
import com.ultracam.Aid
import com.ultracam.CameraController
import com.ultracam.CameraSettings
import com.ultracam.CameraState
import com.ultracam.ClipRecorder
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FocusArea
import com.ultracam.Follow
import com.ultracam.FrameSize
import com.ultracam.Lens
import com.ultracam.LiveReadout
import com.ultracam.Microphones
import com.ultracam.Phase
import com.ultracam.RawCompression
import com.ultracam.Spot
import com.ultracam.Stabilization
import com.ultracam.WhiteBalance
import com.ultracam.Zoom
import com.ultracam.clips.exportsHeld
import com.ultracam.look.lookTable
import com.ultracam.look.rec709Table
import com.ultracam.raw.microphone
import com.ultracam.raw.RawRecorder
import com.ultracam.ui.lutsOf
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "CameraEngine"
/** Besides open gate, the sensor's whole picture. */
private val ENCODED_SIZES = listOf(FrameSize(3840, 2160), FrameSize(1920, 1080))

/** The picture is on the screen faster than it can be read, so more often would only cost power. */
private const val METER_EVERY_MS = 80L

/** Focus goes along with someone who walks this often at most, because each time costs the camera a new request. */
private const val FOLLOW_EVERY_MS = 66L

/** How much of the picture's shorter side a finger covers. */
private const val FINGER = 0.12f

/** How long to wait for the resized preview surface before using the one there is. */
private const val RESIZE_WAIT_MS = 500L

/** How long the last frames of a clip may take to arrive after the camera stopped sending more. */
private const val LAST_FRAMES_WAIT_MS = 1_000L

private val PASSING = setOf(CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE, CameraAccessException.CAMERA_DISABLED)
private const val STALLED_MS = 3_000L

/** So long after the last touch of the zoom the next lens still runs, to be there at once. Two of them need more power. */
private const val COMPANY_MS = 4_000L

/** OPPO's setting for how the driver reads the sensor. */
private val SENSOR_MODE = CaptureRequest.Key("com.oplus.engineercamera.agingtest.mode.select", IntArray::class.java)

/** Tells OPPO's digital stabilizer that a clip is being recorded, as its own camera app does. */
private val STABILIZER_RECORDS = CaptureRequest.Key("com.oplus.eis.record.state", Int::class.javaObjectType)

/**
 * 1 holds the lens in the middle, 2 lets it move against shaking. The camera driver of the CPH2841 takes Android's own switch for
 * on whatever it says, and only obeys this one while the camera's own video stabilization is off. It remembers the last one.
 */
private val LENS_HELD = CaptureRequest.Key("com.oplus.ois.control.mode", IntArray::class.java)

/**
 * Everything runs on one camera thread. Calls from outside only change what is wanted ([preview], the settings,
 * [closing]) and then [sync] brings the camera there, one step at a time.
 */
class CameraEngine(context: Context) : CameraController, AutoCloseable {
    private data class Camera(
        val characteristics: CameraCharacteristics,
        val info: LensInfo,
        val candidate: LensCandidate,
        val faceMode: Int?,
    )

    /** What a session is built for; any difference needs a new one. */
    private data class SessionKey(val cameraId: String, val codec: Codec, val size: FrameSize, val fps: Int, val curve: Curve?, val compression: RawCompression, val dualGain: Boolean, val noiseReduction: Int, val shifts: Stabilization?, val burns: Boolean, val attachment: Int)

    /** The lens that may be next. It runs beside the one in charge while somebody zooms, and [Stage] goes over to it. */
    private class Second(val lens: Lens, val key: SessionKey) {
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var developer: RawDeveloper? = null
        /** What its last request was made for. */
        var sent: Any? = null
        /** Another one is needed instead. */
        var leaves = false
    }

    private val context = context.applicationContext
    private val manager = context.getSystemService(CameraManager::class.java)
    private val memory = context.getSharedPreferences("camera", Context.MODE_PRIVATE)
    private val known = Known({ memory.getString(it, null) }, { key, text -> memory.edit { putString(key, text) } })
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { task -> post { task.run() } }
    /** Makes and closes the second lens, which takes a third of a second. The exposure goes on with every picture and can't wait for that. */
    private val aside = Executors.newSingleThreadExecutor()

    private val _state = MutableStateFlow(CameraState())
    private val _previewSize = MutableStateFlow<FrameSize?>(null)
    override val state: StateFlow<CameraState> = _state
    override val previewSize: StateFlow<FrameSize?> = _previewSize

    // Wanted. From here on, everything belongs to the camera thread.
    private var preview: Surface? = null
    private var detachedAtMs = 0L
    private var attachment = 0
    private var closing = false

    // Actual.
    private var cameras = emptyMap<String, Camera>()
    private var opening = false
    private var device: CameraDevice? = null
    private var configuring = false
    private var configured: SessionKey? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var recorder: ClipRecorder? = null
    /** The look that [recorder] puts into the clip. */
    private var worn: String? = null
    private var resizing = false
    /** Whose pictures belong to which session. */
    private val takers = ConcurrentHashMap<CameraCaptureSession, RawDeveloper>()
    private var second: Second? = null
    /** Whether [second] covers all of the picture and has to be put in charge. */
    private var covered = false
    /** This phone didn't let two lenses run at once, so the zoom only magnifies until the next session. */
    private var alone = false
    @Volatile private var zoomMm = 0f
    /** Where [zoom] can tell at once where it goes. */
    @Volatile private var zooming: Pair<ZoomScale, ZoomPath>? = null
    private var zoomedAtMs = 0L
    /** Whether the zoom went to longer lenses lately, and the furthest it got on that way. */
    private var longer = true
    private var furthestMm = 0f
    private var scale: Pair<Any, ZoomScale?>? = null

    private var recording = false
    private var stopping = false
    private var stopMessage: String? = null
    /** Requests whose pictures belong to the clip and may still be on their way. */
    private val recordingSequences = mutableSetOf<Int>()
    private var lastFrames = 0
    private var lastFrameAtMs = 0L

    private var lastResult: TotalCaptureResult? = null
    private var whiteBalanceSettled = false

    private val focus = Focus()
    private val meter = LightMeter(handler)
    private val colours = ColourSensor(this.context, handler)
    private val headFinder = HeadFinder(this.context) { post { findHeads(it) } }
    private var findsHeads = false
    private val auto = AutoExposure()
    /** On its way to the ISO set by hand. */
    private val iso = Glide()
    /** The [Highlights.full] of the last RAW picture that was looked at. */
    private var full = 0f
    private val brightest = Brightest()
    private var brightestChanged = false
    /** Whether nothing has moved the picture lately and nobody is in it. Doesn't change in a clip, where it would show. */
    private var calm = false
    private var stirredAtMs = 0L
    /** How long the shutter is open now. */
    private var shutterNs = 0L
    private var probedAtMs = 0L
    /** When the last pictures were taken and how much brighter the viewfinder has to show them. Guarded by itself. */
    private val missing = ArrayDeque<Pair<Long, Float>>()
    /** For every lens and way to read its sensor. */
    private val lifts = mutableMapOf<Pair<String, SensorMode>, Lifts>()
    /** How often lamps flicker: twice for each wave of the mains, which most countries have at 50 Hz. */
    private var flickerHz = 100
    /** The light the last pictures were taken with. */
    private val lights = ArrayDeque<Double>()
    private val scales = mutableMapOf<Curve?, DoubleArray>()
    private var shownCaps: Any? = null
    /** [RawDeveloper.room] of the viewfinder's picture. */
    private var room = 1f
    /** The curve of the pictures that arrive, which after a change is the old one for a moment. */
    private var shownCurve: Curve? = null
    private var viewfinder: Viewfinder? = null
    private var meteredAtMs = 0L
    private var sentFocus: Area? = null
    private var sentAtMs = 0L

    private val syncLater = Runnable { guarded(::sync) }
    private val stopWaitingForResize = Runnable { guarded { resizing = false; sync() } }
    private val lastFramesTimeout = Runnable { guarded { finishClip(); sync() } }
    private val tick = object : Runnable {
        override fun run() {
            guarded(::publishLive)
            if (session != null) handler.postDelayed(this, 100)
        }
    }

    // region Calls from the interface

    override fun attachPreview(surface: Surface) = post {
        preview = surface
        // The interface changes surfaces within a moment. Longer means that the app was away, and what was touched is gone.
        if (SystemClock.elapsedRealtime() - detachedAtMs > 2_000) focus.touch(null, lock = false, nowMs = 0)
        attachment++
        resizing = false
        handler.removeCallbacks(stopWaitingForResize)
        headFinder.listen(true)
        syncSoon()
    }

    override fun detachPreview() = post {
        preview = null
        headFinder.listen(false)
        detachedAtMs = SystemClock.elapsedRealtime()
        // Now, not in sync: a new surface may be attached before that runs, and this session can't draw on it.
        stopClip()
        syncSoon()
    }

    override fun sound() = recorder?.stats?.value?.sound ?: emptyList()

    override fun update(change: (CameraSettings) -> CameraSettings) = post {
        val current = _state.value.settings ?: return@post
        var next = change(current)
        if (next.pro != current.pro && !recording) {
            memory.edit { putString(if (current.pro) "pro" else "normal", current.toText()) }
            settingsFrom(memory.getString(if (next.pro) "pro" else "normal", null), _state.value.lenses, current.lens)?.let { next = it.copy(lens = current.lens, pro = next.pro, torch = current.torch) }
        }
        if (recording) {
            next = next.copy(
                lens = current.lens, codec = current.codec, size = current.size, fps = current.fps, curve = current.curve, compression = current.compression, dualGain = current.dualGain,
                noiseReduction = current.noiseReduction, noiseReductionNormal = current.noiseReductionNormal, pro = current.pro,
                stabilization = current.stabilization, // the lens jumps when it is let go, and the others cut the picture
                burn = current.burn, look = if (camera(current).info.burnt(current) == null) next.look else current.look,
            )
        }
        val area = focus.area
        if (next.lens.cameraId in cameras) choose(next)
        // Another place for focus lets go of what was touched, and the camera looks for the best one again.
        if (focus.area != area) {
            focus.touch(null, lock = false, nowMs = 0)
            if (session != null && !stopping && !outdated(_state.value.settings!!)) trigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        }
        // The camera forgets a lock while focus is set by hand.
        if (focus.locked && current.focus != null && _state.value.settings!!.focus == null) focus.restart(SystemClock.elapsedRealtime())
        syncSoon()
    }

    override fun zoom(mm: Float) {
        // At once: the camera's thread is busy for a moment when another lens starts, and the picture must not stand still for that.
        zooming?.let { (scale, path) ->
            zoomMm = mm.coerceIn(scale.range)
            path.goal = scale.at(zoomMm)
        }
        post(::zoomed)
    }

    private fun zoomed() {
        if (zooming == null) return
        zoomedAtMs = SystemClock.elapsedRealtime()
        // A finger that trembles isn't on its way back.
        if (if (longer) zoomMm < furthestMm * 0.94f else zoomMm > furthestMm * 1.06f) longer = !longer
        furthestMm = if (longer) max(furthestMm, zoomMm) else min(furthestMm, zoomMm)
        _state.update { it.copy(zoom = it.zoom?.copy(mm = zoomMm)) }
        keepCompany()
    }

    override fun focusAt(spot: Spot?, lock: Boolean) = post {
        val view = viewfinder
        if (session == null || stopping || view == null || spot == null && !focus.touched) return@post
        val now = SystemClock.elapsedRealtime()
        focus.touch(spot?.let(view::toSensor), lock, now, view.around(Point(0f, 0f), FINGER).width / 2)
        // Lets go of a locked focus and makes the camera look for the best one again.
        trigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
    }

    override fun missingGain(timestampNs: Long) = synchronized(missing) { (missing.firstOrNull { it.first > timestampNs } ?: missing.lastOrNull())?.second ?: 1f }

    override fun startRecording(deviceRotation: Int) = post {
        val state = _state.value
        val s = state.settings ?: return@post
        if (state.phase != Phase.READY || session == null || configured != wantedKey(s)) return@post
        if (secondsLeft(s) == 0L) {
            _state.update { it.copy(message = "The phone's storage is full.") }
            return@post
        }
        wear(s)
        val sensorOrientation = camera(s).characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
        // No label in the file can say LogC3, so its name does. The player looks for it too.
        val name = "UC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + if (camera(s).info.label(s) == Curve.LOGC3) "_LogC3" else ""
        val developers = listOfNotNull((recorder as? EncodedRecorder)?.developer, second?.developer)
        aside.execute { developers.forEach(RawDeveloper::reserve) }
        try {
            val microphone = microphone(if (s.pro) s.microphones else Microphones.STEREO, deviceRotation, s.lens.front)
            recorder!!.start(name, clipRotation(sensorOrientation, deviceRotation, s.lens.front), microphone)
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
            _state.update { it.copy(message = (e as? IOException)?.message ?: "Recording couldn't start.") }
            return@post
        }
        recording = true
        exportsHeld = true
        recordingSequences.clear()
        lastFrames = 0
        lastFrameAtMs = SystemClock.elapsedRealtime()
        _state.update {
            it.copy(phase = Phase.RECORDING, recordingSinceMs = lastFrameAtMs, stats = recorder!!.stats.value, message = null, zoom = zoomOf(s))
        }
        sendRequest()
    }

    override fun stopRecording() = post { stopClip() }

    /** Also the way to try again after a failure. */
    override fun dismissMessage() = post {
        _state.update { it.copy(message = null) }
        if (_state.value.phase == Phase.FAILED) syncSoon()
    }

    /** Returns at once; a clip being recorded is still finished and saved. */
    override fun close() = post {
        closing = true
        headFinder.close()
        syncSoon()
    }

    // endregion

    private fun post(block: () -> Unit) {
        handler.post { guarded(block) }
    }

    /** Camera calls can throw at any time because another app or the system took the camera away. */
    private fun guarded(block: () -> Unit) = try {
        block()
    } catch (e: Exception) {
        Log.e(TAG, "camera", e)
        fail(describe(e))
    }

    /** Runs after the calls already waiting, so a burst of changes costs one step. */
    private fun syncSoon() {
        handler.removeCallbacks(syncLater)
        handler.post(syncLater)
    }

    private fun sync() {
        val surface = preview?.takeIf { it.isValid } // it goes away a moment before we are told
        if (recording) {
            if (closing) stopClip() else if (!stopping) sendRequest()
            return
        }
        if (opening || configuring) return
        if (closing || surface == null) {
            closeCamera()
            _state.update { it.copy(phase = Phase.STARTING, message = if (it.phase == Phase.FAILED) null else it.message) }
            if (closing) quit() else if (cameras.isEmpty()) findCameras()
            return
        }
        if (_state.value.phase == Phase.FAILED) _state.update { it.copy(phase = Phase.STARTING, message = null) }
        if (cameras.isEmpty()) findCameras()
        val s = _state.value.settings ?: throw IOException("No usable camera was found on this phone.")
        val key = wantedKey(s)
        if (key == configured && session != null) {
            wear(s)
            sendRequest()
            _state.update { it.copy(phase = Phase.READY) }
            return
        }
        _state.update { it.copy(phase = Phase.STARTING, live = null, faces = emptyList(), target = null) }
        if (device?.id != s.lens.cameraId) {
            closeCamera()
            open(s.lens.cameraId)
        } else if (!resizing) {
            startSession(key, s, surface)
        }
    }

    private fun wantedKey(s: CameraSettings) = camera(s).info.let {
        SessionKey(s.lens.cameraId, s.codec, s.size, s.fps, it.curve(s), it.compression(s), it.sensorMode(s)?.twoGains == true, it.noiseReduction(s), it.stabilization(s).takeIf { how -> how >= Stabilization.LIGHT }, it.burnt(s) != null, attachment)
    }

    private fun camera(s: CameraSettings) = cameras.getValue(s.lens.cameraId)

    private fun sensor(s: CameraSettings) = rawSize(camera(s).characteristics, ImageFormat.RAW_SENSOR)!!

    private fun sensorMode(s: CameraSettings) = camera(s).info.sensorMode(s)

    private fun seesRaw(s: CameraSettings) = camera(s).info.seesRaw(s)

    // region Finding lenses

    private fun findCameras() {
        NativeDeveloper.keepIn(context.codeCacheDir.path)
        val listed = manager.cameraIdList.toList()
        val physical = listed.flatMap { characteristicsOf(it)?.physicalCameraIds.orEmpty() }
        // Some phones leave a lens out of both lists although it opens fine.
        val hidden = (0..9).map { it.toString() }
        cameras = (listed + physical + hidden).distinct()
            .mapNotNull { id -> describeCamera(id, id in listed)?.let { id to it } }.toMap()
        val lenses = pickLenses(cameras.values.map { it.candidate })
        val lens = closestLens(lenses, 24, front = false) ?: throw IOException("No usable camera was found on this phone.")
        val main = cameras.getValue(lens.cameraId).info
        cameras = cameras.mapValues { (_, camera) -> if (camera.candidate.lens.front) camera else camera.copy(info = camera.info.withSizesOf(main)) }
        _state.update { it.copy(lenses = lenses) }
        choose(settingsFrom(memory.getString("settings", null), lenses, lens) ?: CameraSettings(lens, Codec.HEVC8, ENCODED_SIZES[0], 30, pro = false))
    }

    private fun characteristicsOf(id: String) = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()

    private fun describeCamera(id: String, listed: Boolean): Camera? {
        val c = characteristicsOf(id) ?: return null
        val abilities = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: return null
        val unusable = listOf(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME,
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA,
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA,
        )
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in abilities ||
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in abilities || unusable.any { it in abilities }
        ) return null
        val focal = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return null
        val sensor = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE] ?: return null
        val iso = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: return null
        val shutter = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: return null
        val streams = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return null
        val develops = RawDeveloper.fits(c) && // the viewfinder needs our curve
            c[CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES]?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true
        val modes = modesOf(id, c, streams, develops, rawSize(c, ImageFormat.RAW10)?.takeIf { develops }?.let { tallSize(Build.MODEL, id, it) }).ifEmpty { return null }
        val faceMode = faceMode(Build.MODEL, c[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES] ?: IntArray(0))
        val evStep = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f
        val ev = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]
        val front = c[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_FRONT
        val previews = streams.getOutputSizes(SurfaceHolder::class.java).orEmpty().map { FrameSize(it.width, it.height) }
        return Camera(
            c,
            LensInfo(
                modes = modes,
                isoRange = iso.lower..iso.upper,
                shutterRangeNs = shutter.lower..shutter.upper,
                nearestFocus = c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
                movesLens = c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
                    ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true || hidesStabilization(Build.MODEL, id),
                movesPicture = c[CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]
                    ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                feelsTurns = context.getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null,
                develops = develops,
                packs = develops && encoders[Codec.APV] != null && rawSize(c, ImageFormat.RAW_SENSOR)!!.width % 16 == 0, // see ucraw.h
                logIso = logIsoRange(c)?.let { it[0] / iso.lower } ?: LOG_ISO,
                cleanIso = cleanIso(Build.MODEL, id),
                kelvinRange = kelvinRange(c),
                evRange = if (ev == null) 0f..0f else (ev.lower * evStep).coerceAtLeast(-3f)..(ev.upper * evStep).coerceAtMost(3f),
                follows = follows(faceMode, findsHeads),
                hasTorch = c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
                sensor = rawSize(c, ImageFormat.RAW_SENSOR),
                sensorModes = { height, fps, developed -> sensorMode(Build.MODEL, id, height, fps, developed) },
                previews = previews,
            ),
            LensCandidate(
                Lens(id, equivalentMm(focal, sensor.width, sensor.height), front),
                logical = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in abilities,
                listed = listed,
            ),
            faceMode,
        )
    }

    private fun kelvinRange(c: CameraCharacteristics): IntRange? {
        if (Build.VERSION.SDK_INT < 36) return null
        val range = c[CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE] ?: return null
        if (c[CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_MODES]?.contains(CameraMetadata.COLOR_CORRECTION_MODE_CCT) != true ||
            c[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) != true
        ) return null
        return (range.lower.coerceAtLeast(2000)..range.upper.coerceAtMost(10_000)).takeUnless { it.isEmpty() }
    }

    /** The lowest and highest ISO for O-Log2 in the phone's own camera app, on phones that have one. */
    private fun logIsoRange(c: CameraCharacteristics): IntArray? = try {
        c[CameraCharacteristics.Key("com.oplus.log.extension.iso.range", IntArray::class.java)]
    } catch (_: IllegalArgumentException) {
        null // another maker's phone doesn't know the name
    }

    private fun modesOf(id: String, c: CameraCharacteristics, streams: StreamConfigurationMap, develops: Boolean, tall: FrameSize?): Map<Codec, Map<FrameSize, List<Int>>> {
        val fixedRates = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
            .filter { it.lower == it.upper }.map { it.upper }
        val rawSize = streams.getOutputSizes(ImageFormat.RAW10)?.maxByOrNull { it.width * it.height }
        val openGate = rawSize?.let { FrameSize(it.width, it.height) }
        val encodedSizes = streams.getOutputSizes(MediaCodec::class.java).orEmpty()
            .map { FrameSize(it.width, it.height) }.filter { it in ENCODED_SIZES || it == openGate }

        fun limit(reportedNs: Long) = if (understatesSpeed(Build.MODEL)) 0 else reportedNs

        fun encoded(codec: Codec): Map<FrameSize, List<Int>> {
            val encoder = encoders[codec] ?: return emptyMap()
            return (encodedSizes + listOfNotNull(tall)).sortedByDescending { it.pixels }.associateWith { size ->
                val fastest = if (develops) streams.getOutputMinFrameDuration(ImageFormat.RAW10, rawSize)
                else streams.getOutputMinFrameDuration(MediaCodec::class.java, Size(size.width, size.height))
                // The camera's own list ends at 60 fps for this. Only a mode that we ask for ourselves is faster.
                val fast = 120.takeIf { develops && sensorMode(Build.MODEL, id, size.height * developedScale(rawSize(c, ImageFormat.RAW_SENSOR)!!, size), it, developed = true) != null }
                usableRates(fixedRates - 120 + listOfNotNull(fast), limit(fastest)) { encoder.takes(size, it) }
            }
        }
        val raw = rawSize?.let { full ->
            val rates = usableRates(fixedRates - 120, limit(streams.getOutputMinFrameDuration(ImageFormat.RAW10, full)))
            (rawSizes(FrameSize(full.width, full.height)) + listOfNotNull(tall)).sortedByDescending { it.pixels }.associateWith { rates }
        }.orEmpty()
        val prores = if (develops) Codec.entries.filter { it.prores != null } else emptyList()
        return mapOf(
            Codec.H264 to encoded(Codec.H264),
            Codec.HEVC8 to if (develops) encoded(Codec.HEVC8) else emptyMap(),
            Codec.HEVC10 to if (develops) encoded(Codec.HEVC10) else emptyMap(),
            Codec.APV to if (develops) encoded(Codec.APV) else emptyMap(),
            *prores.map { it to if (it.isRaw) raw.mapValues { (size, rates) -> rates.filter { fps -> packsInTime(it, size, fps) } } else encoded(it) }.toTypedArray(),
            Codec.RAW to raw,
            Codec.UCRAW to raw,
        ).mapValues { (_, sizes) -> sizes.filterValues { it.isNotEmpty() } }.filterValues { it.isNotEmpty() }
    }

    private val encoders by lazy {
        Codec.entries.filter { !it.isRaw }.associateWith { encoderFor(context, it) }
    }

    /** Some phones describe a lens that only the system may open. Go on with the closest one that works. */
    private fun dropLens(id: String) {
        val lost = cameras.getValue(id).candidate.lens
        cameras = cameras - id
        val lenses = pickLenses(cameras.values.map { it.candidate })
        val next = closestLens(lenses, lost.equivalentMm, lost.front)
            ?: throw IOException("No camera on this phone can be opened.")
        val message = "The ${lost.equivalentMm} mm lens can't be used on this phone.".takeUnless { sameView(next, lost) }
        _state.update { it.copy(lenses = lenses, message = message ?: it.message) }
        choose(_state.value.settings!!.copy(lens = next))
        syncSoon()
    }

    // endregion

    /** Makes [wanted] valid for its lens and publishes it. */
    private fun choose(wanted: CameraSettings) {
        val camera = camera(wanted)
        val s = camera.info.settle(wanted)
        if (s.lens != _state.value.settings?.lens) {
            auto.restart()
            brightest.restart()
            iso.jump(s.iso ?: 0)
            focus.touch(null, lock = false, nowMs = 0)
        }
        if (s.pro || s.lens != _state.value.settings?.lens) {
            zoomMm = s.lens.equivalentMm.toFloat()
            furthestMm = zoomMm
        }
        memory.edit { putString("settings", s.toText()) }
        _state.update { it.copy(settings = s, caps = camera.info.caps(s, shownLift(s, room), shownCurve), secondsLeft = secondsLeft(s), zoom = zoomOf(s)) }

        val size = camera.info.previewSize(s)
        viewfinder = viewfinder(s, stage()?.part ?: 1f)
        focus.area = viewfinder?.takeIf { focusesItself(s) }?.run {
            when (camera.info.area(s)) {
                FocusArea.AUTO -> null
                FocusArea.CENTRE -> toSensor(Spot(0.5f, 0.5f))
                FocusArea.SPOT -> toSensor(s.spot)
            }
        }
        if (size != _previewSize.value) {
            _previewSize.value = size
            // The interface now resizes the surface and attaches it again; a session on the old shape would look stretched.
            if (preview != null) {
                resizing = true
                handler.removeCallbacks(stopWaitingForResize)
                handler.postDelayed(stopWaitingForResize, RESIZE_WAIT_MS)
            }
        }
    }

    /** Null when there is nothing to show. [part] is as in [Viewfinder]. */
    private fun viewfinder(s: CameraSettings, part: Float): Viewfinder? {
        val c = camera(s).characteristics
        val size = camera(s).info.previewSize(s) ?: return null
        val sensor = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: return null
        return Viewfinder(sensor.width(), sensor.height(), size, c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90, s.lens.front, part)
    }

    // region Zoom

    private fun stage() = (recorder as? EncodedRecorder)?.developer?.stage?.takeIf { it.path != null }

    /** What the zoom goes through with these settings, null when there is none: with PRO every lens has its own key. */
    private fun zoomScale(s: CameraSettings): ZoomScale? {
        // shortcut: a clip stays with one lens above 60 fps, because the graphics chip has no time for two; try it when a faster phone comes.
        val stays = recording && s.fps > 60
        val key = listOf(s, stays, _state.value.lenses)
        scale?.takeIf { it.first == key }?.let { return it.second }
        fun turn(lens: Lens) = cameras.getValue(lens.cameraId).characteristics[CameraCharacteristics.SENSOR_ORIENTATION]
        val all = _state.value.lenses.map { s.copy(lens = it) }.filter { on ->
            // Only a lens that makes the very same clip can go on with it.
            on.lens == s.lens || !stays && camera(on).info.zooms(on) && turn(on.lens) == turn(s.lens) && camera(on).info.settle(on).run { codec == s.codec && size == s.size && fps == s.fps }
        }
        return (if (!camera(s).info.zooms(s)) null else ZoomScale(all.map { on -> ZoomLens(on.lens, log2(focalPixels(camera(on).characteristics) / camera(on).info.covered(on))) })).also { scale = key to it }
    }

    private fun zoomOf(s: CameraSettings) = zoomScale(s)?.let { scale -> Zoom(zoomMm.coerceIn(scale.range), scale.range, scale.lenses.map { it.lens }) }

    /** Whether [lens] can make sharp what the one in charge is focused on. */
    private fun reaches(lens: Lens): Boolean {
        val nearest = cameras.getValue(lens.cameraId).info.nearestFocus
        return nearest == 0f || (lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f) <= nearest * 1.1f
    }

    /** Tells the stage where the zoom goes, starts the lens it will need next and lets go of one that it won't. For every picture. */
    private fun keepCompany() {
        val s = _state.value.settings ?: return
        val stage = stage() ?: return
        val scale = zoomScale(s) ?: return
        if (session == null || stopping || outdated(s)) return
        if (covered) return takeOver(s, stage)
        val path = stage.path!!
        zooming = scale to path
        val at = scale.at(zoomMm.coerceIn(scale.range))
        path.goal = at
        val wanted = scale.lensFor(at, s.lens, ::reaches)
        if (alone && wanted != s.lens && !recording) {
            // Then it has to go the hard way, with a new session.
            val mm = zoomMm
            choose(s.copy(lens = wanted))
            zoomMm = mm
            _state.update { it.copy(zoom = it.zoom?.copy(mm = mm)) }
            return syncSoon()
        }
        val ready = wanted != s.lens && second?.lens == wanted
        stage.handler.post { path.leaves = ready }
        val zooms = SystemClock.elapsedRealtime() - zoomedAtMs < COMPANY_MS
        val next = if (wanted != s.lens) wanted else if (zooms) scale.beside(s.lens, longer) else null
        val now = second
        if (now != null && now.lens != next) {
            // A picture later, because the stage may be about to show it.
            if (now.leaves && !path.covers) closeSecond()
            now.leaves = true
        } else if (now != null) now.leaves = false
        else if (next != null && !alone) openSecond(s.copy(lens = next), stage)
        sendSecond(stage)
    }

    @SuppressLint("MissingPermission") // The first one couldn't have been opened without it.
    private fun openSecond(s: CameraSettings, stage: Stage) {
        val next = Second(s.lens, wantedKey(s))
        second = next
        fun drop(why: Any) {
            Log.w(TAG, "camera ${s.lens.cameraId} beside another: $why")
            if (second !== next) return
            closeSecond()
            alone = true
        }
        /** For the camera and for what develops its pictures, whichever comes last. */
        fun ready() = try {
            if (next.device != null && next.developer != null) startSecond(next, s, stage) { drop("no session") } else Unit
        } catch (e: Exception) {
            drop(e)
        }
        val make = developer(s, stage.view!!.surface, null, null, stage)
        val films = recording
        aside.execute {
            try {
                manager.openCamera(s.lens.cameraId, executor, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (second !== next) return aside.execute(camera::close)
                        next.device = camera
                        ready()
                    }

                    override fun onDisconnected(camera: CameraDevice) = lost(camera, "Another app took the camera.") { drop("disconnected") }
                    override fun onError(camera: CameraDevice, error: Int) = lost(camera, "The camera stopped working.") { drop("error $error") }
                })
                val made = make().also { if (films) it.reserve() }
                post {
                    if (second !== next) return@post aside.execute(made::close)
                    next.developer = made
                    ready()
                }
            } catch (e: Throwable) { // also when there is no memory for a second one
                post { drop(e) }
            }
        }
    }

    /** What it means depends on which of the two lenses it is by now. */
    private fun lost(camera: CameraDevice, message: String, drop: () -> Unit) {
        camera.close()
        if (camera === device) fail(message) else if (camera === second?.device) {
            closeSecond()
            alone = true
        } else drop()
    }

    private fun startSecond(next: Second, s: CameraSettings, stage: Stage, onFailed: () -> Unit) {
        val made = next.developer!!
        fun aperture(lens: Lens) = cameras.getValue(lens.cameraId).characteristics[CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES]?.firstOrNull() ?: 1.6f
        stage.joins(made, 2.0 * log2(aperture(s.lens) / aperture(_state.value.settings!!.lens)))
        val output = OutputConfiguration(made.surface).apply { timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(output), executor, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(ready: CameraCaptureSession) {
                if (second !== next) return
                next.session = ready
                takers[ready] = made
                sendSecond(stage)
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) = onFailed()
        })
        config.sessionParameters = request(record = false, on = next)
        next.device!!.createCaptureSession(config)
    }

    /** Keeps the second lens' light and focus like those of the first one. */
    private fun sendSecond(stage: Stage) {
        val next = second ?: return
        val session = next.session ?: return
        val record = recording && !stopping
        val wanted = listOf(((auto.light + stage.offset) * 40).roundToInt(), record, sentFocus, _state.value.settings, (log2(stage.part) * 8).roundToInt())
        if (next.sent == wanted) return
        next.sent = wanted
        try {
            session.setSingleRepeatingRequest(request(record, on = next), Runnable::run, captures)
        } catch (e: Exception) {
            Log.w(TAG, "second lens", e)
            closeSecond()
            alone = true
        }
    }

    /** The second lens covers all of the picture, so from now on it is the one that everything is about. Nothing of that can be seen. */
    private fun takeOver(s: CameraSettings, stage: Stage) {
        covered = false
        val next = second?.takeIf { it.session != null && stage.path!!.covers } ?: return
        val recorder = recorder as EncodedRecorder
        val more = stage.offset
        val now = SystemClock.elapsedRealtime()
        val touched = _state.value.target?.takeIf { focus.touched }
        stage.changes()
        second = Second(s.lens, configured!!).also {
            it.device = device
            it.session = session
            it.developer = recorder.developer
        }
        device = next.device
        session = next.session
        configured = next.key
        recorder.developer = next.developer
        // Only what it takes from now on counts, and the numbers of its requests may be the same as the other camera's.
        recordingSequences.clear()
        auto.shift(more)
        brightest.shift(more)
        lights.clear()
        full = 0f
        lastResult = null
        val chosen = s.copy(lens = next.lens)
        memory.edit { putString("settings", chosen.toText()) }
        _state.update { it.copy(settings = chosen, caps = camera(chosen).info.caps(chosen, shownLift(chosen, room), shownCurve)) }
        focus.touch(null, lock = false, nowMs = 0)
        focus.restart(now)
        viewfinder = viewfinder(chosen, 1f)
        if (touched != null) viewfinder?.let { focus.touch(it.toSensor(touched.at), touched.locked, now, it.around(Point(0f, 0f), FINGER).width / 2) }
        sendRequest()
    }

    private fun closeSecond() {
        covered = false
        val last = second ?: return
        second = null
        last.session?.let(takers::remove)
        // The stage must not go over to it any more.
        last.developer?.let { it.stage.leaves(it, waits = false) }
        aside.execute {
            runCatching { last.session?.close() }
            runCatching { last.device?.close() }
            runCatching { last.developer?.close() }
        }
    }

    // endregion

    // region Camera and session

    @SuppressLint("MissingPermission") // Without it openCamera throws, handled below.
    private fun open(id: String) {
        opening = true
        try {
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    device = camera
                    colours.start()
                    sync()
                }

                override fun onDisconnected(camera: CameraDevice) = "Another app took the camera.".let { lost(camera, it) { if (opening) fail(it) } }

                override fun onError(camera: CameraDevice, error: Int) {
                    val message = when (error) {
                        ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "Another app is using the camera."
                        ERROR_CAMERA_DISABLED -> "The camera is turned off in the phone's settings."
                        else -> "The camera stopped working."
                    }
                    lost(camera, message) { if (opening) fail(message) }
                }
            })
        } catch (e: IllegalArgumentException) {
            opening = false
            Log.w(TAG, "camera $id", e)
            dropLens(id)
        } catch (e: CameraAccessException) {
            opening = false
            // Something in the way that passes, not the lens itself. One that is listed can always be opened.
            if (id in manager.cameraIdList || e.reason in PASSING) throw e
            Log.w(TAG, "camera $id", e)
            dropLens(id)
        } catch (e: SecurityException) {
            opening = false
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) throw e
            dropLens(id)
        }
    }

    private fun startSession(key: SessionKey, s: CameraSettings, surface: Surface) {
        closeSession()
        alone = false
        val clip = newRecorder(s, surface).also { recorder = it }
        worn = camera(s).info.burnt(s)
        stage()?.onCovered = { post { covered = true; keepCompany() } }
        val info = camera(s).info
        val outputs = listOfNotNull(OutputConfiguration(surface).takeUnless { info.seesRaw(s) }, OutputConfiguration(clip.surface))
        val fromRaw = info.usesRaw(s)
        // An encoder needs the clock the microphone is timed with. RAW pictures are paired with their metadata by the sensor's.
        outputs.last().timestampBase = if (fromRaw) OutputConfiguration.TIMESTAMP_BASE_SENSOR else OutputConfiguration.TIMESTAMP_BASE_MONOTONIC

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(ready: CameraCaptureSession) {
                if (recorder !== clip) return
                configuring = false
                configured = key
                session = ready
                (clip as? EncodedRecorder)?.developer?.let { takers[ready] = it }
                focus.restart(SystemClock.elapsedRealtime())
                handler.removeCallbacks(tick)
                handler.post(tick)
                sync()
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                if (recorder !== clip) return
                configuring = false
                // If something changed meanwhile, the failure is about a surface or a setting nobody wants any more.
                if (preview == null || wantedKey(_state.value.settings!!) != key) sync()
                else fail("This lens can't record with these settings. Try another size or frame rate.")
            }
        }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback)
        config.sessionParameters = request(record = false)
        configuring = true
        device!!.createCaptureSession(config)
    }

    private fun newRecorder(s: CameraSettings, surface: Surface): ClipRecorder = try {
        val c = camera(s).characteristics
        val info = camera(s).info
        val label = info.label(s)
        if (s.codec.isRaw) RawRecorder(context, c, s.size, s.fps, sensorMode(s), noise(s), s.codec, info.compression(s), encoders[Codec.APV]) { seen -> handler.post { onHighlights(seen, null) } }
        else {
            val newDeveloper = info.developed(s)?.let { { encoder: Surface?, packer: Packer? -> developer(s, surface, encoder, packer)() } }
            if (s.codec.prores != null) ProresRecorder(context, s.codec, s.size, s.fps, label) { newDeveloper!!(null, it) }
            else EncodedRecorder(context, s.codec, s.size, s.fps, label, newDeveloper?.let { new -> { encoder -> new(encoder, null) } })
        }
    } catch (e: Error) {
        // Out of memory for the RAW buffers, or the native library is missing.
        throw IOException("This phone can't prepare this kind of recording right now.", e)
    }

    /** What clips in Rec.709 go through, null for the others. One of a LUT that is gone or made for another curve has our own look, as the viewfinder will at once. */
    private fun look(s: CameraSettings): FloatArray? = camera(s).info.run {
        val curve = developed(s)?.takeIf { label(s) == null } ?: return null
        burnt(s)?.let { lookTable(lutsOf(context), it, curve) } ?: rec709Table(curve)
    }

    /** Another look for the next clip needs no new session. */
    private fun wear(s: CameraSettings) {
        val burnt = camera(s).info.burnt(s)
        if (burnt == worn) return
        worn = burnt
        developer?.wear(look(s) ?: return)
    }

    private val developer get() = (recorder as? EncodedRecorder)?.developer ?: (recorder as? ProresRecorder)?.developer

    private fun noise(s: CameraSettings) = { gain: Double -> sensorNoise(Build.MODEL, s.lens.cameraId, sensorMode(s)?.twoGains == true, gain) }

    /** What makes the clip and the viewfinder from this lens' RAW pictures, on its own or on the stage of another one's. It takes long, so it can be made on any thread. */
    private fun developer(s: CameraSettings, surface: Surface, encoder: Surface?, packer: Packer?, beside: Stage? = null): () -> RawDeveloper {
        val c = camera(s).characteristics
        val info = camera(s).info
        val mode = sensorMode(s)
        val noise = noise(s)
        val view = info.previewSize(s)?.takeIf { info.seesRaw(s) }?.let { RawView(surface, it, (c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90) / 90, s.lens.front, info.viewScale(s)) }
        val zoomed = zoomScale(s)?.let { scale ->
            // While one lens gives way to another the clip needs both their pictures of the same moment.
            val waits = scale.lenses.any { it.lens.cameraId.let(cameras::getValue).info.stabilization(s.copy(lens = it.lens)) >= Stabilization.LIGHT }
            Zoomed(s.lens, info.covered(s), if (waits) picturesAhead(s.fps) else 0, beside?.path ?: ZoomPath(scale.at(zoomMm.coerceIn(scale.range)), s.fps), scale.lenses.getOrNull(scale.lenses.indexOfFirst { it.lens == s.lens } + 1), known)
        }
        return {
            val gyro = info.stabilization(s).takeIf { it >= Stabilization.LIGHT }?.let {
                Gyro(context, pictureAxes(c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90, s.lens.front), it, moves = info.movesLens && !info.holdsLens(s), looks = info.movesLens && !info.holdsLens(s) || !info.feelsTurns)
            }
            RawDeveloper(
                c, s.size, s.fps, mode, unevenRows(Build.MODEL, s.lens.cameraId, s.fps), noise, info.noiseReduction(s), info.developed(s)!!, info.label(s), look(s), s.codec.layout, encoder, packer, gyro, view,
                { seen, result -> handler.post { onHighlights(seen, result) } }, colours.takeIf { it.exists && !s.lens.front }, zoomed, beside,
            )
        }
    }

    private fun closeSession() {
        closeSecond()
        // The same camera may be opened again at once.
        runCatching { aside.submit {}.get(3, TimeUnit.SECONDS) }
        zooming = null
        configured = null
        lastResult = null
        whiteBalanceSettled = false
        lights.clear()
        full = 0f
        session?.let(takers::remove)
        runCatching { session?.close() }
        session = null
        runCatching { recorder?.close() }
        recorder = null
        NativeDeveloper.tidy()
        exportsHeld = false
    }

    private fun closeCamera() {
        closeSession()
        colours.stop()
        runCatching { device?.close() }
        device = null
    }

    private fun fail(message: String) {
        opening = false
        configuring = false
        finishClip()
        closeCamera()
        _state.update { it.copy(phase = Phase.FAILED, message = message, live = null, faces = emptyList(), target = null) }
        if (closing) quit()
    }

    private fun quit() {
        thread.quitSafely()
        aside.shutdown()
    }

    private fun describe(e: Exception) = when (e) {
        is IOException -> e.message ?: "The camera stopped working."
        is SecurityException -> "UltraCam needs permission to use the camera."
        is CameraAccessException -> when (e.reason) {
            CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> "Another app is using the camera."
            CameraAccessException.CAMERA_DISABLED -> "The camera is turned off in the phone's settings."
            else -> "The camera stopped working."
        }
        else -> "The camera stopped working."
    }

    // endregion

    // region Requests

    private fun sendRequest() {
        val record = recording && !stopping
        val id = session!!.setSingleRepeatingRequest(request(record), Runnable::run, captures)
        if (record) recordingSequences += id
    }

    /** Starts something in the focus system with one frame, which belongs to the clip like any other. */
    private fun trigger(focusTrigger: Int) {
        if (_state.value.settings?.focus == null) {
            val record = recording && !stopping
            val id = session!!.captureSingleRequest(request(record, focusTrigger), Runnable::run, captures)
            if (record) recordingSequences += id
        }
        sendRequest()
    }

    /**
     * On the camera system's own thread, because ours can be busy for longer than a picture waits for what the camera says
     * about it. It would be developed like the one before it then, and go into a clip that has ended already.
     */
    private val captures = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(from: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val taker = takers[from]
            if (taker != null) taker.onCaptureResult(result) else if (from === session) recorder?.onCaptureResult(result)
            if (from === session) post { completed(from, result) }
        }

        private fun completed(from: CameraCaptureSession, result: TotalCaptureResult) {
            if (from !== session) return
            lastResult = result
            val gain = result.asked?.takeUnless { it.fromRaw }?.let { cameraLift(result) / it.expected } ?: 1f
            synchronized(missing) {
                missing.addLast((result[CaptureResult.SENSOR_TIMESTAMP] ?: 0) to gain)
                if (missing.size > 8) missing.removeFirst()
            }
            if (result[CaptureResult.CONTROL_AWB_MODE] != CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                whiteBalanceSettled = false // it starts anew after a fixed colour
            } else if (!whiteBalanceSettled && result[CaptureResult.CONTROL_AWB_STATE] == CameraMetadata.CONTROL_AWB_STATE_CONVERGED) {
                whiteBalanceSettled = true
                if (_state.value.settings?.whiteBalance == WhiteBalance.LOCKED) syncSoon()
            }
            if (!stopping) {
                stage()?.let { stage -> _state.value.settings?.let { viewfinder = viewfinder(it, stage.part) } }
                expose(result)
                aim(result)
                keepCompany()
            }
        }

        override fun onCaptureSequenceCompleted(from: CameraCaptureSession, sequenceId: Int, frameNumber: Long) = post { if (from === session) ended(sequenceId) }

        override fun onCaptureSequenceAborted(from: CameraCaptureSession, sequenceId: Int) = post { if (from === session) ended(sequenceId) }

        private fun ended(sequenceId: Int) {
            recordingSequences -= sequenceId
            if (stopping && recordingSequences.isEmpty()) {
                finishClip()
                sync()
            }
        }
    }

    private fun lifts(s: CameraSettings) = sensorMode(s)?.let { lifts.getOrPut(s.lens.cameraId to it) { Lifts() } }

    private fun exposure(s: CameraSettings) =
        camera(s).info.exposure(s, auto.light, flickerHz, s.iso?.let { if (iso.value == 0.0) iso.jump(it); iso.value.roundToInt() }, calm, shutterNs, brightest.at(auto.light))
            .also { if (s.iso == null) iso.jump(it.iso); shutterNs = it.shutterNs }

    private fun onHighlights(seen: Highlights, result: TotalCaptureResult?) {
        val asked = result?.asked
        full = if (asked?.raised == true) 0f else seen.full // which less gain will bring back
        if (asked == null) return
        val now = SystemClock.elapsedRealtime()
        // What is full could be any brighter.
        val light = log2(seen.top.coerceAtLeast(0.001f) * SENSOR_WHITE * lift(result)) + if (seen.top > 0.97f) 1.5 else 0.0
        if (brightest.onSeen(light - asked.exposure.light, now)) brightestChanged = true
        // A thousandth of the picture's width while the shutter is wide open is 4 pixels in 4K. People move, even in front of a phone that doesn't.
        if (seen.moved == null || seen.moved > 0.001f || focus.face != null) stirredAtMs = now
        if (!recording) calm = now - stirredAtMs > 1000
    }

    /** In quarters of a stop, because the interface doesn't have to follow every small change. Only false colour needs it closer. */
    private fun shownLift(s: CameraSettings, room: Float = 1f): Float {
        val exposure = exposure(s)
        val sensorIso = sensorIso(s, exposure)
        val steps = if (Aid.FALSE_COLOUR in s.aids) 16 else 4
        return 2f.pow(floor(log2(exposure.iso / sensorIso.toFloat() * expectedLift(s, sensorIso) * room) * steps) / steps)
    }

    private fun sensorIso(s: CameraSettings, exposure: Exposure, brightest: Double = this.brightest.at(exposure.light)) = camera(s).info.sensorIso(s, exposure.iso, lifts(s)?.newest ?: 1f, brightest)

    private fun expectedLift(s: CameraSettings, sensorIso: Int) = lifts(s)?.expect(sensorIso) ?: 1f

    /** Moves the exposure a step further towards what is set or needed, and measures the light. */
    private fun expose(result: TotalCaptureResult) {
        val s = _state.value.settings ?: return
        val asked = result.asked ?: return
        if (outdated(s)) return
        val now = SystemClock.elapsedRealtime()
        when (result[CaptureResult.STATISTICS_SCENE_FLICKER]) {
            CameraMetadata.STATISTICS_SCENE_FLICKER_50HZ -> flickerHz = 100
            CameraMetadata.STATISTICS_SCENE_FLICKER_60HZ -> flickerHz = 120
        }
        val turned = asked.view != shownCurve
        if (turned) {
            shownCurve = asked.view
            lights.clear() // the meter may still see a picture in the old curve
        }
        lights.addLast(asked.exposure.light)
        if (lights.size > 3) lights.removeFirst()

        var changes = turned || brightestChanged
        brightestChanged = false
        val roomNow = developer?.takeIf { asked.fromRaw }?.room ?: 1f
        if (abs(log2(roomNow / room)) > 0.05f) {
            room = roomNow
            changes = true
        }
        if (result[CaptureResult.SENSOR_SENSITIVITY]?.let { lifts(s)?.learn(it, cameraLift(result)) } == true) changes = true
        if (s.iso != null && iso.advance(s.iso, now)) changes = true
        val gently = recording && !focus.touchedSince(now - 2_000)
        if (s.iso != null && s.shutterNs != null) {
            auto.follow(Exposure(s.iso, s.shutterNs).light)
        } else if (!focus.locked) {
            if (auto.advance(gently, now)) changes = true
        }
        if (!focus.locked && (s.iso == null || s.shutterNs == null) && now - meteredAtMs >= METER_EVERY_MS) meterLight(s, now)
        if (changes) showExposure(s)
    }

    private fun showExposure(s: CameraSettings) {
        sendRequest()
        val lift = shownLift(s, room)
        val shown = Triple(s, lift, shownCurve)
        if (shownCaps != shown) {
            shownCaps = shown
            _state.update { it.copy(caps = camera(s).info.caps(s, lift, shownCurve)) }
        }
    }

    /** Reads the viewfinder for automatic exposure. */
    private fun meterLight(s: CameraSettings, nowMs: Long) {
        val surface = preview ?: return
        val size = _previewSize.value ?: return
        val view = viewfinder ?: return
        meteredAtMs = nowMs
        meter.read(surface, size) { pixels, width ->
            // Nobody knows which of its last pictures the screen shows, so they have to be about the same.
            if (surface !== preview || _state.value.settings != s || outdated(s) || focus.locked || stopping) return@read
            if (lights.size < 3 || lights.max() - lights.min() > 0.5) return@read
            val curve = shownCurve
            val spot = focus.lightArea(view)?.let(view::toScreen)
            val scale = scales.getOrPut(curve) { lightScale(curve) }
            val night = if (spot != null) 0f else nightfall(lights.last(), lastResult?.get(CaptureResult.LENS_APERTURE) ?: 1.6f)
            val error = metering(pixels, width, spot, focus.face?.let(view::toScreen), scale) - s.ev + night
            // The viewfinder ends below what the sensor can hold, so what is that bright there is looked up in a RAW picture.
            val bright = curve != null && shareAbove(pixels, (curve.record(0.85 * min(SENSOR_WHITE * shownLift(s), viewPeak(curve, s.look))) * 255).toInt()) > 0
            if (!bright) full = 0f else if (!recording && nowMs - probedAtMs > 250) {
                probedAtMs = nowMs
                session!!.captureSingleRequest(request(record = false, probe = true), Runnable::run, captures)
            }
            // Who touches something or turns the exposure up wants it that bright.
            val lost = if (spot != null || s.ev > 0) 0f else full
            auto.onReading(error, lost, lights.last(), camera(s).info.lightRange(s), SystemClock.elapsedRealtime())
            if (!auto.settled) sendRequest()
        }
    }

    /** Heads can be followed from now on, or not any more. */
    private fun findHeads(can: Boolean) {
        findsHeads = can
        cameras = cameras.mapValues { (_, camera) -> camera.copy(info = camera.info.copy(follows = follows(camera.faceMode, can))) }
        val s = _state.value.settings ?: return
        _state.update { it.copy(caps = camera(s).info.caps(s, shownLift(s, room), shownCurve)) }
    }

    /** Moves focus along with a face and freezes it when that was asked for. */
    private fun aim(result: TotalCaptureResult) {
        val s = _state.value.settings ?: return
        val view = viewfinder ?: return
        if (outdated(s)) return
        val now = SystemClock.elapsedRealtime()
        focus.follow = camera(s).info.follow(s)
        focus.least = view.around(Point(0f, 0f), 0.05f).width
        val followed = focus.followedHead
        val upright = _previewSize.value?.run { FrameSize(height, width) }
        if (finds(s) && s.focus == null && !focus.locked && upright != null) {
            headFinder.look(preview!!, upright, followed?.let(view::toScreen)?.let { (a, b) -> Area(a.x, a.y, b.x, b.y) }) { heads, close, takenMs ->
                post { if (!outdated(s)) focus.onHeads(heads.map(view::toSensor), takenMs, followed.takeIf { close }) }
            }
        }
        // Without looking for faces there are none, which also lets go of the one that was followed.
        focus.onFaces(result[CaptureResult.STATISTICS_FACES].orEmpty().takeIf { finds(s) }.orEmpty().map { face ->
            val area = face.bounds.run { Area(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()) }
            // Some cameras report an eye they can't see as a corner of the sensor.
            FoundFace(area, listOfNotNull(face.leftEyePosition, face.rightEyePosition).map { Point(it.x.toFloat(), it.y.toFloat()) }.filter { it in area }, face.id)
        }, now)
        // The exposure is turned beside what is touched, so without that nothing could turn it back.
        if (!focus.touched && s.ev != 0f) choose(s.copy(ev = 0f))
        // With every picture, or the boxes would run after the people in it. By hand focus is on nobody, only the light still goes by them.
        _state.update { it.copy(faces = if (finds(s) && s.focus == null) focus.faces(view) else emptyList(), target = focus.target(view, byHand = !focusesItself(s))) }
        val focusState = if (focusesItself(s)) result[CaptureResult.CONTROL_AF_STATE] else null
        when {
            focus.onState(result.asked?.focus ?: return, focusState, auto.settled, now) -> trigger(CameraMetadata.CONTROL_AF_TRIGGER_START)
            now - sentAtMs > FOLLOW_EVERY_MS && movedFrom(sentFocus, focus.focusArea(view)) -> sendRequest()
        }
    }

    /** Whether the running session is about to be replaced, or has lost its surface. */
    private fun outdated(s: CameraSettings) = preview == null || configured != wantedKey(s)

    private fun finds(s: CameraSettings) = camera(s).info.follow(s) != Follow.OFF

    private fun focusesItself(s: CameraSettings) = s.focus == null &&
        camera(s).characteristics[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true

    /** For the lens in charge, or [on] the second one. */
    private fun request(record: Boolean, focusTrigger: Int = CameraMetadata.CONTROL_AF_TRIGGER_IDLE, probe: Boolean = false, on: Second? = null): CaptureRequest {
        val s = _state.value.settings!!.let { if (on == null) it else it.copy(lens = on.lens) }
        val camera = camera(s)
        val c = camera.characteristics
        return (if (on == null) device else on.device)!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            val fromRaw = camera.info.seesRaw(s)
            if (!fromRaw) addTarget(preview!!)
            if (on != null) addTarget(on.developer!!.surface) else if (record || probe || fromRaw) addTarget(recorder!!.surface)

            // The sensor goes by this and not by the frame duration, also at the rates that the camera doesn't list, see listedRate.
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(s.fps, s.fps))
            // The same place is as bright for both.
            val bright = brightest.at(auto.light)
            val exposure = if (on == null) exposure(s) else camera.info.exposure(s, auto.light + (stage()?.offset ?: 0.0), flickerHz, null, calm, shutterNs, bright)
            val sensorIso = if (on == null) sensorIso(s, exposure) else sensorIso(s, exposure, bright)
            val asked = Asked(focus.number, exposure, exposure.iso / sensorIso.toFloat(), camera.info.viewCurve(s), expectedLift(s, sensorIso), probe || !record, fromRaw, raised = sensorIso > sensorIso(s, exposure, Double.POSITIVE_INFINITY))
            setTag(asked)
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_SENSITIVITY, sensorIso)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure.shutterNs)
            set(CaptureRequest.SENSOR_FRAME_DURATION, NS_PER_SECOND / s.fps)

            val view = viewfinder
            if (on == null) {
                sentFocus = view?.let(focus::focusArea)
                sentAtMs = SystemClock.elapsedRealtime()
            }
            if (focusesItself(s)) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, focusTrigger)
                val area = if (on == null) sentFocus else sentFocus?.let { view?.toScreen(it) }?.let { (a, b) -> viewfinder(s, partOf(on))?.toSensor(Area(a.x, a.y, b.x, b.y)) }
                measureIn(CaptureRequest.CONTROL_AF_REGIONS, area, c[CameraCharacteristics.CONTROL_MAX_REGIONS_AF])
            } else {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                if (s.focus != null) set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focus)
            }

            if (on == null && finds(s) && camera.faceMode != null) set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, camera.faceMode)
            set(CaptureRequest.FLASH_MODE, if (s.torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)

            val whiteBalance = when (s.whiteBalance) {
                WhiteBalance.AUTO, WhiteBalance.LOCKED -> CameraMetadata.CONTROL_AWB_MODE_AUTO
                WhiteBalance.DAYLIGHT -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
                WhiteBalance.CLOUDY -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                WhiteBalance.TUNGSTEN -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
                WhiteBalance.FLUORESCENT -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
                WhiteBalance.KELVIN -> CameraMetadata.CONTROL_AWB_MODE_OFF
            }
            if (c[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES]?.contains(whiteBalance) == true) {
                set(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
            }
            if (Build.VERSION.SDK_INT >= 36 && s.whiteBalance == WhiteBalance.KELVIN) {
                set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_CCT)
                set(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE, s.kelvin)
                set(CaptureRequest.COLOR_CORRECTION_COLOR_TINT, s.tint)
            }
            // A new session starts from a wrong colour, so it has to settle before it can be locked.
            set(CaptureRequest.CONTROL_AWB_LOCK, s.whiteBalance == WhiteBalance.LOCKED && whiteBalanceSettled)

            val stabilization = camera.info.stabilization(s)
            val held = camera.info.holdsLens(s)
            // Where we develop the clip we steady it, too.
            val steadies = stabilization >= Stabilization.LIGHT && !camera.info.develops
            if (camera.info.movesLens) {
                set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (held) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
                runCatching { set(LENS_HELD, intArrayOf(if (held) 1 else 2)) } // Other phones don't know it.
            }
            set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (steadies) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            if (record && steadies) runCatching { set(STABILIZER_RECORDS, 1) } // Other phones don't know it.
            // Where we develop the clip, the preview keeps its noise: log lifts the shadows here, and in open gate the phone smears
            // colours and details out of those together with the noise.
            val curve = camera.info.viewCurve(s)
            set(CaptureRequest.NOISE_REDUCTION_MODE, if (curve != null || camera.info.noiseReduction(s) == 0) CameraMetadata.NOISE_REDUCTION_MODE_OFF else CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
            if (curve != null) {
                set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                val peak = SENSOR_WHITE * asked.lift * asked.expected
                // It changes how the camera shares out gain, so only what the camera leaves to us at any light may count here. With the rest the two would
                // chase each other. False colour has to see the sensor's limit, which this cuts off.
                val always = max(1, (sensorMode(s)?.lowestIso ?: 0) / camera.info.isoRange.first)
                val boost = if (Aid.FALSE_COLOUR in s.aids) 100
                else viewBoost(SENSOR_WHITE * asked.lift * always, viewPeak(curve, s.look), c[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]?.upper ?: 100)
                set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost)
                val points = toneCurve(peak * 100 / boost, curve::record)
                set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(points, points, points))
            }
            if (camera.info.usesRaw(s)) {
                // How the lens darkens towards the corners, which RAW pictures still show.
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                sensorMode(s)?.let { set(SENSOR_MODE, intArrayOf(it.mode)) }
                // The clip is cut from the middle of the sensor, so the preview shows the same part.
                if (curve != null && !s.codec.isRaw) sensor(s).let {
                    val cut = if (stabilization >= Stabilization.LIGHT && !steadies) stabilization.room.toFloat() else it.width / (s.size.width * developedScale(it, s.size)).toFloat()
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, cut)
                }
            }
        }.build()
    }

    /** How much of what the second lens has is shown, see [Viewfinder]. */
    private fun partOf(on: Second): Float {
        val s = _state.value.settings!!
        val lenses = zoomScale(s)?.lenses ?: return 1f
        fun own(lens: Lens) = lenses.find { it.lens == lens }?.own ?: 0.0
        return ((stage()?.part ?: 1f) * 2.0.pow(own(on.lens) - own(s.lens)).toFloat()).coerceAtMost(1f)
    }

    private fun CaptureRequest.Builder.measureIn(key: CaptureRequest.Key<Array<MeteringRectangle>>, area: Area?, most: Int?) {
        if (area == null || most == null || most < 1) return
        val left = area.left.toInt().coerceAtLeast(0)
        val top = area.top.toInt().coerceAtLeast(0)
        set(key, arrayOf(MeteringRectangle(left, top, area.width.toInt(), area.height.toInt(), MeteringRectangle.METERING_WEIGHT_MAX)))
    }

    private fun TotalCaptureResult.readout(): LiveReadout? {
        val exposure = asked?.exposure ?: return null
        return LiveReadout(exposure.iso, exposure.shutterNs, get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f)
    }

    // endregion

    // region Recording

    /** First stops sending frames; [finishClip] follows when the last one has arrived. */
    private fun stopClip(message: String? = null) {
        if (!recording || stopping) return
        stopping = true
        stopMessage = message
        _state.update { it.copy(phase = Phase.SAVING) }
        handler.postDelayed(lastFramesTimeout, LAST_FRAMES_WAIT_MS)
        if (preview != null) sendRequest() else session!!.stopRepeating()
    }

    private fun finishClip() {
        if (!recording) return
        handler.removeCallbacks(lastFramesTimeout)
        recording = false
        stopping = false
        _state.update { it.copy(phase = Phase.SAVING) }
        val saved = runCatching { recorder!!.stop() }
        exportsHeld = false
        val problem = saved.exceptionOrNull()
        if (problem != null) Log.e(TAG, "stop", problem)
        _state.update {
            it.copy(
                lastClip = saved.getOrNull() ?: it.lastClip,
                stats = recorder!!.stats.value,
                message = if (problem == null) stopMessage else (problem as? IOException)?.message ?: "The clip couldn't be saved.",
                zoom = it.settings?.let(::zoomOf),
            )
        }
    }

    private fun publishLive() {
        val s = _state.value.settings ?: return
        val left = secondsLeft(s)
        val stats = if (recording) recorder!!.stats.value else _state.value.stats
        val view = viewfinder
        _state.update {
            it.copy(
                live = lastResult?.readout() ?: it.live, secondsLeft = left, stats = stats,
                faces = it.faces.takeUnless { view == null || outdated(s) }.orEmpty(), target = it.target.takeUnless { view == null },
            )
        }
        if (!recording || stopping) return
        val now = SystemClock.elapsedRealtime()
        if (stats.frames != lastFrames) {
            lastFrames = stats.frames
            lastFrameAtMs = now
        }
        // Recorders have no other way to say that they failed halfway.
        if (now - lastFrameAtMs > STALLED_MS) stopClip("Recording stopped because of a problem. The clip up to then was saved.")
        else if (left == 0L) stopClip("Storage is almost full, so the recording was stopped and saved.")
    }

    private fun secondsLeft(s: CameraSettings) = secondsLeft(
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes, bytesPerSecond(s.codec, s.size, s.fps, sensorMode(s)?.bits ?: 10, camera(s).info.compression(s))
    )

    // endregion

    // Last, because the camera thread starts at once and needs every property above.
    init {
        post(::sync)
    }
}
