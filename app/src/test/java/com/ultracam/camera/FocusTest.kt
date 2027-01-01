package com.ultracam.camera

import android.hardware.camera2.CameraMetadata
import com.ultracam.Curve
import com.ultracam.Follow
import com.ultracam.FrameSize
import com.ultracam.Sharpness
import com.ultracam.Spot
import com.ultracam.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

private const val SCANNING = CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN
private const val FOCUSED = CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED
private const val UNFOCUSED = CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED

class FocusTest {
    private val back = Viewfinder(4096, 3072, FrameSize(1920, 1080), 90, mirrored = false)
    private val front = Viewfinder(4096, 3072, FrameSize(1440, 1080), 270, mirrored = true)

    private fun face(x: Float, y: Float, size: Float = 400f, id: Int = -1, eyes: List<Point> = emptyList()) =
        FoundFace(Area(x - size / 2, y - size / 2, x + size / 2, y + size / 2), eyes, id)

    @Test fun `a touch finds its place on the sensor and the way back`() {
        // The sensor's left edge is at the top of an upright phone. 16:9 leaves out 384 rows on each side.
        assertEquals(Point(0f, 2688f), back.toSensor(Spot(0f, 0f)))
        assertEquals(Point(4096f, 384f), back.toSensor(Spot(1f, 1f)))
        assertEquals(Point(2048f, 1536f), back.toSensor(Spot(0.5f, 0.5f)))
        // The front sensor lies the other way round and its picture is a mirror image.
        assertEquals(Point(4096f, 3072f), front.toSensor(Spot(0f, 0f)))
        for (turn in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) {
            val view = Viewfinder(4080, 3064, FrameSize(1920, 1080), turn, mirrored)
            val spot = view.toScreen(view.toSensor(Spot(0.2f, 0.7f)))
            assertEquals(0.2f, spot.x, 0.001f)
            assertEquals(0.7f, spot.y, 0.001f)
        }
    }

    @Test fun `areas stay inside the visible picture`() {
        val corner = back.around(Point(0f, 0f), 0.12f)
        assertEquals(0f, corner.left, 0.01f)
        assertEquals(384f, corner.top, 0.01f)
        assertEquals(2304 * 0.12f, corner.width, 0.01f)
        val (topLeft, bottomRight) = back.toScreen(Area(1000f, 1000f, 1400f, 1300f))
        assertTrue(topLeft.x < bottomRight.x && topLeft.y < bottomRight.y)
    }

    @Test fun `focus stays in its place, whoever is there, until something is touched and again afterwards`() {
        val focus = Focus()
        focus.onFaces(listOf(face(1000f, 1000f)), 0)
        val middle = Point(2048f, 1536f)
        focus.area = middle
        focus.touch(null, lock = false, nowMs = 0)
        // Found just before.
        focus.onHeads(listOf(FoundHead(Area(900f, 900f, 1300f, 1300f))), 0)
        focus.onHeads(listOf(FoundHead(Area(900f, 900f, 1300f, 1300f))), 100)
        for (ms in 100L..2000L step 100) focus.onFaces(emptyList(), ms)
        assertEquals(back.around(middle, 0.07f), focus.focusArea(back))
        assertNull(focus.lightArea(back)) // the whole picture
        assertFalse(focus.onState(focus.number, FOCUSED, true, 5000)) // nothing to lock
        assertEquals(Target(Spot(0.5f, 0.5f), Sharpness.SHARP, locked = false, stays = true), focus.target(back, byHand = false))
        focus.onState(focus.number, SCANNING, true, 5033)
        assertEquals(Sharpness.SEARCHING, focus.target(back, byHand = false)!!.sharpness)

        val touched = Point(3000f, 1000f)
        focus.touch(touched, lock = false, nowMs = 6000)
        assertEquals(back.around(touched, 0.07f), focus.focusArea(back))
        assertFalse(focus.target(back, byHand = false)!!.stays)
        focus.touch(null, lock = false, nowMs = 7000)
        assertEquals(back.around(middle, 0.07f), focus.focusArea(back))
    }

