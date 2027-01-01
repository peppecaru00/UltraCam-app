package com.ultracam.ui

import com.ultracam.Face
import com.ultracam.Spot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

private const val SIZE = 0.3f

class FollowTest {
    private val random = Random(7)
    private val follower = FaceFollower()
    private var nowMs = 10_000L

    /** Up to 2 % of the picture off, in place and size, as the phone's camera tells it. */
    private fun shake() = random.nextFloat() * 0.04f - 0.02f

    private fun face(x: Float, y: Float = 0.4f, followed: Boolean = true, size: Float = SIZE): Face {
        val at = Spot(x + shake(), y + shake())
        val half = (size + shake()) / 2
        return Face(Spot(at.x - half, at.y - half), Spot(at.x + half, at.y + half), at, followed)
    }

    /** Thirty pictures a second for [seconds]; [found] gets the seconds passed. */
    private fun watch(seconds: Float, found: (Float) -> List<Face>) = (1..(seconds * 30).toInt()).map {
        nowMs += 33
        follower.follow(found(it / 30f), nowMs)
    }

    @Test
    fun `a box rests on a face that rests, and stays for as long as it is there`() {
        // One picture in six is missing.
        val boxes = watch(10f) { if (random.nextInt(6) == 0) emptyList() else listOf(face(0.5f)) }.drop(30).map { it.single() }
        assertTrue(boxes.all { it.shown && it.subject == 1 })
        assertTrue(boxes.all { abs(it.at.x - 0.5f) < 0.04f * SIZE && abs(it.size.x - SIZE) < 0.04f * SIZE })
        assertTrue(boxes.zipWithNext().all { (a, b) -> abs(a.at.x - b.at.x) < 0.03f * SIZE })
    }

    @Test
    fun `it has the proportions of the face, and the eye goes along with it`() {
        fun face(x: Float, eye: Boolean) = Face(Spot(x - 0.1f, 0.2f), Spot(x + 0.1f, 0.5f), Spot(x, 0.3f), true, Spot(x + 0.05f + shake() / 10, 0.3f).takeIf { eye })
        val boxes = watch(2f) { listOf(face(0.2f + 0.2f * it, true)) }.map { it.single() }
        assertTrue(boxes.all { abs(it.size.x - 0.2f) < 0.001f && abs(it.size.y - 0.3f) < 0.001f })
        assertTrue(boxes.all { abs(it.eye!!.x - it.at.x - 0.05f) < 0.005f && abs(it.eye!!.y - 0.3f) < 0.001f })
        assertEquals(null, watch(0.1f) { listOf(face(0.6f, false)) }.last().single().eye)
    }

    @Test
    fun `it keeps up with someone who walks and stops with them`() {
        watch(1f) { listOf(face(0.2f)) }
        // One size of the face a second.
        val walk = watch(2f) { listOf(face(0.2f + SIZE * it)) }.map { it.single() }
        assertTrue(walk.withIndex().drop(10).all { (i, box) -> abs(box.at.x - (0.2f + SIZE * (i + 1) / 30)) < 0.12f * SIZE })
        val after = watch(1f) { listOf(face(0.2f + SIZE * 2)) }.map { it.single() }
        assertTrue(after.drop(10).all { abs(it.at.x - (0.2f + SIZE * 2)) < 0.05f * SIZE && it.subject == 1 })
    }

    @Test
    fun `it grows with a face that comes closer`() {
        watch(1f) { listOf(face(0.5f, size = 0.1f)) }
        val box = watch(2f) { listOf(face(0.5f, size = 0.1f + 0.15f * it)) }.last().single()
        assertEquals(0.4f, box.size.x, 0.03f)
        assertEquals(1, box.subject)
    }

    @Test
    fun `everyone has their own box, also when focus goes to somebody else`() {
        fun two(followed: Int) = listOf(face(0.3f, followed = followed == 0), face(0.7f, followed = followed == 1)).shuffled(random)
        assertTrue(watch(1f) { two(0) }.all { boxes -> boxes.sortedBy { it.at.x }.map { it.followed } == listOf(true, false) })
        val first = follower.follow(two(0), nowMs + 1).associate { it.subject to it.at.x }
        val next = watch(1f) { two(1) }
        assertTrue(next.all { boxes -> boxes.sortedBy { it.at.x }.map { it.followed } == listOf(false, true) })
        assertTrue(next.last().all { abs(it.at.x - first.getValue(it.subject)) < 0.02f })
    }

    @Test
    fun `whoever is gone loses the box, and is new when they come back late or elsewhere`() {
        watch(1f) { listOf(face(0.2f)) }
        assertTrue(watch(0.25f) { emptyList() }.all { it.single().shown })
        assertFalse(watch(0.2f) { emptyList() }.last().single().shown)
        assertEquals(1, watch(0.1f) { listOf(face(0.2f)) }.last().single { it.shown }.subject)
        assertEquals(2, watch(0.5f) { listOf(face(0.8f)) }.last().single { it.shown }.subject)
        watch(3f) { emptyList() }
        assertEquals(3, watch(0.1f) { listOf(face(0.8f)) }.last().single { it.shown }.subject)
    }
}
