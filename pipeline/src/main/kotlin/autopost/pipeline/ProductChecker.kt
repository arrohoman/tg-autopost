package autopost.pipeline

import autopost.core.data.CatalogSource
import autopost.core.data.IngestResult
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.domain.CheckResult
import autopost.core.domain.ProductState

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
            SourceLoad.NotModified -> applyToAll(source, CheckReport()) { CheckResult.Loaded(it.toListing()) }
            SourceLoad.Gone -> applyToAll(source, CheckReport()) { CheckResult.NotFound }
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
        var report = CheckReport()
        load.items.forEach { listing ->
            report = when (repo.ingest(source.id, listing)) {
                is IngestResult.Created -> report.copy(created = report.created + 1)
                is IngestResult.Updated -> report.copy(updated = report.updated + 1)
                is IngestResult.Duplicate -> report.copy(duplicates = report.duplicates + 1)
            }
        }
        val seen = load.items.map { it.externalId }.toSet()
        repo.products(source.id).filter { it.externalId !in seen && it.state != ProductState.ARCHIVED }.forEach {
            repo.applyCheck(it.id, CheckResult.NotFound)
            report = report.copy(notFound = report.notFound + 1)
        }
        sources.saveValidators(source.id, load.etag, load.lastModified)
        return report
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
}
