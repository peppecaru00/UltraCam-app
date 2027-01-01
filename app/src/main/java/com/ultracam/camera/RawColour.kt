package com.ultracam.camera

import com.ultracam.raw.Calibration
import com.ultracam.raw.kelvin
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

// From sensor colours to BT.2020. Both ways expect colours already divided by what a grey surface looks like to the sensor.

/** A 3x3 matrix, row by row. */
internal class Matrix(private val m: DoubleArray) {
    operator fun get(row: Int, column: Int) = m[row * 3 + column]
    operator fun times(o: Matrix) = Matrix(DoubleArray(9) { i -> (0..2).sumOf { this[i / 3, it] * o[it, i % 3] } })
    operator fun times(v: DoubleArray) = DoubleArray(3) { row -> (0..2).sumOf { this[row, it] * v[it] } }
    fun inverse(): Matrix {
        fun minor(r: Int, c: Int) = this[(r + 1) % 3, (c + 1) % 3] * this[(r + 2) % 3, (c + 2) % 3] -
            this[(r + 1) % 3, (c + 2) % 3] * this[(r + 2) % 3, (c + 1) % 3]
        val determinant = (0..2).sumOf { this[0, it] * minor(0, it) }
        return Matrix(DoubleArray(9) { minor(it % 3, it / 3) / determinant })
    }

    /** Every row adds up to 1, so white stays white. */
    fun balanced() = FloatArray(9) { i -> (m[i] / (0..2).sumOf { this[i / 3, it] }).toFloat() }
}

private fun diagonal(v: DoubleArray) = Matrix(DoubleArray(9) { if (it % 4 == 0) v[it / 4] else 0.0 })
private fun matrix(values: FloatArray) = Matrix(DoubleArray(9) { values[it].toDouble() })
private fun fractions(pairs: IntArray) = Matrix(DoubleArray(9) { pairs[it * 2].toDouble() / pairs[it * 2 + 1] })

private val BT2020 = Matrix(doubleArrayOf(0.6369580, 0.1446169, 0.1688810, 0.2627002, 0.6779981, 0.0593017, 0.0, 0.0280727, 1.0609851))
private val SRGB_TO_BT2020 = Matrix(doubleArrayOf(0.627404, 0.329283, 0.043313, 0.069097, 0.919540, 0.011362, 0.016391, 0.088013, 0.895595))
private val SRGB_TO_XYZ_D50 = Matrix(doubleArrayOf(0.4360747, 0.3850649, 0.1430804, 0.2225045, 0.7168786, 0.0606169, 0.0139322, 0.0971045, 0.7141733))
/** ALEXA Wide Gamut 3 to XYZ, from ARRI's paper on LogC3. */
private val WIDE_GAMUT = Matrix(doubleArrayOf(0.638008, 0.214704, 0.097744, 0.291954, 0.823841, -0.115795, 0.002798, -0.067034, 1.153294))
private val BRADFORD = Matrix(doubleArrayOf(0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296))
private val D65 = doubleArrayOf(0.95047, 1.0, 1.08883)

/** Colour temperature of a white point, after McCamy. */
internal fun temperature(x: Double, y: Double): Double {
    val n = (x - 0.3320) / (0.1858 - y)
    return ((449 * n + 3525) * n + 6823.3) * n + 5520.33
}

/** Numerator and denominator pairs from OPPO's own copy of the matrix to sRGB: a whole number, nine floats row by row, and three more. */
internal fun oppoMatrix(bytes: ByteArray): IntArray? {
    if (bytes.size < 40) return null
    val values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).let { from -> FloatArray(9) { from.getFloat(4 + it * 4) } }
    // In a matrix to sRGB grey stays grey. Anything else in here is not what we think it is.
    if (!(0..2).all { abs(values[it * 3] + values[it * 3 + 1] + values[it * 3 + 2] - 1) < 0.02f }) return null
    return IntArray(18) { if (it % 2 == 0) (values[it / 2] * 10_000).roundToInt() else 10_000 }.takeIf { toBt2020(it) != null }
}

/** BT.2020 light in ARRI's colours instead, which belong to LogC3. */
internal fun toWideGamut(toBt2020: FloatArray) = (WIDE_GAMUT.inverse() * BT2020 * matrix(toBt2020)).balanced()

/** BT.2020 light in the colours of Rec.709 and sRGB. */
internal fun toSrgb(toBt2020: FloatArray) = (SRGB_TO_BT2020.inverse() * matrix(toBt2020)).balanced()

/** What a DNG calls the forward matrix, as numerator and denominator pairs. With it editors show the colours our video has. */
internal fun forwardMatrix(toSrgb: IntArray): IntArray {
    val forward = SRGB_TO_XYZ_D50 * matrix(fractions(toSrgb).balanced())
    return IntArray(18) { if (it % 2 == 0) (forward[it / 6, it / 2 % 3] * 10_000).roundToInt() else 10_000 }
}

/** The way back from [forwardMatrix], to BT.2020. */
internal fun fromForward(forward: IntArray): FloatArray = (SRGB_TO_BT2020 * SRGB_TO_XYZ_D50.inverse() * fractions(forward)).balanced()

