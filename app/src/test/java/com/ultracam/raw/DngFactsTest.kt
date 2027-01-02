package com.ultracam.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class DngFactsTest {
    private fun matrix(vararg values: Int) = IntArray(18) { if (it % 2 == 0) values[it / 2] else 10_000 }
    private val daylight = Calibration(21, matrix(7012, 1011, 1619, 2812, 7911, -723, 201, -2911, 10_961), matrix(1, 0, 0, 0, 1, 0, 0, 0, 1))
    private val tungsten = Calibration(17, matrix(8012, 1011, 1619, 2812, 7911, -723, 201, -2911, 10_961), null)

    @Test fun `reads back everything the header says`() {
        for ((arrangement, sensorRows, height) in listOf(Triple(0, 3072, 2296), Triple(3, 3072, 3072), Triple(1, 2552, 2552))) {
            val clip = ClipInfo(4080, height, 60, orientation(270), cfaPattern(arrangement), "Maker", "Model", "2026:12:24 10:00:00", listOf(daylight, tungsten), 14, sensorRows)
            val shading = Shading(17, 13, FloatArray(17 * 13 * 4) { 1 + it / 1000f })
            val about = DngFacts(
                dngHeader(clip, FrameInfo(7, FloatArray(4) { 1024f }, 16383, intArrayOf(500_000, 1_000_000, 1_000_000, 1_000_000, 650_000, 1_000_000), lift = 5.66f, forward = matrix(1, 2, 3, 4, 5, 6, 7, 8, -9), shading = shading, noise = 1.85e-5 to 4.1e-9)),
            )
            assertEquals(listOf(4080, height, 14, 60, 270, 16383), about.run { listOf(width, height, bits, fps, rotation, white) })
            assertArrayEquals(cfaPattern(arrangement), about.cfa)
            assertEquals(1024f, about.black, 0f)
            assertEquals(5.66f, about.lift, 0.005f)
            assertEquals(1.85e-5 to 4.1e-9, about.noise)
            assertArrayEquals(doubleArrayOf(0.5, 1.0, 0.65), about.neutral!!, 0.0)
            assertArrayEquals(matrix(1, 2, 3, 4, 5, 6, 7, 8, -9), about.forward)
            // Sorted by temperature in the file.
            assertEquals(listOf(17, 21), about.calibrations.map { it.illuminant })
            assertArrayEquals(daylight.color, about.calibrations[1].color)
            assertArrayEquals(daylight.camera, about.calibrations[1].camera)
            assertNull(about.calibrations[0].camera)
            assertEquals(listOf(17, 13), listOf(about.shading!!.columns, about.shading.rows))
            assertArrayEquals(shading.gains, about.shading.gains, 0f)
            assertEquals(listOf(sensorRows, cropTop(sensorRows, height)), listOf(about.sensorRows, about.top))
        }
    }

    @Test fun `a frame the camera said nothing about`() {
        val about = DngFacts(dngHeader(ClipInfo(100, 60, 24, 1, cfaPattern(3), "Maker", "Model", "2026:12:24 10:00:00", listOf(daylight)), FrameInfo(0, FloatArray(4) { 64f }, 1023)))
        assertEquals(listOf(0, 60, 0), listOf(about.rotation, about.sensorRows, about.top))
        assertEquals(1f, about.lift, 0f)
        assertNull(about.neutral)
        assertNull(about.forward)
        assertNull(about.noise)
        assertNull(about.shading)
    }

    @Test fun `refuses what isn't one of our headers`() {
        for (bytes in listOf(ByteArray(0), ByteArray(8192), "II*\u0000".toByteArray() + ByteArray(8000) { 0x7f })) assertThrows(IOException::class.java) { DngFacts(bytes) }
    }
}
