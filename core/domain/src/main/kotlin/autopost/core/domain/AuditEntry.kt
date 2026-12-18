package autopost.core.domain

import java.time.Instant

/** One row of the append-only audit log. [at] is UTC. Never holds a secret or a full phone number. */
data class AuditEntry(val id: Long, val at: Instant, val actor: String, val action: String, val subject: String, val detail: String)

/** What a caller adds to the audit log; the log gives it an id and the time. */
data class NewAuditEntry(val actor: String, val action: String, val subject: String, val detail: String = "")
