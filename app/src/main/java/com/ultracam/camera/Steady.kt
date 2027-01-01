package com.ultracam.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.ultracam.FrameSize
import com.ultracam.Stabilization
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A steadied picture shows this much less than there is, so that it can be moved. LIGHT is what a 4K clip leaves of the sensor's width anyway, and
 * more than STRONG only follows the hand less, not better.
 */
internal val Stabilization.room get() = when (this) {
    Stabilization.LIGHT -> 1.0625
    Stabilization.MEDIUM -> 1.1
    Stabilization.STRONG -> 1.2
    else -> 1.0
}

/** How many pixels of what there is, [whole], become one of a steadied picture. */
internal fun steadyScale(whole: FrameSize, out: FrameSize, level: Stabilization) = minOf(whole.width.toDouble() / out.width, whole.height.toDouble() / out.height) / level.room

/** So many pictures are held back to see where the camera is going: 0.4 s, or less where that would take too much memory. */
internal fun picturesAhead(fps: Int) = (0.4 * fps).roundToInt().coerceAtMost(16)

/** The side of a block of the native developer's motion, in pixels, and how much detail fixes one; see polish in clean_cl.h. */
private const val BLOCK = 16
private const val FIRM = 2e-5f

/**
 * The sensor reads its lines one after the other, which takes up to 27 ms, so a turning camera bends the picture. The gyroscope
 * tells how far it had turned at the edges of so many bands of lines. developer.h knows this number too.
 */
private const val BANDS = 8

/** The firmest [EACH] of every part of the picture tell how the camera moved: any others are off by far more. With fewer than [FEWEST_BLOCKS] it is a guess. */
private const val ACROSS = 12
private const val DOWN = 8
private const val EACH = 10
private const val FEWEST_BLOCKS = 40

/** How near, in pixels, a block has to be to what the others say to count: loose at first, to find the way there. */
private val NEAR = doubleArrayOf(8.0, 6.0, 4.0, 2.5, 1.5, 1.5, 1.5)

/**
 * So far, in radians, the lens can be from where we think it is after a 24th of a second, and with a phone that turned lately by this share of it, which counts less
 * by so much a second. Measured in the hand at 69 and 230 mm. Whatever goes farther moves by itself: somebody close fills most of the picture, and the clip held on to them.
 */
private const val OFF = 3e-4
private const val OFF_TURNING = 0.15
private const val CALMS = 3.0
/** But as many times as much when the same is seen in half of the parts along the sides and the upper edge: that is the scene. */
private const val AROUND = 4.0
/** The picture counts from the first share of its detail on that agrees, and in full from the second. */
private val AGREES = 0.2..0.5

/** In seconds: the lens comes back to its middle, and after this long an error in what we think of its place is forgotten too. */
private const val FORGETS = 1.0

/** How many blocks of motion there are side by side; the native developer rounds up. */
internal fun blocks(pixels: Int) = (pixels + BLOCK - 1) / BLOCK + 15 and 15.inv()

/**
 * Moves every picture so that the clip looks as if a calmer hand had held the camera. The gyroscope and a model of the lens say how
 * every line was turned and shifted; the picture itself, if there is time to look at it, what they got wrong. Then the steadiest way is looked for that never needs more of the picture than there is, up to the newest one.
 * With nothing [ahead] it works without delay, for the viewfinder, but only sees a pan when it has begun. With a lens that moves that would be
 * shakier than the lens alone.
 * Turns are in radians around the picture's axes: x to the right, y down, z into the scene. [focal] is in pixels.
 */
