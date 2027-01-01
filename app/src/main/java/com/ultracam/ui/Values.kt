package com.ultracam.ui

import com.ultracam.FrameSize
import com.ultracam.Spot
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** One click of the ring. [value] is in the camera's own unit: nanoseconds, ISO, dioptres or kelvin. A [main] one stands out, and a [best] one is recommended. */
data class Stop(val value: Double, val label: String? = null, val main: Boolean = false, val best: Boolean = false)

private const val SECOND_NS = 1e9

private val SHUTTER_SPEEDS = listOf(
    24, 25, 30, 40, 50, 60, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
    1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12500, 16000,
)

/** Every third distance is engraved, so the clicks in between stay readable. */
private val FOCUS_METRES = listOf(
    40.0, 20.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.5, 3.0, 2.7, 2.3, 2.0, 1.8, 1.65, 1.5, 1.3, 1.15, 1.0, 0.9, 0.8,
    0.7, 0.63, 0.56, 0.5, 0.45, 0.4, 0.35, 0.32, 0.28, 0.25, 0.22, 0.18, 0.15, 0.13, 0.12, 0.1, 0.09, 0.08, 0.07,
)

/**
 * Longest exposure first, engraved like a shutter dial: 100 means 1/100. The 180 degree shutter of [fps] is always there
 * and is the main stop, labelled as an angle.
 */
fun shutterStops(rangeNs: LongRange, fps: Int): List<Stop> {
    val halfTurn = 2 * fps
    val speeds = (SHUTTER_SPEEDS + fps + halfTurn).distinct().sorted()
        .filter { it >= fps && (SECOND_NS / it).toLong() in rangeNs }
    val anchor = speeds.indexOf(halfTurn).coerceAtLeast(0)
    return speeds.mapIndexed { i, speed ->
        val label = when {
            speed == halfTurn -> "180°"
            (i - anchor) % 3 == 0 -> "$speed"
            else -> null
        }
        Stop((SECOND_NS / speed).toLong().toDouble(), label, main = speed == halfTurn)
    }
}

private val CLASSIC_ISOS = listOf(100, 200, 400, 640, 800, 1250, 1600, 2500, 3200, 5000, 6400, 10_000, 12_800, 20_000, 25_600, 40_000, 51_200)

/** Thirds of a stop. */
private val ISOS = listOf(
    50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10_000, 12_800, 16_000, 20_000, 25_600, 32_000, 40_000, 51_200, 64_000,
)
private val WHOLE_STOPS = setOf(50, 100, 200, 400, 800, 1600, 3200, 6400, 12_800, 25_600, 51_200)

/** The numbers on every camera, all engraved, or for a [smooth] dial a scale with only the whole stops engraved. The [best] are on both. */
fun isoStops(range: IntRange, best: List<Int> = emptyList(), smooth: Boolean = false): List<Stop> =
    (listOf(range.first, range.last) + best + (if (smooth) ISOS else CLASSIC_ISOS).filter { it in range }).distinct().sorted()
        .map { Stop(it.toDouble(), if (!smooth || it in WHOLE_STOPS) "$it" else null, main = it in best, best = it in best) }

/** Fine enough that no step shows, and still short to read. */
fun roundIso(iso: Double): Int = (if (iso < 400) 5 else if (iso < 5000) 10 else 100).let { step -> (iso / step).roundToInt() * step }

/** From the closest distance to infinity. */
fun focusStops(nearestDioptres: Float): List<Stop> {
    val nearest = nearestDioptres.toDouble()
    val far = listOf(Stop(0.0, "∞")) + FOCUS_METRES.mapIndexed { i, m ->
        Stop(1 / m, if (m == 1.0) "1 m" else if (i % 3 == 2) trimmed(m) else null)
    }.filter { it.value < nearest }
    return (far + Stop(nearest)).asReversed()
}

/** Engraved between the lenses, where there is room. */
private val FOCAL_LENGTHS = listOf(18, 35, 50, 100, 150, 300, 400, 600)

/** In octaves: closer than this two numbers would touch. */
private const val ENGRAVED_APART = 0.3f

/** From the shortest to the [longest] focal length in millimetres, ten clicks for twice as long. The [lenses]' own stand out. */
fun zoomStops(lenses: List<Int>, longest: Int): List<Stop> {
    val own = (lenses + longest).distinct().sorted()
    val all = (own + FOCAL_LENGTHS.filter { mm -> mm in own.first()..longest && own.none { abs(log2(mm / it.toFloat())) < ENGRAVED_APART } }).sorted()
    fun stop(mm: Int) = Stop(mm.toDouble(), "$mm", main = mm in lenses)
    return all.zipWithNext().flatMap { (from, to) ->
        val clicks = (log2(to / from.toFloat()) * 10).roundToInt().coerceAtLeast(1)
        List(clicks) { if (it == 0) stop(from) else Stop(from * (to / from.toDouble()).pow(it / clicks.toDouble())) }
    } + stop(all.last())
}

/** In steps of 100 K. Every 400 are engraved, which includes film's own two: 3200 for lamps and 5600 for the sun. */
fun kelvinStops(range: IntRange): List<Stop> = ((range.first + 99) / 100 * 100..range.last step 100).map {
    Stop(it.toDouble(), if (it % 400 == 0) "$it" else null, main = it == 3200 || it == 5600)
}

