package com.ultracam.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