internal class Steady(
    private val width: Int, private val height: Int, private val out: FrameSize, private val focal: Double, private val fps: Int,
    private val turns: Turns, private val ahead: Int, level: Stabilization = Stabilization.MEDIUM,
) {
    /** [missed] is how far the picture moved since the one before beyond what [turns] knew, and [lens] what the lens took out. */
    private class Shot(val timeNs: Long, val skewNs: Long, val turned: DoubleArray, val missed: DoubleArray, val lens: DoubleArray)

    private val columns = blocks(width)
    private val scale = steadyScale(FrameSize(width, height), out, level)
    /** The last pictures, of which those from [next] on still wait for their warp. */
    private val shots = ArrayDeque<Shot>()
    private var next = 0
    /** A turn of one radian in pixels of a clip that is 3840 wide, at the edge for one around z. */
    private val unit = 3840.0 / out.width
    private val pixels = doubleArrayOf(focal / scale * unit, focal / scale * unit, out.width / 2 * unit)
    private val ways = List(3) { if (ahead > 0) Way(fps, ahead, if (level == Stabilization.STRONG) 0.3 else 0.35, 1.0, 0.35, 1.0) else Way(fps, 0, 1.0, 1.0, 0.015, 0.3) }
    /** How far the last way around x was from the camera's own; the room for the way around y depends on it. */
    private var awayX = DoubleArray(0)

    private val firmest = IntArray(ACROSS * DOWN * EACH)
    private val found = IntArray(ACROSS * DOWN)
    private val seen = DoubleArray(5 * firmest.size)
    private var count = 0
    private val fit = DoubleArray(4)
    /** How far the phone turned from one picture to the next lately, and how many pixels that lets the lens be off by. Without a lens that moves nobody knows. */
    private var turning = 0.0
    private var limit = Double.MAX_VALUE
    /** The part of the picture that each of [seen] is in. */
    private val parts = IntArray(firmest.size)

    /** A new picture, with the middle of its exposure. [moves] is the native developer's motion since the one before, if there is any. */
    fun add(timeNs: Long, skewNs: Long, moves: FloatArray? = null) {
        val now = turns.at(timeNs)
        val last = shots.lastOrNull()
        if (last == null) {
            shots.addLast(Shot(timeNs, skewNs, now.copyOf(3), DoubleArray(3), now.copyOfRange(3, 5)))
            return
        }
        val before = turns.at(last.timeNs)
        val missed = DoubleArray(3)
        if (moves != null) {
            choose(moves, timeNs, skewNs, last)
            if (turns.moves) {
                turning = maxOf(turning * exp(-CALMS / fps), hypot(now[0] - before[0], now[1] - before[1]))
                limit = focal * (OFF * 24 / fps + OFF_TURNING * turning)
            }
            if (count >= FEWEST_BLOCKS) explain() else fit.fill(0.0)
            missed[0] = -fit[1] / focal; missed[1] = fit[0] / focal; missed[2] = fit[3] / focal
        }
        // The lens as the picture shows it: what the model says, less what it got wrong lately.
        val drift = DoubleArray(2) { ((last.lens[it] - before[3 + it]) * exp(-1 / (FORGETS * fps)) - missed[it]).coerceIn(-FARTHEST, FARTHEST) }
        shots.addLast(
            Shot(
                timeNs, skewNs, DoubleArray(3) { last.turned[it] + now[it] - before[it] + missed[it] - if (it < 2) now[3 + it] - before[3 + it] else 0.0 },
                missed, DoubleArray(2) { now[3 + it] + drift[it] },
            ),
        )
    }

    /**
     * For the oldest picture that has had none: from the middle of a pixel of the clip to its place in the picture, 3 x 3, row by row,
     * for each edge of the bands. When the clip [ends] with the newest picture, it goes by those there are.
     */
    fun warp(ends: Boolean = false): FloatArray {
        val shot = shots[next]
        val left = shots.size - next
        val recent = maxOf(0, shots.lastIndex - ((if (ahead > 0) 0.1 else 0.034) * fps).roundToInt())
        val newest = shots.last().turned
        val speed = DoubleArray(3) { (newest[it] - shots[recent].turned[it]) * pixels[it] * fps / maxOf(1, shots.lastIndex - recent) }
        // Half of what the clip shows, and of what there is besides, divided by the focal length.
        val x = out.width * scale / 2 / focal; val y = out.height * scale / 2 / focal
        val sparesX = width / 2 / focal - x; val sparesY = height / 2 / focal - y
        // A turn moves the corners more than the middle, and what bends or shifts the picture takes some of the room away.
        val roomX = DoubleArray(left); val roomY = DoubleArray(left)
        for (i in 0 until left) shots[next + i].let {
            val bent = bent(it)
            val shiftX = abs(it.lens[1]); val shiftY = abs(it.lens[0])
            roomX[i] = sparesX - shiftX * x * x - shiftY * x * y - bent[1] * (1 + x * x) - bent[0] * x * y - bent[2] * y
            roomY[i] = sparesY - shiftY * y * y - shiftX * x * y - bent[0] * (1 + y * y) - bent[1] * x * y - bent[2] * x
        }
        fun way(axis: Int, spares: Double, room: (Int) -> Double): DoubleArray {
            val path = DoubleArray(left) { shots[next + it].turned[axis] * pixels[axis] }
            val plan = ways[axis].plan(path, DoubleArray(left) { maxOf(room(it), 0.08 * spares) * pixels[axis] }, speed[axis], ends)
            return DoubleArray(left) { abs(plan[it] - path[it]) / pixels[axis] }
        }
        val awayZ = way(2, 0.3 * minOf(sparesX / y, sparesY / x)) { 0.3 * minOf(roomX[it] / y, roomY[it] / x) }
        val awayY = way(1, sparesX) { (roomX[it] - awayZ[it] * y - (awayX.getOrNull(it + 1) ?: awayX.lastOrNull() ?: 0.0) * x * y) / (1 + x * x) }
        awayX = way(0, sparesY) { (roomY[it] - awayZ[it] * x - awayY[it] * x * y) / (1 + y * y) }

        val turn = DoubleArray(3) { ways[it].plan[0] / pixels[it] - shot.turned[it] }
        val warps = warps(shot, turn)
        for (i in 0..2) ways[i].went((shot.turned[i] + turn[i]) * pixels[i])
        next++
        while (next > 0 && shots.size > fps / 5 + 1) { shots.removeFirst(); next-- }
        return warps
    }

    /** How far the camera turned at most, as the picture shows it, while the outer lines were read. */
    private fun bent(shot: Shot): DoubleArray {
        val middle = turns.at(shot.timeNs)
        val most = DoubleArray(3)
        for (side in -1..1 step 2) turns.at(shot.timeNs + side * shot.skewNs / 2).let { edge ->
            for (i in 0..2) most[i] = maxOf(most[i], abs(edge[i] - middle[i] - if (i < 2) edge[3 + i] - middle[3 + i] else 0.0))
        }
        for (i in 0..2) most[i] += abs(shot.missed[i]) * fps * shot.skewNs / 2e9
        return most
    }

    /** With [turn] from where the camera pointed to where the clip looks. Shortens it if a corner would show what isn't there. */
    private fun warps(shot: Shot, turn: DoubleArray): FloatArray {
        val middle = turns.at(shot.timeNs)
        val then = (shots.getOrNull(next + 1) ?: shot).missed
        val all = FloatArray(9 * (BANDS + 1))
        val rotation = DoubleArray(3); val shift = DoubleArray(2)
        fun fill(share: Double): Boolean {
            var fits = true
            for (edge in 0..BANDS) {
                val late = shot.skewNs * (2 * edge - BANDS) / (2 * BANDS)
                val line = turns.at(shot.timeNs + late)
                val part = late / 1e9 * fps // of the time from one picture to the next
                // What was missed went on evenly; along x and y it is taken for a shift.
                fun missed(i: Int) = part * (shot.missed[i] + then[i]) / 2 + part * part / 2 * (then[i] - shot.missed[i])
                for (i in 0..2) rotation[i] = (turn[i] - (line[i] - middle[i]) - if (i < 2) shot.lens[i] else missed(i)) * share
                for (i in 0..1) shift[i] = (shot.lens[i] + line[3 + i] - middle[3 + i] - missed(i)) * share
                fits = matrix(rotation, shift, all, 9 * edge) && fits
            }
            return fits
        }
        if (fill(1.0)) return all
        var less = 0.0; var more = 1.0
        repeat(8) { ((less + more) / 2).let { if (fill(it)) less = it else more = it } }
        fill(less)
        for (i in 0..2) turn[i] *= less
        return all
    }

    /** Puts it [into] from [at] on. False when a corner of the clip would be outside of the picture. */
    private fun matrix(turn: DoubleArray, shift: DoubleArray, into: FloatArray, at: Int): Boolean {
        val (x, y, z) = turn
        val angle = sqrt(x * x + y * y + z * z)
        val a = if (angle < 1e-6) 1.0 else sin(angle) / angle
        val b = if (angle < 1e-6) 0.5 else (1 - cos(angle)) / (angle * angle)
        val s = scale / focal
        val middleX = width / 2.0 + focal * shift[1]; val middleY = height / 2.0 - focal * shift[0]
        fun put(row: Int, p: Double, q: Double, r: Double) { into[at + row * 3] = (p * s).toFloat(); into[at + row * 3 + 1] = (q * s).toFloat(); into[at + row * 3 + 2] = (r - (p * out.width + q * out.height) * s / 2).toFloat() }
        val w0 = b * x * z - a * y; val w1 = b * y * z + a * x; val w2 = 1 - b * (x * x + y * y)
        put(0, focal * (1 - b * (y * y + z * z)) + middleX * w0, focal * (b * x * y - a * z) + middleX * w1, focal * (b * x * z + a * y) + middleX * w2)
        put(1, focal * (b * x * y + a * z) + middleY * w0, focal * (1 - b * (x * x + z * z)) + middleY * w1, focal * (b * y * z - a * x) + middleY * w2)
        put(2, w0, w1, w2)
        return (0..3).all { corner ->
            val u = corner % 2 * out.width; val v = corner / 2 * out.height
            fun row(i: Int) = into[at + i * 3] * u + into[at + i * 3 + 1] * v + into[at + i * 3 + 2]
            row(0) / row(2) in 0f..width.toFloat() && row(1) / row(2) in 0f..height.toFloat()
        }
    }

    /**
     * The [firmest] of the picture: x and y divided by the focal length, the movement in pixels that
     * neither gyroscope nor lens explain at the times when these lines were read, and the weight.
     */
    private fun choose(moves: FloatArray, timeNs: Long, skewNs: Long, last: Shot) {
        found.fill(0)
        for (row in 0 until height / BLOCK) for (column in 0 until width / BLOCK) {
            val i = (row * columns + column) * 4
            val firm = moves[i + 3]
            if (firm < FIRM) continue
            val part = row * DOWN / (height / BLOCK) * ACROSS + column * ACROSS / (width / BLOCK)
            val first = part * EACH
            if (found[part] == EACH && firm <= moves[firmest[first + EACH - 1] + 3]) continue
            var at = first + if (found[part] == EACH) EACH - 1 else found[part]++
            while (at > first && moves[firmest[at - 1] + 3] < firm) firmest[at] = firmest[--at]
            firmest[at] = i
        }
        count = 0
        for (part in found.indices) for (which in 0 until found[part]) {
            val i = firmest[part * EACH + which]
            val row = i / 4 / columns; val column = i / 4 % columns
            val line = (row + 0.5) * BLOCK
            val x = ((column + 0.5) * BLOCK - width / 2.0) / focal
            val y = (line - height / 2.0) / focal
            val now = turns.at(timeNs + (skewNs * (line / height - 0.5)).toLong())
            val then = turns.at(last.timeNs + (last.skewNs * ((line + moves[i + 1]) / height - 0.5)).toLong())
            for (axis in now.indices) now[axis] -= then[axis]
            parts[count] = part
            val at = count++ * 5
            seen[at] = x
            seen[at + 1] = y
            seen[at + 2] = moves[i] - (now[1] * (1 + x * x) - now[2] * y - now[0] * x * y - now[4]) * focal
            seen[at + 3] = moves[i + 1] - (now[2] * x + now[1] * x * y - now[0] * (1 + y * y) + now[3]) * focal
            seen[at + 4] = (moves[i + 3] / FIRM).coerceAtMost(10f).toDouble()
        }
    }

    /**
     * Finds the one shift, growth and turn, [fit], that explains most blocks; things that move by themselves are left out, also when they are
     * most of the picture but go farther than [limit]. When too little is left the gyroscope has to do.
     */
    private fun explain() {
        val last = fit.copyOf()
        if (!turns.moves) return explain(last)
        val near = limit
        limit = AROUND * near
        explain(last)
        if (agree { it % ACROSS == 0 || it % ACROSS == ACROSS - 1 || it < ACROSS } > 0.5) return
        limit = near
        last.copyInto(fit)
        explain(last)
        val counts = ((agree { true } - AGREES.start) / (AGREES.endInclusive - AGREES.start)).coerceIn(0.0, 1.0)
        for (i in fit.indices) fit[i] *= counts
    }

    /** In how many of [which] parts of the picture most of the detail goes with [fit], as a share. One without any detail doesn't. */
    private fun agree(which: (Int) -> Boolean): Double {
        val with = DoubleArray(found.size)
        for (i in 0 until count) with[parts[i]] += seen[i * 5 + 4] * ((if (allowed(fit, i * 5) > 0 && far(fit, i * 5) < 9) 1 else 0) - 0.5)
        return found.indices.filter(which).run { count { with[it] > 0 }.toDouble() / size }
    }

    /**
     * Everything grows when the
     * camera comes closer, and to a block on its own that looks like a shift. Only with a lens that moves is there a turn the gyroscope doesn't feel:
     * at 69 mm the picture turns by 0.7 of what the lens shifts it up or down, as behind a prism that tilts.
     */
    private fun explain(last: DoubleArray) {
        var all = 0.0
        for (at in 0 until count) all += seen[at * 5 + 4]
        val middle = (2..3).map { which -> DoubleArray(count) { seen[it * 5 + which] }.apply { sort() }[count / 2] }
        // Rather the way it was before when that explains nearly as much, or it would hop between what is near and what is far.
        fun cost(p: DoubleArray): Double {
            var sum = 0.0
            for (at in 0 until count * 5 step 5) sum += seen[at + 4] * (1 - allowed(p, at) * 16 / (16 + far(p, at)))
            return sum / all + 0.1 * minOf(1.0, ((p[0] - last[0]).pow(2) + (p[1] - last[1]).pow(2)) / 400)
        }
        listOf(DoubleArray(4), last, doubleArrayOf(middle[0], middle[1], last[2], last[3]), doubleArrayOf(middle[0], middle[1], 0.0, 0.0)).minBy(::cost).copyInto(fit)
        for (near in NEAR) {
            var w = all * (1 / 2500.0 + 0.001); var wx = 0.0; var wy = 0.0; var ww = all * (1 / 90000.0 + 0.00004)
            var a = all * 0.001 * last[0]; var b = all * 0.001 * last[1]; var c = all * 0.00004 * last[2]; var d = 0.0
            for (at in 0 until count * 5 step 5) {
                val x = seen[at]; val y = seen[at + 1]; val dx = seen[at + 2]; val dy = seen[at + 3]
                val weight = allowed(fit, at) * seen[at + 4] / (1 + far(fit, at) / (near * near)).pow(2)
                w += weight; wx += weight * x; wy += weight * y; ww += weight * (x * x + y * y)
                a += weight * dx; b += weight * dy; c += weight * (x * dx + y * dy); d += weight * (x * dy - y * dx)
            }
            val spread = ww - (wx * wx + wy * wy) / w
            fit[2] = (c - (wx * a + wy * b) / w) / spread
            if (turns.moves) fit[3] = (d - (wx * b - wy * a) / w) / spread
            fit[0] = (a - wx * fit[2] + wy * fit[3]) / w
            fit[1] = (b - wy * fit[2] - wx * fit[3]) / w
        }
    }

    /** How much the block at [at] counts, by how much of its movement would be the lens' if the picture grew and turned as [p] says. */
    private fun allowed(p: DoubleArray, at: Int): Double {
        val dx = seen[at + 2] - seen[at] * p[2] + seen[at + 1] * p[3]
        val dy = seen[at + 3] - seen[at + 1] * p[2] - seen[at] * p[3]
        return (1 - (dx * dx + dy * dy) / (limit * limit)).coerceAtLeast(0.0).pow(2)
    }

    /** How far, squared, the block at [at] is from where [p] puts it. */
    private fun far(p: DoubleArray, at: Int): Double {
        val dx = seen[at + 2] - p[0] - seen[at] * p[2] + seen[at + 1] * p[3]
        val dy = seen[at + 3] - p[1] - seen[at + 1] * p[2] - seen[at] * p[3]
        return dx * dx + dy * dy
    }
}

