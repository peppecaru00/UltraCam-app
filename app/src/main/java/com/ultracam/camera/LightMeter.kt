package com.ultracam.camera

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Handler
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.Spot
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow

/** What a well exposed spot is compared with. */
private const val MIDDLE_GREY = 0.18

/**
 * What a whole picture reflects on average, which is also what light meters are built for. In O-Log2 this is the code
 * value 0.44 that the phone's own app aims for.
 */
private const val AVERAGE_SCENE = 0.125

/** Skin of every kind lies around it, so a face counts only half and never moves the whole picture by more than [MOST_FOR_FACE] stops. */
private const val AVERAGE_FACE = 0.25
private const val MOST_FOR_FACE = 1.5

/** From this light on, counted as in [Exposure.light] at f/1.6, it is night, which looks wrong as bright as the day: every stop less light makes it darker by [NIGHTFALL] stops, at most [DARKEST_NIGHT]. */
private const val NIGHT = 34.5
private const val NIGHTFALL = 0.2
private const val DARKEST_NIGHT = 0.7

private const val SHORT_SIDE = 72

/** How much darker a picture gets that would lose its highlights otherwise, in stops, and the lost share of it that calls for all of this. */
private const val MOST_FOR_HIGHLIGHTS = 1f
private const val MUCH_LOST = 0.04f

/** For a picture the camera made with a curve of its own, close to that of ordinary screens. */
internal fun lightOfScreen(code: Double) = if (code <= 0.04045) code / 12.92 else ((code + 0.055) / 1.055).pow(2.4)

/** What the 256 values of the viewfinder's picture stand for; [curve] is null where the camera chose it. */
internal fun lightScale(curve: Curve?) = DoubleArray(256) { (it / 255.0).let { code -> curve?.light(code) ?: lightOfScreen(code) } }

/**
 * How many stops too bright the picture is. [rgba] has it upright, four bytes for each of its pixels. [spot] and [face]
 * are two corners each. Only a [spot] counts when there is one.
 */
internal fun metering(rgba: ByteArray, width: Int, spot: Pair<Spot, Spot>?, face: Pair<Spot, Spot>?, light: DoubleArray): Float {
    val height = rgba.size / 4 / width
    // At least one pixel, however small the area is.
    fun range(from: Float, to: Float, size: Int) = (from * size).toInt().coerceIn(0, size - 1)..(to * size).toInt().coerceIn(0, size - 1)
    fun average(area: Pair<Spot, Spot>, weight: (x: Int, y: Int) -> Double): Double {
        var sum = 0.0
        var weights = 0.0
        for (y in range(area.first.y, area.second.y, height)) for (x in range(area.first.x, area.second.x, width)) {
            val at = (y * width + x) * 4
            val here = 0.2126 * light[rgba[at].toInt() and 255] + 0.7152 * light[rgba[at + 1].toInt() and 255] + 0.0722 * light[rgba[at + 2].toInt() and 255]
            // Stops are averaged, not light, so that a lamp in the picture doesn't count more than what it shines on.
            sum += log2(here.coerceAtLeast(MIDDLE_GREY / 256)) * weight(x, y)
            weights += weight(x, y)
        }
        return sum / weights
    }
    if (spot != null) return (average(spot) { _, _ -> 1.0 } - log2(MIDDLE_GREY)).toFloat()
    // The edges count a third of the middle.
    val whole = average(Spot(0f, 0f) to Spot(1f, 1f)) { x, y ->
        1 / (1 + (2.0 * x / width - 1).pow(2) + (2.0 * y / height - 1).pow(2))
    } - log2(AVERAGE_SCENE)
    if (face == null) return whole.toFloat()
    return (whole + ((average(face) { _, _ -> 1.0 } - log2(AVERAGE_FACE) - whole) / 2).coerceIn(-MOST_FOR_FACE, MOST_FOR_FACE)).toFloat()
}

