package com.ultracam.camera

import android.hardware.camera2.CameraMetadata
import com.ultracam.CameraSettings
import com.ultracam.Aid
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FocusArea
import com.ultracam.Follow
import com.ultracam.FrameSize
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.Lens
import com.ultracam.LensCaps
import com.ultracam.Microphones
import com.ultracam.RawCompression
import com.ultracam.SHADED_AIDS
import com.ultracam.Spot
import com.ultracam.Stabilization
import com.ultracam.WhiteBalance
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

// The decisions of the camera engine that need no phone, so they can be unit tested.

internal const val AUDIO_BITRATE = 256_000
internal const val NS_PER_SECOND = 1_000_000_000L
private const val STORAGE_RESERVE = 1_000_000_000L
private val VIDEO_RATES = listOf(24, 25, 30, 50, 60, 120)

/** With one gain and 10 bits the sensor's shadows are much noisier below this ISO. */
private const val TEN_BIT_ISO = 200

/** The lowest ISO to set by hand. The sensor can't go lower than for [LensInfo.lowestAutoIso], so below that a clip has less noise, given the light, and fewer highlights. */
private const val LOWEST_ISO = 100

/** So much above [cleanIso], because what the driver keeps back wanders while the pictures already asked for are on their way. */
private const val CLEAN_FOR_SURE = 1.15f

/** Automatic exposure lets the night stay dark rather than going further than this ISO of the sensor. */
private const val HIGHEST_AUTO_ISO = 3200

internal data class LensCandidate(val lens: Lens, val logical: Boolean, val listed: Boolean)

/** Back lenses from wide to long, then front ones, each focal length once. */
internal fun pickLenses(candidates: List<LensCandidate>): List<Lens> {
    val picked = mutableListOf<Lens>()
    for ((lens) in candidates.sortedWith(compareBy({ it.logical }, { !it.listed }))) {
        if (picked.none { it.front == lens.front && sameView(it, lens) }) picked += lens
    }
    return picked.sortedWith(compareBy({ it.front }, { it.equivalentMm }))
}

/** Within 5 %: the logical camera and its main lens may round to different millimetres. */
internal fun sameView(a: Lens, b: Lens) =
    abs(a.equivalentMm - b.equivalentMm) * 20 <= min(a.equivalentMm, b.equivalentMm)

/** The lens nearest to [mm], on the other side of the phone only if there is none on this one. */
internal fun closestLens(lenses: List<Lens>, mm: Int, front: Boolean) =
    lenses.minByOrNull { abs(it.equivalentMm - mm) + if (it.front != front) 1000 else 0 }

internal fun equivalentMm(focalMm: Float, sensorWidthMm: Float, sensorHeightMm: Float) =
    (focalMm * hypot(36f, 24f) / hypot(sensorWidthMm, sensorHeightMm)).roundToInt()

internal fun rawSizes(full: FrameSize) =
    listOf(full, FrameSize(full.width, full.width * 9 / 16 / 8 * 8)).filter { it.height <= full.height }.distinct()

/** How many RAW pixels in each direction become one pixel of a developed picture: as many as fit across the sensor. */
internal fun developedScale(sensor: FrameSize, size: FrameSize) = sensor.width / size.width

/**
 * What is developed of the [rows] that are read for a clip of [size]: all there is when it needs room to move in. Where that is too much to
 * be cleaned in time it is an eighth more lines than the clip could show, about what there is with two gains.
 */
internal fun developedSize(sensor: FrameSize, rows: Int, size: FrameSize, moves: Boolean, fps: Int): FrameSize {
    if (!moves) return size
    val all = developedScale(sensor, size).let { FrameSize(sensor.width / it and -2, rows / it and -2) }
    return if (effort(all, fps) > 0) all else all.copy(height = min(all.height, all.width * size.height / size.width * 9 / 8 and -2))
}

/** The rate to ask the camera for. Hardly any lists the European ones, but as we time every picture ourselves it can go slower than one it has. */
internal fun listedRate(fps: Int) = when (fps) { 25 -> 30; 50 -> 60; else -> fps }

/** [minFrameNs] is 0 when the camera doesn't report it. */
internal fun usableRates(fixedRates: Collection<Int>, minFrameNs: Long, encoderTakes: (Int) -> Boolean = { true }) =
    VIDEO_RATES.filter {
        // 1 % slack: cameras round the duration of their own fastest rate up.
        listedRate(it) in fixedRates && minFrameNs * 100 <= NS_PER_SECOND / it * 101 && encoderTakes(it)
    }

/**
 * This phone reports 30 fps as its limit for 4K and RAW, but records both at 60 on every lens.
 * shortcut: only the phone that was measured, add others by comparing their camera app in `dumpsys media.camera`.
 */
internal fun understatesSpeed(model: String) = model == "CPH2841"

