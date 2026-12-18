package autopost.core.data

import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(val db: OpenDatabase, val images: ImageRepository, val productId: Long, val audit: AuditLog)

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
        Kit(db, ImageRepository(db.database, clock, audit), id, audit).block()
    }

    private fun Kit.image(key: String, template: TemplateVersion) =
        images.recordImage(NewImage(key, productId, template, "en", "d", "$key.png", "s"))

    @Test
    fun `a changed layout is a new version, the same layout is the same version`(): Unit = withKit {
        val v1 = images.saveTemplate("card", """{"boxes":[{"text":"{title}"}]}""", setOf("title"), "owner")
        assertEquals(1, v1.version)
        assertFalse(v1.showsPrice)
        assertEquals(v1, images.saveTemplate("card", """{"boxes":[{"text":"{title}"}]}""", setOf("title"), "owner"))
        val v2 = images.saveTemplate("card", """{"boxes":[{"text":"{title} {price}"}]}""", setOf("title", "price"), "owner")
        assertEquals(2, v2.version)
        assertTrue(v2.showsPrice)
        assertEquals(setOf("title", "price"), v2.placeholders)
        assertEquals(v2, images.latestTemplate("card"))
        assertNull(images.latestTemplate("other"))
        assertEquals(2, audit.recent().count { it.action == "template.saved" })
    }

    @Test
    fun `an image used just before cleanup is not removed, and drawing it again keeps its kept mark`(): Unit = withKit {
        val t = images.saveTemplate("card", "{}", emptySet(), "owner")
        image("aa", t)
        images.keep("aa")
        image("bb", t)
        clock.advance(Duration.ofDays(31))
        assertTrue(images.claim("bb") { true } != null) // handed out for a post: now in use
        assertEquals(0, images.removeStale { error("must not delete a file in use") })
        image("aa", t) // drawn again (for instance after its file went missing)
        assertTrue(images.image("aa")!!.kept)
        assertNull(images.claim("zz") { true })
        assertNull(images.claim("bb") { false }) // file missing: not handed out
    }

    @Test
    fun `a saved template version can never be edited`(): Unit = withKit {
        images.saveTemplate("card", "{}", emptySet(), "owner")
        assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE template SET layout = 'x'", 0) }
    }

    @Test
    fun `images unused for 30 days are stale unless a sent post kept them`(): Unit = withKit {
        val t = images.saveTemplate("card", "{}", emptySet(), "owner")
        image("aa", t)
        image("bb", t)
        image("cc", t)
        images.keep("bb")
        clock.advance(Duration.ofDays(20))
        images.claim("cc") { true }
        clock.advance(Duration.ofDays(11))
        assertEquals(listOf("aa"), images.stale().map { it.key })
        val deleted = mutableListOf<String>()
        assertEquals(1, images.removeStale { deleted += it.key })
        assertEquals(listOf("aa"), deleted)
        assertNull(images.image("aa"))
        assertTrue(images.image("bb")!!.kept)
        assertFalse(images.keep("aa")) // gone: keeping it says so instead of doing nothing quietly
        assertTrue(images.keep("cc"))
    }
}
