package autopost.core.data

import autopost.core.domain.CheckCounters
import autopost.core.domain.Money
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductTrack
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.core.domain.SourceProblem
import java.time.Instant

/** A listed place products come from. Only listed sources are ever read (PLAN.md Sprint 5). */
data class CatalogSource(
    val id: Long,
    val kind: SourceKind,
    val location: String,
    val host: String?,
    val productType: ProductType,
    val profile: String,
    val accountId: Long?,
    val enabled: Boolean,
    val etag: String?,
    val lastModified: String?,
    val lastRunAt: Instant?,
    /** How many good loads were accepted. A product with [CatalogProduct.seenInLoad] equal to this was in the last one. */
    val goodLoads: Long = 0,
    /** How many checks in a row have shown the same suspicious loss (most products, or every post, gone at once). */
    val suspectCount: Int = 0,
    val suspectSignature: String? = null,
)

data class CatalogProduct(
    val id: Long,
    val sourceId: Long,
    val externalId: String,
    val title: String,
    val description: String,
    val imageUrl: String,
    val link: String,
    val productType: ProductType,
    val state: ProductState,
    /** The last confirmed price. A change that is waiting for a person is in [pendingPrice], never here. */
    val price: Money?,
    /** What the last good load said about stock. The state, not this, decides whether a product can be posted. */
    val inStock: Boolean,
    val contentHash: String,
    val offerHash: String,
    val counters: CheckCounters,
    val pendingPrice: Money?,
    val createdAt: Instant,
    val lastCheckedAt: Instant?,
    val lastGoodLoadAt: Instant?,
    val lastAlertAt: Instant?,
    /** The good load of its source this product was last seen in (0: never seen in a counted load). */
    val seenInLoad: Long = 0,
    /** The good load of its source that last counted this product as not found (so a rerun of that load does not count twice). */
    val judgedInLoad: Long = 0,
) {
    /** A new price is waiting for one confirmation. The planner must leave this product alone (Sprint 10). */
    val priceHeld: Boolean get() = pendingPrice != null

    val track: ProductTrack get() = ProductTrack(state, counters)

    fun toListing(): ProductListing = ProductListing(externalId, title, description, imageUrl, link, pendingPrice ?: price, inStock)
}

enum class HistoryKind {
    CREATED,
    PRICE_CHANGED,
    PRICE_HELD,
    PRICE_CONFIRMED,
    PRICE_RELEASED,
    STOCK_CHANGED,
    CONTENT_CHANGED,
    STATE_CHANGED,
    ARCHIVED,
    UNARCHIVED,
    CHANNEL_POST_DELETED,

    /** The source lists the same product under a new id (a changed web address); history and approvals stay with it. */
    ID_CHANGED,
}

data class HistoryRow(
    val id: Long,
    val productId: Long,
    val at: Instant,
    val kind: HistoryKind,
    val price: Money?,
    val inStock: Boolean?,
    val state: ProductState?,
    val contentHash: String?,
    val offerHash: String?,
    val detail: String,
)

sealed interface AddSourceError {
    data class Refused(val problem: SourceProblem) : AddSourceError

    data class AlreadyListed(val sourceId: Long) : AddSourceError
}

/** What one check changed. [contentChanged] is what retires post texts and asks for approval again (Sprints 7 and 8). */
data class CheckApplied(
    val before: ProductState,
    val after: ProductState,
    val contentChanged: Boolean,
    val priceChanged: Boolean,
    val priceHeld: Boolean,
    val stockChanged: Boolean,
) {
    companion object {
        fun unchanged(state: ProductState) = CheckApplied(state, state, false, false, false, false)
    }
}

sealed interface IngestResult {
    data class Created(val productId: Long) : IngestResult

    /** Another live product already has the same title, description and image. Nothing was added. */
    data class Duplicate(val existingProductId: Long) : IngestResult

    data class Updated(val productId: Long, val applied: CheckApplied) : IngestResult
}

enum class PriceConfirmError {
    NO_PRICE_WAITING,
    NO_SUCH_PRODUCT,

    /** The price waiting is no longer the one the person was shown. They must look again. */
    CHANGED,
}

/** A channel post we have read, so edits, deletions and repeats are noticed. */
data class TrackedMessage(val messageId: Long, val productId: Long?, val textHash: String, val deleted: Boolean)
