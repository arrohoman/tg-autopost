package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.AppSettings
import autopost.core.domain.AppSettingsRules
import autopost.core.domain.CheckedSettings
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

/**
 * The owner's typed settings (PLAN.md Sprint 8) over [SettingsRepository]. A save checks and clamps every value first,
 * then writes only the keys that changed, each with its own audit row, all in one transaction.
 */
class AppSettingsStore(private val db: AutopostDatabase, private val settings: SettingsRepository) {
    fun read(): AppSettings = AppSettingsRules.decode(settings::get)

    fun save(wanted: AppSettings, actor: String): CheckedSettings = DbLock.run {
        val checked = AppSettingsRules.check(wanted)
        db.transaction {
            val stored = AppSettingsRules.encode(read())
            AppSettingsRules.encode(checked.settings).forEach { (key, value) ->
                if (stored[key] != value) settings.set(key, value, actor)
            }
        }
        checked
    }
}