    @Test fun `a touch is sharp only after the camera looked again`() {
        val focus = Focus()
        focus.touch(Point(1000f, 1000f), lock = false, nowMs = 0)
        fun sharpness() = focus.target(back, byHand = false)!!.sharpness
        focus.onState(focus.number - 1, FOCUSED, true, 500) // the answer to an older request
        assertEquals(Sharpness.SEARCHING, sharpness())
        focus.onState(focus.number, FOCUSED, true, 100) // still from before the touch
        assertEquals(Sharpness.SEARCHING, sharpness())
        focus.onState(focus.number, SCANNING, true, 150)
        focus.onState(focus.number, FOCUSED, true, 200)
        assertEquals(Sharpness.SHARP, sharpness())
        focus.onState(focus.number, UNFOCUSED, true, 900)
        assertEquals(Sharpness.BLURRED, sharpness())
        assertNull(focus.target(back, byHand = true)!!.sharpness)
        focus.touch(null, lock = false, nowMs = 1000)
        assertNull(focus.target(back, byHand = false))
        assertNull(focus.focusArea(back))
    }

    @Test fun `a long touch locks once, when sharp and exposed, or after two seconds`() {
        val focus = Focus()
        focus.touch(Point(1000f, 1000f), lock = true, nowMs = 0)
        assertFalse(focus.onState(focus.number, SCANNING, true, 300))
        assertFalse(focus.onState(focus.number, FOCUSED, false, 600))
        assertTrue(focus.onState(focus.number, FOCUSED, true, 700))
        assertTrue(focus.locked)
        assertFalse(focus.onState(focus.number, FOCUSED, true, 800))
        focus.touch(Point(500f, 1000f), lock = true, nowMs = 1000)
        assertFalse(focus.locked)
        assertFalse(focus.onState(focus.number, UNFOCUSED, true, 2900))
        assertTrue(focus.onState(focus.number, UNFOCUSED, true, 3000))
        focus.restart(4000)
        assertFalse(focus.locked)
        assertTrue(focus.onState(focus.number, null, true, 4500))
    }

    @Test fun `follows the nearest face and doesn't jump between two alike`() {
        val focus = Focus()
        focus.onFaces(listOf(face(1000f, 1500f), face(3000f, 1500f, 420f)), 0)
        assertEquals(3000f, focus.focusArea(back)!!.middle.x, 0.1f)
        focus.onFaces(listOf(face(1010f, 1500f, 450f), face(3040f, 1500f, 410f)), 1000)
        assertEquals(3040f, focus.focusArea(back)!!.middle.x, 0.1f)
        focus.onFaces(listOf(face(1010f, 1500f, 700f), face(3040f, 1500f, 410f)), 1100)
        assertEquals(1010f, focus.focusArea(back)!!.middle.x, 0.1f)
        focus.onFaces(emptyList(), 1800)
        assertEquals(1010f, focus.focusArea(back)!!.middle.x, 0.1f)
        focus.onFaces(emptyList(), 2200)
        assertNull(focus.focusArea(back))
        assertNull(focus.lightArea(back))
    }

    @Test fun `a touched face is kept until it is lost for three seconds`() {
        val focus = Focus()
        focus.onFaces(listOf(face(1000f, 1500f, id = 7), face(3000f, 1500f, 900f, id = 8)), 0)
        focus.touch(Point(1100f, 1600f), lock = false, nowMs = 10)
        assertEquals(Point(1000f, 1500f), focus.focusArea(back)!!.middle)
        focus.onFaces(listOf(face(1700f, 1500f, id = 7), face(3000f, 1500f, 900f, id = 8)), 100) // at once, it is far
        assertEquals(back.toScreen(Point(1700f, 1500f)), focus.target(back, false)!!.at)
        assertEquals(listOf(true, false), focus.faces(back).map { it.followed })
        focus.onFaces(listOf(face(3000f, 1500f, 900f, id = 8)), 200)
        assertTrue(focus.touched)
        focus.onFaces(listOf(face(3000f, 1500f, 900f, id = 8)), 3000)
        assertTrue(focus.touched)
        focus.onFaces(listOf(face(3000f, 1500f, 900f, id = 8)), 3200)
        assertFalse(focus.touched)
        focus.onFaces(listOf(face(3000f, 1500f, 900f, id = 8)), 3300)
        assertEquals(3000f, focus.focusArea(back)!!.middle.x, 0.1f)
    }

