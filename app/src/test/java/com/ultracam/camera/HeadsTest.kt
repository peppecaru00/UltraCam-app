package com.ultracam.camera

import com.ultracam.FrameSize
import com.ultracam.Spot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HEAD = 7
private const val FACE = 16
private const val EYE = 17

class HeadsTest {
    private val all = Area(0f, 0f, 1f, 1f)

    /** What the network gives out for boxes of middle and size, each with how certain it is of which kind of thing. */
    private fun out(vararg boxes: Triple<List<Float>, Int, Float>) = FloatArray(boxes.size * 38).also { all ->
        boxes.forEachIndexed { i, (box, kind, certain) ->
            box.forEachIndexed { k, number -> all[k * boxes.size + i] = number * 640 }
            all[(4 + kind) * boxes.size + i] = certain
        }
    }

    private fun found(vararg boxes: Pair<List<Float>, Float>, held: Int = 0, kind: Int = HEAD, part: Area = all) =
        heads(listOf(out(*boxes.map { (box, certain) -> Triple(box, kind, certain) }.toTypedArray()) to Look(all, part)), held).map { it.area }

    private fun assertCorners(left: Float, top: Float, right: Float, bottom: Float, area: Area) =
        listOf(left to area.left, top to area.top, right to area.right, bottom to area.bottom).forEach { (expected, actual) -> assertEquals("$area", expected, actual, 0.001f) }

    @Test fun `only certain heads count, and each once`() {
        val head = listOf(0.5f, 0.4f, 0.2f, 0.1f)
        assertCorners(0.4f, 0.35f, 0.6f, 0.45f, found(head to 0.9f).single())
        assertTrue(found(head to 0.49f).isEmpty())
        assertTrue(found(head to 0.9f, kind = FACE).isEmpty())
        // The second is the first once more, the third somebody close behind.
        assertCorners(0.4f, 0.35f, 0.6f, 0.45f, found(listOf(0.51f, 0.4f, 0.2f, 0.1f) to 0.6f, head to 0.9f, listOf(0.58f, 0.36f, 0.1f, 0.06f) to 0.7f).also { assertEquals(2, it.size) }.first())
    }

    @Test fun `however the phone is held, the network sees people upright and its heads get back to their place`() {
        val side = 8
        for (held in listOf(0, 90, 180, 270)) {
            val into = FloatArray(side * side * 3)
            upright(IntArray(side * side) { it shl 16 or 0x3300 }, side, held, into)
            for (y in 0 until side) for (x in 0 until side) {
                val spot = fromUpright((x + 0.5f) / side, (y + 0.5f) / side, held)
                val at = (y * side + x) * 3
                assertEquals("$held $x $y", ((spot.y * side).toInt() * side + (spot.x * side).toInt()) / 255f, into[at], 0.0001f)
                assertEquals(0.2f, into[at + 1], 0.0001f)
                assertEquals(0f, into[at + 2], 0f)
            }
        }
        // Turned clockwise, the phone's left side is up, so somebody's head is there.
        assertCorners(0f, 0.4f, 0.2f, 0.7f, found(listOf(0.45f, 0.1f, 0.3f, 0.2f) to 0.9f, held = 90).single())
        assertCorners(0.8f, 0.3f, 1f, 0.6f, found(listOf(0.45f, 0.1f, 0.3f, 0.2f) to 0.9f, held = 270).single())
        assertCorners(0.4f, 0.8f, 0.7f, 1f, found(listOf(0.45f, 0.1f, 0.3f, 0.2f) to 0.9f, held = 180).single())
    }

    @Test fun `the smaller picture has its own shape, and its heads get back to their place`() {
        val part = smallerPart(9f / 16)
        assertEquals(0.6f, part.height, 0.0001f)
        assertEquals(0.3375f, part.width, 0.0001f)
        assertEquals(0f, Point(0.5f, 0.5f).distance(part.middle), 0.0001f)
        assertEquals(part.width, smallerPart(16f / 9).height, 0.0001f)
        // The left third of the picture is red, and still is when it is smaller.
        val side = 90
        val small = FloatArray(side * side * 3)
        shrink(FloatArray(side * side * 3) { if (it % 3 == 0 && it / 3 % side < 30) 1f else 0f }, side, part, small)
        fun red(x: Float, y: Float) = small[((part.top + y * part.height) * side).toInt() * side * 3 + ((part.left + x * part.width) * side).toInt() * 3]
        assertEquals(listOf(1f, 1f, 0f, 0f), listOf(red(0.1f, 0.1f), red(0.25f, 0.9f), red(0.42f, 0.5f), red(0.95f, 0.5f)))
        assertEquals(0.45f, small[0], 0f)
        // The left half of the upper half of the picture.
        val head = listOf(part.left + part.width / 4, part.top + part.height / 4, part.width / 2, part.height / 2)
        assertCorners(0f, 0f, 0.5f, 0.5f, found(head to 0.9f, part = part).single())
    }

