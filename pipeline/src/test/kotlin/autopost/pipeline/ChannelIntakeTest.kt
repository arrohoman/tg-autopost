package autopost.pipeline

import autopost.core.data.CatalogSource
import autopost.core.data.HistoryKind
import autopost.core.domain.ChannelMessage
import autopost.core.domain.ChannelReadError
import autopost.core.domain.ChannelReader
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelIntakeTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    /** A channel the tests change by hand. A null text is a deleted message. */
    private class FakeChannel : ChannelReader {
        val messages = sortedMapOf<Long, String?>()
        var error: ChannelReadError? = null
        val asked = mutableListOf<Long>()

        override suspend fun newerThan(chatId: Long, afterMessageId: Long, limit: Int): Outcome<List<ChannelMessage>, ChannelReadError> {
            asked += chatId
            error?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                messages.filter {
                    it.key > afterMessageId && it.value != null
                }.map { ChannelMessage(it.key, it.value!!) }.take(limit),
            )
        }

        override suspend fun lookup(chatId: Long, ids: List<Long>): Outcome<Map<Long, ChannelMessage?>, ChannelReadError> {
            asked += chatId
            error?.let { return Outcome.Err(it) }
            return Outcome.Ok(ids.associateWith { id -> messages[id]?.let { ChannelMessage(id, it) } })
        }
    }

    private class Kit(val db: Db, val source: CatalogSource, val channel: FakeChannel, val intake: ChannelIntake)

    private fun withKit(block: suspend Kit.() -> Unit) = openDb(dir, clock).use { db ->
        val source = db.channel(-1001L, ProductType.GIFT_CARDS)
        val channel = FakeChannel()
        runBlocking { Kit(db, source, channel, ChannelIntake(db.repo, db.sources, db.posts, channel, clock)).block() }
    }

    private fun post(title: String = "Gift Card 25", price: String = "25.00 USD", extra: String = "") =
        "#product\nTitle: $title\nPrice: $price\n$extra".trim()

    private suspend fun Kit.run() = intake.check(db.sources.sourceById(source.id)!!)

    private fun Kit.products() = db.repo.products(source.id)

    @Test
    fun `a new post becomes a product of the channel's type, and chatter is left alone`(): Unit = withKit {
        channel.messages[1] = "Welcome to the shop!"
        channel.messages[2] = post()
        assertEquals(CheckReport(created = 1), run())
        val p = products().single()
        assertEquals("msg:2", p.externalId)
        assertEquals(ProductType.GIFT_CARDS, p.productType)
        assertEquals(Money(2500, "USD"), p.price)
        assertEquals(listOf(2L), db.posts.live(source.id).filter { it.productId != null }.map { it.messageId })
    }

    @Test
    fun `a post can name its own type`(): Unit = withKit {
        channel.messages[1] = post(extra = "Type: subscription")
        run()
        assertEquals(ProductType.SUBSCRIPTIONS, products().single().productType)
    }

    @Test
    fun `reading the same channel again changes nothing`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        val history = db.repo.history(products().single().id).size
        assertEquals(CheckReport(), run())
        assertEquals(history, db.repo.history(products().single().id).size)
    }

    @Test
    fun `an edit that changes the price adds history, and a big rise is held`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        channel.messages[1] = post(price = "27.00 USD")
        assertEquals(CheckReport(updated = 1), run())
        assertEquals(Money(2700, "USD"), products().single().price)
        channel.messages[1] = post(price = "90.00 USD")
        run()
        val p = products().single()
        assertEquals(Money(2700, "USD"), p.price)
        assertEquals(Money(9000, "USD"), p.pendingPrice)
        assertEquals(listOf(HistoryKind.CREATED, HistoryKind.PRICE_CHANGED, HistoryKind.PRICE_HELD), db.repo.history(p.id).map { it.kind })
    }

    @Test
    fun `an edit that changes the words is a content change`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        val before = products().single().contentHash
        channel.messages[1] = post(title = "Gift Card 25 (new)")
        run()
        assertTrue(products().single().contentHash != before)
        assertTrue(HistoryKind.CONTENT_CHANGED in db.repo.history(products().single().id).map { it.kind })
    }

    @Test
    fun `a deleted post archives its product and says why`(): Unit = withKit {
        channel.messages[1] = post()
        channel.messages[2] = post(title = "Gift Card 50", price = "50.00 USD")
        run()
        channel.messages[1] = null
        assertEquals(CheckReport(notFound = 1), run())
        val p = db.repo.productFor(source.id, "msg:1")!!
        assertEquals(ProductState.ARCHIVED, p.state)
        assertEquals(HistoryKind.CHANNEL_POST_DELETED, db.repo.history(p.id).last().kind)
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "msg:2")?.state)
        assertEquals(CheckReport(), run()) // nothing more to do the next time
    }

    @Test
    fun `a post that repeats a live product is skipped`(): Unit = withKit {
        channel.messages[1] = post()
        channel.messages[2] = post()
        assertEquals(CheckReport(created = 1, duplicates = 1), run())
        assertEquals(1, products().size)
    }

    @Test
    fun `a post that is not usable is ignored until it is edited into shape`(): Unit = withKit {
        channel.messages[1] = "#product\nTitle: Gift Card\nPrice: soon"
        assertEquals(CheckReport(), run())
        assertTrue(products().isEmpty())
        channel.messages[1] = post()
        assertEquals(CheckReport(created = 1), run())
    }

    @Test
    fun `an edit that breaks a product post leaves the product as it was`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        channel.messages[1] = "#product\nTitle: Gift Card 25\nPrice: ???"
        run()
        assertEquals(Money(2500, "USD"), products().single().price)
        assertEquals(ProductState.ACTIVE, products().single().state)
    }

    @Test
    fun `a flood wait stops the read, changes nothing and names the wait`(): Unit = withKit {
        channel.messages[1] = post()
        channel.error = ChannelReadError.FloodWait(30)
        assertEquals("Telegram asked to wait 30 seconds", run().failed)
        assertTrue(products().isEmpty())
        channel.error = null
        clock.advance(java.time.Duration.ofSeconds(31)) // Telegram's wait is obeyed in full before anything is asked again
        assertEquals(CheckReport(created = 1), run())
    }

    @Test
    fun `only the listed channel is read`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        assertEquals(setOf(-1001L), channel.asked.toSet())
    }

    @Test
    fun `new posts after the last one read are found, older ones are not read again`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        channel.messages[2] = post(title = "Gift Card 50", price = "50.00 USD")
        assertEquals(CheckReport(created = 1), run())
        assertEquals(2L, db.posts.lastMessageId(source.id))
        assertNull(db.posts.tracked(source.id, 99))
    }

    @Test
    fun `a flood wait blocks the whole account until it is over, and nothing is asked meanwhile`(): Unit = withKit {
        channel.messages[1] = post()
        channel.error = ChannelReadError.FloodWait(3_600)
        assertEquals("Telegram asked to wait 3600 seconds", run().failed)
        channel.error = null
        channel.asked.clear()
        assertTrue(run().failed!!.startsWith("Telegram asked this account to wait until"))
        assertTrue(channel.asked.isEmpty())
        clock.advance(java.time.Duration.ofMinutes(61))
        assertEquals(CheckReport(created = 1), run())
    }

    @Test
    fun `every known post vanishing at once archives nothing until it is confirmed`(): Unit = withKit {
        channel.messages[1] = post()
        channel.messages[2] = post(title = "Gift Card 50", price = "50.00 USD")
        run()
        channel.messages[1] = null
        channel.messages[2] = null
        assertEquals("every known post vanished at once (check 1 of 3); nothing archived yet", run().failed)
        assertTrue(products().none { it.state == ProductState.ARCHIVED })
        channel.messages[2] = post(title = "Gift Card 50", price = "50.00 USD") // access is back: only post 1 is really gone
        assertEquals(CheckReport(notFound = 1), run())
        assertEquals(1, products().count { it.state == ProductState.ARCHIVED })
    }

    @Test
    fun `a channel the owner cleared and filled again is read, new posts come in and the old ones are archived`(): Unit = withKit {
        channel.messages[1] = post()
        channel.messages[2] = post(title = "Gift Card 50", price = "50.00 USD")
        run()
        channel.messages[1] = null
        channel.messages[2] = null
        channel.messages[3] = post(title = "Gift Card 100", price = "100.00 USD")
        // A new post can be read, so access is proven and the deletions are real.
        assertEquals(CheckReport(created = 1, notFound = 2), run())
        assertEquals(ProductState.ACTIVE, db.repo.productFor(source.id, "msg:3")?.state)
        assertEquals(2, products().count { it.state == ProductState.ARCHIVED })
    }

    @Test
    fun `when every post stays gone, the loss is accepted on the third check, so nothing is stuck`(): Unit = withKit {
        channel.messages[1] = post()
        run()
        channel.messages[1] = null // a one-post channel counts too: losing access must not archive it at once
        assertEquals("every known post vanished at once (check 1 of 3); nothing archived yet", run().failed)
        assertEquals("every known post vanished at once (check 2 of 3); nothing archived yet", run().failed)
        assertEquals(ProductState.ACTIVE, products().single().state)
        assertEquals(CheckReport(notFound = 1), run())
        assertEquals(ProductState.ARCHIVED, products().single().state)
        // Once accepted, later posts are read normally.
        channel.messages[5] = post(title = "Gift Card 5", price = "5.00 USD")
        assertEquals(CheckReport(created = 1), run())
    }

    @Test
    fun `a channel listed while its account is told to wait waits too`(): Unit = withKit {
        db.sources.blockAccountReads(source.accountId!!, clock.instant().plusSeconds(600))
        val later = (db.sources.addChannel(-1002L, source.accountId!!, ProductType.GIFT_CARDS, "owner") as Outcome.Ok).value
        channel.messages[1] = post()
        assertTrue(intake.check(later).failed!!.startsWith("Telegram asked this account to wait until"))
        assertTrue(channel.asked.isEmpty())
    }
}