/** The share of the picture, 0..1, whose green is at least [code]. The sensor loses green first. */
internal fun shareAbove(rgba: ByteArray, code: Int) = (1 until rgba.size step 4).count { rgba[it].toInt() and 255 >= code } / (rgba.size / 4f)

/** How many stops darker than by day a picture should be that takes this [light] through this [aperture]. */
internal fun nightfall(light: Double, aperture: Float) = ((light - 2 * log2(aperture / 1.6) - NIGHT) * NIGHTFALL).coerceIn(0.0, DARKEST_NIGHT).toFloat()

/** Reads the viewfinder, the only picture there is while nothing is recorded. */
internal class LightMeter(private val handler: Handler) {
    private var bitmap: Bitmap? = null
    private var busy = false

    /** [then] gets the upright picture's bytes and width, on the camera thread. Skipped while the last one isn't there. */
    fun read(surface: Surface, preview: FrameSize, then: (ByteArray, Int) -> Unit) {
        if (busy) return
        val height = SHORT_SIDE * preview.width / preview.height
        val target = bitmap?.takeIf { it.height == height }
            ?: Bitmap.createBitmap(SHORT_SIDE, height, Bitmap.Config.ARGB_8888, false, ColorSpace.get(ColorSpace.Named.SRGB)).also { bitmap = it }
        busy = true
        try {
            PixelCopy.request(surface, target, { result ->
                busy = false
                if (result == PixelCopy.SUCCESS) {
                    val bytes = ByteArray(target.byteCount)
                    target.copyPixelsToBuffer(ByteBuffer.wrap(bytes))
                    then(bytes, target.width)
                }
            }, handler)
        } catch (e: IllegalArgumentException) {
            busy = false // the interface has just taken the surface away
            Log.w("LightMeter", "surface", e)
        }
    }
}

/**
 * Automatic exposure of our own. The camera's doesn't know about log, misses by up to a stop, differently for each lens,
 * and raises the sensor's gain where with two gains the highlights would have been free. Light counts as in [Exposure.light].
 */
internal class AutoExposure {
    /** What to expose now. Starts in a room in the evening. */
    var light = Exposure(1600, NS_PER_SECOND / 50).light
        private set
    private var goal = light
    private var moving = false
    /** Until the first readings after a start fit, it jumps, because nobody has seen a picture yet. */
    private var found = false
    private var advancedMs = 0L
    private var guard = 0f

    val settled get() = found && !moving

    fun restart() {
        found = false
    }

    /** Another lens needs [stops] more light for the same picture. */
    fun shift(stops: Double) {
        light += stops
        goal += stops
    }

    /** While ISO and shutter are both set by hand, so that automatic exposure starts from there afterwards. */
    fun follow(byHand: Double) {
        light = byHand
        goal = byHand
        moving = false
        found = true
    }

    /** The picture is [error] stops too bright, has [lost] a share of itself to the sensor's limit and was [taken] with this light. */
    fun onReading(error: Float, lost: Float, taken: Double, range: ClosedFloatingPointRange<Double>, nowMs: Long) {
        // Slowly, because less light changes what is lost, and the two would chase each other.
        guard += ((lost / MUCH_LOST).coerceAtMost(1f) * MOST_FOR_HIGHLIGHTS - guard) * 0.25f
        light = light.coerceIn(range)
        goal = (taken - error - guard).coerceIn(range)
        val off = abs(goal - light)
        if (!found) {
            light = goal
            found = off < 0.3
            moving = false
        } else if (!moving && off > 0.2) { // smaller ones don't show, and following them would look restless
            moving = true
            advancedMs = nowMs
        }
    }

