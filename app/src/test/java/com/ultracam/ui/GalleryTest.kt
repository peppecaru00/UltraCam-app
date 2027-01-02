package com.ultracam.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class GalleryTest {
    private val rome = ZoneId.of("Europe/Rome")

    @Test
    fun `days start at midnight where the person is and stay newest first`() {
        val times = listOf("2026-12-24T00:30", "2026-12-23T23:59", "2026-12-23T00:00", "2026-12-21T12:00")
            .map { ZonedDateTime.parse("$it+01:00[Europe/Rome]").toInstant().toEpochMilli() }
        val days = byDay(times, rome) { it }
        assertEquals(listOf(24, 23, 21).map { LocalDate.of(2026, 12, it) }, days.keys.toList())
        assertEquals(listOf(times[1], times[2]), days[LocalDate.of(2026, 12, 23)])
    }

    @Test
    fun `after deleting comes the next clip, at the end the one before`() {
        val clips = listOf("a", "b", "c", "d")
        assertEquals("c", neighbour(clips, "b", setOf("b")))
        assertEquals("d", neighbour(clips, "b", setOf("b", "c")))
        assertEquals("c", neighbour(clips, "d", setOf("d")))
        assertEquals("a", neighbour(clips, "d", setOf("b", "c", "d")))
        assertEquals("b", neighbour(clips, "b", emptySet()))
        assertNull(neighbour(clips, "a", clips.toSet()))
    }

    @Test
    fun `a clip's place in the grid counts the title of every day`() {
        val days = mapOf(LocalDate.of(2026, 12, 24) to listOf("a", "b"), LocalDate.of(2026, 12, 23) to listOf("c"))
        assertEquals(listOf(1, 2, 4), listOf("a", "b", "c").map { cellOf(it, days, before = 0) })
        assertEquals(5, cellOf("c", days, before = 1))
        assertNull(cellOf("d", days, before = 0))
    }

    @Test
    fun `a pinch goes through the sizes of the cells and nothing jumps`() {
        val widths = listOf(80f, 110f, 170f, 350f)
        assertEquals(2 to 1.1f, pinchedCells(2, 1.1f, widths))
        for (zoom in listOf(0.2f, 0.5f, 0.8f, 1.3f, 1.6f, 4f)) {
            val (size, left) = pinchedCells(2, zoom, widths)
            assertEquals(zoom * widths[2], widths[size] * left, 0.01f)
            assertEquals(size, pinchedCells(size, left, widths).first)
        }
        assertEquals(0, pinchedCells(2, 0.05f, widths).first)
        assertEquals(3, pinchedCells(2, 9f, widths).first)
    }

    @Test
    fun `a pinch is free up to the limit and gives way less beyond it`() {
        assertEquals(1f, pinched(1f, 5f))
        assertEquals(3.7f, pinched(3.7f, 5f))
        assertEquals(5f, pinched(5f, 5f))
        assertTrue(pinched(10f, 5f) in 5f..7f)
        assertTrue(pinched(0.5f, 5f) in 0.7f..1f)
    }
}