val TINT_STOPS = (-50..50).map { Stop(it.toDouble(), if (it % 5 == 0) signed(it) else null, main = it == 0) }

/** Where [value] sits on the ring, counted in clicks; between two stops it is a fraction. */
fun positionOf(value: Double, stops: List<Stop>): Float {
    val falling = stops.first().value > stops.last().value
    val next = stops.indexOfFirst { if (falling) it.value <= value else it.value >= value }
    if (next == 0) return 0f
    if (next < 0) return stops.lastIndex.toFloat()
    val from = stops[next - 1].value
    return (next - 1 + (value - from) / (stops[next].value - from)).toFloat()
}

fun valueAt(position: Float, stops: List<Stop>): Double {
    val at = position.coerceIn(0f, stops.lastIndex.toFloat())
    val before = at.toInt()
    val from = stops[before].value
    val to = stops.getOrNull(before + 1)?.value ?: from
    return from + (to - from) * (at - before)
}

fun shutterAngle(shutterNs: Long, fps: Int): Double = 360.0 * fps * shutterNs / SECOND_NS

fun formatShutter(shutterNs: Long): String = "1/${(SECOND_NS / shutterNs.coerceAtLeast(1)).roundToInt()}"

fun formatAngle(degrees: Double): String = "${trimmed((degrees * 10).roundToInt() / 10.0)}°"

/** [fine] keeps centimetres, for the dial; the short form fits a value cell. */
fun formatFocus(dioptres: Float, fine: Boolean = false): String {
    val metres = 1 / dioptres
    return when {
        metres > 40 -> "∞"
        metres >= 10 -> "${metres.roundToInt()} m"
        else -> String.format(Locale.US, if (fine || metres < 1) "%.2f m" else "%.1f m", metres)
    }
}

/** With a real minus, which is as wide as the plus. */
private fun sign(value: Int) = if (value > 0) "+" else if (value < 0) "−" else ""

fun signed(value: Int): String = sign(value) + abs(value)

/** Stops of light, like +1.3. */
fun formatStops(stops: Float): String = (stops * 10).roundToInt().let { "${sign(it)}${abs(it) / 10}.${abs(it) % 10}" }

/** [ev] turned by [clicks], a third of a stop each. */
fun turnedEv(ev: Float, clicks: Int, range: ClosedFloatingPointRange<Float>): Float =
    (((ev * 3).roundToInt() + clicks) / 3f).coerceIn(range)

/** The place in a picture of [width] times [height] that was touched at [x] and [y]. */
fun spotAt(x: Float, y: Float, width: Float, height: Float) = Spot((x / width).coerceIn(0f, 1f), (y / height).coerceIn(0f, 1f))

fun formatTimer(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    val minutesAndSeconds = String.format(Locale.US, "%02d:%02d", s / 60 % 60, s % 60)
    return if (s >= 3600) "${s / 3600}:$minutesAndSeconds" else minutesAndSeconds
}

/** The whole width of the sensor, as high as it goes with two gains at once (DCG). */
const val DCG_TALL = "DCG tall"
/** The same size while the two gains are switched off. */
const val TALL = "Tall"

fun formatSize(size: FrameSize, dualGain: Boolean = true): String {
    val shape = size.width.toFloat() / size.height
    val name = when (size.width) {
        7680 -> "8K"
        3840 -> "4K"
        2560 -> "1440p"
        1920 -> "1080p"
        1280 -> "720p"
        else -> null
    }
    return when {
        // Every sensor here is 4:3, so a clip of that shape has all of it.
        abs(shape - 4 / 3f) < 0.02f -> "Open gate"
        size.width >= 3840 && abs(shape - 8 / 5f) < 0.02f -> if (dualGain) DCG_TALL else TALL
        else -> name?.takeIf { size.width * 9 == size.height * 16 } ?: "${size.width} × ${size.height}"
    }
}

/** Short enough to read sideways: RAW in the shape of 4K is "4K" although it is a little wider. */
fun shortSize(size: FrameSize, dualGain: Boolean = true): String =
    if (size.width >= 3800 && size.width < 7600 && abs(size.width.toFloat() / size.height - 16 / 9f) < 0.02f) "4K" else formatSize(size, dualGain)

/** Height of the sound trace, 0..1, over a 48 dB range so speech is visible and silence is flat. */
fun soundLevel(peak: Float): Float = if (peak <= 0f) 0f else (1 + 20 * log10(peak) / 48).coerceIn(0f, 1f)

/** Shortest way round, -180..180. */
fun turnBetween(from: Float, to: Float): Float = ((to - from) % 360 + 540) % 360 - 180

/** Quarter turn the phone is held at. It only changes past 60 degrees, so a phone held at 45 doesn't flicker. */
fun quarterTurn(current: Int, degrees: Int): Int =
    if (abs(turnBetween(current.toFloat(), degrees.toFloat())) <= 60) current
    else (degrees + 45) / 90 * 90 % 360

private fun trimmed(value: Double): String =
    if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
