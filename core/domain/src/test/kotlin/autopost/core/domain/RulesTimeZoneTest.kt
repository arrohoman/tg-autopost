package autopost.core.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hours and days are judged in the destination's own time zone, through daylight-saving changes. */
class RulesTimeZoneTest {
    private val london = ZoneId.of("Europe/London")
    private val dhaka = ZoneId.of("Asia/Dhaka")
    private val newYork = ZoneId.of("America/New_York")

    private fun rules(hours: DailyHours, days: Set<DayOfWeek> = DayOfWeek.entries.toSet()) =
        RulesEngine.resolve(RuleSet(hours = hours, days = days), null)

    private fun at(text: String) = Instant.parse(text)

    @Test
    fun `the same instant is inside the window in one zone and outside in another`() {
        val r = rules(DailyHours.between(LocalTime.of(10, 0), LocalTime.of(21, 0)))
        val instant = at("2026-12-18T04:30:00Z") // 10:30 in Dhaka, 04:30 in London, 23:30 the day before in New York
        assertTrue(r.allowsAt(instant, dhaka))
        assertFalse(r.allowsAt(instant, london))
        assertFalse(r.allowsAt(instant, newYork))
    }

    @Test
    fun `the window end is not included`() {
        val r = rules(DailyHours.between(LocalTime.of(10, 0), LocalTime.of(21, 0)))
        assertTrue(r.allowsAt(at("2026-12-18T20:59:00Z"), london))
        assertFalse(r.allowsAt(at("2026-12-18T21:00:00Z"), london))
    }

    @Test
    fun `spring forward, a window across the missing hour still works`() {
        // London, 29 March 2026: 01:00 GMT jumps to 02:00 BST.
        val r = rules(DailyHours.between(LocalTime.of(0, 30), LocalTime.of(3, 0)))
        assertTrue(r.allowsAt(at("2026-03-29T00:45:00Z"), london)) // 00:45 GMT
        assertTrue(r.allowsAt(at("2026-03-29T01:15:00Z"), london)) // 02:15 BST
        assertFalse(r.allowsAt(at("2026-03-29T02:15:00Z"), london)) // 03:15 BST
    }

    @Test
    fun `spring forward, a window that starts in the missing hour opens when the clock lands`() {
        val r = rules(DailyHours.between(LocalTime.of(1, 30), LocalTime.of(4, 0)))
        // 01:30 does not exist that night; the first allowed moment is 02:00 BST = 01:00 UTC.
        assertEquals(at("2026-03-29T01:30:00Z"), r.nextAllowedAt(at("2026-03-28T23:00:00Z"), london))
        assertTrue(r.allowsAt(at("2026-03-29T01:00:00Z"), london), "02:00 BST is inside 01:30-04:00")
    }

    @Test
    fun `a window entirely inside the missing hour gives nothing that night`() {
        val r = rules(DailyHours.between(LocalTime.of(1, 10), LocalTime.of(1, 50)))
        val next = r.nextAllowedAt(at("2026-03-29T00:00:00Z"), london)
        assertEquals(at("2026-03-30T00:10:00Z"), next, "the next night, 01:10 BST")
    }

    @Test
    fun `fall back, the repeated hour is allowed both times`() {
        // London, 25 October 2026: 02:00 BST goes back to 01:00 GMT, so 01:00-02:00 happens twice.
        val r = rules(DailyHours.between(LocalTime.of(1, 0), LocalTime.of(1, 30)))
        assertTrue(r.allowsAt(at("2026-10-25T00:15:00Z"), london)) // 01:15 BST
        assertTrue(r.allowsAt(at("2026-10-25T01:15:00Z"), london)) // 01:15 GMT
        assertEquals(at("2026-10-25T00:00:00Z"), r.nextAllowedAt(at("2026-10-24T23:30:00Z"), london), "the first of the two")
    }

    @Test
    fun `new york changes on other dates than london`() {
        val r = rules(DailyHours.between(LocalTime.of(9, 0), LocalTime.of(10, 0)))
        // 9 March 2026 is after the US change (8 March) but before the UK one: New York is UTC-4.
        assertTrue(r.allowsAt(at("2026-03-09T13:30:00Z"), newYork))
        assertFalse(r.allowsAt(at("2026-03-09T14:30:00Z"), newYork))
    }

    @Test
    fun `a window past midnight belongs to the day it starts on`() {
        val r = rules(DailyHours.between(LocalTime.of(22, 0), LocalTime.of(2, 0)), days = setOf(DayOfWeek.FRIDAY))
        assertTrue(r.allowsAt(at("2026-12-18T22:30:00Z"), london)) // Friday 22:30
        assertTrue(r.allowsAt(at("2026-12-18T01:00:00Z"), london)) // Friday 01:00
        assertFalse(r.allowsAt(at("2026-12-19T01:00:00Z"), london)) // Saturday 01:00
    }

    @Test
    fun `days are the destination's days`() {
        val r = rules(DailyHours.ALL_DAY, days = setOf(DayOfWeek.FRIDAY))
        val instant = at("2026-12-18T20:00:00Z") // Friday in London, already Saturday 02:00 in Dhaka
        assertTrue(r.allowsAt(instant, london))
        assertFalse(r.allowsAt(instant, dhaka))
    }

    @Test
    fun `rules that never allow anything have no next time`() {
        assertNull(rules(DailyHours.NEVER).nextAllowedAt(at("2026-12-18T00:00:00Z"), london))
        assertNull(rules(DailyHours.ALL_DAY, days = emptySet()).nextAllowedAt(at("2026-12-18T00:00:00Z"), london))
    }

    @Test
    fun `the PC's own time zone never changes an answer`() {
        val r = rules(DailyHours.between(LocalTime.of(10, 0), LocalTime.of(21, 0)), days = setOf(DayOfWeek.FRIDAY))
        val instants = (0 until 48).map { at("2026-12-18T00:00:00Z").plusSeconds(it * 1_800L) }
        fun answers() = instants.map { r.allowsAt(it, dhaka) to r.nextAllowedAt(it, london) }
        val original = TimeZone.getDefault()
        val expected = answers()
        try {
            for (zone in listOf("Pacific/Kiritimati", "America/Adak", "UTC")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                assertEquals(expected, answers(), "answers changed with the PC set to $zone")
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