/** The same phone says that no lens has optical stabilization. Its camera files list one for these three, and they do react to the setting. */
internal fun hidesStabilization(model: String, cameraId: String) = understatesSpeed(model) && cameraId in listOf("2", "4", "5")

/**
 * How to ask for faces, null when the camera can't find any. Only FULL tells where the eyes are. This phone lists just
 * SIMPLE, but its own camera app asks for FULL and the camera answers that it does it.
 */
internal fun faceMode(model: String, listed: IntArray): Int? = when {
    CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in listed -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE !in listed -> null
    understatesSpeed(model) -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
    else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
}

/** Whom focus can follow with that [faceMode]. Android has no heads, only our own [HeadFinder] does. */
internal fun follows(faceMode: Int?, findsHeads: Boolean) = Follow.entries.filter {
    when (it) {
        Follow.OFF -> faceMode != null || findsHeads
        Follow.EYES -> faceMode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
        Follow.FACE -> faceMode != null
        Follow.HEAD -> findsHeads
    }
}

/**
 * Another way to read the sensor than the camera would choose. [mode] is the driver's number for it. Of the RAW picture only the
 * first [rows] are filled, with values of [bits] bits.
 * With [twoGains], dual conversion gain, every pixel is read with a high and a low gain at once and both are merged, which keeps
 * the highlights and takes noise out of the shadows. Asked for less than [lowestIso], the camera shortens the exposure instead.
 * Above [highestIso] it gives away highlights. The sensor is asked for [spare] times less gain than the picture needs, because
 * so much of its highlights still fits into the log curves; the more light there is, the less gain the driver gives anyway, see [cameraLift].
 * From [waitsAt] to [cleanIso] more gain would cost highlights and take out no noise, so it goes from one straight to the other,
 * and is asked for as much more as the driver keeps back.
 */
internal data class SensorMode(val mode: Int, val rows: Int, val bits: Int, val highestIso: Int = 0, val lowestIso: Int = 0, val spare: Float = 1f, val twoGains: Boolean = true, val waitsAt: Int = 0)

/**
 * The best such mode for a RAW picture [height] rows high, saved as it is or [developed] by us; null for the camera's own choice. The 14 mm lens
 * has no two gains, the others lack the full height or 60 fps with them. 120 fps is only there with one gain, on two lenses.
 * shortcut: only the phone that was measured, because the driver lists its modes nowhere but in its log.
 */
internal fun sensorMode(model: String, cameraId: String, height: Int, fps: Int, developed: Boolean = false): SensorMode? = when {
    !understatesSpeed(model) -> null
    fps > 60 -> if (!developed) null else when (cameraId) {
        "2" -> SensorMode(40, 2296, 10, twoGains = false)
        "4" -> SensorMode(31, 2304, 10, twoGains = false)
        else -> null
    }
    cameraId == "2" -> SensorMode(27, 2552, 12, highestIso = 1600, spare = 2f)
    // Its high gain is always what was asked for, and only the low one depends on the light. So it is asked for more.
    cameraId == "4" -> SensorMode(23, 2560, 14, highestIso = 1600, lowestIso = 200, spare = 0.5f)
    cameraId == "5" && fps <= 30 -> if (height <= 2560) SensorMode(14, 2560, 12, highestIso = 1600, waitsAt = 200) else SensorMode(6, 3072, 12, highestIso = 1600, waitsAt = 200)
    // With two gains the camera reports no colour matrix, and what the maker stored for the front lens is a dummy.
    cameraId == "1" && fps <= 30 && !developed -> SensorMode(12, 2560, 12, highestIso = 200)
    else -> null
}?.takeIf { height <= it.rows }

/**
 * How much too high the 14 mm sensor reports the first and third of every eight rows, and too low the fifth and seventh, in steps of
 * 10 bits. Measured in the dark at three ISOs. Towards the edges, where the lens darkens most, it showed as stripes.
 */
internal fun unevenRows(model: String, cameraId: String, fps: Int) = if (!understatesSpeed(model) || cameraId != "3") 0f else if (fps > 30) 0.03f else 0.062f

/** From this ISO of its own on, the sensor's read noise falls from 7 electrons to less than 3. On the other lenses it falls evenly. Measured in RAW pictures on 2026-12-27. */
internal fun cleanIso(model: String, cameraId: String) = 500.takeIf { understatesSpeed(model) && (cameraId == "1" || cameraId == "5") }

/**
 * What the sensor's noise does to a RAW value x between 0 and 1, by the [gain] it really has, as an ISO: x varies by the first times x and the second.
 * What Android says is up to 1.7 times too much on some lenses of this phone and up to half too little on others, and by how much shadows are made brighter again depends on it. Measured in
 * RAW pictures on 2026-12-27: how many electrons fill a pixel at 100, and how many reading it adds.
 */
