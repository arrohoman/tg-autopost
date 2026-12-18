package autopost.core.domain

import java.time.Duration
import java.time.Instant

/** Why a new app PIN was refused. */
enum class PinProblem {
    NOT_DIGITS,
    TOO_SHORT,
    TOO_LONG,
    TOO_SIMPLE,
}

/** Rules for the app PIN lock. */
object PinRules {
    const val MIN_LENGTH: Int = 6
    const val MAX_LENGTH: Int = 12

    /** Wrong tries allowed before the lock starts making the person wait. */
    const val FREE_ATTEMPTS: Int = 4
    val FIRST_LOCKOUT: Duration = Duration.ofSeconds(30)
    val MAX_LOCKOUT: Duration = Duration.ofHours(1)

    fun validate(pin: String): PinProblem? = when {
        pin.isEmpty() || !pin.all { it in '0'..'9' } -> PinProblem.NOT_DIGITS
        pin.length < MIN_LENGTH -> PinProblem.TOO_SHORT
        pin.length > MAX_LENGTH -> PinProblem.TOO_LONG
        isTooSimple(pin) -> PinProblem.TOO_SIMPLE
        else -> null
    }

    /**
     * When the lock opens again after [failedAttempts] wrong tries in a row, or null if no wait.
     * The wait doubles with each wrong try after the free ones, up to [MAX_LOCKOUT].
     */
    fun lockedUntil(failedAttempts: Int, lastFailure: Instant): Instant? {
        if (failedAttempts <= FREE_ATTEMPTS) return null
        val doublings = (failedAttempts - FREE_ATTEMPTS - 1).coerceAtMost(MAX_DOUBLINGS)
        val wait = FIRST_LOCKOUT.multipliedBy(1L shl doublings).coerceAtMost(MAX_LOCKOUT)
        return lastFailure.plus(wait)
    }

    private fun isTooSimple(pin: String): Boolean {
        val steps = pin.zipWithNext { a, b -> b - a }.toSet()
        // All the same digit, or a straight run up or down such as 123456 or 987654.
        return steps.size == 1 && steps.single() in -1..1
    }

    private const val MAX_DOUBLINGS = 20

    private fun Duration.coerceAtMost(max: Duration): Duration = if (this > max) max else this
}
