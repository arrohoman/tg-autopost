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

    /**
     * Accepts a good load: remembers the validators the server sent (so the next check can ask "has it changed?"),
     * counts the load, and clears any suspicion. Returns the number of the load, for [ProductRepository.ingest].
     */
    fun acceptGoodLoad(sourceId: Long, etag: String?, lastModified: String?): Long = DbLock.run {
        db.transactionWithResult {
            val next = q.sourceById(sourceId).executeAsOne().good_loads + 1
            q.goodLoad(etag, lastModified, next, sourceId)
            next
        }
    }

    /** How many suspicious checks in a row a source has had, and what was missing in every one of them. */
    data class Suspicion(val count: Int, val missingEveryTime: Set<String>)

    /**
     * Records one more suspicious check ([missing] names what seems lost) and returns how many came in a row, whatever
     * was missing each time, with the ids missing in all of them. Counting in a row whatever the set means a page that
     * shows a different part of its products each time is still judged after a few checks, instead of never.
     */
    fun suspect(sourceId: Long, missing: Set<String>): Suspicion = DbLock.run {
        db.transactionWithResult {
            val row = q.sourceById(sourceId).executeAsOne()
            val before = row.suspect_signature?.takeIf { row.suspect_count > 0 }?.split(SEPARATOR)?.toSet()
            val every = before?.intersect(missing) ?: missing
            val count = row.suspect_count.toInt() + 1
            q.setSuspicion(every.sorted().joinToString(SEPARATOR), count.toLong(), sourceId)
            Suspicion(count, every)
        }
    }

    fun clearSuspicion(sourceId: Long): Unit = DbLock.run { q.setSuspicion(null, 0, sourceId) }

    /**
     * Telegram told this account to wait: nothing of this account's is read before [until] (guardrail 3). Kept per account,
     * so a channel listed during the wait waits too, and later Telegram work (sending, joining) can see it. Never shortened.
     */
    fun blockAccountReads(accountId: Long, until: Instant): Unit = DbLock.run {
        db.transaction {
            val current = q.waitFor(accountId).executeAsOneOrNull()
            if (current == null || until.toEpochMilli() > current) q.setWait(accountId, until.toEpochMilli())
        }
    }

    /** The end of Telegram's wait for this account, or null if it was never told to wait. */
    fun accountWaitUntil(accountId: Long): Instant? = DbLock.run { q.waitFor(accountId).executeAsOneOrNull()?.let(Instant::ofEpochMilli) }

    fun touchSourceRun(sourceId: Long): Unit = DbLock.run { q.touchSourceRun(clock.instant().toEpochMilli(), sourceId) }

    private companion object {
        const val SEPARATOR = "\n"
    }
}