/** From the matrix to sRGB that the camera uses itself. Null for the empty one it reports while the sensor merges two gains. */
internal fun toBt2020(toSrgb: IntArray): FloatArray? {
    val camera = fractions(toSrgb)
    if ((0..8).all { camera[it / 3, it % 3] == if (it % 4 == 0) 1.0 else 0.0 }) return null
    return (SRGB_TO_BT2020 * camera).balanced()
}

/** BT.2020 light in CIE XYZ with D65 as white, which is what ProRes RAW has. */
internal fun toXyz(toBt2020: FloatArray): FloatArray = (BT2020 * matrix(toBt2020)).let { m -> FloatArray(9) { m[it / 3, it % 3].toFloat() } }

/** From XYZ to sensor colours in light of [temperature], between the maker's two measurements. */
private fun fromXyz(lights: List<Calibration>, temperature: Double): Matrix {
    val warm = lights.minBy { kelvin(it.illuminant) }
    val cool = lights.maxBy { kelvin(it.illuminant) }
    val low = kelvin(warm.illuminant).toDouble()
    val high = kelvin(cool.illuminant).toDouble()
    fun fromXyz(light: Calibration) = fractions(light.color).let { m -> light.camera?.let { fractions(it) * m } ?: m }
    val atWarm = fromXyz(warm)
    val atCool = fromXyz(cool)
    val t = temperature.coerceIn(low, high)
    val share = if (high > low) (1 / t - 1 / low) / (1 / high - 1 / low) else 1.0
    return Matrix(DoubleArray(9) { share * atCool[it / 3, it % 3] + (1 - share) * atWarm[it / 3, it % 3] })
}

/**
 * What a grey surface looks like to the sensor in light of [kelvin]; [tint] -50 to 50 makes the picture greener or more
 * magenta, in the steps Lightroom has.
 */
internal fun greyPoint(lights: List<Calibration>, kelvin: Int, tint: Int): DoubleArray {
    val (u, v) = glow(kelvin.toDouble())
    val (u2, v2) = glow(kelvin * 1.001)
    // Across the line of temperatures: greener light has the higher v, and taking it for white makes the picture magenta.
    val step = tint / 3000.0 / hypot(u2 - u, v2 - v)
    return greyPoint(lights, u + (v2 - v) * step, v - (u2 - u) * step, kelvin.toDouble())
}

/** The same in light with this [u] and [v] of CIE 1960, see [lightOf]. */
internal fun greyPoint(lights: List<Calibration>, u: Double, v: Double, kelvin: Double? = null): DoubleArray {
    val sum = 2 * u - 8 * v + 4
    val x = 3 * u / sum
    val y = 2 * v / sum
    val grey = fromXyz(lights, kelvin ?: temperature(x, y)) * doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
    return DoubleArray(3) { grey[it] / grey[1] }
}

/** The light in which a grey surface looks like [neutral], in the u and v of CIE 1960. */
internal fun lightOf(lights: List<Calibration>, neutral: DoubleArray): DoubleArray =
    whiteOf(lights, neutral).second.let { (x, y, z) -> doubleArrayOf(4 * x / (x + 15 * y + 3 * z), 6 * y / (x + 15 * y + 3 * z)) }

/** The colour of a body that glows at [kelvin], in the u and v of CIE 1960, after Krystek (1985). */
internal fun glow(kelvin: Double) = Pair(
    (0.860117757 + 1.54118254e-4 * kelvin + 1.28641212e-7 * kelvin * kelvin) / (1 + 8.42420235e-4 * kelvin + 7.08145163e-7 * kelvin * kelvin),
    (0.317398726 + 4.22806245e-5 * kelvin + 4.20481691e-8 * kelvin * kelvin) / (1 - 2.89741816e-5 * kelvin + 1.61456053e-7 * kelvin * kelvin),
)

/** From the maker's measurements, as the DNG specification describes it (chapter 6). [neutral] is the grey surface. */
internal fun toBt2020(lights: List<Calibration>, neutral: DoubleArray): FloatArray {
    val (sensor, white) = whiteOf(lights, neutral)
    val seen = BRADFORD * DoubleArray(3) { white[it] / white[1] }
    val wanted = BRADFORD * D65
    val adapted = BRADFORD.inverse() * diagonal(DoubleArray(3) { wanted[it] / seen[it] }) * BRADFORD
    return (BT2020.inverse() * adapted * sensor.inverse() * diagonal(neutral)).balanced()
}

/** The temperature of the light in which a grey surface looks like [neutral]. */
internal fun kelvinOf(lights: List<Calibration>, neutral: DoubleArray) = whiteOf(lights, neutral).second.let { temperature(it[0] / it.sum(), it[1] / it.sum()) }

/** From XYZ to sensor colours in the light in which a grey surface looks like [neutral], and that light in XYZ. */
private fun whiteOf(lights: List<Calibration>, neutral: DoubleArray): Pair<Matrix, DoubleArray> {
    // The matrix depends on the light's temperature, which follows from the matrix; this settles within a few rounds.
    var sensor = Matrix(DoubleArray(9))
    var white = D65
    repeat(20) {
        val sum = white.sum()
        sensor = fromXyz(lights, temperature(white[0] / sum, white[1] / sum))
        white = sensor.inverse() * neutral
    }
    return sensor to white
}
