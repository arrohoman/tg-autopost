package autopost.core.data

import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.HealthEventType
import autopost.core.domain.InquiryKind
import autopost.core.domain.InquiryOutcome
import autopost.core.domain.JoinedChat
import autopost.core.domain.MessageFacts
import autopost.core.domain.MetricRead
import autopost.core.domain.Outcome
import autopost.core.domain.PostState
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.ReadyPostStates
import autopost.core.domain.SourceKind
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResultsAndInboxTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(
        val db: OpenDatabase,
        val metrics: MetricsRepository,
        val inbox: InboxRepository,
        val posts: PostRepository,
        val health: AccountHealthRepository,
        val ids: Ids,
    ) {
        val account get() = ids.account
        val productId get() = ids.productId
        val readyPostId get() = ids.readyPostId
        val groupId get() = ids.groupId
    }

    private data class Ids(val account: Long, val productId: Long, val readyPostId: Long, val groupId: Long)

    private fun withKit(block: (Kit) -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        val accounts = AccountRepository(db.database, clock, audit)
        val health = AccountHealthRepository(db.database, accounts, clock, audit)
        val account = (accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val source = (
            ProductSources(
                db.database,
                clock,
                audit,
            ).addWebSource(SourceKind.WEBSITE, "https://shop.example/", ProductType.GAME_COINS, "", "owner") as Outcome.Ok
            ).value
        val products = ProductRepository(db.database, clock, audit)
        val productId = (products.ingest(source.id, ProductListing("a", "Coins", "", "", "", null, true)) as IngestResult.Created).productId
        val texts = PostTextRepository(db.database, clock, audit)
        val hash = checkNotNull(products.product(productId)).contentHash
        val text = texts.saveDraft(NewPostText(productId, "es", "Coins {price}", "Coins {price}", hash, "fake"), "system")
        val readyHash = ReadyPostStates.contentHash(text.id, text.text, "es", null, hash)
        val ready = ReadyPostRepository(
            db.database,
            clock,
            audit,
            texts,
        ).freeze(NewReadyPost(productId, "es", text.id, null, readyHash), "system")
        val destinations = DestinationRepository(db.database, clock, audit)
        destinations.sync(
            account,
            listOf(JoinedChat(-101, "Gamers", null, CommunityKind.SUPERGROUP)),
            false,
            NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
            "owner",
        )
        val group = destinations.list(account).single().id
        block(
            Kit(
                db,
                MetricsRepository(db.database, clock, audit, health),
                InboxRepository(db.database, clock, audit),
                PostRepository(db.database, clock, audit),
                health,
                Ids(account, productId, ready.id, group),
            ),
        )
    }

    /** A live post sent now to the group, as Telegram message [messageId]. Returns the post id. */
    private fun Kit.livePost(messageId: Long): Long {
        val p = posts.plan(
            listOf(
                NewPost(
                    readyPostId, groupId, account, productId, "es", clock.instant(),
                    LocalDate.now(
                        clock,
                    ),
                    "k$messageId", dryRun = false,
                ),
            ),
            "planner",
        ).single()
        for (to in listOf(PostState.QUEUED, PostState.FILLED)) posts.move(p.id, to, null, "t")
        posts.fill(p.id, "Coins 4.99", null, dryRun = false)
        posts.move(p.id, PostState.SENDING, null, "t")
        posts.move(p.id, PostState.SENT, null, "t")
        posts.rememberMessage(p.id, -101, messageId)
        return p.id
    }

    @Test
    fun `reads keep the latest numbers, and only the last 7 days are rechecked`(): Unit = withKit { k ->
        k.livePost(20)
        clock.advance(Duration.ofDays(8))
        val recent = k.livePost(10)
        val (sent, deleted) = k.metrics.toRecheck()
        assertEquals(listOf(recent), sent.map { it.postId })
        assertTrue(deleted.isEmpty())
        val m = k.metrics.record(sent.single(), MetricRead.Seen(MessageFacts(300, 5, 2, false)))
        assertEquals(300, m.views)
        assertEquals(recent, k.metrics.isOurMessage(-101, 10))
        assertNull(k.metrics.isOurMessage(-101, 11))
    }

    @Test
    fun `a post deleted within a day is a deletion and a health event, an auto-delete is neither`(): Unit = withKit { k ->
        val first = k.livePost(10)
        val second = k.livePost(20)
        clock.advance(Duration.ofHours(2))
        val (sent, _) = k.metrics.toRecheck()
        k.metrics.record(sent.first { it.postId == second }, MetricRead.Seen(MessageFacts(10, 0, 0, autoDelete = true)))
        sent.forEach { k.metrics.record(it, MetricRead.Gone) }
        assertNotNull(k.metrics.metricOf(first)?.deletedAt)
        assertNull(k.metrics.metricOf(second)?.deletedAt, "it was set to delete itself")
        assertEquals(HealthEventType.ADMIN_DELETION, k.health.card(k.account).lastWarning?.type)
        assertEquals(setOf(first), k.metrics.toRecheck().second)
        // Read again: still one health event.
        k.metrics.record(sent.first { it.postId == first }, MetricRead.Gone)
        assertEquals(95, k.health.score(k.account))
    }

    @Test
    fun `a group where admins delete 20 percent of our posts is flagged`(): Unit = withKit { k ->
        (1L..5L).forEach { k.livePost(it * 10) }
        assertFalse(k.metrics.groups().single().flagged)
        k.metrics.record(k.metrics.toRecheck().first.first(), MetricRead.Gone)
        val g = k.metrics.groups().single()
        assertEquals(5, g.sent)
        assertEquals(1, g.deleted)
        assertTrue(g.flagged)
    }

    @Test
    fun `member counts keep one number a day`(): Unit = withKit { k ->
        k.metrics.saveMembers(k.groupId, 100)
        k.metrics.saveMembers(k.groupId, 105)
        clock.advance(Duration.ofDays(1))
        k.metrics.saveMembers(k.groupId, 110)
        assertEquals(listOf(110, 105), k.metrics.members(k.groupId).map { it.second })
    }

    private fun inquiry(k: Kit, messageId: Long, user: Long = 55, postId: Long? = k.posts.byId(1)?.id) = NewInquiry(
        k.account, -101, messageId, user, "Rafa", "rafa", if (postId != null) InquiryKind.REPLY else InquiryKind.DIRECT, postId,
        "How much for 500 coins?", clock.instant(),
    )

    @Test
    fun `an inquiry is kept once, assigned, closed and counted per post`(): Unit = withKit { k ->
        val post = k.livePost(10)
        assertTrue(k.inbox.add(inquiry(k, 7)))
        assertFalse(k.inbox.add(inquiry(k, 7)), "the same message is kept once")
        val id = k.inbox.list(null).single().id
        k.inbox.assign(id, "member:2", "owner")
        assertEquals(1, k.inbox.list("member:2").size)
        assertTrue(k.inbox.list("member:3").isEmpty())
        k.inbox.setOutcome(id, InquiryOutcome.SOLD, "member:2")
        k.inbox.addReply(id, "It is $4.99", "member:2")
        assertEquals(InquiryCount(1, 1), k.inbox.countsByPost(clock.instant().minusSeconds(60))[post])
        assertEquals(1, k.inbox.replies(id).size)
    }

    @Test
    fun `deleting a contact on request deletes everything they sent and every reply, and the log keeps no words`(): Unit = withKit { k ->
        k.inbox.add(inquiry(k, 7))
        k.inbox.add(inquiry(k, 8, postId = null))
        k.inbox.add(inquiry(k, 9, user = 66))
        val first = k.inbox.list(null).first { it.fromUserId == 55L }
        k.inbox.addReply(first.id, "Hi", "owner")
        val contact = k.inbox.saveContact(first, "owner")
        assertEquals(contact, k.inbox.saveContact(first, "owner"), "saved once")
        k.inbox.deleteContact(contact.id, "owner")
        assertTrue(k.inbox.contacts().isEmpty())
        assertEquals(listOf(66L), k.inbox.list(null).map { it.fromUserId })
        val logged = k.db.driver.queryStrings("SELECT action || ' ' || coalesce(detail, '') FROM audit_log")
        assertTrue(logged.none { "coins" in it || "Rafa" in it }, logged.toString())
        k.inbox.forgetUser(66, "owner")
        assertTrue(k.inbox.list(null).isEmpty())
    }

    @Test
    fun `campaigns keep their products and dates`(): Unit = withKit { k ->
        k.inbox.addCampaign("December coins", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), setOf(k.productId), "owner")
        val c = k.inbox.campaigns().single()
        assertEquals(setOf(k.productId), c.productIds)
        assertEquals("December coins", c.name)
    }
}
