package autopost.core.data

import autopost.core.domain.CheckResult
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.core.domain.SourceProblem
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProductRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val usd = { minor: Long -> Money(minor, "USD") }

    private class Kit(
        val db: OpenDatabase,
        val repo: ProductRepository,
        val sources: ProductSources,
        val posts: ChannelPosts,
        val audit: AuditLog,
        val source: CatalogSource,
    )

    private fun withKit(block: Kit.() -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        val repo = ProductRepository(db.database, clock, audit)
        val sources = ProductSources(db.database, clock, audit)
        val source = (
            sources.addWebSource(
                SourceKind.WEBSITE,
                "https://shop.example/list",
                ProductType.GAME_COINS,
                "",
                "owner",
            ) as Outcome.Ok
            ).value
        Kit(db, repo, sources, ChannelPosts(db.database, repo), audit, source).block()
    }

    private fun listing(
        id: String = "coins-500",
        title: String = "Game Coins 500",
        price: Money? = usd(499),
        inStock: Boolean = true,
        description: String = "500 coins, delivered at once",
    ) = ProductListing(id, title, description, "https://shop.example/i/$id.png", "https://shop.example/p/$id", price, inStock)

    private fun Kit.create(l: ProductListing = listing()): Long = (repo.ingest(source.id, l) as IngestResult.Created).productId

    private fun Kit.check(id: Long, result: CheckResult) = repo.applyCheck(id, result)

    private fun Kit.load(id: Long, l: ProductListing) = repo.applyCheck(id, CheckResult.Loaded(l))

    private fun Kit.kinds(id: Long) = repo.history(id).map { it.kind }

    // ---------------------------------------------------------------------------------------------- sources

    @Test
    fun `a website and a feed can be listed once each, and the audit log says who`(): Unit = withKit {
        val feed = sources.addWebSource(SourceKind.FEED, "https://shop.example/feed.xml", ProductType.GIFT_CARDS, "", "owner")
        assertEquals(SourceKind.FEED, (feed as Outcome.Ok).value.feed())
        assertEquals("shop.example", feed.value.host)
        val again = sources.addWebSource(SourceKind.FEED, "https://shop.example/feed.xml", ProductType.GIFT_CARDS, "", "owner")
        assertEquals(AddSourceError.AlreadyListed(feed.value.id), (again as Outcome.Err).error)
        assertTrue(audit.recent().any { it.action == "product.source_added" && it.actor == "owner" })
        assertEquals(2, sources.sources().size)
    }

    private fun CatalogSource.feed() = kind

    @Test
    fun `social sites and things that are not web addresses cannot be listed`(): Unit = withKit {
        val quora = sources.addWebSource(SourceKind.WEBSITE, "https://www.quora.com/topic", ProductType.GAME_COINS, "", "owner")
        assertEquals(AddSourceError.Refused(SourceProblem.NeverRead("www.quora.com")), (quora as Outcome.Err).error)
        val junk = sources.addWebSource(SourceKind.WEBSITE, "not a url", ProductType.GAME_COINS, "", "owner")
        assertEquals(AddSourceError.Refused(SourceProblem.NotAWebAddress), (junk as Outcome.Err).error)
        assertEquals(1, sources.sources().size)
    }

    @Test
    fun `a channel is listed with the account that reads it, and a disabled source drops out of the enabled list`(): Unit = withKit {
        val account = (AccountRepository(db.database, clock, audit).add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val channel = (sources.addChannel(-1001234L, account, ProductType.GIFT_CARDS, "owner") as Outcome.Ok).value
        assertEquals(account, channel.accountId)
        assertIs<Outcome.Err<AddSourceError>>(sources.addChannel(-1001234L, account, ProductType.GIFT_CARDS, "owner"))
        sources.setSourceEnabled(channel.id, false, "owner")
        assertEquals(listOf(source.id), sources.sources(enabledOnly = true).map { it.id })
    }

    // ---------------------------------------------------------------------------------------------- intake

    @Test
    fun `a new listing becomes a product with a CREATED history row, SOLD_OUT when out of stock`(): Unit = withKit {
        val a = create(listing("a"))
        val b = create(listing("b", title = "Other pack", inStock = false))
        assertEquals(ProductState.ACTIVE, repo.product(a)?.state)
        assertEquals(ProductState.SOLD_OUT, repo.product(b)?.state)
        assertEquals(listOf(HistoryKind.CREATED), kinds(a))
        assertEquals(usd(499), repo.product(a)?.price)
        assertEquals(ProductType.GAME_COINS, repo.product(a)?.productType)
    }

    @Test
    fun `the same product from another place is skipped, not added twice`(): Unit = withKit {
        val first = create()
        val second = (
            sources.addWebSource(
                SourceKind.FEED,
                "https://other.example/feed",
                ProductType.GAME_COINS,
                "",
                "owner",
            ) as Outcome.Ok
            ).value
        val dup = repo.ingest(second.id, listing().copy(externalId = "other-id", link = "https://other.example/p"))
        assertEquals(IngestResult.Duplicate(first), dup)
        assertEquals(1, repo.products().size)
    }

    @Test
    fun `a listing already known is a check, not a second product`(): Unit = withKit {
        val id = create()
        val r = repo.ingest(source.id, listing(price = usd(450)))
        assertIs<IngestResult.Updated>(r)
        assertEquals(1, repo.products().size)
        assertEquals(usd(450), repo.product(id)?.price)
    }

    // ---------------------------------------------------------------------------------------------- price

    @Test
    fun `a price change adds a history row and never touches the content hash`(): Unit = withKit {
        val id = create()
        val before = checkNotNull(repo.product(id))
        val applied = load(id, listing(price = usd(449)))
        val after = checkNotNull(repo.product(id))
        assertTrue(applied.priceChanged)
        assertFalse(applied.contentChanged) // so approval is not re-opened
        assertEquals(before.contentHash, after.contentHash)
        assertNotEquals(before.offerHash, after.offerHash)
        assertEquals(usd(449), after.price)
        assertEquals(listOf(HistoryKind.CREATED, HistoryKind.PRICE_CHANGED), kinds(id))
        assertEquals(usd(449), repo.history(id).last().price)
        assertEquals("was \$4.99", repo.history(id).last().detail)
    }

    @Test
    fun `each price change keeps its own row, so the whole price path can be read back`(): Unit = withKit {
        val id = create()
        listOf(450L, 440L, 460L).forEach { load(id, listing(price = usd(it))) }
        assertEquals(listOf(499L, 450L, 440L, 460L), repo.history(id).mapNotNull { it.price?.minor })
    }

    @Test
    fun `the same price again adds no row`(): Unit = withKit {
        val id = create()
        repeat(5) { load(id, listing()) }
        assertEquals(listOf(HistoryKind.CREATED), kinds(id))
    }

    @Test
    fun `a rise above 30 percent is held for one confirmation and the old price stays`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        val applied = load(id, listing(price = usd(1500)))
        val p = checkNotNull(repo.product(id))
        assertTrue(applied.priceHeld && !applied.priceChanged)
        assertEquals(usd(1000), p.price)
        assertEquals(usd(1500), p.pendingPrice)
        assertTrue(p.priceHeld)
        assertEquals(HistoryKind.PRICE_HELD, repo.history(id).last().kind)
        // The same new price seen again changes nothing.
        load(id, listing(price = usd(1500)))
        assertEquals(2, repo.history(id).size)
        // A different new price replaces the held one.
        load(id, listing(price = usd(1800)))
        assertEquals(usd(1800), repo.product(id)?.pendingPrice)
        assertEquals(usd(1000), repo.product(id)?.price)
    }

    @Test
    fun `confirming the held price applies it, records who, and clears the hold`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = usd(1500)))
        val confirmed = repo.confirmPrice(id, usd(1500), "owner")
        assertEquals(usd(1500), (confirmed as Outcome.Ok).value)
        val p = checkNotNull(repo.product(id))
        assertEquals(usd(1500), p.price)
        assertNull(p.pendingPrice)
        assertEquals(HistoryKind.PRICE_CONFIRMED, repo.history(id).last().kind)
        assertTrue(audit.recent().any { it.action == "product.price_confirmed" && it.actor == "owner" && it.subject == "product:$id" })
        assertEquals(PriceConfirmError.NO_PRICE_WAITING, (repo.confirmPrice(id, usd(1500), "owner") as Outcome.Err).error)
        assertEquals(PriceConfirmError.NO_SUCH_PRODUCT, (repo.confirmPrice(999, usd(1), "owner") as Outcome.Err).error)
    }

    @Test
    fun `confirming a price the person was not shown is refused`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = usd(1500)))
        load(id, listing(price = usd(10_000))) // a newer, bigger price replaces the held one before the press
        assertEquals(PriceConfirmError.CHANGED, (repo.confirmPrice(id, usd(1500), "owner") as Outcome.Err).error)
        assertEquals(usd(1000), repo.product(id)?.price)
        assertEquals(usd(10_000), (repo.confirmPrice(id, usd(10_000), "owner") as Outcome.Ok).value)
    }

    @Test
    fun `alerts stop for delisted products and for sources that are switched off`(): Unit = withKit {
        val a = create(listing("a"))
        val b = create(listing("b", title = "Other"))
        clock.advance(Duration.ofHours(30))
        assertEquals(setOf(a, b), repo.dueForFailedCheckAlert().map { it.id }.toSet())
        repeat(3) { check(a, CheckResult.NotFound) }
        sources.setSourceEnabled(source.id, false, "owner")
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
    }

    @Test
    fun `a flood wait is kept per account, covers channels listed later, and a shorter wait never shortens it`(): Unit = withKit {
        val accounts = AccountRepository(db.database, clock, audit)
        val account = (accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val other = (accounts.add("B", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        assertNull(sources.accountWaitUntil(account))
        val long = clock.instant().plus(Duration.ofHours(6))
        sources.blockAccountReads(account, long)
        sources.blockAccountReads(account, clock.instant().plusSeconds(30))
        assertEquals(long, sources.accountWaitUntil(account))
        assertNull(sources.accountWaitUntil(other))
    }

    @Test
    fun `good loads are counted and suspicious checks are counted in a row with what was missing every time`(): Unit = withKit {
        assertEquals(1L, sources.acceptGoodLoad(source.id, "\"v1\"", null))
        assertEquals(2L, sources.acceptGoodLoad(source.id, "\"v2\"", null))
        assertEquals(ProductSources.Suspicion(1, setOf("x", "y")), sources.suspect(source.id, setOf("x", "y")))
        // Counted in a row whatever is missing; what was missing every time is kept.
        assertEquals(ProductSources.Suspicion(2, setOf("y")), sources.suspect(source.id, setOf("y", "z")))
        assertEquals(ProductSources.Suspicion(3, emptySet()), sources.suspect(source.id, setOf("q")))
        sources.acceptGoodLoad(source.id, null, null)
        assertEquals(0, sources.sourceById(source.id)?.suspectCount)
    }

    @Test
    fun `when the page goes back to the confirmed price the hold is released`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = usd(2000)))
        load(id, listing(price = usd(1000)))
        assertNull(repo.product(id)?.pendingPrice)
        assertEquals(HistoryKind.PRICE_RELEASED, repo.history(id).last().kind)
    }

    @Test
    fun `a check that sees nothing new keeps a held price held`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = usd(2000)))
        // A not-modified answer is applied as the product's own listing.
        load(id, checkNotNull(repo.product(id)).toListing())
        assertEquals(usd(2000), repo.product(id)?.pendingPrice)
        assertEquals(usd(1000), repo.product(id)?.price)
    }

    @Test
    fun `a price in another currency is held, and a missing price keeps the old one`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = Money(1000, "EUR")))
        assertEquals(Money(1000, "EUR"), repo.product(id)?.pendingPrice)
        load(id, listing(price = null))
        assertEquals(usd(1000), repo.product(id)?.price)
        assertEquals(Money(1000, "EUR"), repo.product(id)?.pendingPrice)
    }

    @Test
    fun `a normal change while a hold waits replaces the hold`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        load(id, listing(price = usd(2000)))
        load(id, listing(price = usd(1100)))
        val p = checkNotNull(repo.product(id))
        assertEquals(usd(1100), p.price)
        assertNull(p.pendingPrice)
        assertEquals(listOf(HistoryKind.CREATED, HistoryKind.PRICE_HELD, HistoryKind.PRICE_RELEASED, HistoryKind.PRICE_CHANGED), kinds(id))
    }

    // ---------------------------------------------------------------------------------------------- content and stock

    @Test
    fun `a new title changes the content hash and says so`(): Unit = withKit {
        val id = create()
        val before = checkNotNull(repo.product(id)).contentHash
        val applied = load(id, listing(title = "Game Coins 500 (new look)"))
        assertTrue(applied.contentChanged)
        assertNotEquals(before, repo.product(id)?.contentHash)
        assertEquals("Game Coins 500 (new look)", repo.product(id)?.title)
        assertTrue(HistoryKind.CONTENT_CHANGED in kinds(id))
    }

    @Test
    fun `stock changes add a history row but are not content`(): Unit = withKit {
        val id = create()
        val applied = load(id, listing(inStock = false))
        assertTrue(applied.stockChanged && !applied.contentChanged)
        assertEquals(ProductState.SOLD_OUT, repo.product(id)?.state)
        assertEquals(listOf(HistoryKind.CREATED, HistoryKind.STATE_CHANGED, HistoryKind.STOCK_CHANGED), kinds(id))
    }

    // ---------------------------------------------------------------------------------------------- states

    @Test
    fun `a sold out product is ACTIVE again as soon as a load shows it in stock`(): Unit = withKit {
        val id = create(listing(inStock = false))
        load(id, listing())
        assertEquals(ProductState.ACTIVE, repo.product(id)?.state)
    }

    @Test
    fun `a price drop of 30 percent or more is held too`(): Unit = withKit {
        val id = create(listing(price = usd(1000)))
        val applied = load(id, listing(price = usd(600)))
        assertTrue(applied.priceHeld)
        assertEquals(usd(1000), repo.product(id)?.price)
        assertEquals(usd(600), repo.product(id)?.pendingPrice)
        load(id, listing(price = usd(800)))
        assertEquals(usd(800), repo.product(id)?.price) // a 20% change is just the new price
        assertNull(repo.product(id)?.pendingPrice)
    }

    @Test
    fun `any number of failed loads never delists a product`(): Unit = withKit {
        val id = create()
        repeat(40) { check(id, CheckResult.LoadFailed("HTTP 503")) }
        assertEquals(ProductState.UNKNOWN, repo.product(id)?.state)
        assertFalse(HistoryKind.STATE_CHANGED !in kinds(id))
        assertTrue(repo.history(id).none { it.state == ProductState.DELISTED })
    }

    @Test
    fun `three not found loads delist, and a failed load does not reset the count`(): Unit = withKit {
        val id = create()
        check(id, CheckResult.NotFound)
        check(id, CheckResult.LoadFailed("timeout"))
        check(id, CheckResult.NotFound)
        assertEquals(ProductState.ACTIVE, repo.product(id)?.state)
        check(id, CheckResult.NotFound)
        assertEquals(ProductState.DELISTED, repo.product(id)?.state)
        assertEquals("ACTIVE to DELISTED", repo.history(id).last().detail)
    }

    @Test
    fun `an archived product ignores checks until a person brings it back`(): Unit = withKit {
        val id = create()
        assertTrue(repo.archive(id, "owner", detail = "no longer sold"))
        assertFalse(repo.archive(id, "owner"))
        val applied = load(id, listing(price = usd(1)))
        assertEquals(ProductState.ARCHIVED, applied.after)
        assertEquals(usd(499), repo.product(id)?.price)
        assertTrue(repo.unarchive(id, "owner"))
        assertEquals(ProductState.UNKNOWN, repo.product(id)?.state)
        assertFalse(repo.unarchive(id, "owner"))
        assertEquals(
            listOf("product.archived", "product.unarchived"),
            audit.recent().map { it.action }.filter {
                it.startsWith("product.arch") ||
                    it.startsWith("product.unarch")
            }.reversed(),
        )
    }

    // ---------------------------------------------------------------------------------------------- history and alerts

    @Test
    fun `product history cannot be edited or deleted`(): Unit = withKit {
        val id = create()
        assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE product_history SET detail = 'x' WHERE product_id = $id", 0) }
        assertFailsWith<SQLException> { db.driver.execute(null, "DELETE FROM product_history WHERE product_id = $id", 0) }
        assertEquals(1, repo.history(id).size)
    }

    @Test
    fun `no good load for 24 hours raises one alert a day`(): Unit = withKit {
        val id = create()
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
        clock.advance(Duration.ofHours(23))
        check(id, CheckResult.LoadFailed("down"))
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
        clock.advance(Duration.ofHours(2))
        assertEquals(listOf(id), repo.dueForFailedCheckAlert().map { it.id })
        repo.markAlerted(id)
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
        clock.advance(Duration.ofHours(24))
        assertEquals(listOf(id), repo.dueForFailedCheckAlert().map { it.id })
        load(id, listing())
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
    }

    @Test
    fun `archived products raise no alerts`(): Unit = withKit {
        val id = create()
        repo.archive(id, "owner")
        clock.advance(Duration.ofHours(48))
        assertTrue(repo.dueForFailedCheckAlert().isEmpty())
    }

    // ---------------------------------------------------------------------------------------------- channel posts

    @Test
    fun `a deleted channel post archives its product and the history says why`(): Unit = withKit {
        val id = create()
        posts.remember(source.id, 42, id, "hash-1")
        assertEquals(listOf(42L), posts.live(source.id).map { it.messageId })
        posts.deleted(source.id, 42)
        assertEquals(ProductState.ARCHIVED, repo.product(id)?.state)
        assertEquals(HistoryKind.CHANNEL_POST_DELETED, repo.history(id).last().kind)
        assertTrue(posts.live(source.id).isEmpty())
        assertTrue(checkNotNull(posts.tracked(source.id, 42)).deleted)
        posts.deleted(source.id, 42) // a second time does nothing
        assertEquals(1, repo.history(id).count { it.kind == HistoryKind.CHANNEL_POST_DELETED })
    }

    @Test
    fun `remembering a message twice updates it instead of failing`(): Unit = withKit {
        posts.remember(source.id, 7, null, "a")
        posts.remember(source.id, 7, null, "b")
        assertEquals("b", posts.tracked(source.id, 7)?.textHash)
    }
}
