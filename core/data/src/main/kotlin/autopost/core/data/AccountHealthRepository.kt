package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.AccountHealth
import autopost.core.domain.HealthEvent
import autopost.core.domain.HealthEventType
import autopost.core.domain.PauseReason
import autopost.core.domain.PauseTransitions
import autopost.core.domain.ResumeDecision
import autopost.core.domain.ResumeRules
import java.time.Clock
import java.time.Instant

data class AccountPause(val reason: PauseReason, val since: Instant)

data class LastWarning(val type: HealthEventType, val at: Instant, val detail: String)

/** What an account card shows. [postsToday] stays 0 until sending exists (Sprint 10). */
data class AccountCard(
    val account: AccountRecord,
    val health: Int,
    val pause: AccountPause?,
    val groups: Int,
    val postsToday: Int,
    val lastWarning: LastWarning?,
)

sealed interface LinkResult {
    data class Linked(val inheritedFrom: Long?) : LinkResult

    /** The same Telegram account is already added as slot [existingAccountId]. This slot is paused and not linked. */
    data class Duplicate(val existingAccountId: Long) : LinkResult

    data object AccountRemoved : LinkResult
}

sealed interface ResumeResult {
    data object Resumed : ResumeResult

    data object NotPaused : ResumeResult

    data class RefusedLowHealth(val score: Int) : ResumeResult
}

/**
 * Health events, pauses and cards. Every pause and resume is written with its audit row in one transaction.
 * Only a person resumes an account (guardrails 3 and 4): nothing here resumes by itself.
 */
class AccountHealthRepository(
    private val db: AutopostDatabase,
    private val accounts: AccountRepository,
    private val clock: Clock,
    private val audit: AuditLog,
) {
    /**
     * Records a warning, then pauses the account if the event pauses at once or the score fell below the line.
     * Returns the pause the account is now under, if any.
     */
    fun record(accountId: Long, type: HealthEventType, detail: String, actor: String): AccountPause? = DbLock.run {
        db.transaction {
            db.accountHealthQueries.addEvent(accountId, type.name, clock.instant().toEpochMilli(), detail)
            audit.append(actor, "account.health_event", "account:$accountId", "${type.name} $detail".trim())
            val score = score(accountId)
            when {
                type.pausesAccount -> pauseInside(accountId, PauseReason.WARNING, actor)
                AccountHealth.isBelowPauseLine(score) -> pauseInside(accountId, PauseReason.LOW_HEALTH, actor)
            }
        }
        return pauseOf(accountId)
    }

    fun pause(accountId: Long, reason: PauseReason, actor: String): Unit = DbLock.run {
        db.transaction { pauseInside(accountId, reason, actor) }
    }

    fun resume(accountId: Long, actor: String): ResumeResult = DbLock.run { resumeLocked(accountId, actor) }

    private fun resumeLocked(accountId: Long, actor: String): ResumeResult = db.transactionWithResult {
        val score = score(accountId)
        when (val decision = ResumeRules.decide(paused = pauseOf(accountId) != null, score = score)) {
            ResumeDecision.NotPaused -> ResumeResult.NotPaused
            is ResumeDecision.RefusedLowHealth -> ResumeResult.RefusedLowHealth(decision.score)
            ResumeDecision.Allowed -> {
                db.accountHealthQueries.resume(accountId)
                audit.append(actor, "account.resumed", "account:$accountId", "score $score")
                ResumeResult.Resumed
            }
        }
    }

    fun isPaused(accountId: Long): Boolean = DbLock.run { pauseOf(accountId) != null }

    fun score(accountId: Long): Int = DbLock.run {
        val account = checkNotNull(accounts.byId(accountId)) { "No account $accountId" }
        val events = db.accountHealthQueries.eventsFor(accountId).executeAsList()
            .map { HealthEvent(HealthEventType.valueOf(it.event_type), Instant.ofEpochMilli(it.at_ms)) }
        return AccountHealth.score(account.createdAt, events, clock.instant())
    }

    fun card(accountId: Long): AccountCard = DbLock.run {
        val account = checkNotNull(accounts.byId(accountId)) { "No account $accountId" }
        val last = db.accountHealthQueries.lastEvent(accountId).executeAsOneOrNull()?.let {
            LastWarning(HealthEventType.valueOf(it.event_type), Instant.ofEpochMilli(it.at_ms), it.detail)
        }
        return AccountCard(
            account = account,
            health = score(accountId),
            pause = pauseOf(accountId),
            groups = db.accountHealthQueries.groupCount(accountId).executeAsOne().toInt(),
            postsToday = 0,
            lastWarning = last,
        )
    }

    fun cards(): List<AccountCard> = DbLock.run { accounts.all().map { card(it.id) } }

    private fun pauseOf(accountId: Long): AccountPause? = db.accountHealthQueries.pauseFor(accountId).executeAsOneOrNull()?.let {
        AccountPause(PauseReason.valueOf(it.reason), Instant.ofEpochMilli(it.paused_at_ms))
    }

    private fun pauseInside(accountId: Long, reason: PauseReason, actor: String) {
        val current = pauseOf(accountId)
        val next = PauseTransitions.after(current?.reason, reason)
        when {
            current == null -> {
                db.accountHealthQueries.pause(accountId, next.name, clock.instant().toEpochMilli())
                audit.append(actor, "account.paused", "account:$accountId", next.name)
            }
            next != current.reason -> {
                // A pause the owner chose gives way to the real reason, so the owner is told about it.
                db.accountHealthQueries.changePauseReason(next.name, accountId)
                audit.append(actor, "account.pause_reason_changed", "account:$accountId", "${current.reason} to $next")
            }
        }
    }

    /**
     * Ties a freshly signed-in Telegram user to its slot.
     * - The user is already in another active slot: this slot is paused as a duplicate and not linked, so one Telegram
     *   account never holds two slots (guardrail 4).
     * - The user was removed before: its health history and pause come back with it, so removing and adding the same
     *   account again never clears a warning (guardrail 3).
     */
    fun linkTelegramUser(accountId: Long, telegramUserId: Long, actor: String): LinkResult = DbLock.run {
        db.transactionWithResult {
            val account = accounts.byId(accountId)
            val other = accounts.activeIdForTelegramUser(telegramUserId)
            val removedId = db.accountHealthQueries.removedFor(telegramUserId).executeAsOneOrNull()
            when {
                account == null || account.status == REMOVED -> LinkResult.AccountRemoved
                other != null && other != accountId -> {
                    pauseInside(accountId, PauseReason.DUPLICATE_ACCOUNT, actor)
                    audit.append(actor, "account.duplicate", "account:$accountId", "same Telegram account as account:$other")
                    LinkResult.Duplicate(other)
                }
                else -> {
                    // Only the first time this slot meets this Telegram user.
                    val inheritId = removedId?.takeIf { account.telegramUserId != telegramUserId }
                    if (inheritId != null) inheritFrom(inheritId, accountId, actor)
                    accounts.setTelegramUserId(accountId, telegramUserId)
                    LinkResult.Linked(inheritedFrom = inheritId)
                }
            }
        }
    }

    private fun inheritFrom(removedId: Long, accountId: Long, actor: String) {
        db.accountHealthQueries.copyEvents(accountId, removedId)
        db.accountHealthQueries.copyPause(accountId, removedId)
        audit.append(actor, "account.health_inherited", "account:$accountId", "from removed account:$removedId")
    }

    private companion object {
        const val REMOVED = "REMOVED"
    }
}
