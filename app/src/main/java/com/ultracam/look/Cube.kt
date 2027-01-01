package com.ultracam.look

import com.ultracam.Curve
import java.io.IOException
import kotlin.math.pow

/** [size] points for inputs from [from] to [to], which hold a number each for red, green and blue. Size 0 means there is no such table. */
internal class Scale(val size: Int, val from: FloatArray, val to: FloatArray)

/**
 * A .cube file. Colours go through the [shaper], a curve for each channel, and then through the [grid], a cube of colours.
 * [entries] has red, green and blue of every point as in the file: the shaper's first, then the grid's with red changing fastest.
 */
internal class Cube(val shaper: Scale, val grid: Scale, val entries: FloatArray)

private const val LARGEST_SHAPER = 65536
private const val LARGEST_GRID = 65

/** Throws an IOException with a sentence for the user when [file] isn't a LUT that can be used. */
internal fun parseCube(file: ByteArray): Cube = Reader(file).read()

/** What a .cube file says about itself: its title and comments, which stand at the start. */
internal fun notes(file: ByteArray) = String(file, 0, minOf(file.size, 4096), Charsets.ISO_8859_1).lines().map { it.trim() }.filter { it.startsWith("#") || it.startsWith("TITLE") }

/** O-Log2, then LogC3, which ARRI also calls just LogC, and then those of other cameras, such as LogC4, S-Log3, V-Log and D-Log. */
private val LOG_NAME = Regex(
    "(?<![a-z])(o[\\W_]?log[\\W_]?2)|(?<!ana)(log[\\W_]?c(?![a-z4]))|(?<![a-z0-9'])[cdflnsv][-_]?log(?!c)|(?<![a-z])alog|log[\\W_]?c4|log3g10", RegexOption.IGNORE_CASE,
)
/** What stands behind it is what a LUT makes, as in "Rec709 to LogC3". */
private val INTO = Regex("[\\W_]to[\\W_]", RegexOption.IGNORE_CASE)

/**
 * The log curve that a LUT is made for, by what its name and its notes say. Curve.REC709 stands for the log of another camera. Null
 * when they name no curve or more than one: then only the user knows.
 */
internal fun curveNamed(texts: List<String>): Curve? = texts.flatMap { text ->
    LOG_NAME.findAll(text.split(INTO, 2)[0]).map { if (it.groups[1] != null) Curve.OLOG2 else if (it.groups[2] != null) Curve.LOGC3 else Curve.REC709 }
}.distinct().singleOrNull()

/** By hand, because the largest tables have 800,000 numbers. */
private class Reader(private val file: ByteArray) {
    private var at = if (file.size > 2 && file[0] == 0xEF.toByte() && file[1] == 0xBB.toByte() && file[2] == 0xBF.toByte()) 3 else 0
    private var line = 1

    fun read(): Cube {
        var shaper = 0
        var grid = 0
        // For the first table; the ranges after it are for one table each.
        val from = floatArrayOf(0f, 0f, 0f)
        val to = floatArrayOf(1f, 1f, 1f)
        var shaperRange: Pair<Float, Float>? = null
        var gridRange: Pair<Float, Float>? = null
        var entries = FloatArray(0)
        var count = 0
        while (toText()) {
            val c = file[at].toInt().toChar()
            if (c in '0'..'9' || c == '-' || c == '+' || c == '.') {
                if (count == 0) entries = FloatArray((shaper + grid * grid * grid) * 3).also { if (it.isEmpty()) throw notALut() }
                repeat(3) { i -> number().let { if (count + i < entries.size) entries[count + i] = it } }
                count += 3
            } else when (val word = word()) {
                "LUT_1D_SIZE" -> shaper = size(count, LARGEST_SHAPER)
                "LUT_3D_SIZE" -> grid = size(count, LARGEST_GRID)
                "DOMAIN_MIN" -> repeat(3) { from[it] = number() }
                "DOMAIN_MAX" -> repeat(3) { to[it] = number() }
                "LUT_1D_INPUT_RANGE" -> shaperRange = number() to number()
                "LUT_3D_INPUT_RANGE" -> gridRange = number() to number()
                else -> if (word.trimStart('-', '+').lowercase() in setOf("nan", "inf", "infinity")) throw notANumber()
            }
            skipLine()
        }
        val points = shaper + grid * grid * grid
        if (points == 0) throw notALut()
        if (count != points * 3) throw IOException("This LUT is damaged: it has ${count / 3} colours instead of $points.")
        fun scale(size: Int, range: Pair<Float, Float>?, first: Boolean) = Scale(
            size,
            if (range != null) FloatArray(3) { range.first } else if (first) from else FloatArray(3),
            if (range != null) FloatArray(3) { range.second } else if (first) to else FloatArray(3) { 1f },
        ).also { if ((0..2).any { i -> it.from[i] >= it.to[i] }) throw IOException("This LUT is damaged: its input range is empty.") }
        return Cube(scale(shaper, shaperRange, true), scale(grid, gridRange, shaper == 0), entries)
    }

    private fun notALut() = IOException("This file isn't a .cube LUT.")
    private fun notANumber() = IOException("This LUT is damaged: line $line isn't made of numbers.")

    /** Moves on to the next line with something on it besides a comment. False at the end. */
    private fun toText(): Boolean {
        while (at < file.size) {
            when (file[at].toInt().toChar()) {
                '\n' -> line++.also { at++ }
                ' ', '\t', '\r' -> at++
                '#' -> skipLine()
                else -> return true
            }
        }
        return false
    }

    private fun skipLine() {
        while (at < file.size && file[at] != '\n'.code.toByte() && file[at] != '\r'.code.toByte()) at++
    }

    private fun isEnd() = at >= file.size || file[at] in 9..13 || file[at] == ' '.code.toByte()

    private fun word(): String {
        val start = at
        while (!isEnd()) at++
        return String(file, start, at - start, Charsets.ISO_8859_1)
    }

    private fun size(before: Int, largest: Int): Int {
        val size = number()
        if (before > 0 || size < 2 || size % 1 != 0f) throw notALut()
        if (size > largest) throw IOException("This LUT is too big: ${size.toInt()} points per colour instead of at most $largest.")
        return size.toInt()
    }

    private fun number(): Float {
        while (at < file.size && (file[at] == ' '.code.toByte() || file[at] == '\t'.code.toByte())) at++
        val negative = at < file.size && file[at] == '-'.code.toByte()
        if (negative || at < file.size && file[at] == '+'.code.toByte()) at++
        var digits = 0L
        var exponent = 0
        var any = false
        var fraction = false
        while (!isEnd()) {
            val c = file[at].toInt().toChar()
            if (c in '0'..'9') {
                any = true
                // A Long holds 18 digits, more than a Float can tell apart.
                if (digits < 100_000_000_000_000_000) {
                    digits = digits * 10 + (c - '0')
                    if (fraction) exponent--
                } else if (!fraction) exponent++
            } else if (c == '.' && !fraction) fraction = true
            else break
            at++
        }
        if (any && !isEnd() && (file[at] == 'e'.code.toByte() || file[at] == 'E'.code.toByte())) {
            at++
            exponent += word().toIntOrNull() ?: throw notANumber()
        }
        // An exponent too small for 10.pow() to hold makes 0, as it should.
        val value = (if (digits == 0L) 0.0 else if (exponent < 0) digits / 10.0.pow(-exponent) else digits * 10.0.pow(exponent)).toFloat()
        if (!any || !isEnd() || !value.isFinite()) throw notANumber()
        return if (negative) -value else value
    }
}
