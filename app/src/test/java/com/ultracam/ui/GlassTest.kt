package com.ultracam.ui

import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ultracam.ui.glass.Meter
import com.ultracam.ui.glass.Pane
import com.ultracam.ui.glass.between
import com.ultracam.ui.glass.left
import com.ultracam.ui.glass.nearest
import com.ultracam.ui.glass.pictureTop
import com.ultracam.ui.glass.pour
import com.ultracam.ui.glass.reach
import com.ultracam.ui.glass.seen
import com.ultracam.ui.glass.stretch
import com.ultracam.ui.glass.swell
import com.ultracam.ui.glass.swing
import com.ultracam.ui.glass.within
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassTest {
    @Test
    fun `short pictures leave room for the shutter and tall ones never go under the front camera`() {
        assertEquals(112.dp, pictureTop(height = 852.dp, picture = 528.dp, above = 50.dp))
        assertEquals(52.dp, pictureTop(height = 852.dp, picture = 700.dp, above = 50.dp))
        assertEquals(50.dp, pictureTop(height = 852.dp, picture = 740.dp, above = 50.dp))
    }

    @Test
    fun `corners start early and keep the place of the circle in their middle, also at the ends of a pill`() {
        val pill = bend(corner = 100f, Size(300f, 48f))
        assertEquals(26.88f, pill.wide, 0.01f)
        assertEquals(24f, pill.high, 0f)
        assertEquals(2.13f, pill.power, 0.01f)
        val standing = bend(corner = 100f, Size(48f, 300f))
        assertEquals(listOf(pill.high, pill.wide, pill.power), listOf(standing.wide, standing.high, standing.power))
        with(bend(corner = 100f, Size(48f, 48f))) {
            assertEquals(listOf(24f, 24f), listOf(wide, high))
            assertEquals(2f, power, 0.001f)
        }
        for (half in listOf(20f, 24f, 200f)) with(bend(corner = 20f, Size(2 * half, 400f))) {
            assertTrue(wide in 20f..30.61f && wide <= half && high in wide..30.61f)
            val place = 20 * (1 - sqrt(0.5f))
            assertEquals(1f, (1 - place / wide).pow(power) + (1 - place / high).pow(power), 0.01f)
        }
    }

    @Test
    fun `a menu begins as its key and ends in its place, and the key is gone by then`() {
        val key = Rect(300f, 40f, 340f, 80f)
        val goal = Rect(20f, 40f, 340f, 400f)
        assertEquals(goal, pour(key, goal, 1f))
        assertEquals(key, pour(key, goal, 0f, part = 1f))
        // While they take each other's place they look the same.
        for (opening in listOf(0f, 1f)) {
            assertEquals(key, left(key, pour(key, goal, 0.01f), 0.01f, opening))
            assertEquals(null, left(key, pour(key, goal, 0.8f), 0.8f, opening))
        }
        val hanging = left(key, pour(key, goal, 0.3f), 0.3f, 0f)!!
        assertTrue(hanging.width < key.width && hanging.center.y > key.center.y && hanging.center.x < key.center.x)
    }

    @Test
    fun `a pulled menu keeps the side it hangs by and gets longer away from its key`() {
        val menu = Rect(100f, 50f, 300f, 450f)
        assertEquals(menu, stretch(menu, Offset.Zero, 1f, fromBottom = false))
        with(stretch(menu, Offset(0f, 0.5f), 1f, fromBottom = false)) {
            assertEquals(menu.right, right, 0.01f)
            assertTrue(height > menu.height && width < menu.width && bottom > menu.bottom)
        }
        assertTrue(stretch(menu, Offset(0f, -0.5f), 1f, fromBottom = true).top < menu.top)
    }

    @Test
    fun `a drop goes to what is next to the finger, stays in its line and gives a little at the ends`() {
        val places = mapOf(0 to Rect(0f, 0f, 40f, 30f), 1 to Rect(40f, 0f, 100f, 30f), 2 to Rect(60f, 40f, 100f, 70f))
        assertEquals(listOf(0, 1, 1, 2), listOf(Offset(-50f, 90f / 8), Offset(41f, 5f), Offset(80f, 34f), Offset(80f, 39f)).map { nearest(places, it) { true } })
        assertEquals(0, nearest(places, Offset(90f, 15f)) { it == 0 })
        assertEquals(null, nearest(places, Offset.Zero) { false })
        assertEquals(Offset(50f, 15f), reach(places, 1, Offset(50f, 15f), give = 8f))
        val far = reach(places, 1, Offset(9000f, 15f), give = 8f)
        assertTrue(far.x in 77f..78f && far.y == 15f)
        assertEquals(Rect(-10f, 0f, 50f, 30f), between(Rect(-30f, 0f, 50f, 30f), wide = 200, out = 10f))
        assertEquals(Rect(150f, 0f, 210f, 30f), between(Rect(150f, 0f, 240f, 30f), wide = 200, out = 10f))
    }

    @Test
    fun `a long drop keeps its writing and its ends in sight`() {
        assertEquals(0.18f, swell(20f, grow = 6f))
        assertEquals(3f, swell(300f, grow = 6f) * 300 / 2, 0.001f)
        assertEquals(Rect(10f, 0f, 90f, 20f), within(Rect(-30f, 0f, 120f, 20f), 10f..90f, lifted = 1f))
        assertEquals(Rect(-30f, 0f, 120f, 20f), within(Rect(-30f, 0f, 120f, 20f), 10f..90f, lifted = 0f))
        assertEquals(Rect(-20f, 0f, 0f, 20f), within(Rect(-50f, 0f, 0f, 20f), 10f..90f, lifted = 1f))
        assertEquals(Rect(200f, 0f, 220f, 20f), within(Rect(200f, 0f, 260f, 20f), 10f..90f, lifted = 1f))
    }

    @Test
    fun `glass goes on flowing into another size while what is on it moves`() {
        val clock = BroadcastFrameClock()
        runBlocking(clock) {
            val pane = Pane(20.dp)
            val to = Rect(0f, 0f, 200f, 50f)
            pane.follow(Rect(0f, 0f, 100f, 50f), IntSize(300, 600), this)
            repeat(60) {
                pane.follow(to.translate(it.toFloat(), 0f), IntSize(300, 600), this)
                yield()
                clock.sendFrame(it * 8_333_333L)
                yield()
            }
            assertEquals(to.translate(59f, 0f), pane.goal)
            assertEquals(200f, pane.place!!.width, 1f)
            assertEquals(59f, pane.place!!.left, 1f)
            pane.follow(to, IntSize(600, 300), this)
            assertEquals(to, pane.place)
            coroutineContext.cancelChildren()
        }
    }

    @Test
    fun `a level bar glides up quickly, falls slowly and holds its loudest moment for a while`() {
        val meter = Meter()
        meter.hear(0.8f, 0.016f)
        assertTrue(meter.level in 0.2f..0.6f)
        assertEquals(0.8f, meter.held, 0f)
        repeat(12) { meter.hear(0.8f, 0.016f) }
        assertEquals(0.8f, meter.level, 0.005f)
        repeat(10) { meter.hear(0f, 0.1f) }
        assertEquals(0.3f, meter.level, 0.005f)
        assertEquals(0.8f, meter.held, 0f)
        repeat(50) { meter.hear(0f, 0.1f) }
        assertEquals(0f, meter.level, 0f)
        assertEquals(0f, meter.held, 0f)
    }

    /** Where [spring] is after [seconds] on the way from 0 to [goal]. */
    private fun at(seconds: Float, spring: SpringSpec<Float>, goal: Float = 1f, speed: Float = 0f) =
        FloatSpringSpec(spring.dampingRatio, spring.stiffness, 1e-5f).getValueFromNanos((seconds * 1e9f).toLong(), 0f, goal, speed)

    @Test
    fun `a swing takes the time it is given and goes past its goal only with a bounce`() {
        val times = List(100) { it / 100f }
        assertTrue(times.all { at(it, swing(0.4f)) <= 1f } && at(0.4f, swing(0.4f)) > 0.98f)
        assertEquals(1.005f, times.maxOf { at(it, swing(0.4f, 0.18f)) }, 0.02f)
        assertTrue(times.maxOf { at(it, swing(0.4f, 0.3f)) } > 1.03f)
    }

    @Test
    fun `a pushed dial slows down without ever turning back`() {
        val speed = 40f
        val run = List(60) { at(it / 40f, swing(RUN_SECONDS), ranOn(speed), speed) }
        assertTrue(run.zipWithNext().all { (a, b) -> b >= a - 1e-3f })
        assertEquals(ranOn(speed), run.last(), 0.02f)
    }

    @Test
    fun `what is on glass is gone a little before the glass and there when the glass is`() {
        assertEquals(listOf(0f, 0f, 1f), listOf(0f, 0.15f, 1f).map(::seen))
    }
}