/**
 * The steadiest way along one axis that stays in the room around the camera's own, in pixels: least of all changes of speed, then little speed, but
 * with a wall at the edge of the room that is felt from afar, so that nothing ever has to stop. Goes on for a second after what is known, as if
 * the camera slowed down within [slows] seconds, with room that grows [looser]. Movements slower than [slow], in Hz, are followed. [wall] is how early it is felt.
 * What the camera did before a clip and does after it costs nothing, or the first and last pictures would be drawn along with what nobody sees.
 */
internal class Way(private val fps: Int, ahead: Int, slow: Double, private val wall: Double, private val slows: Double, private val looser: Double) {
    /** How many places are planned. */
    private var size = ahead + 1 + fps
    private val step = fps / (2 * PI * slow)
    /**
     * What speed, its change and the change of that cost: with more for the last the clip would run on after a pan. The viewfinder, which can't see a pan's
     * end coming, would run past it and spring back with anything but little for the second, and with more than a glimpse in [slows].
     */
    private val costs = if (ahead > 0) doubleArrayOf(30 * step * step, step.pow(4), 0.05 * step.pow(6)) else doubleArrayOf(45 * step * step, 0.05 * step.pow(4), 0.0)
    private val meant = DoubleArray(3) { if (it == 0 || ahead > 0) fps.toDouble().pow(it + 1) / MEANT[it] else 0.0 }
    private val changes = arrayOf(doubleArrayOf(1.0, -1.0), doubleArrayOf(1.0, -2.0, 1.0), doubleArrayOf(1.0, -3.0, 3.0, -1.0))

