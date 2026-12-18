package autopost.pipeline

import autopost.ai.Draft
import autopost.ai.DraftRequest
import autopost.ai.WriterError
import autopost.core.data.GlossaryKind
import autopost.core.data.GroupLanguage
import autopost.core.data.IngestResult
import autopost.core.data.NewDestinationDefaults
import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.DestinationResume
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.PostTextState
import autopost.core.domain.ProductListing
import autopost.core.domain.RuleSet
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

/** A writer that answers from a script and records what it was asked. No model is ever reached in tests. */
class FakeWriter(var answer: (DraftRequest) -> Outcome<Draft, WriterError> = { Outcome.Ok(goodDraft(it)) }) {
    val asked = mutableListOf<DraftRequest>()

    suspend fun write(request: DraftRequest): Outcome<Draft, WriterError> {
        asked += request
        return answer(request)
    }

    companion object {
        fun goodDraft(r: DraftRequest) = Draft(
            "[${r.language}] ${r.title} por {price}." + if (r.linksAllowed) " Compra: {link}" else " Escríbenos.",
            "${r.title} for {price}." + if (r.linksAllowed) " Buy: {link}" else " Message us.",
            "fake",
        )
    }
}

class PostTextServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(val db: Db, val service: PostTextService, val writer: FakeWriter, val productId: Long, val account: Long)

    private fun withKit(block: suspend Kit.() -> Unit): Unit = openDb(dir, clock).use { db ->
        val source = db.website()
        val id = (
            db.repo.ingest(
                source.id,
                ProductListing("a", "Coins 500", "500 coins", "", "", null, true),
            ) as IngestResult.Created
            ).productId
        val account = (db.accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val writer = FakeWriter()
        runBlocking { Kit(db, PostTextService(db.repo, db.texts, db.destinations, writer::write), writer, id, account).block() }
    }

    /** A group the admin agreed to, resumed by a person, with its language decided. */
    private fun Kit.group(chatId: Long, language: String?, links: Boolean = false): Long {
        val defaults = NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC"))
        db.destinations.sync(
            account,
            listOf(JoinedChat(chatId, "G$chatId", null, CommunityKind.SUPERGROUP)),
            complete = false,
            defaults,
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
        if (language !=
            null
        ) {
            db.texts.saveLanguage(
                GroupLanguage(id, language, LanguageSource.OWNER, null, emptyList(), emptyMap(), 0, clock.instant()),
                "owner",
            )
        }
        return id
    }

    @Test
    fun `only languages an active group uses are written, and the strictest link rule wins`(): Unit = withKit {
        group(-1, "es", links = true)
        group(-2, "es", links = false)
        group(-3, "ar", links = true)
        group(-4, null)
        val needs = service.needs()
        assertEquals(setOf("es", "ar"), needs.keys)
        assertEquals(false, needs.getValue("es").linksAllowed)
        assertEquals(true, needs.getValue("ar").linksAllowed)
        assertEquals(TextError.LanguageNotNeeded, (service.draft(productId, "fr", "system") as Outcome.Err).error)
    }

    @Test
    fun `a paused group's language is not written`(): Unit = withKit {
        val g = group(-1, "es")
        db.destinations.pause(g, "owner")
        assertEquals(emptyMap(), service.needs())
    }

    @Test
    fun `a draft carries the glossary and the admin's terms, and is saved as a draft`(): Unit = withKit {
        group(-1, "es")
        db.texts.addTerm("es", "Diamonds", GlossaryKind.KEEP, "owner")
        db.texts.addTerm("es", "barato", GlossaryKind.AVOID, "owner")
        val text = (service.draft(productId, "es", "system") as Outcome.Ok).value
        assertEquals(PostTextState.DRAFT, text.state)
        val asked = writer.asked.single()
        assertEquals(listOf("Diamonds") to listOf("barato"), asked.glossary.keep to asked.glossary.avoid)
        assertEquals("Game top-ups, once a day", asked.adminAllows)
        assertEquals(TextError.DraftWaiting, (service.draft(productId, "es", "system") as Outcome.Err).error)
    }

    @Test
    fun `words with a typed price are never saved, whatever the writer says`(): Unit = withKit {
        group(-1, "es")
        writer.answer = { Outcome.Ok(Draft("Monedas por \$4.99", "Coins for \$4.99", "fake")) }
        val error = (service.draft(productId, "es", "system") as Outcome.Err).error
        assertTrue(error is TextError.BadWords && error.problems.any { it is autopost.core.domain.DraftProblem.TypedPrice })
        assertEquals(null, db.texts.current(productId, "es"))
    }

    @Test
    fun `the owner's sample post shapes the style, but a sample that types a price or a link is left out`(): Unit = withKit {
        group(-1, "es", links = true)
        val sample = "**Get {title} for {price}!**\nA full year at a fair price.\nOrder now:\n{link}\nSupport:\n{support}"
        var example = sample
        val styled = PostTextService(db.repo, db.texts, db.destinations, writer::write) { example }
        styled.draft(productId, "es", "system")
        assertEquals(sample, writer.asked.last().styleExample)
        db.texts.current(productId, "es")?.let { styled.decide(it.id, approve = false, "owner") }
        example = "Get Gemini Plus for only \$1.50! Order: https://t.me/shopbot"
        styled.draft(productId, "es", "system")
        assertEquals("", writer.asked.last().styleExample)
    }

    @Test
    fun `three redrafts, then a person edits by hand`(): Unit = withKit {
        group(-1, "es")
        repeat(4) {
            val d = (service.draft(productId, "es", "system") as Outcome.Ok).value
            service.decide(d.id, approve = false, "owner")
        }
        assertEquals(TextError.EditByHand, (service.draft(productId, "es", "system") as Outcome.Err).error)
        assertEquals(4, writer.asked.size)
        val bad = service.editByHand(productId, "es", "Monedas por 5 USD", "Coins for 5 USD", "owner")
        assertIs<TextError.BadWords>((bad as Outcome.Err).error)
        val own = (
            service.editByHand(
                productId,
                "es",
                "Monedas por {price}. Escríbenos.",
                "Coins for {price}. Message us.",
                "owner",
            ) as Outcome.Ok
            ).value
        assertEquals("person:owner" to PostTextState.DRAFT, own.writer to own.state)
    }

    @Test
    fun `an approved text is not drafted again until the product's words change`(): Unit = withKit {
        group(-1, "es")
        val d = (service.draft(productId, "es", "system") as Outcome.Ok).value
        service.decide(d.id, approve = true, "owner")
        assertEquals(TextError.AlreadyApproved, (service.draft(productId, "es", "system") as Outcome.Err).error)
        val source = db.sources.sources().single()
        db.repo.ingest(source.id, ProductListing("a", "Coins 600", "600 coins", "", "", null, true))
        val again = (service.draft(productId, "es", "system") as Outcome.Ok).value
        assertEquals(2, again.version)
        assertEquals(PostTextState.RETIRED, db.texts.byId(d.id)?.state)
    }

    @Test
    fun `words a person types keep the product's name safe but not a typed link`(): Unit = withKit {
        group(-1, "es")
        val source = db.sources.sources().single()
        db.repo.ingest(source.id, ProductListing("a", "Free Fire Diamonds 520", "520 diamonds", "", "", null, true))
        val named = service.editByHand(productId, "es", "Free Fire Diamonds 520 por {price}", "Free Fire Diamonds 520 for {price}", "owner")
        assertIs<Outcome.Ok<*>>(named)
        val linked = service.editByHand(productId, "es", "Compra en shop.vn por {price}", "Buy at shop.vn for {price}", "owner")
        assertTrue(((linked as Outcome.Err).error as TextError.BadWords).problems.any { it is autopost.core.domain.DraftProblem.TypedLink })
    }

    @Test
    fun `a run drafts each missing text once and reports writer failures without retrying`(): Unit = withKit {
        group(-1, "es")
        group(-2, "ar")
        writer.answer =
            { r -> if (r.language == "ar") Outcome.Err(WriterError.Unreachable("down")) else Outcome.Ok(FakeWriter.goodDraft(r)) }
        val report = service.draftMissing("system")
        assertEquals(1, report.drafted)
        assertEquals(setOf(productId to "ar"), report.failed.keys)
        assertEquals(2, writer.asked.size)
        val second = service.draftMissing("system")
        assertEquals(0, second.drafted)
        assertEquals(3, writer.asked.size) // only the failed language is asked again, once per run
    }
}
