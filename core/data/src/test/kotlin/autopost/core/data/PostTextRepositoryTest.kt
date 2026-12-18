package autopost.core.data

import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Outcome
import autopost.core.domain.PostTextState
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PostTextRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(
        val db: OpenDatabase,
        val texts: PostTextRepository,
        val productId: Long,
        val communityId: Long,
        val products: ProductRepository,
        val sourceId: Long,
    )

    private fun withKit(block: Kit.() -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        val sources = ProductSources(db.database, clock, audit)
        val source = (
            sources.addWebSource(
                SourceKind.WEBSITE,
                "https://shop.example/",
                ProductType.GAME_COINS,
                "",
                "owner",
            ) as Outcome.Ok
            ).value
        val products = ProductRepository(db.database, clock, audit)
        val id = (products.ingest(source.id, ProductListing("a", "Coins", "", "", "", null, true)) as IngestResult.Created).productId
        val accounts = AccountRepository(db.database, clock, audit)
        val account = (accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val destinations = DestinationRepository(db.database, clock, audit)
        val defaults = NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC"))
        destinations.sync(account, listOf(JoinedChat(-1001, "G", "g", CommunityKind.SUPERGROUP)), complete = false, defaults, "owner")
        Kit(db, PostTextRepository(db.database, clock, audit), id, destinations.list(account).single().id, products, source.id).block()
    }

    private fun Kit.hash(): String = products.product(productId)?.contentHash.orEmpty()

    private fun Kit.draft(language: String = "es", hash: String = hash(), text: String = "Monedas por {price}") =
        texts.saveDraft(NewPostText(productId, language, text, "Coins for {price}", hash, "ollama:m"), "system")

    @Test
    fun `drafts are versions, and a new draft retires the older one`(): Unit = withKit {
        val v1 = draft()
        val v2 = draft(text = "Monedas a {price}")
        assertEquals(1 to 2, v1.version to v2.version)
        assertEquals(PostTextState.RETIRED, texts.byId(v1.id)?.state)
        assertEquals(v2.id, texts.current(productId, "es")?.id)
    }

    @Test
    fun `the first decision wins`(): Unit = withKit {
        val d = draft()
        assertIs<DecideResult.Done>(texts.decide(d.id, approve = true, "owner"))
        assertEquals(DecideResult.AlreadyDecided(PostTextState.APPROVED), texts.decide(d.id, approve = false, "helper"))
        assertEquals("owner", texts.approved(productId, "es")?.decidedBy)
        assertEquals(DecideResult.NotFound, texts.decide(999, approve = true, "owner"))
    }

    @Test
    fun `a new approval retires the text it replaces`(): Unit = withKit {
        val first = draft()
        texts.decide(first.id, approve = true, "owner")
        val second = draft(text = "Monedas a {price}")
        assertEquals(PostTextState.APPROVED, texts.byId(first.id)?.state) // still the live text until the new one is approved
        texts.decide(second.id, approve = true, "owner")
        assertEquals(PostTextState.RETIRED, texts.byId(first.id)?.state)
        assertEquals(second.id, texts.approved(productId, "es")?.id)
    }

    @Test
    fun `an approved text's words cannot be edited, and no text is ever deleted`(): Unit = withKit {
        val d = draft()
        texts.decide(d.id, approve = true, "owner")
        assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE post_text SET text = 'x \$1' WHERE id = ${d.id}", 0) }
        assertFailsWith<SQLException> { db.driver.execute(null, "DELETE FROM post_text WHERE id = ${d.id}", 0) }
    }

    @Test
    fun `a draft written for older product words is retired, never approved`(): Unit = withKit {
        val d = draft()
        products.ingest(sourceId, ProductListing("a", "Coins 600", "now 600", "", "", null, true))
        assertEquals(DecideResult.OutOfDate, texts.decide(d.id, approve = true, "owner"))
        assertEquals(PostTextState.RETIRED, texts.byId(d.id)?.state)
        assertNull(texts.approved(productId, "es"))
    }

    @Test
    fun `approved words for older product details no longer count as approved`(): Unit = withKit {
        val d = draft()
        texts.decide(d.id, approve = true, "owner")
        assertEquals(d.id, texts.approved(productId, "es")?.id)
        products.ingest(sourceId, ProductListing("a", "Coins 600", "now 600", "", "", null, true))
        assertNull(texts.approved(productId, "es"))
    }

    @Test
    fun `changed product words retire every language's texts once`(): Unit = withKit {
        val es = draft("es")
        texts.decide(es.id, approve = true, "owner")
        draft("fr")
        val now = draft("ar", hash = "h2")
        assertEquals(setOf("es", "fr"), texts.retireStale(productId, "h2", "system"))
        assertEquals(emptySet(), texts.retireStale(productId, "h2", "system"))
        assertNull(texts.approved(productId, "es"))
        assertEquals(now.id, texts.current(productId, "ar")?.id)
    }

    @Test
    fun `rejections are counted per product, language and content`(): Unit = withKit {
        repeat(2) { texts.decide(draft(hash = "h1").id, approve = false, "owner") }
        texts.decide(draft(hash = "h2").id, approve = false, "owner")
        assertEquals(2L, texts.rejections(productId, "es", "h1"))
        assertEquals(1L, texts.rejections(productId, "es", "h2"))
        assertEquals(0L, texts.rejections(productId, "fr", "h1"))
    }

    @Test
    fun `glossary terms are kept per language`(): Unit = withKit {
        texts.addTerm("es", "Diamonds", GlossaryKind.KEEP, "owner")
        texts.addTerm("es", "barato", GlossaryKind.AVOID, "owner")
        texts.addTerm("es", "barato", GlossaryKind.AVOID, "owner")
        assertEquals(mapOf(GlossaryKind.KEEP to listOf("Diamonds"), GlossaryKind.AVOID to listOf("barato")), texts.glossary("es"))
        texts.removeTerm("es", "barato", GlossaryKind.AVOID, "owner")
        assertEquals(mapOf(GlossaryKind.KEEP to listOf("Diamonds")), texts.glossary("es"))
    }

    @Test
    fun `a group's language keeps totals only`(): Unit = withKit {
        val value =
            GroupLanguage(
                communityId,
                "es",
                LanguageSource.DETECTED,
                null,
                emptyList(),
                mapOf("es" to 150, "en" to 30),
                20,
                clock.instant(),
            )
        texts.saveLanguage(value, "system")
        assertEquals(value, texts.language(communityId))
        val columns = db.driver.executeQuery(null, "SELECT name FROM pragma_table_info('community_language')", { c ->
            val names = mutableListOf<String>()
            while (c.next().value) names += c.getString(0).orEmpty()
            app.cash.sqldelight.db.QueryResult.Value(names)
        }, 0).value
        assertTrue(columns.none { "message" in it || "text" in it }, columns.toString())
    }
}
