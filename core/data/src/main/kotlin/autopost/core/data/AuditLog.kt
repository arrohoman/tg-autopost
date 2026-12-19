package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.AuditEntry
import autopost.core.domain.NewAuditEntry
import autopost.core.domain.kit.AppendOnly
import java.time.Clock
import java.time.Instant

/**
 * The append-only audit log, on the kit's [AppendOnly] (CLAUDE.md, core/domain/kit). There is no update or delete here,
 * and the database refuses both with triggers.
 */
class AuditLog(private val db: AutopostDatabase, private val clock: Clock) : AppendOnly<NewAuditEntry, AuditEntry> {
    fun append(actor: String, action: String, subject: String, detail: String = ""): Unit = DbLock.run {
        db.auditLogQueries.append(clock.instant().toEpochMilli(), actor, action, subject, detail)
    }

    override fun add(entry: NewAuditEntry): AuditEntry = DbLock.run {
        db.transactionWithResult {
            append(entry.actor, entry.action, entry.subject, entry.detail)
            recent(1).single()
        }
    }

    override fun recent(limit: Long): List<AuditEntry> = DbLock.run {
        db.auditLogQueries.recent(limit).executeAsList().map {
            AuditEntry(it.id, Instant.ofEpochMilli(it.at_ms), it.actor, it.action, it.subject, it.detail)
        }
    }

    /** Every entry, oldest first, for the CSV export. */
    fun all(): List<AuditEntry> = DbLock.run {
        db.auditLogQueries.allOldestFirst().executeAsList().map {
            AuditEntry(it.id, Instant.ofEpochMilli(it.at_ms), it.actor, it.action, it.subject, it.detail)
        }
    }

    override fun count(): Long = DbLock.run { db.auditLogQueries.count().executeAsOne() }
}