    /** A face as the sensor sees it, on its side, with the eyes [turned] so far from the middle, in face sizes. */
    private fun looking(turned: Float, x: Float = 1500f, size: Float = 1000f, id: Int = 1) =
        listOf(-0.2f, 0.2f).map { Point(x - size * 0.1f, 1500f + size * (turned + it)) }.let { face(x, 1500f, size, id, it) }

    private fun Focus.spot() = focusArea(back)!!.middle

    @Test fun `the nearer eye is sharp, and from the front it stays the same one`() {
        val focus = Focus()
        focus.onFaces(listOf(looking(0.15f)), 0)
        assertEquals(1450f, focus.spot().y, 0.1f)
        assertEquals(300f, focus.focusArea(back)!!.width, 0.1f)
        for (i in 1..30) focus.onFaces(listOf(looking(if (i % 2 == 0) 0.03f else -0.03f)), i * 33L).also { assertTrue(focus.spot().y < 1450f) }
        for (i in 31..60) focus.onFaces(listOf(looking(-0.15f)), i * 33L)
        assertEquals(1550f, focus.spot().y, 1f)
        // Far away an eye is smaller than the least that has contrast, and beside it is what stands behind.
        val far = Focus().apply { least = 2304 * 0.05f }
        far.onFaces(listOf(looking(0.15f, size = 120f)), 0)
        assertEquals(Point(1500f, 1500f), far.spot())
        assertEquals(2304 * 0.05f, far.focusArea(back)!!.width, 0.1f)
    }

    @Test fun `a head seen from behind is where it has got to since its picture was taken, and one that was found only once doesn't count`() {
        val focus = Focus()
        fun head(ms: Long) = 800f + ms.coerceAtLeast(0) // a step a second
        focus.onHeads(listOf(FoundHead(Area(500f, 1200f, 1100f, 1800f))), 0)
        focus.onFaces(emptyList(), 50)
        assertNull(focus.focusArea(back))
        var worst = 0f
        // Ten pictures a second, each known only 100 ms later, while the camera tells of faces every 33 ms.
        for (ms in 200L..2000 step 33) {
            (ms - 100).let { it - it % 100 }.let { taken -> if (ms - 100 - taken < 33) focus.onHeads(listOf(FoundHead(Area(head(taken) - 300, 1200f, head(taken) + 300, 1800f))), taken) }
            focus.onFaces(emptyList(), ms)
            if (ms > 700) worst = maxOf(worst, abs(focus.focusArea(back)!!.middle.x - head(ms)))
        }
        assertTrue("$worst", worst < 170) // of 600
        focus.onFaces(emptyList(), 2700)
        assertTrue(focus.faces(back).isEmpty()) // too long ago
    }

