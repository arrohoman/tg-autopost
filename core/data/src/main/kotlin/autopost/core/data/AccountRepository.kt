package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.AccountLimits
import autopost.core.domain.Outcome
import java.time.Clock
import java.time.Instant

/** There are already as many accounts as the app allows. */
object AccountLimitReached

/** A Telegram account as the app keeps it. No phone number is stored. */
data class AccountRecord(
    val id: Long,
    val label: String,
    val telegramUserId: Long?,
    val status: String,
    val dryRun: Boolean,
    val sessionFolder: String,
    val createdAt: Instant,
)

/** Accounts. Every status change is written with its audit row in one transaction. */
class AccountRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    /** Accounts that are not removed. A removed account keeps its row so its groups and permission records keep their history. */
    fun all(): List<AccountRecord> = DbLock.run { db.accountQueries.selectActive().executeAsList().map { it.toRecord() } }

    fun byId(id: Long): AccountRecord? = DbLock.run { db.accountQueries.selectById(id).executeAsOneOrNull()?.toRecord() }

    /**
     * New accounts start in dry run (guardrail 12). [folderFor] names the account's own TDLib folder.
     * At most [AccountLimits.MAX_ACCOUNTS] accounts; a removed account frees a place, but never takes its groups with it.
     */
    fun add(label: String, actor: String, folderFor: (Long) -> String): Outcome<AccountRecord, AccountLimitReached> =
        DbLock.run { addLocked(label, actor, folderFor) }

    private fun addLocked(label: String, actor: String, folderFor: (Long) -> String): Outcome<AccountRecord, AccountLimitReached> =
        db.transactionWithResult {
            if (db.accountQueries.activeCount().executeAsOne() >= AccountLimits.MAX_ACCOUNTS) {
                return@transactionWithResult Outcome.Err(AccountLimitReached)
            }
            val now = clock.instant().toEpochMilli()
            // Placeholder folder until the id is known; replaced in the same transaction.
            db.accountQueries.insert(label, "pending-$now-${label.hashCode()}", now, now)
            val id = db.accountQueries.lastInsertedId().executeAsOne()
            db.accountQueries.setFolder(folderFor(id), now, id)
            audit.append(actor, "account.added", "account:$id", label)
            Outcome.Ok(checkNotNull(byId(id)))
        }

    /** The account is gone for good: its session folder and key are deleted by the caller first. The row stays. */
    fun markRemoved(id: Long, actor: String): Unit = DbLock.run {
        db.transaction {
            db.accountQueries.markRemoved(clock.instant().toEpochMilli(), id)
            audit.append(actor, "account.removed", "account:$id")
        }
    }

    fun setStatus(id: Long, status: String, actor: String): Unit = DbLock.run {
        db.transaction {
            val old = byId(id)?.status
            // A removed account stays removed, even if a late status update from its closing client arrives.
            if (old == status || old == REMOVED) return@transaction
            db.accountQueries.setStatus(status, clock.instant().toEpochMilli(), id)
            audit.append(actor, "account.status", "account:$id", "from $old to $status")
        }
    }

    fun setTelegramUserId(id: Long, telegramUserId: Long): Unit = DbLock.run {
        db.accountQueries.setTelegramUserId(telegramUserId, clock.instant().toEpochMilli(), id)
    }

    private fun autopost.core.data.db.Account.toRecord() =
        AccountRecord(id, label, telegram_user_id, status, dry_run == 1L, session_folder, Instant.ofEpochMilli(created_at_ms))

    private companion object {
        const val REMOVED = "REMOVED"
    }
}
