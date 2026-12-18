package autopost.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class DestinationPausesTest {
    private val strongestFirst = listOf(
        DestinationPauseReason.NOT_ALLOWED,
        DestinationPauseReason.NOT_A_MEMBER,
        DestinationPauseReason.REVIEW_DUE,
        DestinationPauseReason.OWNER,
        DestinationPauseReason.AWAITING_PERMISSION,
    )

    @Test
    fun `a running destination takes whatever pause arrives`() {
        DestinationPauseReason.entries.forEach { assertEquals(it, DestinationPauses.after(null, it)) }
    }

    @Test
    fun `for every pair, the more serious reason wins and an equal one keeps what is in place`() {
        for (current in DestinationPauseReason.entries) {
            for (requested in DestinationPauseReason.entries) {
                val expected = if (strongestFirst.indexOf(requested) < strongestFirst.indexOf(current)) requested else current
                assertEquals(expected, DestinationPauses.after(current, requested), "$current then $requested")
            }
        }
    }
}
