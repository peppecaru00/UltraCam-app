package com.ultracam.camera

import com.ultracam.raw.Calibration
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RawColourTest {
    @Test fun `BT2020 becomes ALEXA Wide Gamut and white stays white`() {
        val same = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val matrix = toWideGamut(same)
        // Calculated separately in Python from the primaries of both.
        assertArrayEquals(floatArrayOf(1.0128f, -0.0740f, 0.0612f, -0.0407f, 0.8597f, 0.1810f, -0.0048f, 0.0745f, 0.9303f), matrix, 0.0003f)
        for (row in 0..2) assertEquals(1f, matrix[row * 3] + matrix[row * 3 + 1] + matrix[row * 3 + 2], 1e-6f)
    }

    @Test fun `OPPO's copy of the camera's matrix is read, and refused when it is something else`() {
        fun bytes(vararg values: Float) = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).apply { putInt(0); values.forEach(::putFloat) }.array()
        // From a picture of the phone, whose standard matrix said the same within 5 %.
        val read = oppoMatrix(bytes(1.826f, -0.652f, -0.174f, -0.294f, 1.458f, -0.164f, 0.023f, -0.860f, 1.837f))
        assertEquals(listOf(18_260, -6520, -1740, -2940, 14_580, -1640, 230, -8600, 18_370), read!!.filterIndexed { i, _ -> i % 2 == 0 })
        assertNull(oppoMatrix(bytes()))
        assertNull(oppoMatrix(bytes(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
        assertNull(oppoMatrix(bytes(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f)))
        assertNull(oppoMatrix(ByteArray(39)))
    }

    @Test fun `the forward matrix of a camera with sRGB colours is sRGB itself, for the light of D50`() {
        val matrix = forwardMatrix(IntArray(18) { if (it % 2 == 1) 128 else if (it % 8 == 0) 128 else 0 })
        assertEquals(listOf(4361, 3851, 1431, 2225, 7169, 606, 139, 971, 7142), matrix.filterIndexed { i, _ -> i % 2 == 0 })
    }

    @Test fun `a forward matrix leads back to the colours it was made from`() {
        val camera = oppoMatrix(ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0)
            floatArrayOf(1.826f, -0.652f, -0.174f, -0.294f, 1.458f, -0.164f, 0.023f, -0.860f, 1.837f).forEach(::putFloat)
        }.array())!!
        assertArrayEquals(toBt2020(camera), fromForward(forwardMatrix(camera)), 0.0005f)
    }

    /** A sensor that sees XYZ itself, so that results can be compared with published numbers. */
    private val plain = IntArray(18) { if (it % 2 == 1 || it % 8 == 0) 1 else 0 }.let { listOf(Calibration(21, it, null), Calibration(17, it, null)) }

    @Test fun `grey in the light of a temperature`() {
        // CIE illuminant A, 2856 K.
        assertArrayEquals(doubleArrayOf(1.0985, 1.0, 0.3558), greyPoint(plain, 2856, 0), 0.003)
        // Planck's formula at 6500 K gives x = 0.3135, y = 0.3237.
        assertArrayEquals(doubleArrayOf(0.9685, 1.0, 1.1208), greyPoint(plain, 6500, 0), 0.006)
    }

    @Test fun `tint makes the picture magenta when it is positive`() {
        val grey = greyPoint(plain, 5600, 0)
        val magenta = greyPoint(plain, 5600, 50)
        val green = greyPoint(plain, 5600, -50)
        // Red and blue are divided by these, so less is more.
        assertTrue(magenta[0] < grey[0] && magenta[2] < grey[2])
        assertTrue(green[0] > grey[0] && green[2] > grey[2])
        // 50 steps are 1/60 in the CIE 1960 diagram.
        fun uv(g: DoubleArray) = (g[0] + 15 * g[1] + 3 * g[2]).let { 4 * g[0] / it to 6 * g[1] / it }
        val (u, v) = uv(grey)
        val (u2, v2) = uv(magenta)
        assertEquals(1 / 60.0, kotlin.math.hypot(u2 - u, v2 - v), 1e-4)
        assertTrue(v2 > v)
    }

    /** The 23 mm and the 14 mm lens of the CPH2841, daylight and lamp light. */
    private fun lens(vararg values: Double) = listOf(21, 17).mapIndexed { i, light -> Calibration(light, IntArray(18) { if (it % 2 == 1) 10_000 else (values[i * 9 + it / 2] * 10_000).toInt() }, null) }
    private val main = lens(0.7958, -0.2931, -0.0599, -0.4103, 1.2298, 0.1517, -0.1629, 0.3132, 0.4958, 1.0717, -0.4897, 0.0361, -0.4242, 1.3889, 0.2471, -0.1003, 0.262, 0.6874)
    private val wide = lens(0.7387, -0.2388, -0.0681, -0.4394, 1.2479, 0.1503, -0.1678, 0.3424, 0.4286, 0.9905, -0.3888, 0.0076, -0.4535, 1.4172, 0.261, -0.0864, 0.2818, 0.6377)

    @Test fun `the light one lens sees is what another lens takes for grey`() {
        for (kelvin in listOf(2500, 3600, 5000, 6500, 9000)) {
            val (u, v) = lightOf(main, greyPoint(main, kelvin, 0))
            assertArrayEquals(greyPoint(main, kelvin, 0), greyPoint(main, u, v), 0.004)
            assertArrayEquals(greyPoint(wide, kelvin, 0), greyPoint(wide, u, v), 0.004)
        }
    }

    @Test fun `the colour sensor counts in good light of a lamp's colour`() {
        // What it said in a dark street, and in the dark.
        assertEquals(1.2 / 6.2, sensed(0.3926, 0.4033, 1.2)!!.trust, 0.02)
        assertNull(sensed(Double.NaN, Double.NaN, 0.0))
        assertNull(sensed(0.1008, 0.1531, 0.0))
        assertTrue(sensed(0.3135, 0.3237, 500.0)!!.trust > 0.95)
        // A lawn that fills the view.
        assertEquals(0.0, sensed(0.33, 0.47, 500.0)!!.trust, 0.0)
    }

    @Test fun `the light goes gently to where camera and colour sensor see it`() {
        var seen: Sensed? = null
        val ambient = Ambient { seen }
        ambient.follow(doubleArrayOf(0.20, 0.31), 0)
        assertArrayEquals(doubleArrayOf(0.20, 0.31), ambient.light, 0.0)
        seen = Sensed(0.24, 0.35, 1.0)
        var before = 0.20
        for (i in 1..300) {
            ambient.follow(doubleArrayOf(0.20, 0.31), i * 33_333_333L)
            val now = ambient.light!![0]
            assertTrue(now >= before && now - before < 0.001)
            before = now
        }
        assertArrayEquals(doubleArrayOf(0.22, 0.33), ambient.light, 1e-4)
    }

    @Test fun `the maker's calibration turns daylight's white into white`() {
        assertArrayEquals(
            floatArrayOf(1.6317f, -0.3557f, -0.2759f, -0.6337f, 1.6165f, 0.0171f, 0.0168f, -0.0428f, 1.0260f),
            toBt2020(plain, doubleArrayOf(0.95047, 1.0, 1.08883)), 0.002f,
        )
    }
}
