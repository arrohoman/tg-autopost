package autopost.core.domain

import autopost.core.domain.kit.StateMachine

/**
 * Where a product stands (PLAN.md Sprint 5). Only [ProductTransitions] moves a product between states.
 *
 * - [ACTIVE]: last loads showed it in stock.
 * - [SOLD_OUT]: out of stock. Happens at once, and it is ACTIVE again as soon as a load shows it in stock.
 * - [UNKNOWN]: [ProductChecks.FAILED_LOADS_FOR_UNKNOWN] loads in a row failed, so nobody can say. Never "gone".
 * - [DELISTED]: [ProductChecks.NOT_FOUND_FOR_DELISTED] loads in a row said the product is not there.
 * - [ARCHIVED]: a person put it away (or deleted its channel post). Checks ignore it.
 */
enum class ProductState { ACTIVE, SOLD_OUT, UNKNOWN, DELISTED, ARCHIVED }

/** A price in whole minor units (cents), so no float ever touches money. */
data class Money(val minor: Long, val currency: String) {
    init {
        require(minor in 0..MAX_MINOR) { "price out of range" }
        require(currency.length == CURRENCY_LENGTH && currency.all { it in 'A'..'Z' }) { "currency must be 3 capital letters" }
    }

    companion object {
        const val MAX_MINOR: Long = 1_000_000_000_000L
        private const val CURRENCY_LENGTH = 3

        /** Null when the helper's numbers do not make a sane price (missing currency, negative, absurdly large). */
        fun orNull(minor: Long?, currency: String?): Money? {
            if (minor == null || currency == null) return null
            val code = currency.trim().uppercase()
            val valid = minor in 0..MAX_MINOR && code.length == CURRENCY_LENGTH && code.all { it in 'A'..'Z' }
            return if (valid) Money(minor, code) else null
        }
    }
}

/** What one successful load of a source says about one product. */
data class ProductListing(
    val externalId: String,
    val title: String,
    val description: String,
    val imageUrl: String,
    val link: String,
    val price: Money?,
    val inStock: Boolean,
)

/** What one check of one product found. A failed load is never the same as "not found". */
sealed interface CheckResult {
    data class Loaded(val listing: ProductListing) : CheckResult

    /** The source could not be read (network, a 5xx, a blocked page, unreadable data). Says nothing about the product. */
    data class LoadFailed(val reason: String) : CheckResult

    /** The source loaded fine and the product is not in it, or the source said 404 or 410. */
    data object NotFound : CheckResult
}

/** The counters behind the state. Both count loads in a row. */
data class CheckCounters(val failedLoads: Int = 0, val notFoundLoads: Int = 0)

data class ProductTrack(val state: ProductState, val counters: CheckCounters = CheckCounters())

object ProductChecks {
    const val FAILED_LOADS_FOR_UNKNOWN = 3
    const val NOT_FOUND_FOR_DELISTED = 3
}

/** The product state machine (CLAUDE.md: a table, a test per row), on the shared kit. */
object ProductTransitions {
    val machine: StateMachine<ProductState> = StateMachine.table(ProductState.entries) {
        allow(ProductState.ACTIVE, ProductState.SOLD_OUT, because = "a load shows it out of stock")
        allow(ProductState.SOLD_OUT, ProductState.ACTIVE, because = "a load shows it in stock again")
        allow(ProductState.UNKNOWN, ProductState.ACTIVE, because = "a load shows it in stock")
        allow(ProductState.UNKNOWN, ProductState.SOLD_OUT, because = "a load shows it out of stock")
        allow(
            ProductState.ACTIVE,
            ProductState.UNKNOWN,
            because = "${ProductChecks.FAILED_LOADS_FOR_UNKNOWN} loads in a row failed, so nobody can say",
        )
        allow(
            ProductState.SOLD_OUT,
            ProductState.UNKNOWN,
            because = "${ProductChecks.FAILED_LOADS_FOR_UNKNOWN} loads in a row failed, so nobody can say",
        )
        allow(
            listOf(ProductState.ACTIVE, ProductState.SOLD_OUT, ProductState.UNKNOWN),
            ProductState.DELISTED,
            because = "${ProductChecks.NOT_FOUND_FOR_DELISTED} loads in a row did not find it (a failed load never counts)",
        )
        allow(ProductState.DELISTED, ProductState.ACTIVE, because = "it is listed again and in stock")
        allow(ProductState.DELISTED, ProductState.SOLD_OUT, because = "it is listed again, out of stock")
        allow(
            listOf(ProductState.ACTIVE, ProductState.SOLD_OUT, ProductState.UNKNOWN, ProductState.DELISTED),
            ProductState.ARCHIVED,
            because = "a person archived it, or deleted its channel post",
        )
        allow(ProductState.ARCHIVED, ProductState.UNKNOWN, because = "a person brought it back; the next check decides")
    }

    val allowed: Set<Pair<ProductState, ProductState>> = machine.transitions.map { it.from to it.to }.toSet()

    /** What one check does to a product. An archived product is never touched by a check. */
    fun next(track: ProductTrack, result: CheckResult): ProductTrack {
        if (track.state == ProductState.ARCHIVED) return track
        val c = track.counters
        val moved = when (result) {
            is CheckResult.Loaded -> loaded(result.listing.inStock)
            is CheckResult.LoadFailed -> failed(track, c)
            CheckResult.NotFound -> notFound(track, c)
        }
        check(machine.canMoveOrStay(track.state, moved.state)) { "${track.state} to ${moved.state} is not allowed" }
        return moved
    }

    /** A person archives a product, or brings an archived one back (it becomes UNKNOWN until the next check). */
    fun archive(): ProductTrack = ProductTrack(ProductState.ARCHIVED)

    fun unarchive(track: ProductTrack): ProductTrack =
        if (track.state == ProductState.ARCHIVED) ProductTrack(ProductState.UNKNOWN) else track

    /** A good load says what it is: in stock is ACTIVE and out of stock is SOLD_OUT, whatever it was before. */
    private fun loaded(inStock: Boolean): ProductTrack = ProductTrack(if (inStock) ProductState.ACTIVE else ProductState.SOLD_OUT)

    private fun failed(track: ProductTrack, c: CheckCounters): ProductTrack {
        val failedLoads = c.failedLoads + 1
        val state = when {
            failedLoads >= ProductChecks.FAILED_LOADS_FOR_UNKNOWN &&
                (track.state == ProductState.ACTIVE || track.state == ProductState.SOLD_OUT) -> ProductState.UNKNOWN
            else -> track.state
        }
        // Nothing was learned about the product, so the not-found count stays as it was.
        return ProductTrack(state, c.copy(failedLoads = failedLoads))
    }

    private fun notFound(track: ProductTrack, c: CheckCounters): ProductTrack {
        val count = c.notFoundLoads + 1
        val state = if (count >= ProductChecks.NOT_FOUND_FOR_DELISTED) ProductState.DELISTED else track.state
        return ProductTrack(state, CheckCounters(notFoundLoads = count))
    }
}
