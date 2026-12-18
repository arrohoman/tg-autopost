package autopost.core.domain

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountStatusTest {
    @Test
    fun `every status has an entry and the auth statuses match the sign-in names`() {
        assertEquals(AccountStatus.entries.toSet(), AccountStatusTransitions.allowed.keys)
        for (auth in AccountAuthStatus.entries) assertEquals(auth.name, AccountStatusTransitions.parse(auth.name)?.name)
        assertNull(AccountStatusTransitions.parse("SOMETHING_ELSE"))
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("allStatusPairs")
    fun `each pair is allowed or refused exactly as the table says`(from: AccountStatus, to: AccountStatus) {
        val expected = from == to || (from != AccountStatus.REMOVED && to != AccountStatus.NEW)
        assertEquals(expected, AccountStatusTransitions.isAllowed(from, to), "$from -> $to")
    }

    @Test
    fun `removed is final and nothing goes back to new`() {
        AccountStatus.entries.filter {
            it != AccountStatus.REMOVED
        }.forEach { assertFalse(AccountStatusTransitions.isAllowed(AccountStatus.REMOVED, it)) }
        AccountStatus.entries.filter {
            it != AccountStatus.NEW
        }.forEach { assertFalse(AccountStatusTransitions.isAllowed(it, AccountStatus.NEW)) }
        assertTrue(AccountStatusTransitions.isAllowed(AccountStatus.READY, AccountStatus.REMOVED))
    }

    @ParameterizedTest(name = "paused as {0}, now asked {1}")
    @MethodSource("allReasonPairs")
    fun `the stronger reason wins and the first stays on a tie`(current: PauseReason, requested: PauseReason) {
        val expected = if (PauseTransitions.strength(requested) > PauseTransitions.strength(current)) requested else current
        assertEquals(expected, PauseTransitions.after(current, requested))
    }

    @Test
    fun `the order is owner, session, health, warning, then wrong account`() {
        val order = listOf(
            PauseReason.OWNER,
            PauseReason.SESSION_ENDED,
            PauseReason.LOW_HEALTH,
            PauseReason.WARNING,
        )
        assertEquals(order, order.sortedBy { PauseTransitions.strength(it) })
        assertTrue(PauseTransitions.strength(PauseReason.WARNING) < PauseTransitions.strength(PauseReason.DUPLICATE_ACCOUNT))
        assertEquals(PauseTransitions.strength(PauseReason.DUPLICATE_ACCOUNT), PauseTransitions.strength(PauseReason.DIFFERENT_USER))
        assertEquals(
            setOf(PauseReason.DUPLICATE_ACCOUNT, PauseReason.DIFFERENT_USER),
            PauseReason.entries.filter(PauseTransitions::isAccountConflict).toSet(),
        )
    }

    @Test
    fun `a running account takes the requested reason`() {
        PauseReason.entries.forEach { assertEquals(it, PauseTransitions.after(null, it)) }
    }

    companion object {
        @JvmStatic
        fun allStatusPairs(): List<Arguments> = AccountStatus.entries.flatMap { a -> AccountStatus.entries.map { b -> Arguments.of(a, b) } }

        @JvmStatic
        fun allReasonPairs(): List<Arguments> = PauseReason.entries.flatMap { a -> PauseReason.entries.map { b -> Arguments.of(a, b) } }
    }
}
