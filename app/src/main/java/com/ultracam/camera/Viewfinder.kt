package com.ultracam.camera

import com.ultracam.FrameSize
import com.ultracam.Spot
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A place on the sensor, in the pixels that Camera2 counts focus areas and faces in. */
internal data class Point(val x: Float, val y: Float) {
    fun distance(other: Point) = hypot(x - other.x, y - other.y)
}

internal data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val middle get() = Point((left + right) / 2, (top + bottom) / 2)

    /** [share] times as wide and as high, with the same middle. */
    fun scaled(share: Float) = middle.let { Area(it.x - width * share / 2, it.y - height * share / 2, it.x + width * share / 2, it.y + height * share / 2) }

    fun moved(by: Point) = Area(left + by.x, top + by.y, right + by.x, bottom + by.y)

    operator fun contains(p: Point) = p.x in left..right && p.y in top..bottom
}

/**
 * Which part of the sensor the viewfinder shows, the largest of its shape in the middle, and how it lies on the screen.
 * When it is zoomed only [part] of that is left in each direction. [turn] is the clockwise turn that makes the sensor's picture upright.
 * shortcut: ignores that the camera's own video stabilization cuts the edges, so there a mark can be off by 7 % of the picture; measure
 * on the phone whether its viewfinder is cut too, then make [shown] smaller.
 */
internal class Viewfinder(sensorWidth: Int, sensorHeight: Int, picture: FrameSize, private val turn: Int, private val mirrored: Boolean, part: Float = 1f) {
    private val shown = run {
        val scale = min(sensorWidth.toFloat() / picture.width, sensorHeight.toFloat() / picture.height)
        val left = (sensorWidth - picture.width * scale) / 2
        val top = (sensorHeight - picture.height * scale) / 2
        Area(left, top, sensorWidth - left, sensorHeight - top).scaled(part)
    }

    fun toSensor(spot: Spot): Point {
        val x = if (mirrored) 1 - spot.x else spot.x
        val (u, v) = when (turn) {
            90 -> spot.y to 1 - x
            180 -> 1 - x to 1 - spot.y
            270 -> 1 - spot.y to x
            else -> x to spot.y
        }
        return Point(shown.left + u * shown.width, shown.top + v * shown.height)
    }

    /** A part of the viewfinder, from 0 to 1. */
    fun toSensor(part: Area): Area {
        val a = toSensor(Spot(part.left, part.top))
        val b = toSensor(Spot(part.right, part.bottom))
        return Area(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
    }

    fun toSensor(head: FoundHead) = head.copy(area = toSensor(head.area), face = head.face?.let(::toSensor), eyes = head.eyes.map { toSensor(Spot(it.x, it.y)) })

    fun toScreen(p: Point): Spot {
        val u = ((p.x - shown.left) / shown.width).coerceIn(0f, 1f)
        val v = ((p.y - shown.top) / shown.height).coerceIn(0f, 1f)
        val (x, y) = when (turn) {
            90 -> 1 - v to u
            180 -> 1 - u to 1 - v
            270 -> v to 1 - u
            else -> u to v
        }
        return Spot(if (mirrored) 1 - x else x, y)
    }

    /** Top left and bottom right corner on the screen. */
    fun toScreen(area: Area): Pair<Spot, Spot> {
        val a = toScreen(Point(area.left, area.top))
        val b = toScreen(Point(area.right, area.bottom))
        return Spot(min(a.x, b.x), min(a.y, b.y)) to Spot(max(a.x, b.x), max(a.y, b.y))
    }

    /** A square around [p], [size] of the picture's shorter side wide, moved inwards where it would stick out. */
    fun around(p: Point, size: Float): Area {
        val half = min(shown.width, shown.height) * size / 2
        val x = p.x.coerceIn(shown.left + half, shown.right - half)
        val y = p.y.coerceIn(shown.top + half, shown.bottom - half)
        return Area(x - half, y - half, x + half, y + half)
    }
}