    @Test fun `without eyes the face is followed, without a face the head, and back`() {
        val focus = Focus()
        val head = FoundHead(Area(700f, 800f, 2100f, 2200f))
        for (ms in listOf(0L, 100L)) focus.onHeads(listOf(head), ms)
        focus.onFaces(listOf(looking(0.15f)), 0)
        val eye = focus.spot()
        focus.onFaces(listOf(face(1500f, 1500f, 1000f, 1)), 300) // blinks
        assertEquals(eye, focus.spot())
        focus.onFaces(listOf(face(1500f, 1500f, 1000f, 1)), 700)
        assertEquals(1500f, focus.spot().x, 15f)
        // Turns away for longer than anyone is waited for.
        for (ms in 800L..3000 step 100) {
            focus.onHeads(listOf(head), ms)
            focus.onFaces(emptyList(), ms + 10)
        }
        assertEquals(0f, head.area.middle.distance(focus.spot()), 1f)
        assertNull(focus.face)
        assertEquals(listOf(true), focus.faces(back).map { it.followed })
        fun again(ms: Long) {
            focus.onHeads(listOf(head), ms)
            focus.onFaces(listOf(looking(0.15f, id = 2)), ms)
            for (more in listOf(300L, 600L, 900L)) focus.onHeads(listOf(head), ms + more)
            focus.onFaces(listOf(looking(0.15f, id = 2)), ms + 1000)
        }
        again(3100)
        assertEquals(0f, eye.distance(focus.spot()), 1f)
        focus.follow = Follow.FACE
        again(4200)
        assertEquals(0f, Point(1500f, 1500f).distance(focus.spot()), 1f)
        focus.follow = Follow.HEAD
        again(5300)
        assertEquals(600f, focus.focusArea(back)!!.width, 300f)
        // Nobody looks for heads any more.
        focus.onFaces(emptyList(), 7000)
        focus.onFaces(emptyList(), 8100)
        assertNull(focus.focusArea(back))
    }

    @Test fun `among faces a head without one counts only for who has turned away, or when heads are followed`() {
        val focus = Focus()
        val wrong = Area(2500f, 1000f, 3500f, 2000f) // larger than the face
        fun look(ms: Long, faces: List<FoundFace>, vararg heads: Area) {
            focus.onHeads(heads.map { FoundHead(it) }, ms)
            focus.onFaces(faces, ms + 1)
        }
        val face = face(1000f, 1500f, 400f, id = 1)
        for (ms in 0L..500 step 100) look(ms, listOf(face), wrong)
        assertEquals(1000f, focus.spot().x, 1f)
        assertEquals(1, focus.faces(back).size)
        val turned = face.area.scaled(1.4f)
        for (ms in 600L..2500 step 100) look(ms, if (ms < 700) listOf(face) else emptyList(), wrong, turned)
        assertEquals(1000f, focus.spot().x, 1f)
        focus.follow = Follow.HEAD
        look(2600, listOf(face), wrong, turned)
        assertEquals(2, focus.faces(back).size)
    }

    /** What the network makes of an upright person on the sensor, which lies on its side: a face 1.5 times as high as wide, with both eyes. */
    private fun seen(x: Float, y: Float = 1500f, width: Float = 400f, turned: Float = 0.1f, close: Boolean = true, eyes: List<Float> = listOf(-0.2f, 0.2f)) = Point(x, y).let {
        FoundHead(Area(x - width, y - width * 0.7f, x + width, y + width * 0.7f), Area(x - width * 0.75f, y - width / 2, x + width * 0.75f, y + width / 2), eyes.map { eye -> Point(x - width * 0.1f, y + width * (turned + eye)) }, close)
    }

    @Test fun `the network's face has its own proportions, and focus is on the nearer eye without any from the camera`() {
        val focus = Focus()
        for (ms in 0L..990 step 33) {
            focus.onHeads(listOf(seen(1500f)), ms, focus.followedHead)
            focus.onFaces(listOf(face(1520f, 1490f, 500f, 1)), ms + 20)
        }
        assertEquals(0f, Point(1460f, 1460f).distance(focus.spot()), 0.5f)
        assertEquals(400 * 0.3f, focus.focusArea(back)!!.width, 0.1f)
        val face = focus.faces(back).single()
        assertEquals(400f / 2304, face.bottomRight.x - face.topLeft.x, 0.001f)
        assertEquals(600f / 4096, face.bottomRight.y - face.topLeft.y, 0.001f)
        assertEquals(back.toScreen(Point(1460f, 1460f)), face.eye)
        // The other eye alone doesn't take over from one that is hidden for a moment.
        for (ms in 1023L..1155 step 33) {
            focus.onHeads(listOf(seen(1500f, eyes = listOf(0.2f))), ms, focus.followedHead)
            focus.onFaces(emptyList(), ms + 20)
        }
        assertEquals(0f, Point(1460f, 1460f).distance(focus.spot()), 0.5f)
        focus.follow = Follow.FACE
        focus.onFaces(emptyList(), 1180)
        assertNull(focus.faces(back).single().eye)
    }

