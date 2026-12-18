package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.CatalogSource
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.domain.CheckSchedule
import autopost.core.domain.FailedCheckAlerts
import autopost.core.domain.SourceKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * The politeness rules for reading websites: at most [maxSites] different sites at once, and one request every [gap]
 * to the same site (PLAN.md Sprint 5). A site is a host. Channel reads (no host) are not limited here.
 */
class SiteGate(
    private val maxSites: Int = CheckSchedule.MAX_SITES_AT_ONCE,
    private val gap: Duration = CheckSchedule.GAP_PER_SITE,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private class Site {
        val turn = Mutex()
        var lastStartMs = Long.MIN_VALUE / 2
    }

    private val slots = Semaphore(maxSites)
    private val sites = ConcurrentHashMap<String, Site>()

    suspend fun <T> run(host: String?, block: suspend () -> T): T {
        if (host == null) return block()
        val site = sites.getOrPut(host) { Site() }
        // The site's own turn comes first, so a queue of pages from one site never uses up the slots other sites need.
        return site.turn.withLock {
            slots.withPermit {
                val wait = site.lastStartMs + gap.toMillis() - nowMs()
                if (wait > 0) delay(wait)
                site.lastStartMs = nowMs()
                block()
            }
        }
    }
}

/** The hook Sprint 9's approval bot plugs into: products whose checks have failed for 24 hours, and source warnings. */
fun interface FailedCheckAlertSink {
    fun alert(products: List<CatalogProduct>)

    /** A source needs a look (a page that suddenly shows no products). At most once a day per source. */
    fun sourceWarning(source: CatalogSource, message: String) = Unit
}

/** Once a day per product, tells the sink about products with no good load for 24 hours; once a day per source, warnings. */
class FailedCheckMonitor(
    private val repo: ProductRepository,
    private val sink: FailedCheckAlertSink,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val warned = ConcurrentHashMap<Long, Instant>()

    fun warn(source: CatalogSource, message: String) {
        val now = clock.instant()
        val last = warned[source.id]
        if (last != null && Duration.between(last, now) < FailedCheckAlerts.AFTER) return
        warned[source.id] = now
        sink.sourceWarning(source, message)
    }

    fun tick(): Int {
        val due = repo.dueForFailedCheckAlert()
        if (due.isEmpty()) return 0
        sink.alert(due)
        due.forEach { repo.markAlerted(it.id) }
        return due.size
    }
}

/**
 * Runs every enabled source once every two hours, each at its own spot inside the window, within the [SiteGate] limits.
 * After a sleep or a restart it waits for the next spot: it never runs a pile of missed checks at once (guardrail 13).
 */
class CheckRunner(
    private val sources: ProductSources,
    private val checks: Map<SourceKind, SourceCheck>,
    private val clock: Clock,
    private val gate: SiteGate = SiteGate(),
    private val monitor: FailedCheckMonitor? = null,
    private val log: (String) -> Unit = {},
) {
    private val inFlight = ConcurrentHashMap.newKeySet<Long>()

    /** Checks one source now, within the site limits. A bug in one check never stops the others. */
    suspend fun runOne(source: CatalogSource): CheckReport {
        val check = checks[source.kind] ?: return CheckReport(failed = "no reader for this kind of source")
        // One check of a source at a time: a slow site must not pile up runs behind itself.
        if (!inFlight.add(source.id)) return CheckReport(failed = "the previous check of this source is still running")
        return try {
            val report = gate.run(source.host) { check.check(source) }
            report.warning?.let { monitor?.warn(source, it) }
            monitor?.tick()
            report
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log("check of source ${source.id} failed: ${e::class.simpleName}")
            CheckReport(failed = "internal error: ${e::class.simpleName}")
        } finally {
            inFlight.remove(source.id)
        }
    }

    /** "Check now": every enabled source, all at once, still within the limits. Only listed, enabled sources are touched. */
    suspend fun runAllNow(): Map<Long, CheckReport> = coroutineScope {
        sources.sources(enabledOnly = true).map { source -> async { source.id to runOne(source) } }.awaitAll().toMap()
    }

    /** The two-hour loop. Runs until its coroutine is cancelled. */
    suspend fun runForever() = coroutineScope {
        var cursor = clock.instant()
        while (coroutineContext.isActive) {
            val enabled = sources.sources(enabledOnly = true)
            if (enabled.isEmpty()) {
                delay(IDLE_RECHECK.toMillis())
                cursor = clock.instant()
                continue
            }
            val next = enabled.mapIndexed { index, s -> s to CheckSchedule.nextRun(cursor, CheckSchedule.offset(index, enabled.size)) }
                .minBy { it.second }
            val wait = Duration.between(clock.instant(), next.second)
            if (!wait.isNegative) delay(wait.toMillis())
            // Not awaited: a slow site must not hold up the next source's turn.
            launch { runOne(next.first) }
            cursor = maxOf(next.second, clock.instant()).plusMillis(1)
        }
    }

    private companion object {
        val IDLE_RECHECK: Duration = Duration.ofMinutes(1)
    }
}

/** One checker for websites and feeds, and optionally one for channels. */
fun checksOf(web: SourceCheck, channel: SourceCheck? = null): Map<SourceKind, SourceCheck> = listOfNotNull(
    SourceKind.WEBSITE to web,
    SourceKind.FEED to web,
    channel?.let { SourceKind.CHANNEL to it },
).toMap()
