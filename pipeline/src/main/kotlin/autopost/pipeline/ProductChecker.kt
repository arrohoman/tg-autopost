package autopost.pipeline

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
)

/** One way to check one listed source: a website or feed through the helper, or a channel through its account. */
fun interface SourceCheck {
    suspend fun check(source: CatalogSource): CheckReport
}

/**
 * Reads one website page or feed and tells every product in it what happened. Rules that matter:
 * a failed load never says "not found"; a page that parses to nothing counts as a failed load (a layout change must
 * not delist a whole catalog); a not-modified answer is applied as "nothing changed since last time".
 */
class ProductChecker(private val repo: ProductRepository, private val sources: ProductSources, private val loader: SourceLoader) :
    SourceCheck {
    override suspend fun check(source: CatalogSource): CheckReport {
        val report = when (val load = loader.load(source)) {
            is SourceLoad.Items -> applyItems(source, load)
            // "Nothing changed" repeats the last load: a product that was missing then is still missing now.
            SourceLoad.NotModified -> applyToAll(source, CheckReport()) {
                if (it.state == ProductState.DELISTED ||
                    it.counters.notFoundLoads > 0
                ) {
                    CheckResult.NotFound
                } else {
                    CheckResult.Loaded(it.toListing())
                }
            }
            SourceLoad.Gone -> gone(source)
            is SourceLoad.Failed -> applyToAll(source, CheckReport(failed = load.reason)) { CheckResult.LoadFailed(load.reason) }
        }
        sources.touchSourceRun(source.id)
        return report
    }

    private fun applyItems(source: CatalogSource, load: SourceLoad.Items): CheckReport {
        if (load.items.isEmpty()) {
            val reason = "no products were found on the page"
            return applyToAll(source, CheckReport(failed = reason)) { CheckResult.LoadFailed(reason) }
        }
        val known = repo.products(source.id).filter { it.state != ProductState.ARCHIVED }
        val seen = load.items.map { it.externalId }.toSet()
        // A page that suddenly lacks most of what it had is more likely a changed layout or a block page than a sold-out shop.
        if (source.kind != SourceKind.FEED && known.size >= MASS_LOSS_MIN && known.count { it.externalId !in seen } * 2 > known.size) {
            val reason = "most known products vanished from the page at once"
            return applyToAll(source, CheckReport(failed = reason)) { CheckResult.LoadFailed(reason) }
        }
        var report = CheckReport()
        load.items.forEach { listing ->
            report = when (repo.ingest(source.id, listing)) {
                is IngestResult.Created -> report.copy(created = report.created + 1)
                is IngestResult.Updated -> report.copy(updated = report.updated + 1)
                is IngestResult.Duplicate -> report.copy(duplicates = report.duplicates + 1)
            }
        }
        // A feed carries only its newest entries, so an older product falling off it says nothing about the product.
        if (source.kind != SourceKind.FEED) {
            known.filter { it.externalId !in seen }.forEach {
                repo.applyCheck(it.id, CheckResult.NotFound)
                report = report.copy(notFound = report.notFound + 1)
            }
        }
        sources.saveValidators(source.id, load.etag, load.lastModified)
        return report
    }

    /** The source address itself is gone. For a page with many products that is more likely a moved page than all of them gone. */
    private fun gone(source: CatalogSource): CheckReport {
        if (repo.products(source.id).count { it.state != ProductState.ARCHIVED } > 1) {
            val reason = "the source page was not found (404); not judging its products"
            return applyToAll(source, CheckReport(failed = reason)) { CheckResult.LoadFailed(reason) }
        }
        return applyToAll(source, CheckReport()) { CheckResult.NotFound }
    }

    private fun applyToAll(
        source: CatalogSource,
        base: CheckReport,
        result: (autopost.core.data.CatalogProduct) -> CheckResult,
    ): CheckReport {
        var report = base
        repo.products(source.id).filter { it.state != ProductState.ARCHIVED }.forEach {
            val applied = result(it)
            repo.applyCheck(it.id, applied)
            report = when (applied) {
                CheckResult.NotFound -> report.copy(notFound = report.notFound + 1)
                is CheckResult.Loaded -> report.copy(updated = report.updated + 1)
                is CheckResult.LoadFailed -> report
            }
        }
        return report
    }

    private companion object {
        const val MASS_LOSS_MIN = 3
    }
}