    @Test fun `a look at one person leaves the others where they are, and one at everybody doesn't shake who is seen from close up`() {
        val focus = Focus()
        fun widths() = focus.faces(back).map { ((it.bottomRight.x - it.topLeft.x) * 2304).roundToInt() }
        for (i in 0L..30) {
            val everybody = i % 5 == 0L || focus.followedHead == null
            val other = seen(3200f, width = 300f, close = false)
            focus.onHeads(if (everybody) listOf(seen(1500f, width = 380f, close = false), other) else listOf(seen(1500f)), i * 33, focus.followedHead.takeUnless { everybody })
            focus.onFaces(emptyList(), i * 33 + 20)
            if (i > 5) assertEquals("$i", listOf(300, 400), widths().sorted())
        }
        // Who isn't found from close up is gone, not the other one.
        focus.onHeads(emptyList(), 1000, focus.followedHead)
        focus.onFaces(emptyList(), 1010)
        assertEquals(listOf(300), widths())
    }

    @Test fun `between two looks at everybody a face goes along with the camera's place`() {
        val people = people(listOf(face(1100f, 1500f, 500f, 4)), listOf(seen(1000f, close = false)))
        assertEquals(Area(800f, 1300f, 1400f, 1700f), people.single().face)
        assertEquals(listOf(1060f, 1060f), people.single().eyes.map { it.x })
        assertEquals(4, people.single().id)
    }

    @Test fun `every face has its own head`() {
        val near = Area(0f, 0f, 1000f, 1000f)
        val behind = Area(900f, 0f, 1300f, 400f)
        val found = people(listOf(face(1050f, 200f, 200f, 1), face(500f, 500f, 700f, 2), face(3000f, 500f, 100f, 3)), listOf(near, behind, Area(2000f, 0f, 2100f, 100f)).map { FoundHead(it) })
        assertEquals(listOf(behind, near, Area(2930f, 430f, 3070f, 570f), Area(2000f, 0f, 2100f, 100f)), found.map { it.head })
        assertEquals(listOf(1, 2, 3, -1), found.map { it.id })
    }

    @Test fun `focus stays with someone who is hidden by a passer-by`() {
        for (known in listOf(true, false)) {
            val focus = Focus()
            fun passes(x: Float) = face(x, 1500f, 420f, if (known) 9 else -1)
            focus.onFaces(listOf(face(2000f, 1500f, 400f, if (known) 5 else -1), passes(1000f)), 0)
            focus.touch(Point(2000f, 1500f), lock = false, nowMs = 1)
            for (i in 1..30) {
                val x = 1000f + 66 * i
                focus.onFaces(listOfNotNull(passes(x), face(2000f, 1500f, 400f, if (known) 5 + i / 20 else -1).takeUnless { x in 1700f..2300f }), i * 33L)
                assertEquals("$known $x", 2000f, focus.spot().x, 1f)
            }
        }
    }

    @Test fun `focus rests with someone who stands, although the camera's places shake, and keeps up with who walks`() {
        val random = Random(3)
        for ((size, walks) in listOf(1000f to 0f, 250f to 0f, 1000f to 900f, 400f to 1500f)) {
            val focus = Focus().apply { least = 2304 * 0.05f }
            var sent: Area? = null
            var times = 0
            for (i in 0..300) {
                fun shake(share: Float) = (random.nextFloat() - 0.5f) * 2 * 4096 * share
                val x = 700f + walks * (i * 0.033f % 1.5f)
                focus.onFaces(listOf(looking(0.15f, x + shake(0.01f), size).run { copy(eyes = eyes.map { Point(it.x + shake(0.003f), it.y + shake(0.003f)) }) }), i * 33L)
                val area = focus.focusArea(back)
                if (movedFrom(sent, area)) times++.also { sent = area }
                // At least half of the eye, or of the face when it runs by.
                val seen = if (walks < size) Point(x - size * 0.1f, 1500 - size * 0.05f) in sent!!.scaled(1.3f) else sent!!.middle in face(x, 1500f, size).area
                assertTrue("$size $walks $i", seen)
            }
            if (walks == 0f) assertTrue("$size: $times in 10 s", times <= 15)
        }
    }

