package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.Outcome
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.core.domain.SourcePolicy
import java.time.Clock
import java.time.Instant

/** What the owner typed to list a source. */
data class NewSource(
    val kind: SourceKind,
    val location: String,
    val productType: ProductType,
    val profile: String = "",
    val accountId: Long? = null,
)

/** The listed sources. Only what is in this list is ever read, and only while it is enabled (PLAN.md Sprint 5). */
class ProductSources(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.productQueries

    /** Lists a website page or feed. Social sites and anything that is not a web address are refused. */
    fun addWebSource(
        kind: SourceKind,
        address: String,
        productType: ProductType,
        profile: String,
        actor: String,
    ): Outcome<CatalogSource, AddSourceError> = DbLock.run {
        require(kind != SourceKind.CHANNEL) { "a channel is listed with addChannel" }
        when (val host = SourcePolicy.hostOf(address)) {
            is Outcome.Err -> Outcome.Err(AddSourceError.Refused(host.error))
            is Outcome.Ok -> insert(NewSource(kind, address.trim(), productType, profile), host.value, actor)
        }
    }

    /** Lists the owner's own channel, read through [accountId]'s session. */
    fun addChannel(chatId: Long, accountId: Long, productType: ProductType, actor: String): Outcome<CatalogSource, AddSourceError> =
        DbLock.run { insert(NewSource(SourceKind.CHANNEL, chatId.toString(), productType, accountId = accountId), null, actor) }

    private fun insert(new: NewSource, host: String?, actor: String): Outcome<CatalogSource, AddSourceError> = db.transactionWithResult {
        val existing = q.sourceByKey(new.kind.name, new.location).executeAsOneOrNull()
        if (existing != null) return@transactionWithResult Outcome.Err(AddSourceError.AlreadyListed(existing.id))
        q.insertSource(new.kind.name, new.location, host, new.productType.name, new.profile, new.accountId, clock.instant().toEpochMilli())
        val id = q.lastInsertedId().executeAsOne()
        audit.append(actor, "product.source_added", "source:$id", "${new.kind.name} ${new.location}")
        Outcome.Ok(q.sourceById(id).executeAsOne().toSource())
    }

    fun sourceById(id: Long): CatalogSource? = DbLock.run { q.sourceById(id).executeAsOneOrNull()?.toSource() }

    fun sources(enabledOnly: Boolean = false): List<CatalogSource> = DbLock.run {
        (if (enabledOnly) q.enabledSources() else q.allSources()).executeAsList().map { it.toSource() }
    }

    fun setSourceEnabled(id: Long, enabled: Boolean, actor: String): Unit = DbLock.run {
        db.transaction {
            q.setSourceEnabled(enabled.toLong(), id)
            audit.append(actor, "product.source_enabled", "source:$id", enabled.toString())
        }
    }

    /** Remembers the validators the server sent, so the next check can ask "has it changed?". */
    fun saveValidators(sourceId: Long, etag: String?, lastModified: String?): Unit = DbLock.run {
        q.setSourceValidators(etag, lastModified, clock.instant().toEpochMilli(), sourceId)
    }

    /** Telegram said wait: none of this account's channels is read before [until]. Never shortened by a later, shorter wait. */
    fun blockAccountReads(accountId: Long, until: Instant): Unit = DbLock.run {
        db.transaction {
            val current = q.allSources().executeAsList().filter {
                it.account_id == accountId
            }.mapNotNull { it.blocked_until_ms }.maxOrNull()
            if (current == null || until.toEpochMilli() > current) q.blockAccountReads(until.toEpochMilli(), accountId)
        }
    }

    fun touchSourceRun(sourceId: Long): Unit = DbLock.run { q.touchSourceRun(clock.instant().toEpochMilli(), sourceId) }
}
