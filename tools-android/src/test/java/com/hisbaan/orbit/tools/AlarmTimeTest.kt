package com.hisbaan.orbit.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmTimeTest {
    private val toronto = ZoneId.of("America/Toronto")

    /** Monday 14 Dec 2026 at [hour]:[minute]. */
    private fun at(hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 12, 14, hour, minute, 0, 0, toronto)

    private fun resolve(hour: Int, minute: Int, period: String?, now: ZonedDateTime) =
        AlarmTime.resolve(hour, minute, period, now)

    @Test
    fun `without a period the next of AM and PM is chosen`() {
        // Late evening: "7" is tomorrow morning.
        val night = resolve(7, 0, null, at(23))
        assertEquals(at(7).plusDays(1), night.at)
        assertTrue(night.guessed)
        // Afternoon: "7" is this evening.
        assertEquals(at(19), resolve(7, 0, null, at(14)).at)
        // Early morning: "7" is in an hour, not tonight.
        assertEquals(at(7), resolve(7, 0, null, at(6)).at)
        // Just after 7:30 AM: "7 30" is this evening.
        assertEquals(at(19, 30), resolve(7, 30, null, at(7, 31)).at)
    }

    @Test
    fun `twelve without a period is noon or midnight, whichever is next`() {
        assertEquals(at(12), resolve(12, 0, null, at(9)).at)
        assertEquals(at(0).plusDays(1), resolve(12, 30, null, at(13)).at.withMinute(0))
    }

    @Test
    fun `a period fixes the half of the day`() {
        val am = resolve(7, 0, "am", at(14))
        assertEquals(at(7).plusDays(1), am.at)
        assertFalse(am.guessed)
        assertEquals(at(19), resolve(7, 0, "pm", at(14)).at)
        assertEquals(at(19).plusDays(1), resolve(7, 0, "pm", at(20)).at)
        assertEquals(at(0).plusDays(1), resolve(12, 0, "am", at(14)).at)
        assertEquals(at(12).plusDays(1), resolve(12, 0, "pm", at(14)).at)
    }

    @Test
    fun `a 24-hour time is taken as given`() {
        val evening = resolve(19, 0, null, at(8))
        assertEquals(at(19), evening.at)
        assertFalse(evening.guessed)
        assertEquals(at(0).plusDays(1), resolve(0, 0, null, at(8)).at)
        // A stray period doesn't move a 24-hour time.
        assertEquals(at(19), resolve(19, 0, "am", at(8)).at)
    }

    @Test
    fun `the time it is now means tomorrow`() {
        assertEquals(at(9).plusDays(1), resolve(9, 0, "am", at(9)).at)
    }

    @Test
    fun `describes the day and how long until it goes off`() {
        assertEquals(
            "7:00 AM tomorrow (Tuesday), in 8 hours 20 minutes",
            AlarmTime.describe(at(7).plusDays(1), at(22, 40)),
        )
        assertEquals("7:30 PM today, in 1 hour", AlarmTime.describe(at(19, 30), at(18, 30)))
        assertEquals("6:05 AM today, in 5 minutes", AlarmTime.describe(at(6, 5), at(6)))
    }
}