    @Test fun `someone who walks and loses the number is found where they should be by now`() {
        val focus = Focus()
        for (i in 0..10) focus.onFaces(listOf(face(1000f + 50 * i, 1500f, id = 5)), i * 33L)
        // Hidden behind a tree for half a second, and somebody larger is there, too.
        for (i in 11..24) focus.onFaces(listOf(face(3500f, 1500f, 700f, 8)), i * 33L)
        assertTrue(Point(1500f, 1500f) in focus.focusArea(back)!!)
        focus.onFaces(listOf(face(2250f, 1500f, id = 6), face(3500f, 1500f, 450f, 8)), 25 * 33L)
        assertEquals(2250f, focus.spot().x, 0.1f)
        // Somebody of quite another size isn't the same.
        focus.onFaces(listOf(face(2250f, 1500f, 150f, 7)), 26 * 33L)
        assertEquals(2250f, focus.spot().x, 0.1f)
        assertEquals(listOf(false), focus.faces(back).map { it.followed })
    }

    @Test fun `a touch chooses the person and the eye`() {
        val focus = Focus()
        val two = listOf(looking(0.15f, 1000f, id = 1), looking(0.15f, 3000f, 1100f, id = 2))
        focus.onFaces(two, 0)
        assertEquals(2890f, focus.spot().x, 0.1f)
        focus.touch(Point(910f, 1840f), lock = false, nowMs = 10) // the farther eye
        for (i in 1..30) focus.onFaces(two, 10 + i * 33L)
        assertEquals(1850f, focus.spot().y, 0.1f)
        assertEquals(900f, focus.spot().x, 0.1f)
        focus.touch(Point(1100f, 1300f), lock = false, nowMs = 1100) // the cheek
        assertEquals(1450f, focus.spot().y, 0.1f)
        focus.follow = Follow.FACE
        for (ms in 1133L..2200 step 33) focus.onFaces(two, ms)
        assertEquals(0f, Point(1000f, 1500f).distance(focus.spot()), 1f)
        // Beside someone it is that place, unless they are too small for a finger.
        focus.onFaces(listOf(face(1000f, 1500f, 60f)), 2300)
        focus.touch(Point(1090f, 1500f), lock = false, nowMs = 2310)
        assertEquals(1090f, focus.spot().x, 0.1f)
        focus.touch(Point(1090f, 1500f), lock = false, nowMs = 2320, reach = 130f)
        assertEquals(1000f, focus.spot().x, 0.1f)
        focus.touch(Point(2000f, 1500f), lock = false, nowMs = 2330, reach = 130f)
        focus.onFaces(two, 2400)
        assertEquals(2000f, focus.spot().x, 0.1f)
        assertTrue(focus.faces(back).none { it.followed })
    }

    @Test fun `focus is sent again only when it moved noticeably`() {
        val area = Area(0f, 0f, 100f, 100f)
        assertFalse(movedFrom(null, null))
        assertTrue(movedFrom(null, area))
        assertTrue(movedFrom(area, null))
        assertFalse(movedFrom(area, Area(10f, 10f, 110f, 110f)))
        assertTrue(movedFrom(area, Area(30f, 0f, 130f, 100f)))
        assertTrue(movedFrom(area, Area(-30f, -30f, 130f, 130f)))
    }

    private fun picture(width: Int, height: Int, value: (x: Int, y: Int) -> Int) =
        ByteArray(width * height * 4) { value(it / 4 % width, it / 4 / width).toByte() }

