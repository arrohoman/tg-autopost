package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PinRulesTest {
    @Test
    fun `accepts a reasonable pin`() {
        assertNull(PinRules.validate("482913"))
        assertNull(PinRules.validate("482913482913"))
    }

    @Test
    fun `refuses bad pins with the reason`() {
        assertEquals(PinProblem.NOT_DIGITS, PinRules.validate(""))
        assertEquals(PinProblem.NOT_DIGITS, PinRules.validate("12a456"))
        assertEquals(PinProblem.NOT_DIGITS, PinRules.validate("１２３４５６")) // full-width digits
        assertEquals(PinProblem.TOO_SHORT, PinRules.validate("48291"))
        assertEquals(PinProblem.TOO_LONG, PinRules.validate("4829134829134"))
        assertEquals(PinProblem.TOO_SIMPLE, PinRules.validate("000000"))
        assertEquals(PinProblem.TOO_SIMPLE, PinRules.validate("123456"))
        assertEquals(PinProblem.TOO_SIMPLE, PinRules.validate("987654"))
    }

    @Test
    fun `no wait for the free attempts`() {
        val t = Instant.parse("2026-12-18T10:00:00Z")
        for (n in 0..PinRules.FREE_ATTEMPTS) assertNull(PinRules.lockedUntil(n, t))
    }

    @Test
    fun `wait doubles after the free attempts and is capped`() {
        val t = Instant.parse("2026-12-18T10:00:00Z")
        assertEquals(t.plusSeconds(30), PinRules.lockedUntil(5, t))
        assertEquals(t.plusSeconds(60), PinRules.lockedUntil(6, t))
        assertEquals(t.plusSeconds(120), PinRules.lockedUntil(7, t))
        assertEquals(t.plus(Duration.ofHours(1)), PinRules.lockedUntil(20, t))
        assertEquals(t.plus(Duration.ofHours(1)), PinRules.lockedUntil(Int.MAX_VALUE, t))
    }
}
