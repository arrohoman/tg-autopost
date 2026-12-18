package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.IngestResult
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ImageServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private var renderer = "renderer-1"

    private val withPrice =
        """{"id":"card","version":1,"size":[400,200],"boxes":[{"text":"{title}","x":0,"y":0,"width":400,"height":100},""" +
            """{"text":"{price}","x":0,"y":100,"width":400,"height":100}]}"""
    private val titleOnly =
        """{"id":"plain","version":1,"size":[400,200],""" +
            """"boxes":[{"text":"{title}","x":0,"y":0,"width":400,"height":200}]}"""

    private class Kit(val db: Db, val service: ImageService, val helper: ScriptedHelper, val images: Path)

    /** A helper that "draws" by writing the file it was asked for. */
    private fun withKit(block: suspend Kit.() -> Unit) = openDb(dir, clock).use { db ->
        val images = dir.resolve("images")
        val helper = ScriptedHelper { job, args ->
            when (job) {
                "render_image" -> {
                    val out = Path.of(args.getValue("out_dir").jsonPrimitive.content).resolve(args.getValue("name").jsonPrimitive.content)
                    java.nio.file.Files.createDirectories(out.parent)
                    out.writeText("png")
                    Outcome.Ok(buildJsonObject { put("sha256", "ab") })
                }
                "renderer_info" -> Outcome.Ok(buildJsonObject { put("renderer", renderer) })
                else -> Outcome.Ok(buildJsonObject {})
            }
        }
        runBlocking { Kit(db, ImageService(helper, db.images, images, dir.resolve("templates")), helper, images).block() }
    }

    private var made = 0

    private fun Kit.product(price: Long? = 499, title: String = "Game Coins 500"): CatalogProduct {
        val source = db.sources.sources().firstOrNull() ?: db.website()
        made++
        val listing = ProductListing("p$made", title, "500 coins, pack $made", "", "", price?.let { Money(it, "USD") }, true)
        val id = (db.repo.ingest(source.id, listing) as IngestResult.Created).productId
        return db.repo.product(id)!!
    }

    private fun Kit.renders() = helper.calls.count { it.first == "render_image" }

    @Test
    fun `the same data reuses the same file`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        val p = product()
        val first = (service.imageFor(p, "card", "ar") as Outcome.Ok).value
        val second = (service.imageFor(p, "card", "ar") as Outcome.Ok).value
        assertFalse(first.reused)
        assertTrue(second.reused)
        assertEquals(first.file, second.file)
        assertEquals(1, renders())
        val values = helper.calls.single { it.first == "render_image" }.second.getValue("values").jsonObject
        assertEquals("$4.99", values.getValue("price").jsonPrimitive.content)
    }

    @Test
    fun `a price change re-draws only images that show the price`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        service.saveTemplate("plain", titleOnly, "owner")
        val before = product()
        service.imageFor(before, "card", "en")
        service.imageFor(before, "plain", "en")
        db.repo.applyCheck(
            before.id,
            autopost.core.domain.CheckResult.Loaded(
                ProductListing(before.externalId, before.title, before.description, "", "", Money(450, "USD"), true),
            ),
        )
        val after = db.repo.product(before.id)!!
        assertFalse((service.imageFor(after, "card", "en") as Outcome.Ok).value.reused)
        assertTrue((service.imageFor(after, "plain", "en") as Outcome.Ok).value.reused)
        assertEquals(3, renders())
    }

    @Test
    fun `each language and each template version is its own image`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        val p = product()
        service.imageFor(p, "card", "en")
        service.imageFor(p, "card", "zh")
        service.saveTemplate("card", withPrice.replace("\"height\":100}]", "\"height\":90}]"), "owner")
        service.imageFor(p, "card", "en")
        assertEquals(3, renders())
    }

    @Test
    fun `nothing is drawn without a price for a price template, in a language not launched, or with a typed price`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        assertEquals(ImageError.NoPrice, (service.imageFor(product(price = null), "card", "en") as Outcome.Err).error)
        assertEquals(ImageError.NotALaunchLanguage("bn"), (service.imageFor(product(), "card", "bn") as Outcome.Err).error)
        assertEquals(ImageError.NoSuchTemplate, (service.imageFor(product(), "none", "en") as Outcome.Err).error)
        service.saveTemplate("plain", titleOnly, "owner")
        assertIs<ImageError.ProductTextHasPrice>((service.imageFor(product(title = "Coins now $4.99"), "plain", "en") as Outcome.Err).error)
        assertEquals(0, renders())
    }

    @Test
    fun `a missing file is drawn again`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        val p = product()
        val first = (service.imageFor(p, "card", "en") as Outcome.Ok).value
        java.nio.file.Files.delete(first.file)
        assertFalse((service.imageFor(p, "card", "en") as Outcome.Ok).value.reused)
        assertTrue(first.file.exists())
    }

    @Test
    fun `files unused for 30 days are deleted, kept ones stay`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        service.saveTemplate("plain", titleOnly, "owner")
        val p = product()
        val old = (service.imageFor(p, "card", "en") as Outcome.Ok).value
        val sent = (service.imageFor(p, "plain", "en") as Outcome.Ok).value
        db.images.keep(sent.record.key)
        clock.advance(Duration.ofDays(31))
        assertEquals(1, service.cleanup())
        assertFalse(old.file.exists())
        assertTrue(sent.file.exists())
    }

    @Test
    fun `a layout that is not JSON or has no text boxes is refused`(): Unit = withKit {
        assertIs<Outcome.Err<ImageError>>(service.saveTemplate("x", "not json", "owner"))
        assertIs<Outcome.Err<ImageError>>(service.saveTemplate("x", """{"boxes":[]}""", "owner"))
    }

    @Test
    fun `prices are always shown in US dollars`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        val source = db.sources.sources().firstOrNull() ?: db.website()
        val euro = ProductListing("eur", "Gift Card 25", "card", "", "", Money(2500, "EUR"), true)
        val id = (db.repo.ingest(source.id, euro) as IngestResult.Created).productId
        assertEquals(ImageError.PriceNotInUsd("EUR"), (service.imageFor(db.repo.product(id)!!, "card", "en") as Outcome.Err).error)
        service.saveTemplate("plain", titleOnly, "owner")
        assertIs<Outcome.Ok<*>>(service.imageFor(db.repo.product(id)!!, "plain", "en")) // a template without the price is fine
    }

    @Test
    fun `a template whose own words carry a price is refused`(): Unit = withKit {
        val typed = titleOnly.replace("\"{title}\"", "\"{title} - only \$4.99\"")
        assertIs<ImageError.BadTemplate>((service.saveTemplate("plain", typed, "owner") as Outcome.Err).error)
        val fine = titleOnly.replace("\"{title}\"", "\"{title} - only {price}\"")
        assertIs<Outcome.Ok<*>>(service.saveTemplate("plain", fine, "owner"))
    }

    @Test
    fun `a background photo is pinned by its hash, so a replaced photo is a new version`(): Unit = withKit {
        val templates = dir.resolve("templates")
        java.nio.file.Files.createDirectories(templates)
        templates.resolve("bg.png").writeText("photo one")
        val layout = titleOnly.replace("\"boxes\"", "\"background\":{\"image\":\"bg.png\"},\"boxes\"")
        val v1 = (service.saveTemplate("plain", layout, "owner") as Outcome.Ok).value
        kotlin.test.assertTrue("sha256" in v1.layout)
        assertEquals(v1, (service.saveTemplate("plain", layout, "owner") as Outcome.Ok).value)
        templates.resolve("bg.png").writeText("photo two")
        assertEquals(2, (service.saveTemplate("plain", layout, "owner") as Outcome.Ok).value.version)
        val escape = titleOnly.replace("\"boxes\"", "\"background\":{\"image\":\"../bg.png\"},\"boxes\"")
        assertIs<ImageError.BadTemplate>((service.saveTemplate("plain", escape, "owner") as Outcome.Err).error)
    }

    @Test
    fun `an update to what draws the images draws them again`(): Unit = withKit {
        service.saveTemplate("card", withPrice, "owner")
        val p = product()
        service.imageFor(p, "card", "en")
        renderer = "renderer-2"
        val updated = ImageService(helper, db.images, images, dir.resolve("templates"))
        assertFalse((updated.imageFor(p, "card", "en") as Outcome.Ok).value.reused)
    }

    @Test
    fun `a box without a text, or with a text that is not words, is a bad template`(): Unit = withKit {
        assertIs<Outcome.Err<ImageError>>(service.saveTemplate("x", """{"boxes":[{"x":1}]}""", "owner"))
        assertIs<Outcome.Err<ImageError>>(service.saveTemplate("x", """{"boxes":[{"text":5}]}""", "owner"))
    }
}