    @Test fun `the light meter reads the same light through every curve`() {
        for (light in listOf(0.045, 0.125, 0.18, 0.72, 2.0)) for (curve in Curve.entries) {
            val code = (curve.code(light) * 255 + 0.5).toInt()
            assertEquals("$curve $light", Math.log(light / 0.125) / Math.log(2.0), metering(picture(8, 8) { _, _ -> code }, 8, null, null, lightScale(curve)).toDouble(), 0.06)
        }
    }

    @Test fun `the light meter reads a spot, and a face counts half`() {
        val scale = lightScale(Curve.OLOG2)
        fun code(light: Double) = (Curve.OLOG2.code(light) * 255 + 0.5).toInt()
        val sky = picture(10, 20) { _, y -> if (y < 5) 255 else code(0.18) }
        for (spot in listOf(Spot(0.4f, 0.7f) to Spot(0.6f, 0.8f), Spot(1f, 1f) to Spot(1f, 1f))) assertEquals(0f, metering(sky, 10, spot, null, scale), 0.05f)
        assertEquals(0f, metering(picture(4, 4) { _, _ -> (0.4614 * 255).toInt() }, 4, Spot(0f, 0f) to Spot(1f, 1f), null, lightScale(null)), 0.05f)
        val face = Spot(0.4f, 0.4f) to Spot(0.6f, 0.6f)
        fun person(skin: Double) = picture(10, 10) { x, y -> code(if (x in 4..6 && y in 4..6) skin else 0.125) }.let { metering(it, 10, null, face, scale) - metering(it, 10, null, null, scale) }
        assertEquals(-0.5f, person(0.125), 0.1f)
        assertEquals(-1.5f, person(0.01), 0.01f) // someone against a window
    }

    /** Films a [scene] of so many stops of light at 30 fps, metered three pictures late. Returns how much too bright each picture was. */
    private fun AutoExposure.film(ms: LongRange, gently: Boolean = false, lost: (Double) -> Float = { 0f }, scene: (Long) -> Double): List<Double> {
        val taken = ArrayDeque<Pair<Double, Double>>()
        return (ms step 33).map { now ->
            taken.addLast(light to light + scene(now))
            if (taken.size > 3) taken.removeFirst()
            if (now / 33 % 3 == 0L) taken.first().let { (light, bright) -> onReading(bright.toFloat(), lost(bright), light, 10.0..45.0, now) }
            advance(gently, now)
            light + scene(now)
        }
    }

    @Test fun `automatic exposure is there at once after a start and follows smoothly in a clip`() {
        val auto = AutoExposure()
        assertFalse(auto.settled)
        val start = auto.film(0L..2000) { -30.0 }
        assertEquals(0.0, start[12], 0.05)
        assertTrue(auto.settled)
        assertTrue(auto.film(2033L..3000) { -30.15 }.zipWithNext().all { (a, b) -> a == b }) // a cloud nobody notices
        for ((gently, step, end) in listOf(Triple(true, 0.1, 4000L), Triple(false, 0.45, 1200L))) {
            val light = AutoExposure().apply { film(0L..1000) { -30.0 } }
            val errors = light.film(1000L..1000 + end, gently) { -27.0 }
            assertTrue("$errors", errors.zipWithNext().all { (a, b) -> b <= a + 1e-9 && a - b <= step })
            assertEquals(0.0, errors.last(), 0.21)
        }
    }

    @Test fun `automatic exposure doesn't catch up in one step`() {
        val auto = AutoExposure().apply { film(0L..1000) { -30.0 } }
        auto.onReading(-1f, 0f, auto.light, 10.0..40.0, 1000)
        val before = auto.light
        assertTrue(auto.advance(false, 1400)) // nobody had time for 0.4 s
        assertTrue(auto.light - before in 0.1..0.4)
    }

    @Test fun `automatic exposure doesn't wait for light the camera can't collect`() {
        val auto = AutoExposure().apply { film(0L..60_000) { 0.0 } } // 10 is the least here
        assertEquals(10.0, auto.light, 1e-9)
        assertTrue(auto.settled)
        assertEquals(0.0, auto.film(60_033L..63_000) { -20.0 }.last(), 0.21)
        auto.follow(33.0) // by hand
        assertEquals(33.0, auto.light, 0.0)
        assertTrue(auto.settled)
    }

