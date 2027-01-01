package com.ultracam.ui

import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.clips.ExportSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportTest {
    @Test
    fun `whatever is chosen, H264 has a look and the curve is one to choose from`() {
        for (codec in listOf(Codec.RAW, Codec.APV, Codec.HEVC10, Codec.H264)) for (curve in Curve.entries - Curve.REC709) for (look in listOf(LOOK_NONE, LOOK_REC709, "Film")) {
            val settled = ExportSettings(codec, curve = curve, look = look, ev = 1f, kelvin = 4000).settled()
            assertEquals(codec, settled.codec)
            if (codec == Codec.H264) assertTrue(settled.look != LOOK_NONE)
            assertEquals(codec != Codec.RAW && settled.look == LOOK_NONE, settled.curve in curvesFor(settled))
            assertEquals(settled, settled.settled())
        }
        val allowed = ExportSettings(Codec.APV, curve = Curve.LOGC3, look = LOOK_NONE)
        assertEquals(allowed, allowed.settled())
    }

    @Test
    fun `a log clip always gets a look and never becomes RAW`() {
        for (codec in listOf(Codec.RAW, Codec.APV, Codec.H264)) for (last in listOf(LOOK_NONE, LOOK_REC709, "Film")) for (shown in listOf(null, LOOK_NONE, "Mine")) {
            val settings = ExportSettings(codec, look = last).forLog(shown)
            assertEquals(if (codec == Codec.RAW) Codec.HEVC10 else codec, settings.codec)
            assertEquals(if (shown == "Mine") shown else if (last == LOOK_NONE) LOOK_REC709 else last, settings.look)
        }
    }

    @Test
    fun `trimming keeps the start before the end`() {
        assertEquals(2_000L..10_000L, trimmed(null, 10_000, start = 2_000))
        assertEquals(2_000L..6_000L, trimmed(2_000L..10_000L, 10_000, end = 6_000))
        assertEquals(7_000L..10_000L, trimmed(2_000L..6_000L, 10_000, start = 7_000))
        assertEquals(0L..1_000L, trimmed(2_000L..6_000L, 10_000, end = 1_000))
    }

    @Test
    fun `a trim that cuts nothing or everything is none`() {
        assertNull(trimmed(null, 10_000, start = 0))
        assertNull(trimmed(2_000L..10_000L, 10_000, start = 0))
        assertNull(trimmed(null, 10_000, start = 10_000))
        assertNull(trimmed(null, 10_000, end = 0))
    }
}