    /** The three last places it went to, and then the plan. */
    private val places = DoubleArray(3 + size)
    val plan get() = places.copyOfRange(3, places.size)
    /** How many of the three it really went to. */
    private var gone = 0

    private val goal = DoubleArray(size)
    private val room = DoubleArray(size)
    private val slope = DoubleArray(size)
    /** The equations' matrix, of which only four diagonals aren't zero: row and how far left of the middle. */
    private val m = Array(size) { DoubleArray(4) }

    /** [path] is the camera's way from the picture on that is next, [rooms] how far the clip may be from it, and [speed] how fast it goes at the end, in pixels per second. Nothing comes after it if the clip [ends] there. */
    fun plan(path: DoubleArray, rooms: DoubleArray, speed: Double, ends: Boolean = false): DoubleArray {
        if (ends) size = path.size
        // Around zero, because the sixth power of the frame rate leaves few digits.
        val zero = path[0]
        for (i in 0 until size) {
            val late = (i - path.lastIndex).coerceAtLeast(0) / fps.toDouble()
            goal[i] = path[minOf(i, path.lastIndex)] - zero + speed * slows * (1 - exp(-late / slows))
            room[i] = rooms[minOf(i, rooms.lastIndex)] * minOf(1 + late * looser, 3.0)
        }
        if (gone == 0) places.fill(zero)
        for (i in 0 until size) places[3 + i] = places[minOf(4 + i, places.lastIndex)] // the last plan went one picture less far
        for (i in places.indices) places[i] -= zero
        for (i in 0 until size) places[3 + i] = goal[i] + ((places[3 + i] - goal[i]) / room[i]).coerceIn(-0.97, 0.97) * room[i]
        // Newton's method, and never more than nine tenths of the way to a wall. shortcut: stops after 12 steps, which the next picture goes on from; 8 are usual.
        for (round in 1..12) {
            equations()
            solve()
            var share = 1.0
            var most = 0.0
            for (i in 0 until size) {
                val d = (places[3 + i] - goal[i]) / room[i]
                val by = slope[i] / room[i]
                if (by != 0.0) share = minOf(share, 0.9 * (if (by > 0) (1 - d) / by else (-1 - d) / by))
                most = maxOf(most, abs(slope[i]))
            }
            for (i in 0 until size) places[3 + i] += share * slope[i]
            if (share == 1.0 && most < 0.05) break
        }
        for (i in places.indices) places[i] += zero
        return plan
    }