    @Test fun `a picture that loses highlights gets darker and then rests`() {
        // A lamp that fills 3 % of the picture a little above the sensor's limit, and its glow down to two stops below.
        val errors = AutoExposure().film(0L..12_000, lost = { bright -> (0.03 + bright * 0.015).coerceIn(0.0, 1.0).toFloat() }) { -30.0 }
        assertEquals(-0.55, errors.last(), 0.25)
        assertEquals(1, errors.takeLast(100).distinct().size)
        assertEquals(0.25f, shareAbove(picture(4, 4) { _, y -> if (y == 0) 252 else 251 }, 252))
    }

    @Test fun `the brightest place counts at once when it gets brighter and only after a while when it is gone`() {
        val brightest = Brightest()
        assertEquals(Double.POSITIVE_INFINITY, brightest.at(30.0), 0.0)
        assertTrue(brightest.onSeen(-30.0, 0))
        assertEquals(4.0, brightest.at(32.0), 1e-9) // with more light it is brighter
        assertTrue(brightest.onSeen(-28.0, 100)) // a lamp
        assertFalse(brightest.onSeen(-28.4, 200))
        assertEquals(listOf(false, false, true), listOf(300L, 1000, 1900).map { brightest.onSeen(if (it == 1000L) -30.0 else -31.0, it) }) // it went out
        assertEquals(1.0, brightest.at(30.0), 1e-9)
        assertFalse(brightest.onSeen(-32.0, 2000))
        assertFalse(brightest.onSeen(-30.2, 3000)) // back again, so the time starts anew
        assertFalse(brightest.onSeen(-32.0, 4000))
    }

    @Test fun `the night stays darker than the day`() {
        for ((light, darker) in listOf(25.0 to 0f, 34.5 to 0f, 36.0 to 0.3f, 38.0 to 0.7f, 45.0 to 0.7f)) assertEquals(darker, nightfall(light, 1.6f), 1e-6f)
        assertEquals(nightfall(35.0, 1.6f), nightfall(37.0, 3.2f), 1e-6f) // the same place through a smaller aperture
    }

    @Test fun `ISO glides from click to click`() {
        val iso = Glide().apply { jump(400) }
        val values = List(40) { i -> iso.advance(3200, i * 33L).let { iso.value } }
        assertTrue("$values", values.zipWithNext().all { (a, b) -> b / a in 1.0..1.15 })
        assertEquals(3200.0, values.last(), 0.0)
        assertFalse(iso.advance(3200, 2000))
    }

    @Test fun `what the camera leaves to us is guessed until it said so`() {
        val lifts = Lifts()
        assertEquals(1f, lifts.expect(400))
        assertTrue(lifts.learn(400, 4f))
        assertFalse(lifts.learn(400, 4f))
        assertEquals(listOf(1f, 2f, 8f), listOf(50, 200, 800).map(lifts::expect))
        assertTrue(lifts.learn(3200, 2f))
        assertEquals(2.83f, lifts.expect(1131), 0.01f)
    }

    @Test fun `without faces nothing is followed after a second`() {
        val focus = Focus()
        focus.onFaces(listOf(face(1000f, 1500f)), 0)
        assertTrue((focus.face != null))
        focus.onFaces(emptyList(), 100)
        assertTrue((focus.face != null))
        focus.onFaces(emptyList(), 1200)
        assertFalse((focus.face != null))
        assertNull(focus.focusArea(back))
        // A touched face that is missing in the very next picture isn't lost yet.
        focus.onFaces(listOf(face(1000f, 1500f)), 5000)
        focus.touch(Point(3000f, 1500f), lock = false, nowMs = 5100)
        focus.onFaces(listOf(face(1000f, 1500f)), 9000)
        focus.touch(Point(1000f, 1500f), lock = false, nowMs = 9100)
        focus.onFaces(emptyList(), 9130)
        assertTrue(focus.touched)
    }
}
