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
    fun `a pause by the owner is replaced by a real reason, any other pause keeps its first`(current: PauseReason, requested: PauseReason) {
        val expected = if (current == PauseReason.OWNER) requested else current
        assertEquals(expected, PauseTransitions.after(current, requested))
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
