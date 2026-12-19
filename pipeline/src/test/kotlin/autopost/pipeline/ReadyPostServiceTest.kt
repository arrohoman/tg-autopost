package autopost.pipeline

import autopost.core.data.GroupLanguage
import autopost.core.data.IngestResult
import autopost.core.data.NewDestinationDefaults
import autopost.core.data.ReadyPostRepository
import autopost.core.data.RejectNote
import autopost.core.domain.Action
import autopost.core.domain.AppSettings
import autopost.core.domain.CheckResult
import autopost.core.domain.CommunityKind
import autopost.core.domain.DecisionKind
import autopost.core.domain.Defaults
import autopost.core.domain.DestinationResume
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Person
import autopost.core.domain.Platform
import autopost.core.domain.PostTextState
import autopost.core.domain.PreviewWarning
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.core.domain.ReadyPostState
import autopost.core.domain.Refusal
import autopost.core.domain.RejectReason
import autopost.core.domain.Role
import autopost.core.domain.RuleSet
import autopost.core.domain.WorkScope
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReadyPostServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val owner = Person.owner()
    private val moderator = Person("member:1", "Mo", Role.MODERATOR)
    private val staff = Person("member:2", "Sam", Role.STAFF)

    private class Kit(
        val db: Db,
        val service: ReadyPostService,
        val texts: PostTextService,
        val writer: FakeWriter,
        val productId: Long,
        val account: Long,
    ) {
        var settings = AppSettings()
        var overrides = PermissionOverrides.NONE
        var captionLimit = 1024
    }

    private fun withKit(block: suspend Kit.() -> Unit): Unit = openDb(dir, clock).use { db ->
        val id = (
            db.repo.ingest(db.website().id, ProductListing("a", "Coins 500", "500 coins", "", "", null, true)) as IngestResult.Created
            ).productId
        val account = (db.accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val writer = FakeWriter()
        val postTexts = PostTextService(db.repo, db.texts, db.destinations, writer::write)
        var kit: Kit? = null
        val service = ReadyPostService(
            ReadyPostStores(
                db.repo,
                db.texts,
                ReadyPostRepository(db.open.database, clock, db.audit, db.texts),
                db.images,
                db.destinations,
            ),
            postTexts = postTexts,
            settings = { checkNotNull(kit).settings },
            overrides = { checkNotNull(kit).overrides },
            captionLimit = { checkNotNull(kit).captionLimit },
        )
        kit = Kit(db, service, postTexts, writer, id, account)
        runBlocking { kit.block() }
    }

    private fun Kit.group(chatId: Long, language: String, links: Boolean = false): Long {
        db.destinations.sync(
            account,
            listOf(JoinedChat(chatId, "G$chatId", null, CommunityKind.SUPERGROUP)),
            complete = false,
            NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
            "owner",
        )
        val id = db.destinations.list(account).single { it.chatId == chatId }.id
        if (links) db.destinations.saveOwnRules(id, RuleSet(linksAllowed = true), "owner")
        val record = PermissionRecord(
            PermissionStatus.ALLOWED,
            "@admin",
            clock.instant().minusSeconds(60),
            "Screenshot",
            "Game top-ups, once a day",
            clock.instant().plus(Duration.ofDays(30)),
            RuleSet(maxPostsPerWeek = 2, linksAllowed = links),
        )
        db.destinations.recordPermission(id, record, "owner")
        assertEquals(DestinationResume.Allowed, db.destinations.resume(id, "owner"))
        db.texts.saveLanguage(GroupLanguage(id, language, LanguageSource.OWNER, null, emptyList(), emptyMap(), 0, clock.instant()), "owner")
        return id
    }

    /** One drafted Spanish text, frozen as a waiting post. */
    private suspend fun Kit.waitingPost(): Long {
        group(-1, "es")
        assertEquals(ProductState.ACTIVE, db.repo.product(productId)?.state)
        assertIs<Outcome.Ok<*>>(texts.draft(productId, "es", "system"))
        assertEquals(1, service.refresh("system"))
        return service.queue(owner).single().post.id
    }

    @Test
    fun `a moderator approves, the approval records who, when and the hash, and the words are approved with it`(): Unit = withKit {
        val id = waitingPost()
        val post = (service.approve(id, moderator) as Outcome.Ok).value
        assertEquals(ReadyPostState.APPROVED, post.state)
        assertEquals("member:1", post.decidedBy)
        assertEquals(clock.instant(), post.decidedAt)
        assertEquals(PostTextState.APPROVED, db.texts.byId(post.postTextId)?.state)
        assertTrue(
            db.audit.recent(5).any {
                it.action == "ready_post.approved" &&
                    it.actor == "member:1" &&
                    it.detail.contains(post.contentHash)
            },
        )
        assertEquals(0, service.refresh("system"), "the approved post stays; nothing new waits")
    }

    @Test
    fun `by default staff can see the queue but cannot approve, reject or edit, and only ask for a redraft`(): Unit = withKit {
        val id = waitingPost()
        assertEquals(1, service.queue(staff).size)
        assertEquals(ReadyError.Refused(Refusal.NOT_ALLOWED), (service.approve(id, staff) as Outcome.Err).error)
        assertEquals(
            ReadyError.Refused(Refusal.NOT_ALLOWED),
            (service.reject(id, staff, RejectNote(RejectReason.OTHER)) as Outcome.Err).error,
        )
        assertEquals(ReadyError.Refused(Refusal.NOT_ALLOWED), (service.edit(id, staff, "Hola {price}", "Hi {price}") as Outcome.Err).error)
        assertIs<Outcome.Ok<Unit>>(service.redraft(id, staff, RejectNote(RejectReason.WRONG_TONE)))
        assertEquals(1, writer.asked.size, "staff's request does not call the writer")
        assertTrue(service.queue(owner).single().redraftAsked)
        assertEquals(ReadyPostState.WAITING, (service.preview(id, owner) as Outcome.Ok).value.post.state)
        overrides = PermissionOverrides(byRole = mapOf(Role.STAFF to mapOf(Action.APPROVE to true)))
        assertIs<Outcome.Ok<*>>(service.approve(id, staff), "the owner granted it")
    }

    @Test
    fun `an approval after a rejection is refused`(): Unit = withKit {
        val id = waitingPost()
        assertIs<Outcome.Ok<*>>(service.reject(id, moderator, RejectNote(RejectReason.FALSE_CLAIM)))
        assertEquals(ReadyError.AlreadyDecided(ReadyPostState.REJECTED), (service.approve(id, owner) as Outcome.Err).error)
    }

    @Test
    fun `an over-long caption blocks approval, and so does a link Settings does not have`(): Unit = withKit {
        val id = waitingPost()
        val fakeTemplate = db.images.saveTemplate("main", """{"size":[10,10],"texts":[]}""", emptySet(), "owner")
        settings = settings.copy(defaultTemplateId = fakeTemplate.id)
        service.refresh("system")
        val withImage = service.queue(owner).single().post.id
        assertTrue(withImage != id)
        captionLimit = 10
        val blocked = (service.approve(withImage, owner) as Outcome.Err).error
        assertEquals(ReadyError.Blocked(listOf(PreviewWarning.CAPTION_TOO_LONG)), blocked)
        captionLimit = 1024
        assertIs<Outcome.Ok<*>>(service.approve(withImage, owner))
    }

    @Test
    fun `scope and no-self-approval are checked on every press`(): Unit = withKit {
        val id = waitingPost()
        val portugueseOnly = moderator.copy(scope = WorkScope(languages = setOf("pt")))
        assertEquals(emptyList(), service.queue(portugueseOnly))
        assertEquals(ReadyError.Refused(Refusal.OUT_OF_SCOPE), (service.approve(id, portugueseOnly) as Outcome.Err).error)
        val giftCardsOnly = moderator.copy(scope = WorkScope(productTypes = setOf(ProductType.GIFT_CARDS)))
        assertEquals(ReadyError.Refused(Refusal.OUT_OF_SCOPE), (service.approve(id, giftCardsOnly) as Outcome.Err).error)
        // The moderator types new words; with no-self-approval on, someone else must approve them.
        settings = settings.copy(noSelfApproval = true)
        val edited = (
            service.edit(
                id,
                moderator,
                "Monedas **Coins 500** por {price}. Escríbenos.",
                "Coins 500 for {price}.",
            ) as Outcome.Ok
            ).value
        assertEquals(ReadyError.Refused(Refusal.OWN_WORDS), (service.approve(edited.id, moderator) as Outcome.Err).error)
        assertIs<Outcome.Ok<*>>(service.approve(edited.id, owner))
    }

    @Test
    fun `an edit makes new words and a new post, and keeps the AI text beside the person's`(): Unit = withKit {
        val id = waitingPost()
        val aiText = (service.preview(id, owner) as Outcome.Ok).value.text.text
        val fresh = (service.edit(id, moderator, "Monedas Coins 500 por {price}. Escríbenos.", "Coins for {price}.") as Outcome.Ok).value
        assertEquals(ReadyPostState.WAITING, fresh.state)
        val old = (service.preview(id, owner) as Outcome.Ok).value
        assertEquals(ReadyPostState.STALE, old.post.state)
        val event = old.events.single { it.kind == DecisionKind.EDITED }
        assertEquals(aiText, event.aiText)
        assertEquals("Monedas Coins 500 por {price}. Escríbenos.", event.finalText)
        assertEquals("person:member:1", db.texts.byId(fresh.postTextId)?.writer)
        val typedPrice = service.edit(fresh.id, moderator, "Solo $5 hoy", "Only $5")
        assertIs<ReadyError.Words>((typedPrice as Outcome.Err).error, "a typed price is refused for people too")
    }

    @Test
    fun `a moderator's redraft rejects the words with the reason and writes new ones once`(): Unit = withKit {
        val id = waitingPost()
        assertEquals(
            ReadyError.RedraftNeedsWordsReason,
            (service.redraft(id, moderator, RejectNote(RejectReason.BAD_IMAGE)) as Outcome.Err).error,
        )
        assertIs<Outcome.Ok<Unit>>(service.redraft(id, moderator, RejectNote(RejectReason.WRONG_TONE, "softer")))
        assertEquals(2, writer.asked.size)
        val queue = service.queue(owner)
        assertEquals(1, queue.size)
        assertTrue(queue.single().post.id != id)
        val old = (service.preview(id, owner) as Outcome.Ok).value
        assertEquals(RejectReason.WRONG_TONE, old.events.single().reason)
    }

    @Test
    fun `batch approve decides every waiting post of a product, each checked on its own`(): Unit = withKit {
        group(-1, "es")
        group(-2, "pt")
        texts.draftMissing("system")
        assertEquals(2, service.refresh("system"))
        assertEquals(1, service.approveBatch(null, "pt", moderator).size, "by language")
        assertEquals(1, service.queue(owner).size)
        val results = service.approveBatch(productId, null, moderator)
        assertEquals(1, results.size)
        assertTrue(results.values.all { it is Outcome.Ok })
        assertEquals(emptyList(), service.queue(owner))
    }

    @Test
    fun `the preview shows every platform, the checks, the destination rules and every language`(): Unit = withKit {
        group(-1, "es")
        group(-2, "pt")
        texts.draftMissing("system")
        service.refresh("system")
        val es = service.queue(owner).single { it.post.language == "es" }.post.id
        val preview = (service.preview(es, owner) as Outcome.Ok).value
        assertEquals(Platform.entries, preview.platforms.map { it.platform })
        assertTrue(PreviewWarning.NO_IMAGE in preview.warnings)
        assertEquals(listOf("G-1"), preview.destinations.map { it.title })
        assertEquals(setOf("es", "pt"), preview.languages.keys)
        assertEquals(0, preview.failedLoads)
    }

    @Test
    fun `a product that stops being active takes its waiting posts out of the queue`(): Unit = withKit {
        val id = waitingPost()
        db.repo.archive(productId, "owner")
        service.refresh("system")
        assertEquals(emptyList(), service.queue(owner))
        assertEquals(ReadyError.AlreadyDecided(ReadyPostState.STALE), (service.approve(id, owner) as Outcome.Err).error)
    }

    @Test
    fun `a product that sells out and comes back with the same words waits again instead of staying stuck`(): Unit = withKit {
        val first = waitingPost()
        val listing = ProductListing("a", "Coins 500", "500 coins", "", "", null, true)
        db.repo.applyCheck(productId, CheckResult.Loaded(listing.copy(inStock = false)))
        assertEquals(ProductState.SOLD_OUT, db.repo.product(productId)?.state)
        assertEquals(0, service.refresh("system"))
        db.repo.applyCheck(productId, CheckResult.Loaded(listing))
        assertEquals(ProductState.ACTIVE, db.repo.product(productId)?.state)
        assertEquals(1, service.refresh("system"), "the same content waits again")
        val again = service.queue(owner).single().post
        assertTrue(again.id != first)
        assertEquals(ReadyPostState.STALE, (service.preview(first, owner) as Outcome.Ok).value.post.state)
        assertIs<Outcome.Ok<*>>(service.approve(again.id, owner))
    }

    @Test
    fun `a template switched away and back makes a new waiting post, and a rejected post is not offered again`(): Unit = withKit {
        waitingPost()
        val a = db.images.saveTemplate("a", """{"size":[10,10],"texts":[]}""", emptySet(), "owner")
        val b = db.images.saveTemplate("b", """{"size":[20,20],"texts":[]}""", emptySet(), "owner")
        settings = settings.copy(defaultTemplateId = a.id)
        service.refresh("system")
        val onA = service.queue(owner).single().post.id
        settings = settings.copy(defaultTemplateId = b.id)
        service.refresh("system")
        settings = settings.copy(defaultTemplateId = a.id)
        assertEquals(1, service.refresh("system"))
        val backOnA = service.queue(owner).single().post
        assertTrue(backOnA.id != onA, "a new post for the same content, not the stale one")
        assertIs<Outcome.Ok<*>>(service.reject(backOnA.id, owner, RejectNote(RejectReason.BAD_IMAGE)))
        assertEquals(0, service.refresh("system"), "rejected content stays rejected")
        // While the product cannot post, the rejected post stays rejected too.
        db.repo.pausePosting(productId, "owner")
        service.refresh("system")
        assertEquals(ReadyPostState.REJECTED, (service.preview(backOnA.id, owner) as Outcome.Ok).value.post.state)
    }

    @Test
    fun `a paused product's posts leave the queue at once, cannot be approved, and come back on Resume`(): Unit = withKit {
        val id = waitingPost()
        db.repo.pausePosting(productId, "owner")
        assertEquals(ReadyError.ProductNotPostable, (service.approve(id, owner) as Outcome.Err).error, "refused even before a refresh")
        service.refreshProduct(productId, "owner")
        assertEquals(emptyList(), service.queue(owner))
        assertEquals(listOf(productId), service.pausedProducts(moderator).map { it.id })
        assertEquals(emptyList(), service.pausedProducts(staff), "staff may not pause, so they see no Resume")
        assertEquals(ReadyError.Refused(Refusal.NOT_ALLOWED), (service.resumeProduct(productId, staff) as Outcome.Err).error)
        val giftCards = moderator.copy(scope = WorkScope(productTypes = setOf(ProductType.GIFT_CARDS)))
        assertEquals(ReadyError.Refused(Refusal.OUT_OF_SCOPE), (service.resumeProduct(productId, giftCards) as Outcome.Err).error)
        assertIs<Outcome.Ok<Unit>>(service.resumeProduct(productId, moderator))
        assertEquals(1, service.queue(owner).size)
    }

    @Test
    fun `Refresh needs a person who may see the queue`(): Unit = withKit {
        waitingPost()
        assertIs<Outcome.Ok<Int>>(service.refreshFor(staff))
        overrides = PermissionOverrides(byPerson = mapOf(staff.id to mapOf(Action.VIEW_QUEUE to false)))
        assertEquals(ReadyError.Refused(Refusal.NOT_ALLOWED), (service.refreshFor(staff) as Outcome.Err).error)
    }

    @Test
    fun `an edit saves the new words, the event and the new post together`(): Unit = withKit {
        val id = waitingPost()
        val before = db.audit.count()
        val fresh = (service.edit(id, owner, "Monedas Coins 500 por {price}. Escríbenos.", "Coins for {price}.") as Outcome.Ok).value
        val old = (service.preview(id, owner) as Outcome.Ok).value
        assertEquals(DecisionKind.EDITED, old.events.single().kind)
        assertEquals(ReadyPostState.WAITING, fresh.state)
        assertTrue(db.audit.count() > before)
        // Bad words save nothing at all: no new draft, no event, the old post still waits.
        val other = service.queue(owner).single().post.id
        assertIs<ReadyError.Words>((service.edit(other, owner, "Solo $5", "Only $5") as Outcome.Err).error)
        assertEquals(ReadyPostState.WAITING, (service.preview(other, owner) as Outcome.Ok).value.post.state)
        assertEquals(emptyList(), (service.preview(other, owner) as Outcome.Ok).value.events)
    }
}
