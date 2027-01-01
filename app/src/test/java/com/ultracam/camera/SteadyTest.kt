package com.ultracam.camera

import com.ultracam.FrameSize
import com.ultracam.Stabilization
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val WIDTH = 4080
private const val HEIGHT = 2552
private const val FOCAL = 2890.0
private const val SKEW = 0.012

class SteadyTest {
    private val out = FrameSize(3840, 2160)
    private val random = Random(1)
    private val straight = List(3) { i -> DoubleArray(3) { if (it == i) 1.0 else 0.0 } }

    /**
     * Films points of the scene with a sensor that reads its lines one after the other. The camera points to [path] and the lens is shifted
     * by [lens], both at a time in seconds and as [Turns] has them. Returns where the clip shows each point, picture by picture. [moving] of the
     * blocks go their own way, and with [slides] pixels a second the camera moves sideways as well. A lens behind a prism [rolls] the picture as it shifts it.
     */
    private inner class Film(
        val seconds: Double, val fps: Int = 30, val ahead: Int = picturesAhead(30) - 1, val moving: Double = 0.0, val looks: Boolean = true, val steadies: Boolean = true,
        val lens: ((Double) -> DoubleArray)? = null, val rolls: Double = 0.0, val sways: (Double) -> Double = { 0.0 }, val path: (Double) -> DoubleArray,
    ) {
        private val turns = Turns(straight, lens != null)
        private var sample = -0.1

        /** What the gyroscope measures up to [time], 200 times a second, as the phone does. It turns [away] when nothing is filmed, and so does the scene. */
        private fun feel(time: Double, away: Double = 0.0) {
            while (sample < time) {
                val speed = DoubleArray(3) { (path(sample + 1e-4)[it] - path(sample - 1e-4)[it]) / 2e-4 + away }
                turns.add(ns(sample), speed[0].toFloat(), speed[1].toFloat(), speed[2].toFloat())
                sample += 0.005
            }
        }

        /** Where the direction (x, y) is seen at [time], in pixels from the middle of the picture. */
        private fun seen(x: Double, y: Double, time: Double): Pair<Double, Double> {
            val c = path(time)
            val l = lens?.invoke(time) ?: DoubleArray(2)
            val w = 1 - (c[0] * y - c[1] * x)
            val u = (x - (c[1] - c[2] * y)) / w + l[1]; val v = (y - (c[2] * x - c[0])) / w - l[0]
            val roll = rolls * l[1]
            return (u + roll * v) * FOCAL + sways(time) to (v - roll * u) * FOCAL
        }

        /** The same for a picture whose middle is at [time], and which row of it that is. */
        private fun shown(x: Double, y: Double, time: Double): Pair<Double, Double> {
            var at = 0.0 to y * FOCAL
            repeat(5) { at = seen(x, y, time + SKEW * at.second / HEIGHT) }
            return at
        }

        private fun ns(time: Double) = (time * 1e9).toLong() + 1_000_000_000

        /** What the gyroscope alone says of the middle. */
        fun told(before: Double, now: Double) = feel(now + 0.02).let { turns.moved(ns(before), ns(now), FOCAL) }

        fun moves(now: Double, before: Double) = FloatArray(blocks(WIDTH) * blocks(HEIGHT) * 4).also { m ->
            for (row in 0 until HEIGHT / 16) for (column in 0 until WIDTH / 16) if ((row + column) % 12 == 0) {
                val x = (column + 0.5) * 16 - WIDTH / 2.0
                val y = (row + 0.5) * 16 - HEIGHT / 2.0
                // Which direction is seen there: back from the picture in a few steps.
                var u = x / FOCAL; var v = y / FOCAL
                repeat(4) { shown(u, v, now).let { (a, b) -> u += (x - a) / FOCAL; v += (y - b) / FOCAL } }
                val then = shown(u, v, before)
                val i = (row * blocks(WIDTH) + column) * 4
                val own = column < WIDTH / 16 * moving
                m[i] = (then.first - x + random.nextGaussian() * 0.2 + if (own) 25 else 0).toFloat()
                m[i + 1] = (then.second - y + random.nextGaussian() * 0.2 + if (own) -9 else 0).toFloat()
                m[i + 3] = 1e-4f
            }
        }

        /** A clip that begins at [from]. If it [ends] the pictures that were held back until then come as well. */
        fun shoot(points: List<Pair<Double, Double>> = listOf(0.02 to 0.01), from: Double = 0.0, ends: Boolean = false): List<List<Pair<Double, Double>>> {
            val clip = ArrayList<List<Pair<Double, Double>>>()
            val pictures = (seconds * fps).toInt()
            val steady = Steady(WIDTH, HEIGHT, out, FOCAL, fps, turns, ahead)
            feel(from - 1, away = 0.3)
            for (i in 0 until if (ends) pictures + ahead else pictures) {
                val now = from + i.toDouble() / fps
                feel(now + 0.02)
                if (i < pictures) steady.add(ns(now), (SKEW * 1e9).toLong(), if (!looks) null else if (i > 0) moves(now, now - 1.0 / fps) else FloatArray(blocks(WIDTH) * blocks(HEIGHT) * 4) { 40f })
                if (i < ahead) continue
                val warps = steady.warp(ends = i >= pictures) // the last picture that came has pushed one out before anyone knew that it was the last
                assertEquals(9 * 9, warps.size)
                for (edge in 0 until warps.size / 9) for (corner in 0..3) { // never shows what is outside of the picture
                    val (x, y) = place(warps, edge, corner % 2 * out.width.toDouble(), corner / 2 * out.height.toDouble())
                    assertTrue("$x $y", x in -0.5..WIDTH + 0.5 && y in -0.5..HEIGHT + 0.5)
                }
                clip += points.map { (a, b) ->
                    val (x, y) = shown(a, b, now - ahead.toDouble() / fps).let { it.first + WIDTH / 2.0 to it.second + HEIGHT / 2.0 }
                    val scale = HEIGHT / Stabilization.MEDIUM.room / out.height
                    if (!steadies) return@map x / scale to y / scale
                    // Where the clip shows this place of the picture: a few steps of Newton's method, as the matrix hardly differs from a scale.
                    val row = y / HEIGHT * 8
                    val band = row.toInt().coerceIn(0, 7)
                    var u = out.width / 2.0; var v = out.height / 2.0
                    repeat(20) {
                        val upper = place(warps, band, u, v); val lower = place(warps, band + 1, u, v)
                        u += (x - upper.first - (lower.first - upper.first) * (row - band)) / scale
                        v += (y - upper.second - (lower.second - upper.second) * (row - band)) / scale
                    }
                    u to v
                }
            }
            return clip
        }

        private fun place(m: FloatArray, warp: Int, u: Double, v: Double) = (warp * 9).let {
            val w = m[it + 6] * u + m[it + 7] * v + m[it + 8]
            (m[it] * u + m[it + 1] * v + m[it + 2]) / w to (m[it + 3] * u + m[it + 4] * v + m[it + 5]) / w
        }
    }