    @Test fun `everyone gets their own face and eyes, and from behind none`() {
        val (one, two, three) = heads(listOf(out(
            Triple(listOf(0.3f, 0.3f, 0.2f, 0.3f), HEAD, 0.9f), Triple(listOf(0.7f, 0.3f, 0.2f, 0.3f), HEAD, 0.8f), Triple(listOf(0.42f, 0.32f, 0.1f, 0.1f), HEAD, 0.7f),
            Triple(listOf(0.31f, 0.32f, 0.1f, 0.2f), FACE, 0.9f), Triple(listOf(0.42f, 0.32f, 0.06f, 0.08f), FACE, 0.6f), Triple(listOf(0.7f, 0.3f, 0.1f, 0.2f), FACE, 0.3f),
            Triple(listOf(0.29f, 0.3f, 0.02f, 0.01f), EYE, 0.9f), Triple(listOf(0.33f, 0.3f, 0.02f, 0.01f), EYE, 0.4f), Triple(listOf(0.292f, 0.301f, 0.02f, 0.01f), EYE, 0.8f),
            Triple(listOf(0.7f, 0.3f, 0.02f, 0.01f), EYE, 0.9f), Triple(listOf(0.42f, 0.31f, 0.02f, 0.01f), EYE, 0.1f),
        ) to Look(all, all)), 0)
        assertCorners(0.26f, 0.22f, 0.36f, 0.42f, one.face!!)
        assertEquals(listOf(0.29f, 0.33f), one.eyes.map { it.x })
        assertEquals(null to emptyList<Point>(), two.face to two.eyes)
        assertCorners(0.39f, 0.28f, 0.45f, 0.36f, three.face!!)
        assertTrue(three.eyes.isEmpty())
    }

    @Test fun `from close up someone is found in their place, however the phone is held`() {
        val shape = 9f / 16
        val head = Area(0.6f, 0.2f, 0.8f, 0.3f)
        val part = closeUp(head, shape)!!
        assertEquals(part.width * shape, part.height, 0.0001f) // as wide as high on the screen
        assertEquals(0f, head.middle.distance(part.middle), 0.0001f)
        assertEquals(1.7f * 0.2f, part.width, 0.0001f)
        for (held in listOf(0, 90, 180, 270)) {
            // The eye in the middle of the head, and the head a bit left of the middle as the network sees it.
            val (seen) = heads(listOf(out(Triple(listOf(0.4f, 0.5f, 0.5f, 0.5f), HEAD, 0.9f), Triple(listOf(0.4f, 0.5f, 0.3f, 0.4f), FACE, 0.9f), Triple(listOf(0.4f, 0.5f, 0.1f, 0.1f), EYE, 0.9f)) to Look(part, all)), held)
            val left = fromUpright(0.4f, 0.5f, held)
            assertEquals("$held", 0f, Point(part.left + left.x * part.width, part.top + left.y * part.height).distance(seen.eyes.single()), 0.0001f)
            assertEquals("$held", if (held % 180 == 0) 0.3f * part.width else 0.4f * part.width, seen.face!!.width, 0.0001f)
        }
        // In a corner it moves inwards, and around a head that nearly fills the picture there is nothing to see.
        assertCorners(0f, 1 - 0.34f * shape, 0.34f, 1f, closeUp(Area(-0.05f, 0.95f, 0.15f, 1f), shape)!!)
        assertEquals(null, closeUp(Area(0.2f, 0.3f, 0.8f, 0.6f), shape))
        // Zoomed out of the picture, only its place at the edge is left.
        assertEquals(null, closeUp(Area(1f, 0.3f, 1f, 0.4f), shape))
    }

    @Test fun `a head is as large on the sensor as in the viewfinder, which isn't square`() {
        for (turn in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) for (picture in listOf(FrameSize(1920, 1080), FrameSize(1440, 1080))) {
            val view = Viewfinder(4080, 3064, picture, turn, mirrored)
            val area = view.toSensor(Area(0.1f, 0.3f, 0.4f, 0.5f))
            assertTrue(area.width > 0 && area.height > 0)
            val (first, second) = view.toScreen(area)
            assertCorners(0.1f, 0.3f, 0.4f, 0.5f, Area(first.x, first.y, second.x, second.y))
        }
        // 0.3 of the width of an upright 16:9 picture on a sensor that lies on its side.
        val area = Viewfinder(4096, 3072, FrameSize(1920, 1080), 90, mirrored = false).toSensor(Area(0.1f, 0.3f, 0.4f, 0.5f))
        assertEquals(0.2f * 4096, area.width, 0.5f)
        assertEquals(0.3f * 2304, area.height, 0.5f)
    }
}
