package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.CatalogSource
import autopost.core.domain.CheckSchedule
import autopost.core.domain.ProductListing
import autopost.testing.FakeClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CheckRunnerTest {
    @TempDir
    lateinit var dir: Path

    /** A clock that follows the test's virtual time, and can jump forward the way a PC does when it sleeps. */
    private class VirtualClock(private val scheduler: TestCoroutineScheduler, private val start: Instant) : Clock() {
        var jumpMs = 0L

        override fun instant(): Instant = start.plusMillis(scheduler.currentTime + jumpMs)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private val epochWindow = Instant.parse("2026-12-18T10:00:00Z") // an even two-hour boundary

    private fun source(id: Long, host: String?) = CatalogSource(
        id, if (host == null) autopost.core.domain.SourceKind.CHANNEL else autopost.core.domain.SourceKind.WEBSITE,
        "https://$host/x", host, autopost.core.domain.ProductType.GAME_COINS, "", null, true, null, null, null,
    )

    // ------------------------------------------------------------------------------------------ the site gate

    @Test
    fun `at most 4 different sites are read at once`(): Unit = runTest {
        val gate = SiteGate(nowMs = { testScheduler.currentTime })
        var running = 0
        var peak = 0
        (1..10).forEach { n ->
            launch {
                gate.run("site$n.example") {
                    running++
                    peak = maxOf(peak, running)
                    delay(10_000)
                    running--
                }
            }
        }
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(4, peak)
    }

    @Test
    fun `one request every 2 seconds to the same site, however many are waiting`(): Unit = runTest {
        val gate = SiteGate(nowMs = { testScheduler.currentTime })
        val starts = mutableListOf<Long>()
        repeat(5) { launch { gate.run("shop.example") { starts += testScheduler.currentTime } } }
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(5, starts.size)
        starts.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 2_000, "starts $a then $b") }
    }

    @Test
    fun `a queue of pages from one site does not use up the slots other sites need`(): Unit = runTest {
        val gate = SiteGate(nowMs = { testScheduler.currentTime })
        val started = mutableMapOf<String, Long>()
        repeat(8) { n ->
            launch {
                gate.run("busy.example") {
                    started["busy$n"] = testScheduler.currentTime
                    delay(5_000)
                }
            }
        }
        listOf("a", "b", "c").forEach { h -> launch { gate.run("$h.example") { started[h] = testScheduler.currentTime } } }
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(listOf("a", "b", "c").all { it in started }, "other sites started: $started")
    }

    @Test
    fun `reading a channel is not limited by the website gate`(): Unit = runTest {
        val gate = SiteGate(maxSites = 1, nowMs = { testScheduler.currentTime })
        var n = 0
        repeat(5) { launch { gate.run(null) { n++ } } }
        runCurrent()
        assertEquals(5, n)
    }

    // ------------------------------------------------------------------------------------------ the two-hour loop

    private fun runnerWith(db: Db, clock: Clock, scheduler: TestCoroutineScheduler, log: MutableList<Pair<Long, Long>>) = CheckRunner(
        db.sources,
        checksOf({ s ->
            log += s.id to scheduler.currentTime
            CheckReport()
        }),
        clock,
        SiteGate(nowMs = { scheduler.currentTime }),
    )

    @Test
    fun `4 sources are spread 30 minutes apart and each runs once every 2 hours`(): Unit = runTest {
        val clock = VirtualClock(testScheduler, epochWindow.plusSeconds(1))
        openDb(dir, FakeClock()).use { db ->
            val ids = (1..4).map { db.website("https://site$it.example/list").id }
            val log = mutableListOf<Pair<Long, Long>>()
            val job = launch { runnerWith(db, clock, testScheduler, log).runForever() }
            advanceTimeBy(Duration.ofHours(4).toMillis())
            runCurrent()
            job.cancel()
            // From 10:00:01 the spots 30, 60, 90 and 120 minutes into each window come due: 8 runs in 4 hours, 30 minutes apart.
            assertEquals(8, log.size, "$log")
            log.zipWithNext().forEach { (a, b) -> assertEquals(Duration.ofMinutes(30).toMillis(), b.second - a.second) }
            // Every source runs exactly twice in the 4 hours, in a fixed order.
            assertEquals(listOf(ids[1], ids[2], ids[3], ids[0], ids[1], ids[2], ids[3], ids[0]), log.map { it.first })
        }
    }

    @Test
    fun `a PC that sleeps for 5 hours runs each source once on waking, not the missed checks`(): Unit = runTest {
        val clock = VirtualClock(testScheduler, epochWindow.plusSeconds(1))
        openDb(dir, FakeClock()).use { db ->
            repeat(4) { db.website("https://site$it.example/list") }
            val log = mutableListOf<Pair<Long, Long>>()
            val job = launch { runnerWith(db, clock, testScheduler, log).runForever() }
            advanceTimeBy(Duration.ofMinutes(40).toMillis())
            runCurrent()
            val before = log.size
            clock.jumpMs = Duration.ofHours(5).toMillis() // the lid closes; the wall clock moves on
            advanceTimeBy(Duration.ofHours(2).toMillis())
            runCurrent()
            job.cancel()
            val after = log.drop(before)
            assertTrue(after.size <= 5, "no burst of catch-up checks, got ${after.size}")
            after.zipWithNext().forEach { (a, b) ->
                assertTrue(b.second - a.second >= Duration.ofMinutes(1).toMillis(), "runs too close: $a $b")
            }
        }
    }

    @Test
    fun `with nothing listed the loop idles and checks again`(): Unit = runTest {
        val clock = VirtualClock(testScheduler, epochWindow)
        openDb(dir, FakeClock()).use { db ->
            val log = mutableListOf<Pair<Long, Long>>()
            val job = launch { runnerWith(db, clock, testScheduler, log).runForever() }
            advanceTimeBy(Duration.ofMinutes(10).toMillis())
            runCurrent()
            assertTrue(log.isEmpty())
            db.website("https://late.example/list")
            advanceTimeBy(Duration.ofHours(2).toMillis())
            runCurrent()
            job.cancel()
            assertEquals(1, log.size)
        }
    }

    // ------------------------------------------------------------------------------------------ check now, bugs, alerts

    @Test
    fun `check now touches only enabled, listed sources`(): Unit = runTest {
        openDb(dir, FakeClock()).use { db ->
            val a = db.website("https://a.example/list")
            val b = db.website("https://b.example/list")
            db.sources.setSourceEnabled(b.id, false, "owner")
            val seen = mutableListOf<Long>()
            val runner = CheckRunner(
                db.sources,
                checksOf({ s ->
                    seen += s.id
                    CheckReport()
                }),
                VirtualClock(testScheduler, epochWindow),
                SiteGate(nowMs = { testScheduler.currentTime }),
            )
            assertEquals(setOf(a.id), runner.runAllNow().keys)
            assertEquals(listOf(a.id), seen)
        }
    }

    @Test
    fun `a bug in one check is reported and the other sources still run`(): Unit = runTest {
        openDb(dir, FakeClock()).use { db ->
            val bad = db.website("https://bad.example/list")
            val good = db.website("https://good.example/list")
            val runner = CheckRunner(
                db.sources,
                checksOf({ s -> if (s.id == bad.id) error("boom") else CheckReport(created = 1) }),
                VirtualClock(testScheduler, epochWindow),
                SiteGate(nowMs = { testScheduler.currentTime }),
            )
            val reports = runner.runAllNow()
            assertEquals("internal error: IllegalStateException", reports[bad.id]?.failed)
            assertEquals(CheckReport(created = 1), reports[good.id])
        }
    }

    @Test
    fun `a channel source with no reader fails cleanly`(): Unit = runTest {
        openDb(dir, FakeClock()).use { db ->
            val runner = CheckRunner(
                db.sources,
                checksOf({ CheckReport() }),
                VirtualClock(testScheduler, epochWindow),
                SiteGate(nowMs = { testScheduler.currentTime }),
            )
            assertEquals("no reader for this kind of source", runner.runOne(source(1, null)).failed)
        }
    }

    @Test
    fun `24 hours of failed checks reach the alert hook once a day`(): Unit = runTest {
        val clock = FakeClock()
        openDb(dir, clock).use { db ->
            val src = db.website()
            db.repo.ingest(src.id, ProductListing("a", "Coins", "d", "i", "l", null, true))
            val alerts = mutableListOf<List<CatalogProduct>>()
            val monitor = FailedCheckMonitor(db.repo, FailedCheckAlertSink { alerts += it })
            val runner = CheckRunner(
                db.sources,
                checksOf({ CheckReport(failed = "down") }),
                clock,
                SiteGate(nowMs = { testScheduler.currentTime }),
                monitor,
            )
            clock.advance(Duration.ofHours(23))
            runner.runAllNow()
            assertTrue(alerts.isEmpty())
            clock.advance(Duration.ofHours(2))
            runner.runAllNow()
            assertEquals(1, alerts.size)
            assertEquals(listOf("a"), alerts.single().map { it.externalId })
            runner.runAllNow()
            assertEquals(1, alerts.size) // once a day
            clock.advance(Duration.ofHours(24))
            runner.runAllNow()
            assertEquals(2, alerts.size)
        }
    }

    @Test
    fun `the spread keeps the two-hour interval and the site limits from the plan`() {
        assertEquals(Duration.ofHours(2), CheckSchedule.INTERVAL)
        assertEquals(4, CheckSchedule.MAX_SITES_AT_ONCE)
        assertEquals(Duration.ofSeconds(2), CheckSchedule.GAP_PER_SITE)
    }

    @Test
    fun `a source is never checked twice at once`(): Unit = runTest {
        openDb(dir, FakeClock()).use { db ->
            val src = db.website()
            val runner = CheckRunner(
                db.sources,
                checksOf({
                    delay(5_000)
                    CheckReport(created = 1)
                }),
                VirtualClock(testScheduler, epochWindow),
                SiteGate(nowMs = { testScheduler.currentTime }),
            )
            val first = async { runner.runOne(src) }
            runCurrent()
            assertEquals("the previous check of this source is still running", runner.runOne(src).failed)
            advanceTimeBy(6_000)
            assertEquals(CheckReport(created = 1), first.await())
        }
    }

    @Test
    fun `a source warning reaches the alert hook at most once a day`(): Unit = runTest {
        val clock = FakeClock()
        openDb(dir, clock).use { db ->
            db.website()
            val warnings = mutableListOf<String>()
            val sink = object : FailedCheckAlertSink {
                override fun alert(products: List<CatalogProduct>) = Unit

                override fun sourceWarning(source: CatalogSource, message: String) {
                    warnings += message
                }
            }
            val runner = CheckRunner(
                db.sources,
                checksOf({ CheckReport(warning = "the page loaded but showed no products") }),
                clock,
                SiteGate(nowMs = { testScheduler.currentTime }),
                FailedCheckMonitor(db.repo, sink, clock),
            )
            runner.runAllNow()
            runner.runAllNow()
            assertEquals(1, warnings.size)
            clock.advance(Duration.ofHours(25))
            runner.runAllNow()
            assertEquals(2, warnings.size)
        }
    }
}
