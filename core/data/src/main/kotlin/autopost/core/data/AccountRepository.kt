package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import java.time.Clock

/** A Telegram account as the app keeps it. No phone number is stored. */
data class AccountRecord(
    val id: Long,
    val label: String,
    val telegramUserId: Long?,
    val status: String,
    val dryRun: Boolean,
    val sessionFolder: String,
)

/** Accounts. Every status change is written with its audit row in one transaction. */
class AccountRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    fun all(): List<AccountRecord> = db.accountQueries.selectAll().executeAsList().map { it.toRecord() }

    fun byId(id: Long): AccountRecord? = db.accountQueries.selectById(id).executeAsOneOrNull()?.toRecord()

    /** New accounts start in dry run (guardrail 12). [folderFor] names the account's own TDLib folder. */
    fun add(label: String, actor: String, folderFor: (Long) -> String): AccountRecord = db.transactionWithResult {
        val now = clock.instant().toEpochMilli()
        // Placeholder folder until the id is known; replaced in the same transaction.
        db.accountQueries.insert(label, "pending-$now-${label.hashCode()}", now, now)
        val id = db.accountQueries.lastInsertedId().executeAsOne()
        db.accountQueries.setFolder(folderFor(id), now, id)
        audit.append(actor, "account.added", "account:$id", label)
        checkNotNull(byId(id))
    }

    fun setStatus(id: Long, status: String, actor: String) {
        db.transaction {
            val old = byId(id)?.status
            if (old == status) return@transaction
            db.accountQueries.setStatus(status, clock.instant().toEpochMilli(), id)
            audit.append(actor, "account.status", "account:$id", "from $old to $status")
        }
    }

    fun setTelegramUserId(id: Long, telegramUserId: Long) {
        db.accountQueries.setTelegramUserId(telegramUserId, clock.instant().toEpochMilli(), id)
    }

    private fun autopost.core.data.db.Account.toRecord() = AccountRecord(id, label, telegram_user_id, status, dry_run == 1L, session_folder)
}
