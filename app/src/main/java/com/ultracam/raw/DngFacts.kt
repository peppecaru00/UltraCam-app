package com.ultracam.raw

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.roundToInt

/** What [dngHeader] wrote about a frame, read back so that we can develop it ourselves. */
internal class DngFacts(header: ByteArray) {
    private class Entry(val type: Int, val count: Int, val at: Int)

    private val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    private val entries = HashMap<Int, Entry>()

    val width: Int
    val height: Int
    val bits: Int
    val fps: Int
    /** Clockwise degrees that make the picture upright. */
    val rotation: Int
    val cfa: ByteArray
    val black: Float
    val white: Int
    /** What a grey surface looks like to the sensor; null when the camera didn't say. */
    val neutral: DoubleArray?
    val forward: IntArray?
    val lift: Float
    /** As in [FrameInfo.noise]. */
    val noise: Pair<Double, Double>?
    val calibrations: List<Calibration>
    val shading: Shading?
    /** The rows of the sensor that [shading] covers, and how many of them are above the clip's first. */
    val sensorRows: Int
    val top: Int

    init {
        try {
            if (data.getInt(0) != 0x002A4949) throw IOException()
            directory(data.getInt(4))
            width = whole(256)
            height = whole(257)
            bits = whole(258)
            fps = number(51044)!!.roundToInt()
            rotation = when (whole(274)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
            cfa = entries.getValue(33422).let { header.copyOfRange(it.at, it.at + 4) }
            black = numbers(50714)!!.average().toFloat()
            white = whole(50717)
            neutral = numbers(50728)
            forward = pairs(50964)
            lift = 2.0.pow(number(50730) ?: 0.0).toFloat()
            noise = numbers(51041)?.let { it[0] to it[1] }
            calibrations = (0..1).mapNotNull { i -> pairs(50721 + i)?.let { Calibration(whole(50778 + i), it, pairs(50723 + i)) } }
            val map = entries[51009]?.let { gainMaps(it.at) }
            shading = map?.first
            sensorRows = map?.second ?: height
            top = map?.third ?: 0
        } catch (e: RuntimeException) { // it isn't as long as it says, or something is missing
            throw IOException("The clip is damaged", e)
        }
    }

    private fun directory(at: Int) {
        for (i in 0 until data.getShort(at)) {
            val entry = at + 2 + i * 12
            val type = data.getShort(entry + 2).toInt()
            val count = data.getInt(entry + 4)
            val size = when (type) { 3 -> 2; 4 -> 4; 5, 10, 12 -> 8; else -> 1 }
            entries[data.getShort(entry).toInt() and 0xffff] = Entry(type, count, if (size * count <= 4) entry + 8 else data.getInt(entry + 8))
        }
    }

    private fun number(tag: Int) = numbers(tag)?.first()
    private fun whole(tag: Int) = numbers(tag)!!.first().toInt()

    private fun numbers(tag: Int): DoubleArray? = entries[tag]?.run {
        DoubleArray(count) {
            when (type) {
                3 -> (data.getShort(at + it * 2).toInt() and 0xffff).toDouble()
                4 -> data.getInt(at + it * 4).toDouble()
                12 -> data.getDouble(at + it * 8)
                else -> data.getInt(at + it * 8).toDouble() / data.getInt(at + it * 8 + 4)
            }
        }
    }

    private fun pairs(tag: Int): IntArray? = entries[tag]?.run { IntArray(count * 2) { data.getInt(at + it * 4) } }

    /** The opposite of the function with this name in DngHeader.kt: the map, the sensor's rows and where the clip starts in them. */
    private fun gainMaps(at: Int): Triple<Shading, Int, Int> {
        val list = data.duplicate().order(ByteOrder.BIG_ENDIAN)
        fun start(place: Int) = at + 4 + place * (16 + list.getInt(at + 16)) + 16
        val rows = list.getInt(start(0) + 32)
        val columns = list.getInt(start(0) + 36)
        val gains = FloatArray(rows * columns * 4)
        for (place in 0..3) {
            val gain = when (cfa[place].toInt()) { 0 -> 0; 2 -> 3; else -> 1 + place / 2 }
            for (point in 0 until rows * columns) gains[point * 4 + gain] = list.getFloat(start(place) + 76 + point * 4)
        }
        val covered = (list.getDouble(start(0) + 40) * (rows - 1) * height).roundToInt()
        return Triple(Shading(columns, rows, gains), covered, (-list.getDouble(start(0) + 56) * height).roundToInt())
    }
}