internal fun sensorNoise(model: String, cameraId: String, twoGains: Boolean, gain: Double): Pair<Double, Double>? {
    if (!understatesSpeed(model)) return null
    val (fills, read) = when (cameraId) {
        "2" -> if (twoGains) 54_000 to listOf(100 to 8.2, 275 to 4.6, 400 to 3.3, 800 to 2.7, 1800 to 1.9) else 55_000 to listOf(100 to 33.0, 200 to 19.0, 400 to 10.0, 800 to 5.8, 1600 to 3.4, 6400 to 2.3)
        "3" -> 18_000 to listOf(100 to 9.4, 200 to 5.7, 400 to 3.7, 800 to 2.6, 6400 to 1.7)
        "4" -> 31_000 to if (twoGains) listOf(120 to 10.0, 350 to 5.5, 800 to 3.7, 1600 to 3.1) else listOf(100 to 19.0, 200 to 9.4, 400 to 4.6, 800 to 3.7)
        "1", "5" -> if (twoGains && cameraId == "1") return null else 22_900 to if (twoGains) listOf(100 to 8.7, 200 to 6.7, 450 to 6.3, 500 to 1.8, 1400 to 1.4) else listOf(100 to 14.0, 200 to 9.0, 450 to 7.0, 500 to 2.8, 800 to 2.0, 1600 to 1.5)
        else -> return null
    }
    val (below, above) = read.zipWithNext().run { firstOrNull { gain < it.second.first } ?: last() }
    val part = (ln(gain / below.first) / ln(above.first.toDouble() / below.first)).coerceIn(0.0, 1.0)
    val full = fills * 100 / gain
    return 1 / full to (below.second * (above.second / below.second).pow(part) / full).pow(2)
}

/** "DCG tall": everything the sensor gives with two gains, where that works up to 60 fps. More than 4K, less than open gate. */
internal fun tallSize(model: String, cameraId: String, sensor: FrameSize): FrameSize? =
    sensorMode(model, cameraId, 2160, 60, developed = true)?.let { FrameSize(sensor.width, it.rows) }

/** To find the same settings again the next time the app starts. */
internal fun CameraSettings.toText() =
    listOf(lens.cameraId, codec, size.width, size.height, fps, iso, shutterNs, focus, whiteBalance, stabilization, curve, look, ev, kelvin, tint, follow, aids.joinToString(","), compression, dualGain, noiseReduction, pro, area, spot.x, spot.y, noiseReductionNormal, isoSmooth, microphones, burn).joinToString(";")

/** Null when [text] isn't from this version of the app. When its lens isn't there, [otherwise] takes its place. */
internal fun settingsFrom(text: String?, lenses: List<Lens>, otherwise: Lens): CameraSettings? = runCatching {
    val v = text!!.split(";")
    CameraSettings(
        lenses.find { it.cameraId == v[0] } ?: otherwise, Codec.valueOf(v[1]), FrameSize(v[2].toInt(), v[3].toInt()), v[4].toInt(),
        v[5].toIntOrNull(), v[6].toLongOrNull(), v[7].toFloatOrNull(), WhiteBalance.valueOf(v[8]),
        // Names that older versions had are left out, not the rest along with them.
        Stabilization.entries.find { it.name == v[9] } ?: Stabilization.MEDIUM, Curve.entries.find { it.name == v[10] } ?: Curve.OLOG2, v[11], v[12].toFloat(), v[13].toInt(), v[14].toInt(),
        // It was only on or off once.
        if (v[15] == "false") Follow.OFF else Follow.entries.find { it.name == v[15] } ?: Follow.EYES,
        v[16].split(",").mapNotNull { name -> Aid.entries.find { it.name == name } }.toSet(),
        // Versions before they had these didn't write them.
        v.getOrNull(17)?.let(RawCompression::valueOf) ?: RawCompression.LOSSLESS, v.getOrNull(18) != "false", v.getOrNull(19)?.toInt() ?: 2, v.getOrNull(20) != "false",
        FocusArea.entries.find { it.name == v.getOrNull(21) } ?: FocusArea.AUTO, if (v.size < 24) Spot(0.5f, 0.5f) else Spot(v[22].toFloat(), v[23].toFloat()), noiseReductionNormal = v.getOrNull(24)?.toInt() ?: 3, isoSmooth = v.getOrNull(25) == "true",
        microphones = Microphones.entries.find { it.name == v.getOrNull(26) } ?: Microphones.STEREO, burn = v.getOrNull(27) == "true",
    )
}.getOrNull()

/** Without PRO every lens makes clips in the sizes of the [main] one: a clip can't change its size when the zoom goes to another lens, and their own differ by a few pixels. */
internal fun LensInfo.withSizesOf(main: LensInfo): LensInfo {
    if (!develops || !main.develops || sensor == null) return this
    return copy(shared = modes.mapValues { (codec, own) ->
        val rates = own.maxBy { it.key.pixels }.value
        main.modes[codec].orEmpty().filterKeys { it.width <= sensor.width && it.height <= sensor.height }
            .mapValues { (size, all) -> own[size] ?: all.filter { it in rates } }.filterValues { it.isNotEmpty() }.ifEmpty { own }
    })
}

