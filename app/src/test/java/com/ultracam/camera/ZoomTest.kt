package com.ultracam.camera

import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.Lens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

class ZoomTest {
    private fun lens(id: String, mm: Int, own: Double) = ZoomLens(Lens(id, mm, false), own)
    private val lenses = listOf(lens("3", 14, -1.156), lens("2", 23, -0.41), lens("4", 69, 1.096), lens("5", 230, 2.824))
    private val scale = ZoomScale(lenses.reversed())

    @Test fun `every lens shows all it has at its own number, and between them the zoom only rises`() {
        for (it in lenses) assertEquals(it.own, scale.at(it.lens.equivalentMm.toFloat()), 1e-6)
        assertEquals(14f..460f, scale.range)
        assertEquals(lenses.last().own + 1, scale.at(460f), 1e-6)
        val steps = generateSequence(14f) { it * 1.01f }.takeWhile { it <= 460f }.map(scale::at).toList()
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a && b - a < 0.02 })
    }

    @Test fun `the longest lens that shows all of it is used, and the one in use a little longer`() {
        fun used(mm: Float, now: Int) = scale.lensFor(scale.at(mm), lenses[now].lens).equivalentMm
        assertEquals(listOf(14, 23, 23, 69, 230, 230), listOf(14f, 23f, 68.9f, 69f, 230f, 460f).map { used(it, 0) })
        assertEquals(listOf(69, 23), listOf(68f, 66f).map { used(it, 2) })
        assertEquals(listOf(69, 14), listOf(true, false).map { scale.beside(lenses[1].lens, it)!!.equivalentMm })
        assertEquals(23, scale.beside(lenses[0].lens, longer = false)!!.equivalentMm)
    }

    /** Goes on until [until], and checks that nothing jumps from one picture to the next. */
    private fun ZoomPath.run(own: Double, other: Double?, from: Long, until: (ZoomStep) -> Boolean): List<ZoomStep> {
        val steps = mutableListOf<ZoomStep>()
        var time = from
        while (steps.size < 200 && (steps.isEmpty() || !until(steps.last()))) steps += step(time, own, other).also { time += 33_333_333 }
        assertTrue("never", steps.size < 200)
        for ((a, b) in steps.zipWithNext()) {
            assertTrue(abs(b.zoom - a.zoom) < 0.45)
            assertTrue(abs(b.near - a.near) < 0.25 && abs(b.away - a.away) < 0.15 && abs(b.share - a.share) < 0.21)
        }
        return steps
    }

    @Test fun `a longer lens fades in only after the picture has moved to where it looks`() {
        val path = ZoomPath(-0.41, 30)
        path.goal = 1.2
        path.leaves = true
        // It isn't there yet, and the finger doesn't wait for it.
        assertEquals(1.2, path.run(-0.41, null, 1) { it.zoom > 1.19 }.last().zoom, 0.02)
        val steps = path.run(-0.41, 1.25, 10_000_000_000) { it.share == 1f }
        assertTrue(steps.all { it.share == 0f || it.near == 1f && it.zoom > 1.24 })
        assertTrue(steps.size in 10..16)
        path.taken()
        val after = path.step(11_000_000_000, 1.25, null)
        assertEquals(listOf(0f, 0f, 0f), listOf(after.near, after.away, after.share))
        assertEquals("it shows all it has", 1.25, after.zoom, 1e-9)
    }

    @Test fun `a wider lens appears where the longer one looks and moves back slowly`() {
        val path = ZoomPath(1.1, 30)
        path.goal = 0.5
        path.leaves = true
        assertTrue("nothing is around its picture", path.run(1.1, null, 1) { it.timeNs > 500_000_000 }.all { it.zoom == 1.1 })
        val steps = path.run(1.1, -0.41, 10_000_000_000) { it.share == 1f }
        assertTrue(steps.size <= 6 && steps.all { it.zoom == 1.1 && !it.longer })
        path.taken()
        val back = path.run(-0.41, null, steps.last().timeNs + 33_333_333) { it.away == 0f }
        assertTrue(back.first().away > 0.95f && back.size in 15..22)
        assertEquals(0.5, back.last().zoom, 0.02)
    }

    @Test fun `the frame goes to where the next lens looks only while the zoom moves`() {
        val lean = Lean()
        val there = Likeness(0.01f, 0f, 0.12f, -0.02f)
        var found: Likeness? = null
        // Up from one lens to the next, with a rest on the way and what lies there found only after a while.
        fun go(from: Double, to: Double, steps: Int = 30, next: Double? = 1.0) = (0 until steps).map { i ->
            val at = { n: Int -> from + (to - from) * n / steps }
            lean.step(at(i), at(i + 1), 0.0, next, found, 1 / 30.0)
            lean.now.closer(at(i + 1) - lean.longer)
        }
        assertTrue(go(0.0, 0.3).all { it == Likeness.SAME })
        found = there
        assertTrue("it moves by itself", go(0.3, 0.3).all { it == Likeness.SAME })
        val up = go(0.3, 1.0) + go(1.0, 1.0)
        assertTrue("$up", up.zipWithNext().all { (a, b) -> b.x >= a.x && b.x - a.x < 0.01f })
        assertEquals(there.x, up.last().x, 1e-4f)
        // Zoomed further it lies further apart on the screen.
        assertEquals(there.x * 2, there.closer(1.0).x, 1e-6f)
        // Down again: the wider lens begins there, and when it shows all it has nothing is left.
        lean.taken(there, own = 1.0)
        val rests = go(1.0, 0.5, next = null) + go(0.5, 0.5, next = null)
        assertEquals(1, rests.takeLast(30).distinct().size)
        assertEquals(there.x / 2 / 2.0.pow(0.5).toFloat(), rests.last().x, 1e-3f)
        assertEquals(Likeness.SAME, go(0.5, 0.0, next = null).last())
    }

    @Test fun `where a lens looks is remembered`() {
        val memory = mutableMapOf<String, String>()
        val known = Known(memory::get, memory::set)
        val (wide, long) = lenses[1].lens to lenses[2].lens
        assertNull(known[wide, long])
        known[wide, long] = Likeness(0.01f, -2e-5f, 0.12f, -0.02f)
        assertEquals(Likeness(0.01f, -2e-5f, 0.12f, -0.02f), known[wide, long])
        assertNull(known[long, wide])
        for (key in memory.keys.toList()) memory[key] = "0.1 NaN 3"
        assertNull(known[wide, long])
    }

    @Test fun `who turns back before the next lens can be seen stays, and later it goes on`() {
        val path = ZoomPath(1.0, 30)
        path.goal = 1.3
        path.leaves = true
        path.run(-0.41, 1.1, 1) { it.near > 0.5f }
        path.leaves = false
        assertTrue(path.run(-0.41, 1.1, 3_000_000_000) { it.near == 0f }.all { it.share == 0f })
        path.leaves = true
        path.run(-0.41, 1.1, 6_000_000_000) { it.share > 0f }
        path.leaves = false
        path.run(-0.41, 1.1, 9_000_000_000) { it.share == 1f }
    }

    @Test fun `a zoomed picture stays in the middle and only what lies like another one is moved`() {
        val hd = FrameSize(1920, 1080)
        assertNull(zoomed(null, hd, hd, 1.0, Likeness.SAME))
        assertNull("nothing is left of it", zoomed(null, hd, hd, 1.0, Likeness(-0.01f, 0.02f, -0.03f, 0f) * 0f))
        fun FloatArray.at(x: Double, y: Double) = this[0] * x + this[1] * y + this[2] to this[3] * x + this[4] * y + this[5]
        val twice = zoomed(null, hd, FrameSize(3840, 2160), 2.0, Likeness.SAME)!!
        twice.at(960.0, 540.0).let { (x, y) -> assertEquals(1920.0, x, 1e-3); assertEquals(1080.0, y, 1e-3) }
        twice.at(0.0, 0.0).let { (x, y) -> assertEquals(960.0, x, 1e-3); assertEquals(540.0, y, 1e-3) }
        val moved = zoomed(null, hd, hd, 2.0, Likeness(0f, 0f, 0.1f, 0f))!!
        assertEquals(960 + 96.0, moved.at(960.0, 540.0).first, 1e-2)
        // Every band of a steadied picture is zoomed.
        val bands = FloatArray(18) { i -> if (i % 9 == 2) (i / 9 * 10f) else if (i % 9 % 4 == 0) 1f else 0f }
        val both = zoomed(bands, hd, hd, 2.0, Likeness.SAME)!!
        assertEquals(480.0, both.copyOfRange(0, 9).at(0.0, 540.0).first, 1e-3)
        assertEquals(490.0, both.copyOfRange(9, 18).at(0.0, 540.0).first, 1e-3)
    }

    // A scene of many sizes of detail, at a place in widths of the picture.
    private val waves = Random(3).run { List(60) { i -> doubleArrayOf(nextGaussian() * (4 + i), nextGaussian() * (4 + i), nextDouble() * 7, 1.0 / (4 + i * 0.4)) } }
    private fun scene(x: Double, y: Double) = 0.18 * 2.0.pow(waves.sumOf { (a, b, c, d) -> d * sin(a * x + b * y + c) } + if (floor(x * 6 + y).toInt() % 2 == 0) 0.7 else 0.0)

    /** How a lens sees it, whose picture lies [like] that in the scene's, with its own [colour] and noise. [near] is something that lies elsewhere. */
    private fun seen(like: Likeness, colour: List<Double>, noise: Double, seed: Long, near: Double = 0.0, light: (Double, Double) -> Double = ::scene): Small {
        val random = Random(seed)
        val width = 240; val height = 136
        return Small(ByteArray(width * height * 4) { i ->
            val x = (i / 4 % width + 0.5 - width / 2) / width; val y = (i / 4 / width + 0.5 - height / 2) / width
            val aside = if (hypot(x + 0.2, y) < 0.13) near else 0.0
            val here = light((1 + like.grows) * x - like.turns * y + like.x + aside, like.turns * x + (1 + like.grows) * y + like.y)
            if (i % 4 == 3) -1 else ((Curve.OLOG2.record(here * colour[i % 4]) + random.nextGaussian() * noise) * 255).toInt().coerceIn(0, 255).toByte()
        }, width)
    }

    private val light = lightScale(Curve.OLOG2)
    private val plain = listOf(1.0, 1.0, 1.0)

    /** The furthest that a corner or the middle is off, in pixels of a 4K clip. */
    private fun Likeness.off(o: Likeness) = listOf(0.0 to 0.0, 0.5 to 0.28, -0.5 to 0.28, 0.5 to -0.28).maxOf { (x, y) ->
        hypot((grows - o.grows) * x - (turns - o.turns) * y + this.x - o.x, (turns - o.turns) * x + (grows - o.grows) * y + this.y - o.y) * 3840
    }

    @Test fun `one lens' picture is found in another's, with its brightness and colour`() {
        for ((i, like) in listOf(Likeness.SAME, Likeness(0.02f, 0.01f, 0.05f, -0.03f), Likeness(-0.03f, -0.02f, -0.12f, 0.08f), Likeness(0f, 0f, 0.004f, 0.002f)).withIndex()) {
            val wide = seen(Likeness.SAME, listOf(1.0, 1.0, 0.9), 0.006, 1L + i)
            val long = seen(like, listOf(0.6, 0.5, 0.5), 0.006, 9L + i)
            val found = compare(wide, long, light)!!
            assertTrue("$like: ${found.like}", found.like.off(like) < 8)
            listOf(1 / 0.6, 1 / 0.5, 0.9 / 0.5).forEachIndexed { c, more -> assertEquals(more, 2.0.pow(found.stops[c].toDouble()), 0.08) }
            // From there on it only has to look around.
            assertTrue(compare(wide, long, light, near = like + Likeness(0f, 0f, 0.008f, -0.006f))!!.like.off(like) < 8)
        }
    }

    @Test fun `what lies nearer than the rest doesn't pull the picture along`() {
        val like = Likeness(0.01f, 0f, 0.04f, 0.01f)
        val found = compare(seen(Likeness.SAME, plain, 0.004, 1), seen(like, plain, 0.004, 2, near = 0.05), light)!!
        assertTrue("${found.like}", found.like.off(like) < 12)
    }

    @Test fun `a lens that has gone elsewhere is found again`() {
        val like = Likeness(0f, 0f, -0.1f, 0.05f)
        assertTrue(compare(seen(Likeness.SAME, plain, 0.004, 1), seen(like, plain, 0.004, 2), light, near = Likeness(0f, 0f, 0.1f, 0f))!!.like.off(like) < 8)
    }

    @Test fun `in the dark, on a wall and in another scene nothing is found`() {
        fun flat(level: Double) = compare(seen(Likeness.SAME, plain, 0.006, 1) { _, _ -> level }, seen(Likeness.SAME, plain, 0.006, 2) { _, _ -> level }, light)
        assertNull(flat(0.0005))
        assertNull(flat(0.4))
        assertNull(compare(seen(Likeness.SAME, plain, 0.004, 1), seen(Likeness.SAME, plain, 0.004, 2) { x, y -> scene(y * 1.7 + 40, x + 90) }, light))
        assertNotNull(compare(seen(Likeness.SAME, plain, 0.004, 1), seen(Likeness.SAME, plain, 0.004, 2), light))
    }

    @Test fun `comparing doesn't take long`() {
        val (wide, long) = seen(Likeness.SAME, plain, 0.004, 1) to seen(Likeness(0f, 0f, 0.05f, 0f), plain, 0.004, 2)
        repeat(20) { compare(wide, long, light) }
        val start = System.nanoTime()
        repeat(20) { compare(wide, long, light) }
        val first = (System.nanoTime() - start) / 20e6
        repeat(20) { compare(wide, long, light, Likeness(0f, 0f, 0.05f, 0f)) }
        println("compare: $first ms, then ${(System.nanoTime() - start) / 20e6 - first} ms")
        assertTrue(first < 60)
    }
}
