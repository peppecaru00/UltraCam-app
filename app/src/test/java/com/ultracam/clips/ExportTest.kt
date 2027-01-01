package com.ultracam.clips

import com.ultracam.Curve
import com.ultracam.LOOK_NONE
import com.ultracam.raw.Calibration
import com.ultracam.raw.ClipInfo
import com.ultracam.raw.DngFacts
import com.ultracam.raw.FrameInfo
import com.ultracam.raw.cfaPattern
import com.ultracam.raw.dngHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.util.Calendar

class ExportTest {
    @Test fun `trimming keeps whole frames and never nothing`() {
        assertEquals(0..125, framesOf(null, 126, 30))
        assertEquals(0..125, framesOf(0L..4200L, 126, 30))
        assertEquals(30..59, framesOf(1000L..2000L, 126, 30))
        assertEquals(125..125, framesOf(9000L..9999L, 126, 30))
        assertEquals(30..30, framesOf(1000L..1000L, 126, 30))
        assertEquals(1..2, framesOf(17L..50L, 600, 60))
    }

    @Test fun `the name says what the colours are`() {
        val clip = "UC_20261224_120000.ucraw"
        assertEquals("UC_20261224_120000_Rec709", exportName(clip, ExportSettings()))
        assertEquals("UC_20261224_120000_LogC3", exportName(clip, ExportSettings(look = LOOK_NONE)))
        assertEquals("UC_20261224_120000_OLog2", exportName(clip, ExportSettings(look = LOOK_NONE, curve = Curve.OLOG2)))
        assertEquals("UC_20261224_120000_Kodak-2383-D65-", exportName(clip, ExportSettings(look = "Kodak 2383 (D65)")))
    }

    @Test fun `a log clip's name loses its curve with it`() {
        assertEquals("UC_20261224_120000_Rec709", exportName("UC_20261224_120000_LogC3.mov", ExportSettings()))
        assertEquals("UC_20261224_120000_LogC3", exportName("UC_20261224_120000_LogC3.ucraw", ExportSettings(look = LOOK_NONE)))
    }

    @Test fun `a cut keeps the nearest pictures`() {
        val times = List(120) { it * 1_000_000L / 30 }
        fun kept(cut: Cut) = times.indices.dropWhile { cut.isBefore(times[it]) }.let { left -> left.filterIndexed { done, it -> !cut.isBehind(times[it], done) } }
        assertEquals(times.indices.toList(), kept(Cut(null, 4_000_000, 30)))
        assertEquals(120, Cut(null, 4_000_000, 30).count)
        for (trim in listOf(1000L..2000L, 990L..1010L, 1010L..1990L)) assertEquals(framesOf(trim, 120, 30).toList(), kept(Cut(trim, 4_000_000, 30)))
        assertEquals(30, Cut(1000L..2000L, 4_000_000, 30).count)
        assertEquals(1, Cut(1000L..1001L, 4_000_000, 30).count)
    }

    @Test fun `only our own names have a time`() {
        val at = Calendar.getInstance().apply { timeInMillis = takenMs("UC_20261224_165605_Rec709.mp4")!! }
        assertEquals(listOf(2026, 11, 24, 16, 56, 5), listOf(Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH, Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND).map(at::get))
        assertNull(takenMs("Holiday"))
        assertNull(takenMs("UC_2026"))
    }

    @Test fun `unpacks the pixels of a DNG file`() {
        for (bits in listOf(10, 12, 14, 16)) {
            val values = List(80) { it * 7919 % (1 shl bits) }
            val packed = values.fold(BigInteger.ONE) { all, value -> all.shiftLeft(bits).or(BigInteger.valueOf(value.toLong())) }.toByteArray().let { it.copyOfRange(it.size - 10 * bits, it.size) }
            val header = dngHeader(ClipInfo(20, 4, 24, 1, cfaPattern(0), "M", "M", "2026:12:24 10:00:00", listOf(Calibration(21, IntArray(18) { 1 }, null)), bits), FrameInfo(0, FloatArray(4) { 64f }, 1023))
            val about = DngFacts(header)
            val pixels = unpacked(header + packed, about).asShortBuffer()
            assertEquals(values, List(80) { pixels[it].toInt() and 0xffff })
            assertThrows(IOException::class.java) { unpacked((header + packed).copyOf(header.size + packed.size - 1), about) }
        }
    }
}