/** What one lens can do. [modes] has the frame rates that work for every codec and size. */
internal data class LensInfo(
    val modes: Map<Codec, Map<FrameSize, List<Int>>>,
    val isoRange: IntRange,
    val shutterRangeNs: LongRange,
    val nearestFocus: Float,
    val movesLens: Boolean,
    val movesPicture: Boolean,
    /** Whether the phone has a gyroscope. */
    val feelsTurns: Boolean = false,
    /** Whether we make every clip from RAW, with our own exposure, instead of the camera. */
    val develops: Boolean = false,
    /** Whether the phone's APV encoder can make UCRAW clips smaller. */
    val packs: Boolean = false,
    /** See [LOG_ISO]. */
    val logIso: Int = LOG_ISO,
    /** [com.ultracam.camera.cleanIso] for this lens. */
    val cleanIso: Int? = null,
    val kelvinRange: IntRange? = null,
    val evRange: ClosedFloatingPointRange<Float> = 0f..0f,
    val follows: List<Follow> = emptyList(),
    val hasTorch: Boolean = false,
    /** The largest RAW picture. */
    val sensor: FrameSize? = null,
    /** [com.ultracam.camera.sensorMode] for this lens. */
    val sensorModes: (height: Int, fps: Int, developed: Boolean) -> SensorMode? = { _, _, _ -> null },
    /** The sizes the camera has for the viewfinder. */
    val previews: List<FrameSize> = emptyList(),
    /** Instead of [modes] without PRO, see [withSizesOf]. */
    val shared: Map<Codec, Map<FrameSize, List<Int>>>? = null,
) {
    /** Without PRO only what plays everywhere as it is. */
    private fun modes(s: CameraSettings) = if (s.pro) modes else (shared ?: modes).filterKeys { !it.isLog && !it.isRaw }.ifEmpty { modes }

    private fun shutterRange(fps: Int) =
        shutterRangeNs.first..min(shutterRangeNs.last, NS_PER_SECOND / fps).coerceAtLeast(shutterRangeNs.first)

    /** Moves everything this lens can't do to the nearest thing it can. */
    fun settle(wanted: CameraSettings): CameraSettings {
        val modes = modes(wanted)
        val codec = listOf(wanted.codec, if (wanted.pro) Codec.HEVC10 else Codec.HEVC8).find { it in modes } ?: modes.keys.first()
        val sizes = modes.getValue(codec)
        val size = if (wanted.size in sizes) wanted.size else sizes.keys.minBy { abs(it.pixels - wanted.size.pixels) }
        val fps = sizes.getValue(size).minBy { abs(it - wanted.fps) }
        val chosen = if (wanted.pro) wanted else wanted.copy(
            iso = null, shutterNs = null, focus = null, area = FocusArea.AUTO, whiteBalance = WhiteBalance.AUTO, curve = Curve.REC709, look = LOOK_REC709,
            aids = wanted.aids - SHADED_AIDS, dualGain = true,
        )
        return chosen.copy(
            codec = codec,
            size = size,
            fps = fps,
            shutterNs = chosen.shutterNs?.coerceIn(shutterRange(fps)),
            focus = chosen.focus?.takeIf { nearestFocus > 0 }?.coerceIn(0f, nearestFocus),
            ev = if (wanted.pro) 0f else wanted.ev.coerceIn(evRange),
            whiteBalance = chosen.whiteBalance.takeUnless { it == WhiteBalance.KELVIN && kelvinRange == null } ?: WhiteBalance.AUTO,
            kelvin = kelvinRange?.let { wanted.kelvin.coerceIn(it) } ?: wanted.kelvin,
            tint = wanted.tint.coerceIn(-50, 50),
            torch = wanted.torch && hasTorch,
        ).let { it.copy(iso = it.iso?.coerceIn(isos(it))) }
    }

    private fun curves(codec: Codec) = if (codec.isLog) Curve.entries else emptyList()

    /** The clip's log curve, null when it is in Rec.709. */
    fun curve(s: CameraSettings) = s.curve.takeIf { s.codec.isLog && it != Curve.REC709 }

    /** What we develop clips in, also those that become Rec.709 afterwards. Null when the camera makes them. */
    fun developed(s: CameraSettings) = if (develops) curve(s) ?: Curve.OLOG2 else null

    private fun hasLook(s: CameraSettings) = develops && curve(s) != null

    /** See [LensCaps.burnt]. */
    fun burnt(s: CameraSettings) = s.look.takeIf { s.burn && hasLook(s) && it != LOOK_NONE }

    /** What the clip itself is in, null for Rec.709. */
    fun label(s: CameraSettings) = curve(s).takeIf { burnt(s) == null }

    /** The Rec.709 look is in the viewfinder's picture already: from a log picture in 8 bits our shader would lift the steps in the shadows. */
    fun viewCurve(s: CameraSettings) =
        if (develops && Aid.FALSE_COLOUR !in s.aids && (s.look == LOOK_REC709 || !hasLook(s))) Curve.REC709 else developed(s)

    /**
     * Whether the viewfinder shows what we develop from RAW. The camera's own pictures for it take so much of the graphics chip that
     * clips lost one every few seconds, and more at higher rates.
     */
    fun seesRaw(s: CameraSettings) = develops && !s.codec.isRaw

    /** How many RAW pixels in each direction become one of the viewfinder's. At 120 fps there is little time for it. */
    fun viewScale(s: CameraSettings) = if (s.fps > 60) 4 else 2

    /** Whether the zoom goes from lens to lens. */
    fun zooms(s: CameraSettings) = !s.pro && !s.lens.front && sensor != null && seesRaw(s)

    /** How many RAW pixels a clip is wide before it is zoomed. */
    fun covered(s: CameraSettings): Double {
        val scale = developedScale(sensor!!, s.size)
        if (stabilization(s) < Stabilization.LIGHT) return s.size.width * scale.toDouble()
        return s.size.width * scale * steadyScale(developedSize(sensor, sensorMode(s)?.rows ?: sensor.height, s.size, true, s.fps), s.size, stabilization(s))
    }

    /** Where the clip is steadied the viewfinder shows as much less as that, but it can't change its size from lens to lens. */
    fun previewSize(s: CameraSettings): FrameSize? {
        if (!seesRaw(s)) return previewSizeFor(s.size, previews)
        val smaller = (if (zooms(s)) 1.0 else stabilization(s).room) * viewScale(s) / (sensor?.let { developedScale(it, s.size) } ?: 1)
        return FrameSize((s.size.width / smaller).toInt() and -8, (s.size.height / smaller).toInt() and -8)
    }

    private fun compressions(s: CameraSettings): List<RawCompression> {
        if (s.codec != Codec.UCRAW) return emptyList()
        // shortcut: this limit for DENSE is a guess from other phones' speeds, measure it on this one before allowing more.
        val dense = s.size.pixels.toLong() * s.fps <= 4096L * 3072 * 30
        return COMPRESSIONS.filter { if (it == RawCompression.DENSE) dense else packs || it.exact }.takeIf { it.size > 1 }.orEmpty()
    }

    fun compression(s: CameraSettings) = s.compression.takeIf { it in compressions(s) } ?: RawCompression.LOSSLESS

    fun usesRaw(s: CameraSettings) = s.codec.isRaw || develops

    /** How many times higher the ISO is in the settings than on the sensor. */
    val isoFactor get() = if (develops) logIso else 1

    private val lowestAutoIso = isoRange.first * isoFactor
    private val highestIso = isoRange.last * isoFactor

    private fun isos(s: CameraSettings) =
        (if (develops) maxOf(LOWEST_ISO, isoRange.first, sensorMode(s)?.lowestIso ?: 0).coerceAtMost(lowestAutoIso) else isoRange.first)..highestIso

    /** The least noise for the light a clip gets: the lowest ISO that costs no highlights, and the one where [cleanIso] sets in. */
    private fun bestIsos(s: CameraSettings): List<Int> {
        val room = isoFactor * min(sensorMode(s)?.takeIf { it.twoGains }?.spare ?: 1f, 1f)
        val lowest = generateSequence(isos(s).first) { it * 2 }.first { it >= sensorIso(s, it) * room || it >= highestIso }
        return listOfNotNull(lowest, cleanIso?.times(isoFactor)?.takeIf { sensorIso(s, it) >= cleanIso })
    }

    /**
     * What to ask the sensor for when the picture is to look like [iso]. The rest is made up for afterwards, which costs
     * nothing but the sensor's own small noise and keeps twice to ten times brighter highlights. [kept]: the newest [cameraLift].
     * Where nothing is that bright, this would only be noise for nothing: more is asked for, as much as leaves the
     * [brightest] place, whose light counts as in the clip's curve, a stop below the sensor's limit. Not with an ISO by hand in a
     * log curve, where the highlights that fit are to stay the same all the time.
     */
    fun sensorIso(s: CameraSettings, iso: Int, kept: Float = 1f, brightest: Double = Double.POSITIVE_INFINITY): Int {
        val wanted = iso / isoFactor
        if (!develops) return wanted
        val two = sensorMode(s)?.takeIf { it.twoGains }
        val clean = ((cleanIso ?: 0) * CLEAN_FOR_SURE * kept).toInt()
        val gain = if (two == null) min(max(wanted, TEN_BIT_ISO), iso / 2) else min((wanted / two.spare).toInt(), two.highestIso)
        val shared = when {
            two == null || cleanIso == null || two.waitsAt == 0 || gain <= two.waitsAt -> gain
            gain < cleanIso -> two.waitsAt
            else -> max(gain, clean)
        }.coerceAtLeast(two?.lowestIso ?: 0)
        if (s.iso != null && curve(s) != null || s.codec.isRaw) return shared.coerceIn(isoRange)
        val free = min((iso * min(1.0, SENSOR_WHITE / 2 / brightest) * kept).toInt(), two?.highestIso ?: isoRange.last)
        return (if (free < clean) shared else max(shared, free)).coerceIn(isoRange)
    }

    /** Only for RAW: the camera's own processing makes a picture with two gains too dark, with coloured rings in the shadows. */
    fun sensorMode(s: CameraSettings) = offeredMode(s)?.takeIf { s.dualGain || !it.twoGains }

    private fun offeredMode(s: CameraSettings) = when {
        s.codec.isRaw -> sensorModes(s.size.height, s.fps, false)
        develops && sensor != null -> sensorModes(s.size.height * developedScale(sensor, s.size), s.fps, true)
        else -> null
    }

    /** RAW keeps its noise, and the graphics chip can't clean open gate at 60 fps or 4K at 120. A camera that makes the clip itself has one way to do it. */
    private fun noiseReductions(s: CameraSettings) = when {
        s.codec.isRaw -> emptyList()
        !develops || sensor == null -> listOf(0, 1)
        effort(developedSize(sensor, sensorMode(s)?.rows ?: sensor.height, s.size, stabilization(s) >= Stabilization.LIGHT, s.fps), s.fps) == 0 -> emptyList()
        else -> listOf(0, 1, 2, 3)
    }

    fun noiseReduction(s: CameraSettings) = (if (s.pro) s.noiseReduction else s.noiseReductionNormal).coerceIn(0, noiseReductions(s).lastOrNull() ?: 0)

    private fun stabilizations(s: CameraSettings): List<Stabilization> {
        val shifts = !s.codec.isRaw && s.fps <= 60 // a RAW clip has every pixel where it was, and at 120 fps there is no time to look for movement
        return listOfNotNull(
            Stabilization.OFF,
            Stabilization.OPTICAL.takeIf { movesLens },
            Stabilization.LIGHT.takeIf { shifts && develops },
            Stabilization.MEDIUM.takeIf { shifts && (develops || movesPicture) }, // the camera's own knows only one level
            Stabilization.STRONG.takeIf { shifts && develops },
        )
    }

    /** A lens that can't move is steadied by the gyroscope instead. */
    fun stabilization(s: CameraSettings) = stabilizations(s).let { all ->
        val wanted = if (s.stabilization == Stabilization.OPTICAL && !movesLens && develops && feelsTurns) Stabilization.MEDIUM else s.stabilization
        all.last { it <= wanted }
    }

    /**
     * Whether the lens is held still. The gyroscope is most exact then, because nothing tells where a moving lens is: on 23 mm a hand's shake was
     * 35 to 42 pixels with it and 3 without. A longer one shakes more than there is room for, and blurs more while a picture is taken.
     */
    fun holdsLens(s: CameraSettings) = when (stabilization(s)) {
        Stabilization.OFF -> true
        Stabilization.OPTICAL -> false
        else -> develops && feelsTurns && s.lens.equivalentMm < 40
    }

    fun area(s: CameraSettings) = s.area.takeIf { nearestFocus > 0 && s.focus == null } ?: FocusArea.AUTO

    /** Focus that stays in one place goes along with nobody. */
    private fun follows(s: CameraSettings) = if (area(s) == FocusArea.AUTO) follows else emptyList()

    fun follow(s: CameraSettings) = follows(s).run { s.follow.takeIf { it in this } ?: lastOrNull() } ?: Follow.OFF

    /** For [lift] see the function of that name. [shown] is the curve of the viewfinder's picture. */
    fun caps(s: CameraSettings, lift: Float = isoFactor.toFloat(), shown: Curve? = viewCurve(s)) = LensCaps(
        codecs = modes(s).keys.toList(),
        sizes = modes(s).getValue(s.codec).keys.toList(),
        frameRates = modes(s).getValue(s.codec).getValue(s.size),
        isoRange = isos(s),
        bestIsos = bestIsos(s),
        shutterRangeNs = shutterRange(s.fps),
        nearestFocus = nearestFocus,
        stabilizations = stabilizations(s),
        stabilization = stabilization(s),
        curves = if (s.pro) curves(s.codec) else emptyList(),
        curve = curve(s),
        compressions = compressions(s),
        compression = compression(s),
        hasLook = hasLook(s),
        burnt = burnt(s),
        viewCurve = shown,
        clipCode = shown?.record(SENSOR_WHITE * lift)?.toFloat() ?: 1f,
        kelvinRange = kelvinRange,
        evRange = if (s.pro) 0f..0f else evRange,
        follows = follows(s),
        follow = follow(s),
        area = area(s),
        hasTorch = hasTorch,
        dualGain = sensorMode(s)?.twoGains == true,
        offersDualGain = s.pro && offeredMode(s)?.twoGains == true,
        noiseReductions = noiseReductions(s),
        noiseReduction = noiseReduction(s),
        everySize = modes(s).values.flatMap { it.keys }.distinct().sortedByDescending { it.pixels },
        everyFrameRate = modes(s).values.flatMap { it.values.flatten() }.distinct().sorted(),
    )

    /**
     * Divides [light], as [Exposure.light] counts it, between ISO and shutter, where neither is set by hand. Lamps flicker
     * [flickerHz] times a second, so the shutter stays open for whole flickers wherever it is open for one at all.
     * First the shutter opens as far as a film camera's, then the ISO rises, and only in dim light the shutter opens further. When
     * all is [calm] it does so earlier, because twice the light is better than twice the gain. [before] is how long it was open last:
     * light that wavers must not switch it back and forth. [brightest] is as in [sensorIso]: where highlights need less room, the
     * ISO can be lower and the shutter open for longer.
     */
    fun exposure(
        s: CameraSettings, light: Double, flickerHz: Int, iso: Int? = s.iso, calm: Boolean = false, before: Long = 0, brightest: Double = Double.POSITIVE_INFINITY,
    ): Exposure {
        val shutters = shutterRange(s.fps)
        val total = 2.0.pow(light)
        // With two gains this is one step above the lowest, which leaves highlights as much room as in dimmer light.
        val usual = if (sensorMode(s)?.twoGains == true) lowestAutoIso * 2 else lowestAutoIso
        val fits = max(isoRange.first, sensorMode(s)?.lowestIso ?: 0) * 2 * brightest / SENSOR_WHITE
        val base = if (!develops || s.codec.isRaw) usual else fits.coerceIn(isos(s).first.toDouble(), usual.toDouble()).roundToInt()
        val lowest = min(base, lowestAutoIso)
        fun with(shutterNs: Long) = Exposure((total / shutterNs).coerceIn(lowest.toDouble(), highestIso.toDouble()).roundToInt(), shutterNs)
        if (iso != null) return Exposure(iso.coerceIn(isos(s)), s.shutterNs?.coerceIn(shutters) ?: (total / iso).toLong().coerceIn(shutters))
        if (s.shutterNs != null) return with(s.shutterNs.coerceIn(shutters))
        val flicker = NS_PER_SECOND / flickerHz
        fun whole(ns: Long) = if (ns < flicker) ns else ns / flicker * flicker
        val longest = whole(shutters.last)
        val film = (NS_PER_SECOND / s.fps / 2).let { half -> ((half + flicker / 2) / flicker * flicker).takeIf { it in 1..longest } ?: half }
        val needed = total / base
        // A lower ISO is better than lamps that flicker.
        if (needed < flicker && total / lowest >= flicker) return with(flicker.coerceIn(shutters))
        val dim = longest * (if (calm) 1.0 else 2.0) * (if (before >= longest && longest > film) 0.7 else 1.0)
        return with(if (needed <= film) whole(needed.toLong()).coerceIn(shutters) else if (total / usual < dim) film else longest)
    }

    /** The least and the most light that automatic exposure can go by. */
    fun lightRange(s: CameraSettings): ClosedFloatingPointRange<Double> {
        val shutters = shutterRange(s.fps)
        return Exposure(s.iso ?: lowestAutoIso, s.shutterNs ?: shutters.first).light..
            Exposure(s.iso ?: highestIso.coerceAtMost(HIGHEST_AUTO_ISO * isoFactor), s.shutterNs ?: shutters.last).light
    }
}

