package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.CatalogSource
import autopost.core.data.IngestResult
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.domain.CheckResult
import autopost.core.domain.ProductState
import autopost.core.domain.SourceKind

/** What one pass over one source did. [failed] is set when the source could not be read; no product was judged then. */
data class CheckReport(
    val created: Int = 0,
    val updated: Int = 0,
    val duplicates: Int = 0,
    val notFound: Int = 0,
    val failed: String? = null,
    /** Something the owner should hear about even though the load counted (a page that suddenly shows no products). */
    val warning: String? = null,
)

/** One way to check one listed source: a website or feed through the helper, or a channel through its account. */
fun interface SourceCheck {
    suspend fun check(source: CatalogSource): CheckReport
}

/**
 * Reads one website page or feed and tells every product in it what happened. The rules:
 *
 * - A failed load never says "not found".
 * - A good load says what is on the page: products on it are refreshed (and new ones added), products missing from it
 *   count one "not found"; three in a row delist a product.
 * - A feed carries only its newest entries: a product that falls off it is not judged at all (it is never refreshed
 *   either, so its last good load ages and the failed-check alert names it).
 * - "Not modified" repeats the last accepted load: products in it are refreshed, products missing from it are still
 *   missing, and on a feed products that had fallen off stay untouched.
 *
 * The mass-loss guard and suspicious-page handling (many products vanishing at once, an empty or block page held as a
 * failed load) are v1.1 work (PLAN.md, "Deferred to v1.1").
 */
class ProductChecker(private val repo: ProductRepository, private val sources: ProductSources, private val loader: SourceLoader) :
    SourceCheck {
    override suspend fun check(source: CatalogSource): CheckReport {
        val current = sources.sourceById(source.id) ?: source
        val report = when (val load = loader.load(current)) {
            is SourceLoad.Items -> applyItems(current, load)
            SourceLoad.NotModified -> notModified(current)
            SourceLoad.Gone -> gone(current)
            is SourceLoad.Failed -> failAll(current, load.reason)
        }
        sources.touchSourceRun(source.id)
        return report
    }

    /** Seen in the last accepted load. A load that was cut short has already marked its products with the next number. */
    private fun inLastLoad(source: CatalogSource, product: CatalogProduct): Boolean =
        source.goodLoads == 0L || product.seenInLoad >= source.goodLoads

    private fun applyItems(source: CatalogSource, load: SourceLoad.Items): CheckReport {
        val seen = load.items.map { it.externalId }.toSet()
        // The load is numbered first and saved last, with its validators: if the run dies half way, the next check loads the
        // page again in full, and the products already marked still count as seen.
        val loadNumber = source.goodLoads + 1
        load.items.forEach { repo.rekeyTwin(source.id, it, seen) }
        var report = ingestAll(source, load, loadNumber)
        if (source.kind != SourceKind.FEED) {
            repo.products(source.id).filter { it.externalId !in seen && it.state != ProductState.ARCHIVED }.forEach {
                repo.applyCheck(it.id, CheckResult.NotFound, inLoad = loadNumber)
                report = report.copy(notFound = report.notFound + 1)
            }
        }
        sources.acceptGoodLoad(source.id, load.etag, load.lastModified)
        // The empty-page guard is v1.1 work, but the owner is at least told when a page that had products shows none.
        if (load.items.isEmpty() && report.notFound > 0) report = report.copy(warning = "the page loaded but showed no products")
        return report
    }

    private fun ingestAll(source: CatalogSource, load: SourceLoad.Items, loadNumber: Long?): CheckReport =
        load.items.fold(CheckReport()) { report, listing ->
            when (repo.ingest(source.id, listing, seenInLoad = loadNumber)) {
                is IngestResult.Created -> report.copy(created = report.created + 1)
                is IngestResult.Updated -> report.copy(updated = report.updated + 1)
                is IngestResult.Duplicate -> report.copy(duplicates = report.duplicates + 1)
            }
        }

    private fun notModified(source: CatalogSource): CheckReport = applyToAll(source, CheckReport()) {
        when {
            source.goodLoads > 0 && inLastLoad(source, it) -> CheckResult.Loaded(it.toListing())
            source.kind == SourceKind.FEED -> null
            else -> CheckResult.NotFound
        }
    }

    /**
     * The source address itself is gone. For a page with several products that is more likely a moved page. A feed's
     * products outside its last load (older entries that fell off it) are not judged at all, as everywhere else.
     */
    private fun gone(source: CatalogSource): CheckReport {
        val onSale = repo.products(source.id).count { it.state in LIVE_STATES && it.counters.notFoundLoads == 0 }
        if (onSale > 1) return failAll(source, "the source page was not found (404); not judging its products")
        return applyToAll(source, CheckReport()) {
            if (source.kind == SourceKind.FEED && !(source.goodLoads > 0 && inLastLoad(source, it))) null else CheckResult.NotFound
        }
    }

    private fun failAll(source: CatalogSource, reason: String): CheckReport =
        applyToAll(source, CheckReport(failed = reason)) { CheckResult.LoadFailed(reason) }

    /** Applies [result] to every product of the source that is not archived; a null result leaves that product untouched. */
    private fun applyToAll(source: CatalogSource, base: CheckReport, result: (CatalogProduct) -> CheckResult?): CheckReport =
        repo.products(source.id).filter { it.state != ProductState.ARCHIVED }.fold(base) { report, product ->
            when (val applied = result(product)) {
                null -> report
                CheckResult.NotFound -> report.also { repo.applyCheck(product.id, applied) }.copy(notFound = report.notFound + 1)
                is CheckResult.Loaded -> report.also { repo.applyCheck(product.id, applied) }.copy(updated = report.updated + 1)
                is CheckResult.LoadFailed -> report.also { repo.applyCheck(product.id, applied) }
            }
        }

    private companion object {
        val LIVE_STATES = setOf(ProductState.ACTIVE, ProductState.SOLD_OUT, ProductState.UNKNOWN)
    }
}
