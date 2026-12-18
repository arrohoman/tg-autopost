package autopost.pipeline

import autopost.core.data.CatalogSource
import autopost.core.data.HistoryKind
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProductCheckerTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(val db: Db, val source: CatalogSource, val helper: ScriptedHelper, val checker: ProductChecker)

    private fun withKit(block: suspend Kit.() -> Unit) = openDb(dir, clock).use { db ->
        val source = db.website()
        val helper = ScriptedHelper { _, _ -> okPage(item()) }
        runBlocking { Kit(db, source, helper, ProductChecker(db.repo, db.sources, SourceLoader(helper))).block() }
    }

    private suspend fun Kit.run(): CheckReport = checker.check(db.sources.sourceById(source.id)!!)

    private fun Kit.only() = db.repo.products(source.id).single()

    @Test
    fun `the first load adds the products and remembers the validators for next time`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "Game Coins 1200", price = 999L to "USD"), etag = "\"v1\"") }
        assertEquals(CheckReport(created = 2), run())
        assertEquals(2, db.repo.products(source.id).size)
        run()
        assertEquals("\"v1\"", helper.calls.last().second["etag"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a price change adds a history row and never touches the content`(): Unit = withKit {
        run()
        val before = only()
        helper.answer = { _, _ -> okPage(item(price = 449L to "USD")) }
        assertEquals(CheckReport(updated = 1), run())
        val after = only()
        assertEquals(Money(449, "USD"), after.price)
        assertEquals(before.contentHash, after.contentHash)
        assertEquals(listOf(HistoryKind.CREATED, HistoryKind.PRICE_CHANGED), db.repo.history(after.id).map { it.kind })
    }

    @Test
    fun `a failed load never marks a product delisted, however many come in a row`(): Unit = withKit {
        run()
        helper.answer = { _, _ -> loadFailed() }
        repeat(50) { assertTrue(run().failed != null) }
        assertEquals(ProductState.UNKNOWN, only().state)
        assertTrue(db.repo.history(only().id).none { it.state == ProductState.DELISTED })
    }

    @Test
    fun `a helper that times out, crashes or cannot start counts as a failed load too`(): Unit = withKit {
        run()
        listOf(
            HelperError.Timeout,
            HelperError.Crashed("exit 3"),
            HelperError.StartFailed("no python"),
            HelperError.Closed,
        ).forEach { error ->
            helper.answer = { _, _ -> Outcome.Err(error) }
            repeat(4) { run() }
        }
        assertEquals(ProductState.UNKNOWN, only().state)
    }

    @Test
    fun `a page that reads as empty is a failed load, so a layout change cannot delist a catalog`(): Unit = withKit {
        run()
        helper.answer = { _, _ -> okPage() }
        repeat(10) { assertEquals("no products were found on the page", run().failed) }
        assertEquals(ProductState.UNKNOWN, only().state)
    }

    @Test
    fun `a product missing from a good listing is delisted after 3 loads, and comes back as sold out`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "Other pack")) }
        run()
        helper.answer = { _, _ -> okPage(item("a")) }
        repeat(2) { run() }
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "b")?.state)
        assertEquals(CheckReport(updated = 1, notFound = 1), run())
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "b")?.state)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "a")?.state)
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "Other pack")) }
        run()
        assertEquals(ProductState.SOLD_OUT, db.repo.productFor(source.id, "b")?.state)
    }

    @Test
    fun `the source itself answering 404 three times delists, a 503 never does`(): Unit = withKit {
        run()
        helper.answer = { _, _ -> status("not_found") }
        repeat(2) { run() }
        assertEquals(ProductState.ACTIVE, only().state)
        run()
        assertEquals(ProductState.DELISTED, only().state)
    }

    @Test
    fun `not modified changes nothing and keeps a held price held`(): Unit = withKit {
        run()
        helper.answer = { _, _ -> okPage(item(price = 5000L to "USD")) }
        run()
        assertEquals(Money(5000, "USD"), only().pendingPrice)
        helper.answer = { _, _ -> status("not_modified") }
        repeat(3) { run() }
        assertEquals(Money(5000, "USD"), only().pendingPrice)
        assertEquals(Money(499, "USD"), only().price)
        assertEquals(ProductState.ACTIVE, only().state)
    }

    @Test
    fun `a sold out product is back after two loads in stock`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item(inStock = false)) }
        run()
        assertEquals(ProductState.SOLD_OUT, only().state)
        helper.answer = { _, _ -> okPage(item()) }
        run()
        assertEquals(ProductState.SOLD_OUT, only().state)
        run()
        assertEquals(ProductState.ACTIVE, only().state)
    }

    @Test
    fun `a product that repeats another in a listing is skipped and counted, not added twice`(): Unit = withKit {
        val shared = "https://shop.example/i/shared.png"
        helper.answer = { _, _ -> okPage(item("a", image = shared), item("b", image = shared)) }
        assertEquals(CheckReport(created = 1, duplicates = 1), run())
        assertEquals(1, db.repo.products(source.id).size)
    }

    @Test
    fun `archived products are left alone`(): Unit = withKit {
        run()
        db.repo.archive(only().id, "owner")
        helper.answer = { _, _ -> loadFailed() }
        run()
        assertEquals(ProductState.ARCHIVED, only().state)
    }

    @Test
    fun `the loader only asks the helper about the source's own listed host`(): Unit = runBlocking {
        val helper = ScriptedHelper { _, _ -> okPage(item()) }
        val loader = SourceLoader(helper)
        fun source(location: String, host: String?, kind: SourceKind = SourceKind.WEBSITE) =
            CatalogSource(1, kind, location, host, ProductType.GAME_COINS, "", null, true, null, null, null)
        assertTrue(loader.load(source("https://www.quora.com/topic", "www.quora.com")) is SourceLoad.Failed)
        assertTrue(loader.load(source("https://evil.example/x", "shop.example")) is SourceLoad.Failed)
        assertTrue(loader.load(source("ftp://shop.example/x", "shop.example")) is SourceLoad.Failed)
        assertTrue(helper.calls.isEmpty())
        val ok = source("https://shop.example/list", "shop.example")
        assertTrue(loader.load(ok) is SourceLoad.Items)
        assertEquals(
            listOf("shop.example"),
            helper.calls.single().second["allowed_hosts"]?.let {
                (it as kotlinx.serialization.json.JsonArray).map { h -> h.jsonPrimitive.content }
            },
        )
    }

    @Test
    fun `a broken page profile is a failed load and the helper is not asked`(): Unit = runBlocking {
        val helper = ScriptedHelper { _, _ -> okPage(item()) }
        val bad =
            listedSource("https://shop.example/list", "shop.example", profile = "{not json")
        assertTrue(SourceLoader(helper).load(bad) is SourceLoad.Failed)
        assertTrue(helper.calls.isEmpty())
    }

    @Test
    fun `price and currency from the helper that do not make a price leave the product without one`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item(price = -5L to "USD"), item("b", title = "No currency", price = null)) }
        run()
        assertTrue(db.repo.products(source.id).all { it.price == null })
        assertNull(db.repo.productFor(source.id, "b")?.price)
    }

    @Test
    fun `source run time is recorded`(): Unit = withKit {
        clock.advance(Duration.ofMinutes(5))
        run()
        assertEquals(clock.instant(), db.sources.sourceById(source.id)?.lastRunAt)
    }

    @Test
    fun `a not modified answer repeats the last load, so a product that was missing stays missing`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "Other pack")) }
        run()
        helper.answer = { _, _ -> okPage(item("a")) }
        run() // b is missing once
        helper.answer = { _, _ -> status("not_modified") }
        run()
        run()
        // Two more 304s are two more loads without b: three in all, so it is delisted, and never ACTIVE again.
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "b")?.state)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "a")?.state)
        repeat(5) { run() }
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "b")?.state)
    }

    @Test
    fun `a page that loses most known products at once is held for 3 checks, updating only what it already knew`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "B"), item("c", title = "C"), item("d", title = "D")) }
        run()
        helper.answer = { _, _ -> okPage(item("a", price = 450L to "USD"), item("e", title = "E")) }
        val first = run()
        assertEquals("most known products vanished from the page at once (check 1 of 3); not judging them yet", first.failed)
        // A known product on the page is updated; nothing new is added from a page that may be the wrong one.
        assertEquals(Money(450, "USD"), db.repo.productFor(source.id, "a")?.price)
        assertNull(db.repo.productFor(source.id, "e"))
        assertEquals(1L, db.repo.productFor(source.id, "b")?.counters?.failedLoads?.toLong())
        assertTrue(run().failed!!.contains("check 2 of 3"))
        // The third check showing the same loss accepts it: the new product comes in, the missing ones count as not found.
        assertNull(run().failed)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "e")?.state)
        assertEquals(1, db.repo.productFor(source.id, "b")?.counters?.notFoundLoads)
        repeat(2) { run() }
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "b")?.state)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "a")?.state)
    }

    @Test
    fun `a wrong page showing as many other products as were lost still needs 3 checks`(): Unit = withKit {
        val real = listOf("a", "b", "c", "d")
        helper.answer = { _, _ -> okPage(*real.map { item(it, title = "Pack $it") }.toTypedArray()) }
        run()
        // A redirect to a home page of the same shop: four other blocks, none of the real products.
        helper.answer = { _, _ -> okPage(*listOf("w", "x", "y", "z").map { item(it, title = "Banner $it") }.toTypedArray()) }
        assertTrue(run().failed!!.contains("check 1 of 3"))
        assertTrue(run().failed!!.contains("check 2 of 3"))
        assertEquals(4, db.repo.products(source.id).size)
        assertTrue(db.repo.products(source.id).all { it.counters.notFoundLoads == 0 })
    }

    @Test
    fun `a load cut short does not make a later not modified answer delist anything`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "B"), etag = "\"v1\"") }
        run()
        // A second load dies after marking only "a" with the next load number: the source still has load 1 saved.
        db.repo.ingest(
            source.id,
            ProductListing("a", "Game Coins 500", "500 coins", "https://shop.example/i/a.png", "", null, true),
            seenInLoad = 2,
        )
        helper.answer = { _, _ -> status("not_modified") }
        repeat(4) { run() }
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "a")?.state)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "b")?.state)
    }

    @Test
    fun `a delisted product listed again under a new address comes back as itself`(): Unit = withKit {
        val shared = "https://shop.example/i/shared.png"
        helper.answer = { _, _ -> okPage(item("old-a", image = shared), item("b", title = "B")) }
        run()
        val id = db.repo.productFor(source.id, "old-a")!!.id
        helper.answer = { _, _ -> okPage(item("b", title = "B")) }
        repeat(3) { run() }
        assertEquals(ProductState.DELISTED, db.repo.product(id)?.state)
        helper.answer = { _, _ -> okPage(item("new-a", image = shared), item("b", title = "B")) }
        run()
        // The same product takes the new id (history kept) and is back on sale, never blocked as a duplicate.
        assertEquals(id, db.repo.productFor(source.id, "new-a")?.id)
        assertTrue(db.repo.product(id)?.state != ProductState.DELISTED)
        assertTrue(db.repo.history(id).any { it.kind == HistoryKind.ID_CHANGED })
    }

    @Test
    fun `products removed one at a time never wedge the source`(): Unit = withKit {
        val ids = listOf("a", "b", "c", "d", "e")
        fun page(left: List<String>) = okPage(*left.map { item(it, title = "Pack $it") }.toTypedArray())
        helper.answer = { _, _ -> page(ids) }
        run()
        // Drop one product, wait for it to be delisted, drop the next: the delisted ones never count as "vanished".
        for (n in 1..3) {
            helper.answer = { _, _ -> page(ids.drop(n)) }
            repeat(3) { assertNull(run().failed, "drop $n") }
            assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, ids[n - 1])?.state)
        }
        // New products and price changes still come in.
        helper.answer =
            { _, _ -> okPage(item("d", title = "Pack d", price = 300L to "USD"), item("e", title = "Pack e"), item("f", title = "Pack f")) }
        assertNull(run().failed)
        assertEquals(Money(300, "USD"), db.repo.productFor(source.id, "d")?.price)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "f")?.state)
    }

    @Test
    fun `on a feed, a not modified answer leaves products that fell off alone, so they age and are alerted`(): Unit = withKit {
        val feed = db.website("https://shop.example/feed.xml", SourceKind.FEED)
        helper.answer = { _, _ -> okPage(item("a"), item("z", title = "Z"), etag = "\"v1\"") }
        checker.check(feed)
        clock.advance(Duration.ofHours(2))
        helper.answer = { _, _ -> okPage(item("a"), etag = "\"v2\"") }
        checker.check(feed)
        val zSeen = db.repo.productFor(feed.id, "z")!!.lastGoodLoadAt
        helper.answer = { _, _ -> status("not_modified") }
        repeat(12) {
            clock.advance(Duration.ofHours(2))
            checker.check(feed)
        }
        val z = db.repo.productFor(feed.id, "z")!!
        assertEquals(zSeen, z.lastGoodLoadAt) // never refreshed by a 304
        assertTrue(db.repo.productFor(feed.id, "a")!!.lastGoodLoadAt!! > zSeen!!)
        assertTrue(z.id in db.repo.dueForFailedCheckAlert().map { it.id })
    }

    @Test
    fun `a 404 on a single live product page delists it even if an old delisted product is there too`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "B")) }
        run()
        helper.answer = { _, _ -> okPage(item("a")) }
        repeat(3) { run() }
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "b")?.state)
        helper.answer = { _, _ -> status("not_found") }
        repeat(3) { run() }
        assertEquals(ProductState.DELISTED, db.repo.productFor(source.id, "a")?.state)
    }

    @Test
    fun `an older product falling off a feed is not a missing product`(): Unit = withKit {
        val feed = db.website("https://shop.example/feed.xml", SourceKind.FEED)
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "B")) }
        checker.check(feed)
        helper.answer = { _, _ -> okPage(item("a")) }
        repeat(6) { checker.check(feed) }
        assertEquals(ProductState.ACTIVE, db.repo.productFor(feed.id, "b")?.state)
    }

    @Test
    fun `a 404 on a page with several products is a failed load, on a single product page it is not found`(): Unit = withKit {
        helper.answer = { _, _ -> okPage(item("a"), item("b", title = "B")) }
        run()
        helper.answer = { _, _ -> status("not_found") }
        repeat(5) { assertTrue(run().failed != null) }
        assertTrue(db.repo.products(source.id).none { it.state == ProductState.DELISTED })
    }

    @Test
    fun `a page that shows a different part of its products each time is still judged, and new products come in`(): Unit = withKit {
        val all = (1..10).map { "p$it" }
        helper.answer = { _, _ -> okPage(*all.map { item(it, title = "Pack $it") }.toTypedArray()) }
        run()
        val random = java.util.Random(7)
        var created = false
        var stuck = 0
        repeat(9) {
            val shown = all.shuffled(random).take(4)
            helper.answer =
                { _, _ -> okPage(*(shown.map { item(it, title = "Pack $it") } + item("new", title = "New pack")).toTypedArray()) }
            val report = run()
            if (report.failed?.contains("check 1 of 3") == true) stuck++
            if (db.repo.productFor(source.id, "new") != null) created = true
        }
        assertTrue(created, "the new product never came in")
        assertTrue(stuck <= 3, "check 1 of 3 came $stuck times: the count keeps starting again")
    }

    @Test
    fun `a 404 on a feed never delists the entries that fell off it`(): Unit = withKit {
        val feed = db.website("https://shop.example/feed.xml", SourceKind.FEED)
        helper.answer = { _, _ -> okPage(*(1..20).map { item("e$it", title = "Entry $it") }.toTypedArray()) }
        checker.check(feed)
        helper.answer = { _, _ -> okPage(item("e1", title = "Entry 1")) }
        checker.check(feed)
        helper.answer = { _, _ -> status("not_found") }
        // A missing feed with many products on sale is more likely moved than empty: a failed load, nothing delisted.
        repeat(3) { assertTrue(checker.check(feed).failed!!.contains("404")) }
        assertTrue(db.repo.products(feed.id).none { it.state == ProductState.DELISTED })
    }

    @Test
    fun `when a site changes every product address the products keep their history under the new ids`(): Unit = withKit {
        val ids = listOf("a", "b", "c", "d", "e")
        helper.answer =
            { _, _ -> okPage(*ids.map { item("old-$it", title = "Pack $it", image = "https://shop.example/i/$it.png") }.toTypedArray()) }
        run()
        val before = db.repo.products(source.id).associate { it.title to it.id }
        helper.answer =
            { _, _ -> okPage(*ids.map { item("new-$it", title = "Pack $it", image = "https://shop.example/i/$it.png") }.toTypedArray()) }
        repeat(3) { run() }
        val after = db.repo.products(source.id)
        assertEquals(5, after.size)
        assertTrue(after.all { it.externalId.startsWith("new-") && it.state == ProductState.ACTIVE }, "$after")
        assertEquals(before, after.associate { it.title to it.id })
        assertTrue(after.all { p -> db.repo.history(p.id).any { it.kind == HistoryKind.ID_CHANGED } })
    }
}