    /** The clip went to [place]. */
    fun went(place: Double) {
        places[0] = places[1]; places[1] = places[2]; places[2] = place
        gone = minOf(3, gone + 1)
    }

    private fun equations() {
        for (i in 0 until size) {
            val d = (places[3 + i] - goal[i]) / room[i]
            val left = 1 - d * d
            slope[i] = -(d + 2 * wall * d / left) * room[i]
            m[i].fill(0.0)
            m[i][0] = 1 + 2 * wall * (1 + d * d) / (left * left)
        }
        for (i in 0 until size) for (order in 0..2) {
            if (i + gone <= order) continue // it begins as fast as it likes
            val c = changes[order]
            var change = 0.0
            for (k in c.indices) change += c[k] * places[3 + i - k]
            val cost = costs[order] / sqrt(1 + (change * meant[order]).pow(2))
            for (k in 0..minOf(i, c.lastIndex)) {
                slope[i - k] -= cost * c[k] * change
                for (l in k..minOf(i, c.lastIndex)) m[i - k][l - k] += cost * c[k] * c[l]
            }
        }
    }

    /** Leaves the solution in [slope]; by Cholesky without roots. */
    private fun solve() {
        for (i in 0 until size) {
            for (k in minOf(3, i) downTo 1) {
                var v = m[i][k]
                for (l in k + 1..minOf(3, i)) v -= m[i][l] * m[i - k][l - k] * m[i - l][0]
                m[i][k] = v / m[i - k][0]
            }
            for (k in 1..minOf(3, i)) { m[i][0] -= m[i][k] * m[i][k] * m[i - k][0]; slope[i] -= m[i][k] * slope[i - k] }
        }
        for (i in size - 1 downTo 0) {
            slope[i] /= m[i][0]
            for (k in 1..minOf(3, size - 1 - i)) slope[i] -= m[i + k][k] * slope[i + k]
        }
    }
}

