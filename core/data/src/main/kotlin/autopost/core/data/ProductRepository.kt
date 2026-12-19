package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.CheckResult
import autopost.core.domain.Defaults
import autopost.core.domain.FailedCheckAlerts
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.PriceText
import autopost.core.domain.ProductHashes
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductTransitions
import autopost.core.domain.ProductType
import autopost.core.domain.kit.PriceRules
import java.time.Clock

/** The parts of a product a history row keeps. */
private data class Snapshot(
    val price: Money?,
    val inStock: Boolean?,
    val state: ProductState?,
    val contentHash: String?,
    val offerHash: String?,
)

private fun CatalogProduct.snapshot() = Snapshot(price, inStock, state, contentHash, offerHash)

/**
 * Products and their history. Every change that the owner could ask "why" about adds a history row in the same
 * transaction. Price changes and stock changes add history only; they never touch the content hash.
 */
@Suppress("TooManyFunctions") // One function per change to a product, its price, checks and posting pause.
class ProductRepository(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    /** The owner's price-jump threshold from Settings (Sprint 8), read at each check. */
    private val priceJumpPercent: () -> Int = { Defaults.PRICE_JUMP_PERCENT },
) {
    private val q get() = db.productQueries

    fun product(id: Long): CatalogProduct? = DbLock.run { q.productById(id).executeAsOneOrNull()?.toProduct() }

    fun products(sourceId: Long? = null): List<CatalogProduct> = DbLock.run {
        (if (sourceId == null) q.allProducts() else q.productsBySource(sourceId)).executeAsList().map { it.toProduct() }
    }

    fun productFor(sourceId: Long, externalId: String): CatalogProduct? = DbLock.run {
        q.productBySourceExternal(sourceId, externalId).executeAsOneOrNull()?.toProduct()
    }

    fun history(productId: Long): List<HistoryRow> = DbLock.run { q.historyForProduct(productId).executeAsList().map { it.toHistory() } }

    /**
     * A listing seen in a source. A new one becomes a product (unless it repeats a live product); one we know is
     * checked like any other load. [productType] overrides the source's own type for one post (a channel may mix).
     * [seenInLoad] is the number of the accepted good load it was seen in (see [ProductSources.acceptGoodLoad]).
     */
    fun ingest(sourceId: Long, listing: ProductListing, productType: ProductType? = null, seenInLoad: Long? = null): IngestResult =
        DbLock.run {
            db.transactionWithResult {
                val known = q.productBySourceExternal(sourceId, listing.externalId).executeAsOneOrNull()
                if (known != null) {
                    val applied = applyLocked(known.id, CheckResult.Loaded(listing))
                    seenInLoad?.let { q.markSeen(it, known.id) }
                    return@transactionWithResult IngestResult.Updated(known.id, applied)
                }
                val hash = ProductHashes.content(listing)
                val twin = q.otherWithContentHash(hash, NO_PRODUCT).executeAsOneOrNull()
                if (twin != null) return@transactionWithResult IngestResult.Duplicate(twin)
                val type = productType ?: ProductType.valueOf(q.sourceById(sourceId).executeAsOne().product_type)
                val id = create(sourceId, listing, hash, type)
                seenInLoad?.let { q.markSeen(it, id) }
                IngestResult.Created(id)
            }
        }

    /**
     * A listing with an id this source does not know, but the same words and image as one of its products that is not
     * in the current load ([seen] holds the load's ids): the source changed the product's address. The product takes the
     * new id, so its history, post texts and approvals stay with it. Returns whether that happened.
     */
    fun rekeyTwin(sourceId: Long, listing: ProductListing, seen: Set<String>): Boolean = DbLock.run {
        db.transactionWithResult {
            if (q.productBySourceExternal(sourceId, listing.externalId).executeAsOneOrNull() != null) return@transactionWithResult false
            val twin = q.twinInSource(sourceId, ProductHashes.content(listing), seen).executeAsOneOrNull()
                ?: return@transactionWithResult false
            val row = q.productById(twin).executeAsOne().toProduct()
            q.setExternalId(listing.externalId, clock.instant().toEpochMilli(), twin)
            record(twin, HistoryKind.ID_CHANGED, row.snapshot(), "${row.externalId} to ${listing.externalId}")
            true
        }
    }

    private fun create(sourceId: Long, listing: ProductListing, contentHash: String, type: ProductType): Long {
        val now = clock.instant().toEpochMilli()
        val state = if (listing.inStock) ProductState.ACTIVE else ProductState.SOLD_OUT
        val offerHash = ProductHashes.offer(listing)
        q.insertProduct(
            sourceId, listing.externalId, listing.title, listing.description, listing.imageUrl, listing.link, type.name, state.name,
            listing.price?.minor, listing.price?.currency, listing.inStock.toLong(), contentHash, offerHash, now, now, now, now,
        )
        val id = q.lastInsertedId().executeAsOne()
        record(id, HistoryKind.CREATED, Snapshot(listing.price, listing.inStock, state, contentHash, offerHash))
        return id
    }

    /**
     * Applies one check result to one product, in one transaction, with a history row for each thing that changed.
     * [inLoad] is the number of the good load the result comes from: a result is counted once per load, so if the app
     * stopped after counting it and the same load runs again, the product is not counted twice.
     */
    fun applyCheck(productId: Long, result: CheckResult, inLoad: Long? = null): CheckApplied = DbLock.run {
        db.transactionWithResult {
            if (inLoad != null) {
                val row = q.productById(productId).executeAsOne().toProduct()
                if (row.judgedInLoad == inLoad) return@transactionWithResult CheckApplied.unchanged(row.state)
                q.markJudged(inLoad, productId)
            }
            applyLocked(productId, result)
        }
    }

    private fun applyLocked(productId: Long, result: CheckResult): CheckApplied {
        val row = q.productById(productId).executeAsOne().toProduct()
        if (row.state == ProductState.ARCHIVED) return CheckApplied.unchanged(row.state)
        val now = clock.instant().toEpochMilli()
        val moved = ProductTransitions.next(row.track, result)
        val c = moved.counters
        q.updateTrack(moved.state.name, c.failedLoads.toLong(), c.notFoundLoads.toLong(), now, productId)
        if (moved.state !=
            row.state
        ) {
            record(productId, HistoryKind.STATE_CHANGED, row.snapshot().copy(state = moved.state), "${row.state} to ${moved.state}")
        }
        if (result !is CheckResult.Loaded) {
            q.markChecked(now, productId)
            return CheckApplied(row.state, moved.state, false, false, false, false)
        }
        q.markGoodLoad(now, now, productId)
        val listing = result.listing
        val contentChanged = updateContent(row, listing, now)
        if (listing.link != row.link && listing.link.isNotBlank()) q.updateLink(listing.link, now, productId)
        val price = updatePrice(row, listing.price, now)
        val stockChanged = listing.inStock != row.inStock
        if (price.changed || stockChanged) {
            val offerHash = ProductHashes.offer(price.confirmed, listing.inStock)
            q.updateOffer(price.confirmed?.minor, price.confirmed?.currency, listing.inStock.toLong(), offerHash, now, productId)
            if (stockChanged) {
                record(
                    productId,
                    HistoryKind.STOCK_CHANGED,
                    Snapshot(price.confirmed, listing.inStock, moved.state, row.contentHash, offerHash),
                )
            }
        }
        return CheckApplied(row.state, moved.state, contentChanged, price.changed, price.held, stockChanged)
    }

    private fun updateContent(row: CatalogProduct, listing: ProductListing, now: Long): Boolean {
        val hash = ProductHashes.content(listing)
        if (hash == row.contentHash) return false
        q.updateContent(listing.title, listing.description, listing.imageUrl, hash, now, row.id)
        record(row.id, HistoryKind.CONTENT_CHANGED, row.snapshot().copy(contentHash = hash))
        return true
    }

    private class PriceOutcome(val confirmed: Money?, val changed: Boolean, val held: Boolean)

    /** A missing price keeps the old one. A change of 30% or more waits for a person. Anything else is just the new price. */
    private fun updatePrice(row: CatalogProduct, seen: Money?, now: Long): PriceOutcome {
        val confirmed = row.price
        val pending = row.pendingPrice
        return when {
            seen == null -> PriceOutcome(confirmed, changed = false, held = pending != null)
            seen == confirmed -> {
                if (pending != null) release(row, now, "the page shows the confirmed price again")
                PriceOutcome(confirmed, changed = false, held = false)
            }
            PriceRules.holds(confirmed, seen, priceJumpPercent()) -> {
                if (seen != pending) {
                    q.setPending(seen.minor, seen.currency, now, now, row.id)
                    record(row.id, HistoryKind.PRICE_HELD, row.snapshot().copy(price = seen), "was ${confirmed?.show()}")
                }
                PriceOutcome(confirmed, changed = false, held = true)
            }
            else -> {
                if (pending != null) release(row, now, "a normal price replaced it")
                record(row.id, HistoryKind.PRICE_CHANGED, row.snapshot().copy(price = seen), "was ${confirmed?.show()}")
                PriceOutcome(seen, changed = true, held = false)
            }
        }
    }

    private fun release(row: CatalogProduct, now: Long, why: String) {
        q.clearPending(now, row.id)
        record(row.id, HistoryKind.PRICE_RELEASED, row.snapshot().copy(price = row.pendingPrice), why)
    }

    /**
     * One person confirms the price that was held, the one they were shown ([expected]). If a newer price has replaced it
     * since, nothing is confirmed. Roles are checked by the caller (Sprint 8).
     */
    fun confirmPrice(productId: Long, expected: Money, actor: String): Outcome<Money, PriceConfirmError> = DbLock.run {
        db.transactionWithResult {
            val row = q.productById(productId).executeAsOneOrNull()?.toProduct()
                ?: return@transactionWithResult Outcome.Err(PriceConfirmError.NO_SUCH_PRODUCT)
            val pending = row.pendingPrice ?: return@transactionWithResult Outcome.Err(PriceConfirmError.NO_PRICE_WAITING)
            if (pending != expected) return@transactionWithResult Outcome.Err(PriceConfirmError.CHANGED)
            val now = clock.instant().toEpochMilli()
            val offerHash = ProductHashes.offer(pending, row.inStock)
            q.updateOffer(pending.minor, pending.currency, row.inStock.toLong(), offerHash, now, productId)
            q.clearPending(now, productId)
            record(
                productId,
                HistoryKind.PRICE_CONFIRMED,
                row.snapshot().copy(price = pending, offerHash = offerHash),
                "was ${row.price?.show()}",
            )
            audit.append(actor, "product.price_confirmed", "product:$productId", "${row.price?.show()} to ${pending.show()}")
            Outcome.Ok(pending)
        }
    }

    fun archive(productId: Long, actor: String, kind: HistoryKind = HistoryKind.ARCHIVED, detail: String = ""): Boolean = DbLock.run {
        db.transactionWithResult {
            val row = q.productById(productId).executeAsOneOrNull()?.toProduct()
            if (row == null || row.state == ProductState.ARCHIVED) return@transactionWithResult false
            val moved = ProductTransitions.archive()
            q.updateTrack(moved.state.name, 0, 0, clock.instant().toEpochMilli(), productId)
            record(productId, kind, row.snapshot().copy(state = moved.state), detail)
            audit.append(actor, "product.archived", "product:$productId", detail)
            true
        }
    }

    fun unarchive(productId: Long, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            val row = q.productById(productId).executeAsOneOrNull()?.toProduct()
            if (row == null || row.state != ProductState.ARCHIVED) return@transactionWithResult false
            val moved = ProductTransitions.unarchive(row.track)
            q.updateTrack(moved.state.name, 0, 0, clock.instant().toEpochMilli(), productId)
            record(productId, HistoryKind.UNARCHIVED, row.snapshot().copy(state = moved.state))
            audit.append(actor, "product.unarchived", "product:$productId")
            true
        }
    }

    /** Products with no good load for 24 hours that have not been alerted about in the last 24 hours. */
    fun dueForFailedCheckAlert(): List<CatalogProduct> = DbLock.run {
        val now = clock.instant()
        q.allProducts().executeAsList().map { it.toProduct() }.filter {
            // Archived and delisted products, and those of a source the owner switched off, are not worth a daily alert.
            it.state != ProductState.ARCHIVED &&
                it.state != ProductState.DELISTED &&
                q.sourceById(it.sourceId).executeAsOne().enabled == 1L &&
                FailedCheckAlerts.isDue(it.lastGoodLoadAt, it.createdAt, it.lastAlertAt, now)
        }
    }

    /**
     * A person paused this product's posting (the failed-check alert's Pause, Sprint 9). Its posts are not made ready until
     * a person resumes it. Returns false for a product that does not exist or is already paused.
     */
    fun pausePosting(productId: Long, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            if (q.productById(productId).executeAsOneOrNull() == null) return@transactionWithResult false
            if (db.botQueries.productPause(productId).executeAsOneOrNull() != null) return@transactionWithResult false
            db.botQueries.pauseProduct(productId, actor, clock.instant().toEpochMilli())
            audit.append(actor, "product.posting_paused", "product:$productId")
            true
        }
    }

    fun resumePosting(productId: Long, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            if (db.botQueries.productPause(productId).executeAsOneOrNull() == null) return@transactionWithResult false
            db.botQueries.resumeProduct(productId)
            audit.append(actor, "product.posting_resumed", "product:$productId")
            true
        }
    }

    /** Products whose posting a person paused, for the app's Resume button. */
    fun pausedProducts(): List<CatalogProduct> = DbLock.run {
        db.botQueries.pausedProducts().executeAsList().mapNotNull { id -> q.productById(id).executeAsOneOrNull()?.toProduct() }
    }

    /**
     * Whether the product was in its source's last good load (Sprint 5's condition for the planner: a product that fell
     * off its feed or page is never planned). A source with no counted loads (a channel) keeps every product.
     */
    fun inLastGoodLoad(productId: Long): Boolean = DbLock.run {
        val p = q.productById(productId).executeAsOneOrNull() ?: return@run false
        val loads = q.sourceById(p.source_id).executeAsOne().good_loads
        loads == 0L || p.seen_in_load >= loads
    }

    fun postingPaused(productId: Long): Boolean = DbLock.run { db.botQueries.productPause(productId).executeAsOneOrNull() != null }

    fun markAlerted(productId: Long): Unit = DbLock.run { q.markAlerted(clock.instant().toEpochMilli(), productId) }

    private fun record(productId: Long, kind: HistoryKind, s: Snapshot, detail: String = "") = q.insertHistory(
        productId, clock.instant().toEpochMilli(), kind.name, s.price?.minor, s.price?.currency, s.inStock?.toLong(), s.state?.name,
        s.contentHash, s.offerHash, detail,
    )

    private fun Money.show(): String = PriceText.show(this)

    private companion object {
        const val NO_PRODUCT = -1L
    }
}