    private fun speeds(clip: List<List<Pair<Double, Double>>>) = clip.zipWithNext { (a), (b) -> b.first - a.first to b.second - a.second }

    /** How much the speed of a point changes from picture to picture, in pixels. */
    private fun allJolts(clip: List<List<Pair<Double, Double>>>) = speeds(clip).zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }
    private fun jolts(clip: List<List<Pair<Double, Double>>>) = allJolts(clip).drop(15)

    private fun wave(size: Double, hertz: Double, time: Double, late: Double = 0.0) = size * sin(2 * PI * hertz * time + late)
    private fun shake(t: Double) = doubleArrayOf(wave(0.004, 1.9, t) + wave(0.001, 7.3, t), wave(0.003, 2.6, t), wave(0.004, 1.3, t, 1.0))

    /** A lens that takes out nine tenths of all that is faster than a slow sway. */
    private fun follows(share: Double) = { t: Double -> shake(t).let { doubleArrayOf(it[0] * share, it[1] * share) } }

    @Test fun `a shaking hand hardly shows, with a lens that moves or without`() {
        for (lens in listOf(null, follows(0.9), follows(0.6))) {
            val before = jolts(Film(5.0, steadies = false, lens = lens, path = ::shake).shoot()).average()
            val after = jolts(Film(5.0, lens = lens, path = ::shake).shoot()).average()
            assertTrue("$after of $before", after < before / 10 && after < 0.6)
        }
    }

    @Test fun `neither does it when much of the picture moves by itself`() {
        val after = jolts(Film(4.0, moving = 0.4, lens = follows(0.9), path = ::shake).shoot()).average()
        assertTrue("$after", after < 0.6)
    }

    @Test fun `a lens that turns the picture as it shifts it does not show`() {
        // Points at the sides, so that a turn moves them up and down.
        fun turns(steadies: Boolean, moving: Double = 0.0) = Film(4.0, moving = moving, lens = follows(0.9), rolls = 1.5, steadies = steadies, path = ::shake).shoot(listOf(-0.5 to 0.0, 0.5 to 0.0))
            .map { (left, right) -> right.second - left.second }.zipWithNext { a, b -> b - a }.zipWithNext { a, b -> abs(b - a) }.drop(15).average()
        assertTrue("${turns(true)} of ${turns(false)}", turns(true) < turns(false) / 10)
        assertTrue("${turns(true, moving = 0.4)}", turns(true, moving = 0.4) < turns(false) / 8)
    }

    @Test fun `something large that passes a still camera moves nothing`() {
        val clip = Film(2.0, moving = 0.4) { DoubleArray(3) }.shoot()
        assertTrue("${clip.maxOf { abs(it[0].first - clip[0][0].first) }}", clip.maxOf { abs(it[0].first - clip[0][0].first) } < 2)
    }

    @Test fun `somebody close who fills the picture and moves does not take the clip along`() {
        val still = { _: Double -> DoubleArray(2) }
        for (moving in listOf(0.6, 0.85, 1.0)) {
            val clip = Film(2.0, moving = moving, lens = still) { DoubleArray(3) }.shoot()
            val most = clip.maxOf { abs(it[0].first - clip[0][0].first) }
            assertTrue("$moving: $most", most < 2) // of 1500
            val shakes = jolts(Film(4.0, moving = moving, lens = follows(0.9), path = ::shake).shoot()).average()
            assertTrue("$moving: $shakes", shakes < 0.6)
        }
    }

    @Test fun `what the picture shows takes out the steps of someone who walks`() {
        val step = { t: Double -> wave(12.0, 1.9, t) }
        val (blind, seeing) = listOf(false, true).map { jolts(Film(4.0, looks = it, sways = step, path = ::shake).shoot()).average() }
        assertTrue("$seeing of $blind", seeing < blind / 5)
    }

    /** Stands still, turns by [far] in a second and stands still again. */
    private fun pan(far: Double) = { t: Double -> shake(t).also { val s = ((t - 2) / 1.0).coerceIn(0.0, 1.0); it[1] += far * s * s * s * (10 - 15 * s + 6 * s * s) } }

    @Test fun `a pan begins and ends without a jolt`() {
        for (fps in listOf(24, 60)) {
            val clip = Film(5.0, fps, picturesAhead(fps) - 1, path = pan(0.6)).shoot() // 34 degrees
            val most = jolts(clip).max() * fps * fps
            // What the turn itself needs at its fastest change, in pixels per second per second, and a quarter more.
            val needed = 0.6 * 5.77 * FOCAL * out.height / (HEIGHT / Stabilization.MEDIUM.room)
            assertTrue("$fps: $most of $needed", most < needed * 1.25)
            val rest = speeds(clip).takeLast(fps / 2).maxOf { hypot(it.first, it.second) * fps }
            assertTrue("$fps: $rest", rest < 80) // of 200 without
        }
    }

    @Test fun `the clip stops when the hand does, and doesn't swing back`() {
        for (fps in listOf(24, 60)) for (far in listOf(300.0, 800.0)) {
            val ahead = picturesAhead(fps) - 1
            val way = Way(fps, ahead, 0.35, 1.0, 0.35, 1.0)
            fun hand(picture: Int) = ((picture.toDouble() / fps - 1) / 0.8).coerceIn(0.0, 1.0).let { far * it * it * it * (10 - 15 * it + 6 * it * it) }
            val clip = List(4 * fps) { i ->
                val known = DoubleArray(ahead + 1) { hand(i + it) }
                way.plan(known, DoubleArray(ahead + 1) { 170.0 }, (known[ahead] - known[ahead - 1]) * fps)[0].also(way::went)
            }
            assertTrue("$fps $far: ${clip.max()}", clip.max() < far + 2)
            val creeps = clip.drop((2.3 * fps).toInt()).zipWithNext { a, b -> (b - a) * fps }.max()
            assertTrue("$fps $far: $creeps", creeps < 15) // pixels per second, half a second after the hand
        }
    }

    @Test fun `the viewfinder doesn't run past the end of a pan`() {
        for (fps in listOf(24, 30, 60)) for (far in listOf(300.0, 800.0, 2000.0)) for (room in listOf(110.0, 350.0)) {
            val way = Way(fps, 0, 1.0, 1.0, 0.015, 0.3)
            fun hand(picture: Int) = ((picture.toDouble() / fps - 1) / 0.6).coerceIn(0.0, 1.0).let { far * it * it * it * (10 - 15 * it + 6 * it * it) }
            val seen = List(3 * fps) { i -> way.plan(doubleArrayOf(hand(i)), doubleArrayOf(room), (hand(i) - hand(i - 1)) * fps)[0].also(way::went) }
            assertTrue("$fps $far $room: ${seen.max()}", seen.max() < far + 2) // 97 past it before
            assertTrue("$fps $far $room: ${seen[2 * fps]}", seen[2 * fps] > far - 5) // and is there 0.4 s after the hand
        }
    }

    @Test fun `the viewfinder is steadied without knowing what comes`() {
        fun jolts(steadies: Boolean, path: (Double) -> DoubleArray) = jolts(Film(5.0, ahead = 0, looks = false, steadies = steadies, path = path).shoot())
        assertTrue("${jolts(true, ::shake).average()}", jolts(true, ::shake).average() < jolts(false, ::shake).average() / 2)
        assertTrue("${jolts(true, pan(0.6)).max()}", jolts(true, pan(0.6)).max() < 60) // it goes through the whole room, but never leaves it
    }

    @Test fun `every line is straightened`() {
        val hand = { t: Double -> doubleArrayOf(wave(0.004, 1.9, t) + wave(0.001, 9.3, t), wave(0.003, 2.6, t) + wave(0.001, 11.0, t), 0.0) }
        val line = listOf(-0.25, -0.1, 0.05, 0.25).map { 0.0 to it }
        fun lean(steadies: Boolean, lens: ((Double) -> DoubleArray)?, path: (Double) -> DoubleArray) =
            Film(4.0, steadies = steadies, lens = lens, path = path).shoot(line).drop(15).maxOf { abs(it.last().first - it.first().first) }
        assertTrue("${lean(false, null, hand)}", lean(false, null, hand) > 2)
        assertTrue("${lean(true, null, hand)}", lean(true, null, hand) < 0.6)
        val lens = { t: Double -> hand(t).let { doubleArrayOf(it[0] * 0.9, it[1] * 0.9) } }
        assertTrue("${lean(true, lens, hand)}", lean(true, lens, hand) < 0.6)
        // 40 degrees a second, only while the line passes the middle: farther out these small turns no longer add up.
        val fast = Film(1.0, ahead = 0) { t -> doubleArrayOf(0.0, 0.7 * (t - 0.5), 0.0) }.shoot(line).subList(12, 18).maxOf { abs(it.last().first - it.first().first) }
        assertTrue("$fast", fast < 2.5)
    }

    @Test fun `the pictures at the end of a clip get their warps too`() {
        val turns = Turns(straight, false)
        val steady = Steady(WIDTH, HEIGHT, out, FOCAL, 30, turns, 11)
        for (i in 0..11) steady.add(i * 33_333_333L, 12_000_000)
        val still = steady.warp()
        repeat(11) { assertArrayEquals(still, steady.warp(ends = true), 1e-3f) }
    }

    /** The [jolts] of a clip's first and last pictures, and the mean of those in between. */
    private fun ends(clip: List<List<Pair<Double, Double>>>) = allJolts(clip).let { Triple(it.take(12), it.drop(15).dropLast(15).average(), it.takeLast(12)) }

    @Test fun `a clip begins as steady as it goes on, whatever the camera did since the last one`() {
        for (fps in listOf(25, 60)) for (lens in listOf(null, follows(0.9))) {
            val film = Film(3.0, fps, picturesAhead(fps) - 1, lens = lens, path = ::shake)
            film.shoot(ends = true)
            for (from in listOf(5.1, 20.3)) {
                val (first, rest) = ends(film.shoot(from = from, ends = true))
                assertTrue("$fps $from: $first, then $rest", first.average() < 1.6 * rest && first.max() < 3 * rest)
            }
        }
    }

    @Test fun `a clip can begin in the middle of a pan`() {
        for (fps in listOf(25, 60)) {
            val most = allJolts(Film(3.0, fps, picturesAhead(fps) - 1, path = pan(0.6)).shoot(from = 2.3, ends = true)).max() * fps * fps
            val needed = 0.6 * 5.77 * FOCAL * out.height / (HEIGHT / Stabilization.MEDIUM.room) // as below
            assertTrue("$fps: $most of $needed", most < needed)
        }
    }

    @Test fun `a clip ends as steady as it was, though the phone is tapped and lowered`() {
        val end = { t: Double -> shake(t).also { it[0] += wave(0.006, 6.0, t) * exp(-((t - 2.9) / 0.06).pow(2)) - 1.5 * (t - 2.9).coerceAtLeast(0.0).pow(2) } }
        for (fps in listOf(25, 60)) for (lens in listOf(null, { t: Double -> end(t).let { doubleArrayOf(it[0] * 0.9, it[1] * 0.9) } })) {
            val (_, rest, last) = ends(Film(3.0, fps, picturesAhead(fps) - 1, lens = lens, path = end).shoot(ends = true))
            assertTrue("$fps: $last after $rest", last.average() < 1.6 * rest + 0.1)
        }
    }

    @Test fun `a way stays in its room and is the steadiest there`() {
        val way = Way(30, 11, 0.4, 1.0, 0.35, 1.0)
        val path = List(200) { 1e5 + if (it < 100) 0.0 else (it - 100) * 20.0 } // stands still far out, then pans at once
        val went = (0 until 180).map { i ->
            val plan = way.plan(path.subList(i, i + 12).toDoubleArray(), DoubleArray(12) { 100.0 }, (path[i + 11] - path[i + 8]) / 3 * 30)
            for (k in 0..11) assertTrue(abs(plan[k] - path[i + k]) < 100)
            plan[0].also(way::went)
        }
        val changes = went.zipWithNext { a, b -> b - a }.zipWithNext { a, b -> abs(b - a) }
        assertTrue("${changes.max()}", changes.max() < 3) // where the camera needed 20
        assertTrue(changes.take(80).max() < 0.1)
    }

    @Test fun `the gyroscope is asked for any time it knows`() {
        val turns = Turns(pictureAxes(90, front = false), false)
        for (i in 0..10) turns.add(i * 5_000_000L, 0f, -2f, 0f) // down is where the picture's right is
        fun between(from: Long, to: Long) = (turns.at(to) zip turns.at(from)).map { (a, b) -> a - b }.toDoubleArray()
        assertArrayEquals(doubleArrayOf(0.034, 0.0, 0.0, 0.0, 0.0), between(3_000_000, 20_000_000), 1e-6)
        assertArrayEquals(doubleArrayOf(0.02, 0.0, 0.0, 0.0, 0.0), between(45_000_000, 55_000_000), 1e-6) // a sample on its way
        assertArrayEquals(turns.at(2_000_000_000), turns.at(3_000_000_000), 0.0)
        for (i in 11..2000) turns.add(i * 5_000_000L, 0f, -2f, 0f) // more than it keeps
        assertArrayEquals(doubleArrayOf(0.02, 0.0, 0.0, 0.0, 0.0), between(9_900_000_000, 9_910_000_000), 1e-6)
    }

    @Test fun `the lens follows a shake, but not a pan`() {
        val turns = Turns(straight, true)
        val far = DoubleArray(400) { i ->
            turns.add(i * 5_000_000L, 0f, (0.1 * sin(2 * PI * 4 * i * 0.005)).toFloat(), 0f)
            turns.at(i * 5_000_000L).let { it[4] - it[1] }
        }
        val swing = 0.1 / (2 * PI * 4)
        assertTrue(sqrt(far.drop(200).map { it - far.drop(200).average() }.map { it * it }.average()) < 0.2 * swing)
        for (i in 400..1000) turns.add(i * 5_000_000L, 0f, 1f, 0f)
        assertTrue(turns.at(5_000_000_000)[4] in 0.001..0.023)
    }

    @Test fun `the gyroscope tells where the picture was before, also with a long lens`() {
        for (lens in listOf(false, true)) {
            val turns = Turns(straight, lens)
            // 20 degrees a second to the right and 10 up, which moves the picture of a 69 mm lens by 120 pixels.
            for (i in 0..200) turns.add(i * 5_000_000L, 0.17f, 0.35f, 0f)
            val (right, down) = turns.moved(900_000_000, 940_000_000, 8670.0)
            val lag = turns.at(940_000_000).let { now -> turns.at(900_000_000).let { (now[4] - it[4]) * 8670 to (now[3] - it[3]) * 8670 } }
            assertEquals(0.35 * 0.04 * 8670 - lag.first, right.toDouble(), 0.5)
            assertEquals(-0.17 * 0.04 * 8670 + lag.second, down.toDouble(), 0.5)
        }
        // The same as the blocks of a filmed picture say.
        val film = Film(1.0) { t -> doubleArrayOf(0.1 * t, -0.3 * t, 0.0) }
        val (right, down) = film.told(0.5, 0.5 + 1 / 30.0)
        val middle = film.moves(0.5 + 1 / 30.0, 0.5).let { m -> (HEIGHT / 32 * blocks(WIDTH) + WIDTH / 32).let { near -> (near - 12..near + 12).map { it * 4 }.first { m[it + 3] > 0 }.let { m[it] to m[it + 1] } } }
        assertEquals(right, middle.first, 2.5f)
        assertEquals(down, middle.second, 2.5f)
    }

    @Test fun `the picture's axes in a phone held upright`() {
        assertArrayEquals(doubleArrayOf(0.0, -1.0, 0.0), pictureAxes(90, front = false)[0], 1e-9)
        assertArrayEquals(doubleArrayOf(-1.0, 0.0, 0.0), pictureAxes(90, front = false)[1], 1e-9)
        assertArrayEquals(doubleArrayOf(0.0, 1.0, 0.0), pictureAxes(270, front = true)[0], 1e-9)
        assertArrayEquals(doubleArrayOf(-1.0, 0.0, 0.0), pictureAxes(270, front = true)[1], 1e-9)
        assertEquals(256, blocks(4080))
    }
}