/**
 * From so many pixels per second, per second squared and cubed on, more hardly costs more: what is small is a hand that shakes, what is large is meant.
 * Without the last two the clip swings past the end of a pan and back. Where nobody knows what comes they would make it jump.
 */
private val MEANT = doubleArrayOf(10.0, 30.0, 1000.0)

/** The picture's axes, as [Steady] has them, in the phone's. [orientation] is SENSOR_ORIENTATION. */
internal fun pictureAxes(orientation: Int, front: Boolean): List<DoubleArray> {
    val side = if (front) -1.0 else 1.0
    val c = cos(Math.toRadians(orientation.toDouble()))
    val s = sin(Math.toRadians(orientation.toDouble()))
    return listOf(doubleArrayOf(c * side, -s, 0.0), doubleArrayOf(-s * side, -c, 0.0), doubleArrayOf(0.0, 0.0, -side))
}

/** The lens follows so much of a turn, returns to its middle at this frequency in Hz, and can't go farther than so many radians. */
private const val FOLLOWS = 0.92
private const val RETURNS = 0.45
private const val FARTHEST = 0.023
/** So much later than the gyroscope feels a turn the lens has answered. */
private const val ANSWERS_NS = 2_000_000L

/**
 * Remembers how the phone turned around [axes] in the last seconds. No app gets to know where the stabilizer has moved the lens,
 * so with one that [moves] this works it out as well: it follows the gyroscope, too, and always creeps back to its middle.
 */
