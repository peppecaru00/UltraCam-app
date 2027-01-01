package com.ultracam.ui

import com.ultracam.Face
import com.ultracam.Spot
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** One jump by more than its own size isn't a movement but somebody else. */
private const val SOMEBODY_ELSE = 1f

/** The camera misses a face now and then. After so long its box goes, and who comes back even later is new. */
internal const val LOST_MS = 300L
private const val FORGOTTEN_MS = 2_000L

/**
 * How calm a box is while its face rests, and how closely it follows one that moves, in changes a second and per size a second. What is
 * slower than [SHAKING] is taken for the camera's shaking. Tried out for a shake of 2 % of the picture: at rest a box is off by 0.5 %
 * of its size, and behind someone who walks by less than 10 %.
 */
private const val CALM = 0.5f
private const val KEEN = 8f
private const val SHAKING = 0.2f

/** Someone's box on the screen, in shares of the picture. Focus is on the [followed] one, and on their [eye] if it is seen. A new [subject] has a new box, so that nothing slides from one to another. */
data class FaceBox(val at: Spot, val size: Spot, val subject: Int, val followed: Boolean, val shown: Boolean = true, val eye: Spot? = null)

/** Boxes that go along with their faces at once and stand still when those do, although the camera's places shake by a percent or two of the picture. */
class FaceFollower {
    private var subjects = 0
    private val people = mutableListOf<Someone>()

    /** Call it for all that the camera tells of, and once more [LOST_MS] after somebody was missing. */
    fun follow(faces: List<Face>, nowMs: Long): List<FaceBox> {
        people.removeAll { nowMs - it.seenMs >= FORGOTTEN_MS }
        val left = people.toMutableList()
        val unknown = faces.toMutableList()
        // The closest first, so that nobody gets the box of whoever stands next to them.
        for ((face, someone) in faces.flatMap { face -> left.map { face to it } }.sortedBy { (face, someone) -> someone.distance(face) }) {
            if (someone.distance(face) >= SOMEBODY_ELSE || face !in unknown || someone !in left) continue
            left -= someone
            unknown -= face
            someone.see(face, nowMs)
        }
        for (face in unknown) people += Someone(++subjects, face, nowMs)
        return people.map { it.box(nowMs) }
    }
}

private class Someone(private val subject: Int, face: Face, var seenMs: Long) {
    private val x = Calm(face.middle().x)
    private val y = Calm(face.middle().y)
    private val width = Calm(face.size().x)
    private val height = Calm(face.size().y)
    private var followed = face.followed

    /** Where in the box the eye is, from its middle and in its sizes, so that it goes along with the box. */
    private var eye = face.eye()?.let { Calm(it.x) to Calm(it.y) }

    fun distance(face: Face) = face.middle().let { hypot((it.x - x.value) / max(face.size().x, width.value), (it.y - y.value) / max(face.size().y, height.value)) }

    fun see(face: Face, nowMs: Long) {
        val seconds = (nowMs - seenMs).coerceAtLeast(1) / 1000f
        seenMs = nowMs
        followed = face.followed
        val at = face.middle()
        val size = face.size()
        x.follow(at.x, size.x, seconds)
        y.follow(at.y, size.y, seconds)
        width.follow(size.x, size.x, seconds)
        height.follow(size.y, size.y, seconds)
        eye = face.eye()?.let { now ->
            eye?.also { (right, down) ->
                right.follow(now.x, 1f, seconds)
                down.follow(now.y, 1f, seconds)
            } ?: (Calm(now.x) to Calm(now.y))
        }
    }

    fun box(nowMs: Long) = FaceBox(
        Spot(x.value, y.value), Spot(width.value, height.value), subject, followed, nowMs - seenMs < LOST_MS,
        eye?.let { (right, down) -> Spot(x.value + right.value * width.value, y.value + down.value * height.value) },
    )
}

/** The "1 € filter" by Casiez and others: the faster something moves, the less it is smoothed. */
private class Calm(var value: Float) {
    private var last = value
    private var speed = 0f

    /** [size] is that of the thing, so that a face far away is as calm as a near one. */
    fun follow(next: Float, size: Float, seconds: Float) {
        speed += ((next - last) / size.coerceAtLeast(0.01f) / seconds - speed) * share(0.7f, seconds)
        last = next
        value += (next - value) * share(CALM + KEEN * (abs(speed) - SHAKING).coerceAtLeast(0f), seconds)
    }

    private fun share(changes: Float, seconds: Float) = (2 * PI.toFloat() * changes * seconds).let { it / (it + 1) }
}

internal fun Face.size() = Spot(bottomRight.x - topLeft.x, bottomRight.y - topLeft.y)
internal fun Face.middle() = Spot((topLeft.x + bottomRight.x) / 2, (topLeft.y + bottomRight.y) / 2)
private fun Face.eye() = eye?.let { Spot((it.x - middle().x) / size().x.coerceAtLeast(0.001f), (it.y - middle().y) / size().y.coerceAtLeast(0.001f)) }
