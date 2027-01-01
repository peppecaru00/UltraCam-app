package com.ultracam.look

import com.ultracam.camera.code
import com.ultracam.Curve
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.math.pow
import kotlin.system.measureTimeMillis

class LooksTest {
    private fun parse(text: String) = parseCube(text.toByteArray())
    private fun problem(text: String) = assertThrows(IOException::class.java) { parse(text) }.message!!

    /** The smallest cube that changes nothing, red changing fastest. */
    private val points = (0..7).joinToString("\n") { "${it % 2} ${it / 2 % 2} ${it / 4}" }
    private val identity = (0..7).flatMap { listOf(it % 2f, (it / 2 % 2).toFloat(), (it / 4).toFloat()) }.toFloatArray()

    @Test
    fun `reads a cube in file order`() {
        val lut = parse("TITLE \"0.5 of LUT_3D_SIZE\"\nLUT_3D_SIZE 2\n$points\n")
        assertEquals(0, lut.shaper.size)
        assertEquals(2, lut.grid.size)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), lut.grid.from, 0f)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), lut.grid.to, 0f)
        assertArrayEquals(identity, lut.entries, 0f)
    }

    @Test
    fun `takes what real files contain`() {
        val rows = points.lines().joinToString("\r\n\r\n# between\r\n") { "  \t$it  " }
        val lut = parse("\uFEFF# comment\r\n\r\n  LUT_3D_SIZE\t2 \r\nSOMETHING_ELSE 5\r\nDOMAIN_MIN -0.1 0 0.1\r\nDOMAIN_MAX 1 2 3e0\r\n$rows")
        assertArrayEquals(identity, lut.entries, 0f)
        assertArrayEquals(floatArrayOf(-0.1f, 0f, 0.1f), lut.grid.from, 0f)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), lut.grid.to, 0f)
        // Line ends of old Macs.
        assertArrayEquals(identity, parse("# comment\rLUT_3D_SIZE 2\r${points.replace('\n', '\r')}").entries, 0f)
    }

    @Test
    fun `numbers are read as Kotlin reads them`() {
        val numbers = listOf(
            "0.123456789", "-0.000001", "1.5e-3", "+2E+2", ".5", "5.", "1e-60", "0.100000000000000000000000001", "12345678901234567890123", "-0", "0.0000000000000000000000012", "65504",
        )
        for (n in numbers) assertEquals(n, n.toFloat(), parse("LUT_1D_SIZE 2\n$n 0 0\n1 1 1").entries[0], Math.ulp(n.toFloat()))
    }

    @Test
    fun `reads curves, alone and in front of a cube`() {
        val alone = parse("LUT_1D_SIZE 3\nDOMAIN_MAX 2 2 2\n0 0 0\n.5 .6 .7\n1 1 1")
        assertEquals(3, alone.shaper.size)
        assertEquals(0, alone.grid.size)
        assertArrayEquals(floatArrayOf(2f, 2f, 2f), alone.shaper.to, 0f)

        val both = parse("LUT_1D_SIZE 2\nLUT_1D_INPUT_RANGE -0.5 1.5\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 4\n9 9 9\n8 8 8\n$points")
        assertEquals(2, both.shaper.size)
        assertEquals(2, both.grid.size)
        assertArrayEquals(floatArrayOf(-0.5f, -0.5f, -0.5f), both.shaper.from, 0f)
        assertArrayEquals(floatArrayOf(1.5f, 1.5f, 1.5f), both.shaper.to, 0f)
        assertArrayEquals(floatArrayOf(4f, 4f, 4f), both.grid.to, 0f)
        assertArrayEquals(floatArrayOf(9f, 9f, 9f, 8f, 8f, 8f) + identity, both.entries, 0f)
    }

    @Test
    fun `says what is wrong with a file`() {
        val notALut = "This file isn't a .cube LUT."
        assertEquals(notALut, problem(""))
        assertEquals(notALut, problem("Dear diary,\n1 2 3"))
        assertEquals(notALut, problem("LUT_3D_SIZE 1\n1 1 1"))
        assertEquals(notALut, problem("LUT_3D_SIZE 2.5\n$points"))
        assertEquals(notALut, assertThrows(IOException::class.java) { parseCube(ByteArray(5000) { (it * 7919 shr 3).toByte() }) }.message)
        assertEquals("This LUT is damaged: it has 7 colours instead of 8.", problem("LUT_3D_SIZE 2\n" + points.substringBeforeLast('\n')))
        assertEquals("This LUT is damaged: it has 9 colours instead of 8.", problem("LUT_3D_SIZE 2\n$points\n1 1 1"))
        assertEquals("This LUT is damaged: it has 0 colours instead of 8.", problem("LUT_3D_SIZE 2\n"))
        assertEquals("This LUT is too big: 129 points per colour instead of at most 65.", problem("LUT_3D_SIZE 129\n"))
        for (bad in listOf("nan 0 0", "0 NaN 0", "-inf 0 0", "0 1e99 0", "0 0", "0 0 -", "0 0 1.2.3", "0 0 1e", "0,5 0,5 0,5", "0 0 x")) {
            assertEquals(bad, "This LUT is damaged: line 3 isn't made of numbers.", problem("LUT_3D_SIZE 2\n0 0 0\n$bad\n$points"))
        }
        assertEquals("This LUT is damaged: its input range is empty.", problem("LUT_3D_SIZE 2\nDOMAIN_MAX 0 1 1\n$points"))
    }

    @Test
    fun `the largest cube is read fast`() {
        val text = "LUT_3D_SIZE 65\n" + (0 until 65 * 65 * 65).joinToString("\n") { "0.123456 0.${100000 + it} -0.000001" }
        val bytes = text.toByteArray()
        assertEquals(0.374624f, parseCube(bytes).entries[274624 * 3 + 1], 1e-6f)
        val ms = measureTimeMillis { parseCube(bytes) }
        assertTrue("$ms ms", ms < 1000)
    }

    @Test
    fun `names are the file's without what settings can't hold`() {
        assertEquals("Film", lutName("Film.cube", emptyList()))
        assertEquals("Film", lutName("Film.CUBE", emptyList()))
        assertEquals("My.film v1.2", lutName("My.film v1.2.cube", emptyList()))
        assertEquals("a b c d", lutName("a; b,c/\r\n d.cube", emptyList()))
        assertEquals("LUT", lutName(".cube", emptyList()))
        assertEquals("LUT", lutName(" ; ", emptyList()))
        assertEquals("Rec.709 2", lutName("Rec.709.cube", emptyList()))
        assertEquals("rec.709 2", lutName("rec.709.cube", emptyList()))
        assertEquals("Film 3", lutName("Film.cube", listOf("Film", "Film 2")))
        assertEquals("x".repeat(59), lutName("x".repeat(59) + "😀.cube", emptyList()))
    }

    @Test
    fun `a LUT is for the one log curve that it names`() {
        fun named(name: String, vararg notes: String) = curveNamed(listOf(name) + notes)
        // Names of real files.
        for (name in listOf("ARRI LogC to Linear.cube", "AlexaV3_K1S1_LogC2Video_Rec709_EE.cube", "ARRI_LogC3_to_Rec709_Alexa35.cube", "Film Log C3", "3D LogC3 look")) assertEquals(name, Curve.LOGC3, named(name))
        for (name in listOf("O-Log2 to Rec709.cube", "OPPO_OLog2_709.cube", "film o_log_2")) assertEquals(name, Curve.OLOG2, named(name))
        for (name in listOf("ALog to ARRI Log C.cube", "ARRI_LogC4-to-Gamma24.cube", "SLog3SGamut3.CineToSLog2-709.cube", "FLog2C_to_ETERNA_VLog.cube", "V-Log to V-709.cube", "DJI_X7_DLOG2Rec709.cube", "C-Log3", "RWG_Log3G10_to_REC709")) {
            assertEquals(name, Curve.REC709, named(name))
        }
        // They don't say what goes in, or only what comes out.
        for (name in listOf("Teal & Orange.cube", "AnalogColor", "Analog Cinema", "Rec709 to LogC3.cube", "Eterna A7s3 Sl2sg3c.cube", "Linear_to_O-Log2", "OLog film")) assertNull(name, named(name))
        // The notes know it, or they say something else than the name.
        assertEquals(Curve.LOGC3, named("K1S1.cube", "TITLE \"AlexaV3 K1S1 LogC to Video Rec709\""))
        assertNull(named("ARRI_LogC2Video_Classic709_VLog.cube", "#LUMIXPHOTOSTYLE VLOG"))
        assertEquals(listOf("TITLE \"A LogC\"", "# b"), notes("TITLE \"A LogC\"\r\n  # b\rLUT_3D_SIZE 2\n0 0 0".toByteArray()))
    }

    @Test
    fun `the curve of a LUT is kept with its file`() {
        val files = arrayOf(lutFile("b", Curve.OLOG2), lutFile("B 2", Curve.LOGC3), lutFile("a", null), "part", "Old LogC3.lut", "V-Log.lut")
        assertEquals(listOf("a" to null, "b" to Curve.OLOG2, "B 2" to Curve.LOGC3, "Old LogC3" to Curve.LOGC3, "V-Log" to Curve.REC709), lutsIn(files).toList())
    }

    @Test
    fun `colours go through a LUT in the order red, green, blue`() {
        fun through(lut: Cube, r: Float, g: Float, b: Float) = colourOf(floatArrayOf(r, g, b), lut.shaper, lut.grid, lut.entries)
        val same = parse("LUT_3D_SIZE 2\n$points\n")
        assertArrayEquals(floatArrayOf(0.2f, 0.7f, 0.4f), through(same, 0.2f, 0.7f, 0.4f), 1e-6f)
        // Red becomes green, green blue and blue red.
        val turned = parse("LUT_3D_SIZE 2\n" + (0..7).joinToString("\n") { "${it / 4} ${it % 2} ${it / 2 % 2}" })
        assertArrayEquals(floatArrayOf(0.4f, 0.2f, 0.7f), through(turned, 0.2f, 0.7f, 0.4f), 1e-6f)
        val curve = parse("LUT_1D_SIZE 3\n0 0 0\n0.25 0.5 1\n1 1 1\n")
        assertArrayEquals(floatArrayOf(0.125f, 0.75f, 1f), through(curve, 0.25f, 0.75f, 0.5f), 1e-6f)
        // What is outside of a LUT gets its nearest colour.
        assertArrayEquals(floatArrayOf(0f, 1f, 0.5f), through(same, -1f, 3f, 0.5f), 1e-6f)
    }

    @Test
    fun `the Rec 709 table has white and grey where the look has them`() {
        val table = greyLine(com.ultracam.Curve.LOGC3)
        // Middle grey, 18 %, is at code 0.391 in LogC3.
        assertEquals(com.ultracam.camera.rec709(0.18).toFloat(), table(0.391f), 0.004f)
        assertTrue(table(0f) < 0.02f && table(1f) > 0.99f)
    }

    /** What the table makes of a grey with this code, between its points as the graphics chip does it. */
    private fun greyLine(curve: com.ultracam.Curve): (Float) -> Float {
        val table = rec709Table(curve)
        return { code ->
            val at = code * (TABLE_POINTS - 1)
            val below = at.toInt().coerceAtMost(TABLE_POINTS - 2)
            fun entry(i: Int) = table[i * (1 + TABLE_POINTS + TABLE_POINTS * TABLE_POINTS) * 4 + 1]
            entry(below) + (entry(below + 1) - entry(below)) * (at - below)
        }
    }

    @Test fun `the scale of false colour counts stops from middle grey`() {
        for (log in LOGS) for (stops in listOf(-6, 0, 1, 5)) assertEquals(stops.toDouble(), log.stops(log.code(0.18 * 2.0.pow(stops))), 1e-4)
    }
}
