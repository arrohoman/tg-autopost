package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.AuditEntry
import java.time.Clock
import java.time.Instant

/** The append-only audit log. There is no update or delete here, and the database refuses both. */
class AuditLog(private val db: AutopostDatabase, private val clock: Clock) {
    fun append(actor: String, action: String, subject: String, detail: String = ""): Unit = DbLock.run {
        db.auditLogQueries.append(clock.instant().toEpochMilli(), actor, action, subject, detail)
    }

    fun recent(limit: Long = DEFAULT_LIMIT): List<AuditEntry> = DbLock.run {
        db.auditLogQueries.recent(limit).executeAsList().map {
            AuditEntry(it.id, Instant.ofEpochMilli(it.at_ms), it.actor, it.action, it.subject, it.detail)
        }
    }

    fun count(): Long = DbLock.run { db.auditLogQueries.count().executeAsOne() }

    private companion object {
        const val DEFAULT_LIMIT = 100L
    }
}