internal data class Exposure(val iso: Int, val shutterNs: Long) {
    /** In stops. */
    val light get() = log2(iso.toDouble() * shutterNs)
}

internal val FrameSize.pixels get() = width * height

/**
 * The largest preview up to 1080p, the size every camera must support next to a recording, in the clip's shape.
 */
internal fun previewSizeFor(clip: FrameSize, available: List<FrameSize>): FrameSize? {
    val small = available.filter { it.width <= 1920 && it.height <= 1080 }
    val usable = small.filter { it.pixels > 1_000_000 }.ifEmpty { small } // sharp enough to judge the focus
    val best = usable.minOfOrNull { shapeError(it, clip) } ?: return null
    return usable.filter { shapeError(it, clip) <= best + 0.02f }.maxBy { it.pixels }
}

private fun shapeError(a: FrameSize, b: FrameSize) = abs(a.width.toFloat() / a.height - b.width.toFloat() / b.height)

/** Recorded in 10 bits, with a [Curve] to choose. */
internal val Codec.isLog get() = this == Codec.HEVC10 || this == Codec.APV || prores != null && !isRaw

/** Which kind of ProRes it is, as prores.h numbers them. */
internal val Codec.prores get() = (ordinal - Codec.PRORES_LT.ordinal).takeIf { this in Codec.PRORES_LT..Codec.PRORES_RAW }