    /** One step towards the goal, for every picture. [gently] so that a clip doesn't show it. False when it is there. */
    fun advance(gently: Boolean, nowMs: Long): Boolean {
        if (!moving) return false
        // Whoever had no time for some pictures must not catch up in one step, which would be seen.
        val seconds = ((nowMs - advancedMs) / 1000.0).coerceAtMost(0.05)
        advancedMs = nowMs
        val most = (if (gently) 2.5 else 12.0) * seconds
        light += ((goal - light) * (1 - exp(-seconds / if (gently) 0.5 else 0.12))).coerceIn(-most, most)
        if (abs(goal - light) < 0.02) moving = false
        return true
    }
}

/** Remembers how bright the brightest place is, so that the sensor's gain neither costs highlights nor wavers. */
internal class Brightest {
    private companion object {
        /** In stops: what gets darker by less isn't worth a change. */
        const val CLEARLY = 0.5
        /** A lamp may come back into the picture. */
        const val FOR_MS = 1500L
    }

    /** In stops, for a picture taken with a [Exposure.light] of 0. */
    private var stops = Double.POSITIVE_INFINITY
    private var lately = Double.NEGATIVE_INFINITY
    private var darkerSinceMs = 0L

    fun restart() {
        stops = Double.POSITIVE_INFINITY
        lately = Double.NEGATIVE_INFINITY
    }

    /** Another lens needs [by] more light for the same picture. */
    fun shift(by: Double) {
        stops -= by
        lately -= by
    }

    /** How bright it is in a picture taken with this [light], infinite while nobody knows. */
    fun at(light: Double) = 2.0.pow(stops + light)

    /** True when it changed: at once to more, and to less only after a while. */
    fun onSeen(seen: Double, nowMs: Long): Boolean {
        if (stops.isInfinite() || seen > stops) {
            stops = seen
            lately = Double.NEGATIVE_INFINITY
            return true
        }
        if (seen > stops - CLEARLY) {
            lately = Double.NEGATIVE_INFINITY
            return false
        }
        if (lately.isInfinite()) darkerSinceMs = nowMs
        lately = maxOf(lately, seen)
        if (nowMs - darkerSinceMs < FOR_MS) return false
        stops = lately
        lately = Double.NEGATIVE_INFINITY
        return true
    }
}

/** Turns the clicks of the ISO ring into one movement. */
internal class Glide {
    private companion object {
        /** In a second: a jump over the whole ring must not look like a cut either. */
        const val MOST_STOPS = 6.0
    }

    var value = 0.0
        private set
    private var advancedMs = 0L

    fun jump(to: Int) {
        value = to.toDouble()
    }

    /** One step, for every picture. False when it is there. */
    fun advance(to: Int, nowMs: Long): Boolean {
        val seconds = ((nowMs - advancedMs) / 1000.0).coerceAtMost(0.04)
        advancedMs = nowMs
        if (value == to.toDouble()) return false
        val stops = log2(to / value) * (1 - exp(-seconds / 0.06))
        value *= 2.0.pow(stops.coerceIn(-MOST_STOPS * seconds, MOST_STOPS * seconds))
        if (abs(log2(to / value)) < 0.015) value = to.toDouble()
        return true
    }
}

/**
 * How much of an ISO the camera leaves to us, see [lift]. It only says so along with the picture, but the viewfinder's
 * curve has to fit from the first one on, so this remembers.
 */
internal class Lifts {
    private val known = java.util.TreeMap<Int, Float>()

    var newest = 1f
        private set

    /** False when it was already clear. */
    fun learn(iso: Int, lift: Float): Boolean {
        val expected = expect(iso)
        known[iso] = lift
        newest = lift
        return abs(log2(lift / expected)) > 0.03f
    }

    fun expect(iso: Int): Float {
        val below = known.floorEntry(iso)
        val above = known.ceilingEntry(iso)
        if (below == null || above == null) return ((below ?: above ?: return 1f).let { it.value * iso / it.key }).coerceAtLeast(1f)
        if (below.key == above.key) return below.value
        val share = log2(iso.toFloat() / below.key) / log2(above.key.toFloat() / below.key)
        return below.value * (above.value / below.value).pow(share)
    }
}
