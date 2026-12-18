package autopost.core.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Things that lower an account's health score (PLAN.md Sprint 3). */
enum class HealthEventType(
    val points: Int,
    /** Pauses the account at once, whatever the score (CLAUDE.md guardrail 3: a limit or a removal pauses). */
    val pausesAccount: Boolean,
) {
    /** Telegram limited the account (PEER_FLOOD or a spam warning). */
    SPAM_LIMIT(points = -40, pausesAccount = true),

    /** Removed or banned from a group. */
    REMOVED_OR_BANNED(points = -20, pausesAccount = true),

    /** An admin deleted one of our posts within a day of it going out. Callers record only those. */
    ADMIN_DELETION(points = -5, pausesAccount = false),
}

data class HealthEvent(val type: HealthEventType, val at: Instant)

/**
 * The health score: start 100, lose points for warnings, gain 1 for each clean day, never above 100 or
 * below 0. Below 50 the account is paused. Days are UTC days, so the result never depends on the PC's
 * time zone. The score is worked out from the event list each time, so it can never drift from it.
 */
object AccountHealth {
    const val START: Int = 100
    const val MAX: Int = 100
    const val MIN: Int = 0
    const val CLEAN_DAY_BONUS: Int = 1

    /** Below this score the account is paused and stays paused until it recovers and the owner resumes it. */
    const val PAUSE_BELOW: Int = 50

    fun score(createdAt: Instant, events: List<HealthEvent>, now: Instant): Int {
        val byDay = events.groupBy { it.at.utcDay() }
        val first = minOf(createdAt.utcDay(), byDay.keys.minOrNull() ?: createdAt.utcDay())
        val today = now.utcDay()
        var score = START
        var day = first
        while (!day.isAfter(today)) {
            val todays = byDay[day].orEmpty().filter { !it.at.isAfter(now) }
            score = (score + todays.sumOf { it.type.points }).coerceIn(MIN, MAX)
            // A day only counts as clean once it is over.
            if (day.isBefore(today) && todays.isEmpty()) score = (score + CLEAN_DAY_BONUS).coerceAtMost(MAX)
            day = day.plusDays(1)
        }
        return score
    }

    fun isBelowPauseLine(score: Int): Boolean = score < PAUSE_BELOW

    private fun Instant.utcDay(): LocalDate = atZone(ZoneOffset.UTC).toLocalDate()
}

/** Why an account is paused. */
enum class PauseReason {
    /** The owner paused it. */
    OWNER,

    /** A limit, a removal or a ban (guardrail 3). */
    WARNING,

    /** The health score fell below the pause line. */
    LOW_HEALTH,

    /** The session was ended from another device or by Telegram. Signing in again does not resume it; a person does. */
    SESSION_ENDED,

    /** The same Telegram account is already added as another slot. One account never holds two slots (guardrail 4). */
    DUPLICATE_ACCOUNT,
}

/**
 * The pause state machine. An account is either running or paused for one reason. A pause the owner chose is the
 * weakest: a warning, a low score, an ended session or a duplicate replaces it, so the owner sees the real reason
 * and not "paused by you". Any other pause keeps its first reason. Only a person leaves the paused state (resume).
 */
object PauseTransitions {
    /** The reason the account is paused for after a pause is requested, given how it was paused before (null = running). */
    fun after(current: PauseReason?, requested: PauseReason): PauseReason = when {
        current == null -> requested
        current == PauseReason.OWNER -> requested
        else -> current
    }
}

/** The states an account row can be in. The first six come from the sign-in; the row is kept after REMOVED. */
enum class AccountStatus {
    NEW,
    SIGNING_IN,
    READY,
    STOPPED,
    SIGNED_OUT,
    SIGNED_OUT_ELSEWHERE,

    /** Gone for good: files and key deleted, groups and permission records keep their history. Never leaves this state. */
    REMOVED,
}

object AccountStatusTransitions {
    val allowed: Map<AccountStatus, Set<AccountStatus>> = AccountStatus.entries.associateWith { from ->
        when (from) {
            AccountStatus.REMOVED -> emptySet()
            // Nothing goes back to NEW: an account that has been used is never new again.
            else -> AccountStatus.entries.toSet() - AccountStatus.NEW - from
        }
    }

    fun isAllowed(from: AccountStatus, to: AccountStatus): Boolean = from == to || to in allowed.getValue(from)

    fun parse(name: String): AccountStatus? = AccountStatus.entries.firstOrNull { it.name == name }
}

/** Account limits. */
object AccountLimits {
    /** Up to 10 accounts (PLAN.md Sprint 3). A ceiling, not a default. */
    const val MAX_ACCOUNTS: Int = 10
}

/** Whether a paused account may be resumed. Only a person resumes it, and never while the score is low. */
sealed interface ResumeDecision {
    data object Allowed : ResumeDecision

    data class RefusedLowHealth(val score: Int) : ResumeDecision

    data object NotPaused : ResumeDecision
}

object ResumeRules {
    fun decide(paused: Boolean, score: Int): ResumeDecision = when {
        !paused -> ResumeDecision.NotPaused
        AccountHealth.isBelowPauseLine(score) -> ResumeDecision.RefusedLowHealth(score)
        else -> ResumeDecision.Allowed
    }
}
