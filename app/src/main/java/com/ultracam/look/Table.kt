package com.ultracam.look

import android.annotation.SuppressLint
import android.util.Half
import com.ultracam.Curve
import com.ultracam.LOOK_REC709
import com.ultracam.camera.code
import com.ultracam.camera.light
import com.ultracam.camera.rec709
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.IntStream

/** Points along each side of a [lookTable]. */
internal const val TABLE_POINTS = 65

/**
 * A look as a cube of colours for the graphics chip: from the code values of a clip in [curve] to those of a Rec.709 screen.
 * Red changes fastest and every point has 4 numbers, the last one unused. Null when there is no LUT called [look] any more or it isn't made for [curve].
 */
internal fun lookTable(luts: Luts, look: String, curve: Curve): FloatArray? {
    if (look == LOOK_REC709) return rec709Table(curve)
    val lut = luts.load(look, curve) ?: return null
    val entries = lut.numbers()
    return table { colourOf(it, lut.shaper, lut.grid, entries) }
}

private val rec709Tables = ConcurrentHashMap<Curve, FloatArray>()

/** Always the same one, because it takes long to calculate. Don't change it. */
internal fun rec709Table(curve: Curve): FloatArray = rec709Tables.getOrPut(curve) {
    val matrix = toRec709(curve)
    table { code ->
        val light = matrix * DoubleArray(3) { curve.light(code[it].toDouble()) }
        FloatArray(3) { rec709(light[it]).toFloat() }
    }
}

private fun table(colour: (FloatArray) -> FloatArray): FloatArray {
    val table = FloatArray(TABLE_POINTS * TABLE_POINTS * TABLE_POINTS * 4)
    // On all cores, because the camera waits for it.
    IntStream.range(0, table.size / 4).parallel().forEach { i ->
        fun code(point: Int) = point % TABLE_POINTS / (TABLE_POINTS - 1f)
        colour(floatArrayOf(code(i), code(i / TABLE_POINTS), code(i / TABLE_POINTS / TABLE_POINTS))).copyInto(table, i * 4)
    }
    return table
}

/** As in the file: red, green and blue of every point. */
@SuppressLint("HalfFloat") // the numbers it warns about are places
private fun Lut.numbers(): FloatArray {
    val pixels = ByteBuffer.allocate(entries.byteCount).order(ByteOrder.nativeOrder()).also(entries::copyPixelsToBuffer)
    return FloatArray(pixels.capacity() / 8 * 3) { Half.toFloat(pixels.getShort(it / 3 * 8 + it % 3 * 2)) }
}

/** The same as lut() in Shading.kt. */
internal fun colourOf(code: FloatArray, shaper: Scale, grid: Scale, entries: FloatArray): FloatArray {
    var c = code
    if (shaper.size > 0) c = FloatArray(3) { i ->
        val (below, part) = place(c[i], shaper, i)
        entries[below * 3 + i] * (1 - part) + entries[(below + 1) * 3 + i] * part
    }
    if (grid.size > 0) {
        val places = List(3) { place(c[it], grid, it) }
        val steps = intArrayOf(1, grid.size, grid.size * grid.size)
        var corner = shaper.size + (0..2).sumOf { places[it].first * steps[it] }
        // Tetrahedral: from the darkest corner of the cell to the brightest, along the channel that has the furthest to go first.
        val order = (0..2).sortedByDescending { places[it].second }
        val sum = FloatArray(3)
        var left = 1f
        for (i in 0..3) {
            val next = if (i < 3) places[order[i]].second else 0f
            for (k in 0..2) sum[k] += entries[corner * 3 + k] * (left - next)
            if (i < 3) corner += steps[order[i]]
            left = next
        }
        c = sum
    }
    return FloatArray(3) { c[it].coerceIn(0f, 1f) }
}

private fun place(value: Float, scale: Scale, channel: Int): Pair<Int, Float> {
    val at = ((value - scale.from[channel]) / (scale.to[channel] - scale.from[channel])).coerceIn(0f, 1f) * (scale.size - 1)
    val below = at.toInt().coerceAtMost(scale.size - 2)
    return below to at - below
}