/** Whether it is one file that others can open, and not a folder or our own format, for which the user has to approve the clips' folder. */
internal val Codec.isMovie get() = this != Codec.RAW && this != Codec.UCRAW

/** The sensor's own pictures. */
internal val Codec.isRaw get() = !isMovie || this == Codec.PRORES_RAW

/** All the phone's HEVC encoder can do. Things that move are a quarter closer to the truth with it than with half of it. */
private const val HEVC_MOST = 180_000_000L

/**
 * For 4K30, in proportion for other sizes and rates. APV and ProRes need more, because no frame borrows from another. Those for
 * ProRes are Apple's, which has a quarter more up to 1080p.
 */
internal fun videoBitrate(codec: Codec, size: FrameSize, fps: Int): Int {
    val uhd30 = when (codec) {
        Codec.HEVC8, Codec.HEVC10 -> HEVC_MOST
        Codec.APV -> 600_000_000L
        Codec.H264 -> 150_000_000L
        else -> (when (codec) { Codec.PRORES_LT -> 328_000_000L; Codec.PRORES -> 471_000_000L; Codec.PRORES_HQ -> 707_000_000L; else -> 1_061_000_000L }) * (if (size.pixels > 1920 * 1088) 4 else 5) / 4
    }
    return (uhd30 * size.pixels * fps / (3840L * 2160 * 30)).coerceAtMost(if (codec == Codec.HEVC8 || codec == Codec.HEVC10) HEVC_MOST else Long.MAX_VALUE).toInt()
}

