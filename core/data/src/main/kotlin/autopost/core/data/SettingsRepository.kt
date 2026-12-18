package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import java.time.Clock

/**
 * Owner settings. Each change and its audit row are written in one transaction.
 * Secrets never go here; they belong in the secret store.
 */
class SettingsRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    fun get(key: String): String? = DbLock.run { db.settingsQueries.get(key).executeAsOneOrNull() }

    fun set(key: String, value: String, actor: String): Unit = DbLock.run {
        db.transaction {
            val old = get(key)
            db.settingsQueries.upsert(key, value, clock.instant().toEpochMilli())
            audit.append(actor, "settings.changed", key, "from ${old ?: "(unset)"} to $value")
        }
    }
}