internal class Turns(private val axes: List<DoubleArray>, val moves: Boolean) {
    private val times = LongArray(SAMPLES)
    /** For each time how far it had turned around the three axes, and how much of that around x and y the lens had taken out. */
    private val places = Array(SAMPLES) { DoubleArray(5) }
    private val speed = DoubleArray(3)
    private var count = 0L

    /** What the gyroscope measures, in radians per second around the phone's axes. */
    @Synchronized
    fun add(timeNs: Long, x: Float, y: Float, z: Float) {
        val now = DoubleArray(3) { i -> axes[i].let { a -> a[0] * x + a[1] * y + a[2] * z } }
        val into = places[slot(count)]
        if (count == 0L) into.fill(0.0) else {
            val last = slot(count - 1)
            if (timeNs <= times[last]) return
            val before = places[last]
            val seconds = (timeNs - times[last]) / 1e9
            for (i in 0..2) into[i] = before[i] + (speed[i] + now[i]) / 2 * seconds
            for (i in 3..4) into[i] = if (!moves) 0.0 else before[i].let {
                // The farther out, the harder it is pulled back.
                it + FOLLOWS * (into[i - 3] - before[i - 3]) - it * minOf(1.0, seconds * 2 * PI * RETURNS * (1 + 3 * (it / FARTHEST).pow(4)))
            }.coerceIn(-FARTHEST, FARTHEST)
        }
        times[slot(count++)] = timeNs
        now.copyInto(speed)
    }