/** From the largest files to the smallest. */
internal val COMPRESSIONS = listOf(RawCompression.LOSSLESS, RawCompression.DENSE, RawCompression.FINE, RawCompression.SMALL)

/**
 * For the APV encoder. Measured on real pictures: FINE changes them by a third to half of the sensor's own noise, SMALL
 * by 0.7 to 0.8 of it; with less, blocks show in lifted shadows. With 10 bits lossless isn't much larger than 30 here.
 */
internal fun codedBitrate(compression: RawCompression, size: FrameSize, fps: Int, rawBits: Int): Long =
    size.pixels.toLong() * fps * (if (compression == RawCompression.SMALL) 17 else if (rawBits == 10) 24 else 30) / 10

/**
 * Whether the phone's processor packs ProRes that fast. Measured at 4K with 6 threads, a picture takes 4 ms for LT, 5.5 for 422, 7.5 for HQ,
 * 9 for 4444 and 11 for RAW, and a fifth more on a hot phone. While filming the camera needs the processor too.
 */
internal fun packsInTime(codec: Codec, size: FrameSize, fps: Int) = size.pixels.toLong() * fps <= when (codec) {
    Codec.PRORES_LT, Codec.PRORES -> 3840L * 2160 * 60
    Codec.PRORES_4444 -> 4096L * 2560 * 24
    else -> 4096L * 3072 * 30
}

