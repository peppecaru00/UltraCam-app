package com.ultracam.ui

import com.ultracam.FrameSize
import com.ultracam.Spot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValuesTest {
    private val shutterRange = 60_000L..1_000_000_000L

    @Test
    fun `shutter ring marks 180 degrees for every frame rate and never exceeds the frame time`() {
        for (fps in listOf(24, 25, 30, 60, 120)) {
            val stops = shutterStops(shutterRange, fps)
            val marked = stops.single { it.main }
            assertEquals("180°", marked.label)
            assertEquals(180.0, shutterAngle(marked.value.toLong(), fps), 0.01)
            assertEquals(360.0, shutterAngle(stops.first().value.toLong(), fps), 0.01)
            assertTrue(stops.zipWithNext().all { (a, b) -> a.value > b.value })
        }
    }

    @Test
    fun `iso ring covers exactly the sensor range`() {
        val stops = isoStops(55..6000)
        assertEquals(55.0, stops.first().value, 0.0)
        assertEquals(6000.0, stops.last().value, 0.0)
        assertTrue(stops.any { it.label == "400" })
        val marked = isoStops(100..25_600, listOf(800, 2000))
        assertEquals(listOf(100, 200, 400, 640, 800, 1250, 1600, 2000, 2500, 3200, 5000, 6400, 10_000, 12_800, 20_000, 25_600).map { "$it" }, marked.map { it.label })
        assertEquals(listOf("25600", "36400"), isoStops(100..36_400).takeLast(2).map { it.label })
        assertEquals(listOf("800", "2000"), marked.filter { it.best }.map { it.label })
        // The smooth one marks them too, and every third click is a whole stop.
        val smooth = isoStops(100..25_600, listOf(800, 2000), smooth = true)
        assertEquals(listOf(100, 200, 400, 800, 1600, 3200, 6400, 12_800, 25_600).map { "$it" }, smooth.filterIndexed { i, _ -> i % 3 == 0 }.map { it.label })
        assertEquals(listOf(800.0, 2000.0), smooth.filter { it.best }.map { it.value })
    }

    @Test
    fun `focus ring runs from nearest to infinity`() {
        val stops = focusStops(12.5f)
        assertEquals(12.5, stops.first().value, 0.0)
        assertEquals(Stop(0.0, "∞"), stops.last())
        assertTrue(stops.zipWithNext().all { (a, b) -> a.value > b.value })
    }

    @Test
    fun `the zoom has every lens at its number and even clicks between`() {
        val stops = zoomStops(listOf(69, 14, 230, 23), 460)
        assertEquals(listOf(14, 23, 69, 230), stops.filter { it.main }.map { it.value.toInt() })
        assertEquals(listOf("14", "18", "23", "35", "50", "69", "100", "150", "230", "300", "460"), stops.mapNotNull { it.label })
        assertTrue(stops.zipWithNext().all { (a, b) -> b.value / a.value in 1.05..1.1 })
        assertEquals(listOf(24.0, 48.0), zoomStops(listOf(24), 48).run { listOf(first().value, last().value) })
    }

    @Test
    fun `position and value are inverse`() {
        for (stops in listOf(zoomStops(listOf(14, 23, 69, 230), 460), focusStops(10f), isoStops(50..12800), shutterStops(shutterRange, 25))) {
            for (position in listOf(0f, 0.4f, 3f, 7.25f, stops.lastIndex.toFloat())) {
                assertEquals(position, positionOf(valueAt(position, stops), stops), 0.001f)
            }
        }
        assertEquals(0f, positionOf(99.0, focusStops(10f)), 0f)
        assertEquals(0f, positionOf(1.0, isoStops(50..100)), 0f)
    }

    @Test
    fun `values read as a filmmaker writes them`() {
        assertEquals("1/50", formatShutter(20_000_000))
        assertEquals("172.8°", formatAngle(shutterAngle(20_000_000, 24)))
        assertEquals("180°", formatAngle(shutterAngle(20_833_333, 24)))
        assertEquals("∞", formatFocus(0f))
        assertEquals("0.45 m", formatFocus(1 / 0.45f))
        assertEquals("2.3 m", formatFocus(1 / 2.27f))
        assertEquals("2.27 m", formatFocus(1 / 2.27f, fine = true))
        assertEquals("00:09", formatTimer(9_900))
        assertEquals("1:00:05", formatTimer(3_605_000))
        assertEquals("4K", formatSize(FrameSize(3840, 2160)))
        assertEquals("4096 × 2304", formatSize(FrameSize(4096, 2304)))
        assertEquals(listOf("Open gate", "Open gate"), listOf(formatSize(FrameSize(4096, 3072)), shortSize(FrameSize(4080, 3064))))
        for (tall in listOf(FrameSize(4080, 2552), FrameSize(4096, 2560))) {
            assertEquals(listOf("DCG tall", "DCG tall"), listOf(formatSize(tall), shortSize(tall)))
        }
        assertEquals("1920 × 1200", formatSize(FrameSize(1920, 1200)))
        assertEquals("4K", shortSize(FrameSize(4096, 2304)))
        assertEquals("1080p", shortSize(FrameSize(1920, 1080)))
    }

    @Test
    fun `kelvin ring clicks every 100 and engraves film's two temperatures`() {
        val stops = kelvinStops(2350..10050)
        assertEquals(listOf(2400.0, 2500.0, 10000.0), listOf(stops[0].value, stops[1].value, stops.last().value))
        assertEquals(listOf("3200", "5600"), stops.filter { it.main }.map { it.label })
        assertEquals(listOf(-50.0, 0.0, 50.0), listOf(TINT_STOPS.first(), TINT_STOPS.single { it.main }, TINT_STOPS.last()).map { it.value })
    }

    @Test
    fun `stops of light are signed and never minus zero`() {
        assertEquals(
            listOf("+1.3", "−0.7", "0.0", "0.0", "+10.0", "−3.0"),
            listOf(1.3333f, -0.6667f, 0f, -0.04f, 10f, -3f).map(::formatStops),
        )
        assertEquals(listOf("+5", "0", "−5"), listOf(5, 0, -5).map(::signed))
    }

    @Test
    fun `exposure turns in thirds and comes back to exactly zero`() {
        val range = -2f..2f
        assertEquals(1 / 3f, turnedEv(0f, 1, range), 0f)
        assertEquals(0f, turnedEv(turnedEv(0f, 4, range), -4, range), 0f)
        assertEquals(2f, turnedEv(1.6667f, 5, range), 0f)
        assertEquals(-2f, turnedEv(0f, -50, range), 0f)
    }

    @Test
    fun `ISO is set in steps too small to see`() {
        assertEquals(listOf(100, 105, 400, 440, 4990, 5100), listOf(101.0, 104.0, 399.0, 437.0, 4994.0, 5060.0).map(::roundIso))
    }

    @Test
    fun `a touch becomes a spot inside the picture`() {
        assertEquals(Spot(0.25f, 0.5f), spotAt(100f, 400f, 400f, 800f))
        assertEquals(Spot(1f, 0f), spotAt(410f, -5f, 400f, 800f))
    }

    @Test
    fun `sound trace is flat in silence and full at clipping`() {
        assertEquals(0f, soundLevel(0f), 0f)
        assertEquals(0f, soundLevel(0.001f), 0f)
        assertEquals(1f, soundLevel(1f), 0f)
    }

    @Test
    fun `phone rotation has hysteresis and wraps`() {
        assertEquals(0, quarterTurn(0, 55))
        assertEquals(90, quarterTurn(0, 65))
        assertEquals(90, quarterTurn(90, 35))
        assertEquals(0, quarterTurn(90, 25))
        assertEquals(270, quarterTurn(0, 295))
        assertEquals(0, quarterTurn(270, 340))
        assertEquals(0, quarterTurn(0, 310))
        assertEquals(-90f, turnBetween(0f, 270f), 0f)
    }
}