    private fun slot(number: Long) = (number % SAMPLES).toInt()

    /** Since the first measurement: the turns around x, y and z, and the lens' share of the first two. Beyond what is known it stands still. */
    @Synchronized
    fun at(timeNs: Long) = DoubleArray(5).also { fill(it, 0..2, timeNs); if (moves) fill(it, 3..4, timeNs - ANSWERS_NS) }

    /**
     * Where the middle of a picture was in the one before, less where it is now, in pixels to the right and down. With a long lens an ordinary
     * pan goes farther than the native developer looks by itself.
     */
    fun moved(beforeNs: Long, nowNs: Long, focal: Double): FloatArray {
        val before = at(beforeNs)
        val now = at(nowNs)
        fun turned(axis: Int) = now[axis] - before[axis]
        return floatArrayOf(((turned(1) - turned(4)) * focal).toFloat(), ((turned(3) - turned(0)) * focal).toFloat())
    }

    private fun fill(into: DoubleArray, which: IntRange, timeNs: Long) {
        if (count == 0L) return
        var low = maxOf(0, count - SAMPLES); var high = count - 1
        while (high - low > 1) ((low + high) / 2).let { if (times[slot(it)] <= timeNs) low = it else high = it }
        val a = slot(low); val b = slot(high)
        val share = if (a == b) 0.0 else ((timeNs - times[a]).toDouble() / (times[b] - times[a])).coerceIn(0.0, MOST_AFTER)
        for (i in which) into[i] = places[a][i] + (places[b][i] - places[a][i]) * share
    }

    private companion object {
        /** More than two seconds, five times what [Steady] looks back. */
        const val SAMPLES = 512
        /** The newest pictures may be asked for before the measurements after them have come. */
        const val MOST_AFTER = 6.0
    }
}

/** Asks the phone's gyroscope. [moves], whether the lens does, is as in [Turns]. Without [looks] nothing else counts: with a lens that stands still it knows all, and somebody close would lead the picture astray. */
internal class Gyro(context: Context, axes: List<DoubleArray>, val level: Stabilization, val moves: Boolean, val looks: Boolean) : SensorEventListener, AutoCloseable {
    private val manager = context.getSystemService(SensorManager::class.java)
    val turns = Turns(axes, moves)
    /** Its own, because the viewfinder's pictures need what was measured a moment ago. */
    private val thread = HandlerThread("gyro").apply { start() }

    init {
        // 200 times a second, the most there is without asking for a permission.
        manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { manager.registerListener(this, it, 5000, Handler(thread.looper)) }
    }

    override fun onSensorChanged(event: SensorEvent) = turns.add(event.timestamp, event.values[0], event.values[1], event.values[2])

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun close() {
        manager.unregisterListener(this)
        thread.quitSafely()
    }
}
