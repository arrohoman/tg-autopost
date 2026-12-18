package autopost.core.domain

import java.time.Instant
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountHealthTest {
    private val created = Instant.parse("2026-12-01T10:00:00Z")

    private fun at(text: String) = Instant.parse(text)

    private fun event(type: HealthEventType, time: String) = HealthEvent(type, at(time))

    @Test
    fun `a new account starts at 100 and a clean day cannot pass 100`() {
        assertEquals(100, AccountHealth.score(created, emptyList(), created))
        assertEquals(100, AccountHealth.score(created, emptyList(), at("2026-12-18T10:00:00Z")))
    }

    @Test
    fun `each warning costs its points on the day it happens`() {
        val now = created.plusSeconds(60)
        assertEquals(60, AccountHealth.score(created, listOf(event(HealthEventType.SPAM_LIMIT, "2026-12-01T10:00:30Z")), now))
        assertEquals(80, AccountHealth.score(created, listOf(event(HealthEventType.REMOVED_OR_BANNED, "2026-12-01T10:00:30Z")), now))
        val deletions = List(3) { event(HealthEventType.ADMIN_DELETION, "2026-12-01T10:00:3${it}Z") }
        assertEquals(85, AccountHealth.score(created, deletions, now))
    }

    @Test
    fun `each clean day gives back one point`() {
        val limit = listOf(event(HealthEventType.SPAM_LIMIT, "2026-12-01T10:30:00Z"))
        // Dec 1 had the warning (no bonus); Dec 2 to Dec 11 are ten clean days; Dec 12 is today (no bonus yet).
        assertEquals(70, AccountHealth.score(created, limit, at("2026-12-12T08:00:00Z")))
        assertEquals(71, AccountHealth.score(created, limit, at("2026-12-13T00:00:00Z")))
    }

    @Test
    fun `a day with a warning is not a clean day`() {
        val events = listOf(event(HealthEventType.ADMIN_DELETION, "2026-12-03T12:00:00Z"))
        // Dec 1, 2 clean (+2, capped at 100), Dec 3 -5 = 95, Dec 4 clean = 96, today Dec 5 no bonus.
        assertEquals(96, AccountHealth.score(created, events, at("2026-12-05T09:00:00Z")))
    }

    @Test
    fun `days are UTC days`() {
        val late = event(HealthEventType.SPAM_LIMIT, "2026-12-02T23:59:59Z")
        val early = event(HealthEventType.SPAM_LIMIT, "2026-12-03T00:00:01Z")
        // Different UTC days: the clean day in between does not exist, so both count; 100 -> 60 -> 20.
        assertEquals(20, AccountHealth.score(created, listOf(late, early), at("2026-12-03T00:10:00Z")))
        // Same UTC day, two warnings: 100 - 80 = 20 on the day, and the same total.
        val sameDay =
            listOf(event(HealthEventType.SPAM_LIMIT, "2026-12-03T00:00:01Z"), event(HealthEventType.SPAM_LIMIT, "2026-12-03T23:00:00Z"))
        assertEquals(20, AccountHealth.score(created, sameDay, at("2026-12-03T23:30:00Z")))
    }

    @Test
    fun `the score never goes below zero`() {
        val many = List(5) { event(HealthEventType.SPAM_LIMIT, "2026-12-01T10:0$it:00Z") }
        assertEquals(0, AccountHealth.score(created, many, at("2026-12-01T11:00:00Z")))
        // After a floor of 0, recovery is one point a day.
        assertEquals(2, AccountHealth.score(created, many, at("2026-12-04T00:00:00Z")))
    }

    @Test
    fun `events in the future are ignored and the order of events does not matter`() {
        val a = event(HealthEventType.SPAM_LIMIT, "2026-12-02T10:00:00Z")
        val b = event(HealthEventType.ADMIN_DELETION, "2026-12-02T11:00:00Z")
        val now = at("2026-12-02T12:00:00Z")
        assertEquals(AccountHealth.score(created, listOf(a, b), now), AccountHealth.score(created, listOf(b, a), now))
        val future = event(HealthEventType.SPAM_LIMIT, "2026-12-02T13:00:00Z")
        assertEquals(AccountHealth.score(created, listOf(a, b), now), AccountHealth.score(created, listOf(a, b, future), now))
    }

    @Test
    fun `below 50 pauses, 50 does not`() {
        assertTrue(AccountHealth.isBelowPauseLine(49))
        assertFalse(AccountHealth.isBelowPauseLine(50))
        val twoLimits = List(2) { event(HealthEventType.SPAM_LIMIT, "2026-12-01T10:0$it:00Z") }
        assertTrue(AccountHealth.isBelowPauseLine(AccountHealth.score(created, twoLimits, at("2026-12-01T12:00:00Z"))))
    }

    @Test
    fun `limits and removals pause at once, deletions only through the score`() {
        assertTrue(HealthEventType.SPAM_LIMIT.pausesAccount)
        assertTrue(HealthEventType.REMOVED_OR_BANNED.pausesAccount)
        assertFalse(HealthEventType.ADMIN_DELETION.pausesAccount)
    }

    @Test
    fun `the score always stays between 0 and 100`() {
        val random = Random(42)
        repeat(200) {
            val events = List(random.nextInt(30)) {
                HealthEvent(HealthEventType.entries[random.nextInt(3)], created.plusSeconds(random.nextInt(60 * 86_400).toLong()))
            }
            val score = AccountHealth.score(created, events, created.plusSeconds(random.nextInt(90 * 86_400).toLong()))
            assertTrue(score in 0..100, "score $score")
        }
    }

    @Test
    fun `resume is for people, refused while the score is low and for a conflicting account`() {
        assertEquals(ResumeDecision.NotPaused, ResumeRules.decide(pause = null, score = 100))
        assertEquals(ResumeDecision.Allowed, ResumeRules.decide(PauseReason.WARNING, score = 50))
        assertEquals(ResumeDecision.RefusedLowHealth(49), ResumeRules.decide(PauseReason.OWNER, score = 49))
        // A duplicate or a different user is refused whatever the score, so a clean score cannot hide it.
        for (reason in listOf(PauseReason.DUPLICATE_ACCOUNT, PauseReason.DIFFERENT_USER)) {
            assertEquals(ResumeDecision.RefusedAccountConflict(reason), ResumeRules.decide(reason, score = 100))
        }
    }

    @Test
    fun `up to ten accounts`() {
        assertEquals(10, AccountLimits.MAX_ACCOUNTS)
    }
}