/** Lossless UCRAW takes 30 to 50 % of CinemaDNG in dim light, up to 70 % in bright light or at a high ISO, and DENSE about a tenth less. This counts on the worst. */
internal fun bytesPerSecond(codec: Codec, size: FrameSize, fps: Int, rawBits: Int = 10, compression: RawCompression = RawCompression.LOSSLESS): Long =
    if (!compression.exact) codedBitrate(compression, size, fps, rawBits) / 8
    else if (codec == Codec.PRORES_RAW) size.pixels.toLong() * fps * 26 / 80 // 2.6 bits for each pixel, between what Apple gives for RAW and RAW HQ
    else if (codec.isRaw) (size.pixels * rawBits.toLong() / 8 * fps).let { if (codec != Codec.UCRAW) it else if (compression == RawCompression.DENSE) it * 63 / 100 else it * 7 / 10 }
    else (videoBitrate(codec, size, fps) + AUDIO_BITRATE) / 8L

internal fun secondsLeft(freeBytes: Long, bytesPerSecond: Long) =
    (freeBytes - STORAGE_RESERVE).coerceAtLeast(0) / bytesPerSecond

/** Clockwise turn that makes the clip upright. Front sensors see the phone turn the other way. */
internal fun clipRotation(sensorOrientation: Int, deviceRotation: Int, front: Boolean) =
    (sensorOrientation + (if (front) -deviceRotation else deviceRotation)).mod(360)

/** Frames missing between two that follow each other in the file. */
internal fun droppedBetween(previousUs: Long, currentUs: Long, fps: Int) =
    (((currentUs - previousUs) * fps / 1e6).roundToInt() - 1).coerceAtLeast(0)
