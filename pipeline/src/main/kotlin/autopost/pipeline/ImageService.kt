package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.ImageRecord
import autopost.core.data.ImageRepository
import autopost.core.data.NewImage
import autopost.core.data.TemplateVersion
import autopost.core.domain.DraftCheck
import autopost.core.domain.ImageKeys
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.PriceText
import autopost.core.domain.TemplateRef
import autopost.core.domain.kit.PriceRules
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

sealed interface ImageError {
    data object NoSuchTemplate : ImageError

    data class NotALaunchLanguage(val language: String) : ImageError

    /** The template shows the price and the product has no confirmed price: nothing is drawn rather than a wrong price. */
    data object NoPrice : ImageError

    /** Prices are always shown in US dollars; this product's price is in another currency. */
    data class PriceNotInUsd(val currency: String) : ImageError

    /** The product's own title or description carries a price; only {price} may show one (guardrail 14). */
    data class ProductTextHasPrice(val found: List<String>) : ImageError

    data class BadTemplate(val reason: String) : ImageError

    data class RenderFailed(val reason: String) : ImageError

    /** The template's own words (a tagline, "12 MONTHS") have no version in this language: nothing is drawn. */
    data class TemplateWordsMissing(val language: String) : ImageError

    /** The approved template version is not the one saved under that number (its layout changed): nothing is drawn. */
    data object NotTheApprovedTemplate : ImageError
}

/** An image ready to post: the file, and whether it was drawn now or reused. */
data class ProductImage(val record: ImageRecord, val file: Path, val reused: Boolean)

/**
 * Draws each product's image per template and language through the helper (PLAN.md Sprint 6). The image key covers the
 * template version (its layout and background photo), the language, only the values the template shows and what draws
 * it (helper, Pillow, fonts), so the same data reuses the same file and a price change re-draws only templates that show
 * the price. Prices are always shown in US dollars. Files not used by a sent post go after 30 days.
 */
class ImageService(
    private val helper: Helper,
    private val images: ImageRepository,
    private val imagesDir: Path,
    private val templatesDir: Path,
    private val renderTimeout: Duration = Duration.ofSeconds(RENDER_SECONDS),
) {
    @Volatile private var renderer: String? = null

    /**
     * Reads a template's layout and saves it as the next version if it changed. Its own words may not carry a price
     * (only {price} may), and a background photo's SHA-256 is written into the layout, so a replaced photo is a new
     * version that needs approval again, never a silent change to an approved one.
     */
    fun saveTemplate(id: String, layout: String, actor: String): Outcome<TemplateVersion, ImageError> {
        val json = runCatching { Json.parseToJsonElement(layout).jsonObject }.getOrNull()
            ?: return Outcome.Err(ImageError.BadTemplate("the layout is not a JSON object"))
        val texts = boxTexts(json) ?: return Outcome.Err(ImageError.BadTemplate("every box needs a text, and there must be one"))
        val typed = texts.flatMap { PriceRules.typedPrices(it.replace(PLACEHOLDER, " ")) }
        if (typed.isNotEmpty()) return Outcome.Err(ImageError.BadTemplate("the template's own words carry a price: $typed"))
        val withPhoto = when (val background = json["background"]) {
            is JsonObject -> when (val pinned = pinPhoto(background)) {
                is Outcome.Err -> return Outcome.Err(pinned.error)
                is Outcome.Ok -> JsonObject(json + ("background" to pinned.value))
            }
            else -> json
        }
        return Outcome.Ok(images.saveTemplate(id, withPhoto.toString(), ImageKeys.placeholders(texts), actor))
    }

    /** Every word of every box, in every language it is written in (for the price check and the placeholders). */
    private fun boxTexts(json: JsonObject): List<String>? {
        val boxes = json["boxes"] as? JsonArray ?: return null
        val texts = boxes.flatMap { box -> TemplateWords.allTexts((box as? JsonObject)?.get("text")) ?: return null }
        return texts.ifEmpty { null }
    }

    private fun pinPhoto(background: JsonObject): Outcome<JsonObject, ImageError> {
        val name = (background["image"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (!PHOTO_NAME.matches(name) ||
            ".." in name
        ) {
            return Outcome.Err(ImageError.BadTemplate("the background must be a plain file name"))
        }
        val file = templatesDir.resolve(name)
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Outcome.Err(ImageError.BadTemplate("$name is not a file in the templates folder"))
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }
        return Outcome.Ok(JsonObject(mapOf("image" to JsonPrimitive(name), "sha256" to JsonPrimitive(sha))))
    }

    /** The values a product gives a template. The price is the confirmed one, in US dollars, written "$4.99". */
    fun valuesFor(product: CatalogProduct): Map<String, String> = buildMap {
        put("title", product.title)
        put("description", product.description)
        product.price?.takeIf(PriceRules::canShow)?.let { put("price", PriceText.show(it)) }
    }

    suspend fun imageFor(product: CatalogProduct, templateId: String, language: String): Outcome<ProductImage, ImageError> =
        imageOf(product, images.latestTemplate(templateId), language)

    /**
     * The image from exactly the template version a person approved (Sprint 10: the send step never draws from a newer
     * one). A version whose layout no longer matches the approved hash is refused.
     */
    suspend fun imageForVersion(product: CatalogProduct, template: TemplateRef, language: String): Outcome<ProductImage, ImageError> {
        val saved = images.template(template.id, template.version) ?: return Outcome.Err(ImageError.NoSuchTemplate)
        if (saved.layoutHash != template.layoutHash) return Outcome.Err(ImageError.NotTheApprovedTemplate)
        return imageOf(product, saved, language)
    }

    /**
     * Whether the image would show a link or an @name, in its own words or the product's (Sprint 10: words drawn on an
     * image count as links, so it goes only where links are allowed). Null if the words cannot be read in that language.
     */
    fun showsLink(product: CatalogProduct, template: TemplateVersion, language: String): Boolean? =
        TemplateWords.showsLink(template.layout, language, valuesFor(product))

    private suspend fun imageOf(product: CatalogProduct, template: TemplateVersion?, language: String): Outcome<ProductImage, ImageError> {
        val problem = when {
            LaunchLanguages.byCode(language) == null -> ImageError.NotALaunchLanguage(language)
            template == null -> ImageError.NoSuchTemplate
            else -> problemWith(template, product)
        }
        if (problem != null || template == null) return Outcome.Err(problem ?: ImageError.NoSuchTemplate)
        val renderer = rendererId() ?: return Outcome.Err(ImageError.RenderFailed("the helper could not say what draws the images"))
        val values = valuesFor(product).filterKeys { it in template.placeholders }
        val job = Job(product, template, language, values, renderer)
        images.claim(job.key) { imagesDir.resolve(it.fileName).exists() }?.let {
            return Outcome.Ok(ProductImage(it, imagesDir.resolve(it.fileName), reused = true))
        }
        return draw(job)
    }

    private fun problemWith(template: TemplateVersion, product: CatalogProduct): ImageError? {
        val values = valuesFor(product)
        val missing = template.placeholders - values.keys - "price"
        // Words drawn on an image are post text too: only {price} may show a price (guardrail 14).
        val typed = template.placeholders.filter { it != "price" && it in values }.flatMap { PriceRules.typedPrices(values.getValue(it)) }
        val price = product.price
        return when {
            template.showsPrice && price == null -> ImageError.NoPrice
            template.showsPrice && !PriceRules.canShow(price) -> ImageError.PriceNotInUsd(price?.currency.orEmpty())
            missing.isNotEmpty() -> ImageError.BadTemplate("the template shows ${missing.sorted()}, which products do not have")
            typed.isNotEmpty() -> ImageError.ProductTextHasPrice(typed)
            else -> null
        }
    }

    private suspend fun rendererId(): String? {
        renderer?.let { return it }
        val reply = helper.call("renderer_info", JsonObject(emptyMap()), renderTimeout) as? Outcome.Ok ?: return null
        return reply.value["renderer"]?.jsonPrimitive?.contentOrNull?.also { renderer = it }
    }

    private class Job(
        val product: CatalogProduct,
        val template: TemplateVersion,
        val language: String,
        val values: Map<String, String>,
        renderer: String,
    ) {
        val dataHash: String = ImageKeys.dataHash(template.placeholders, values)
        val key: String = ImageKeys.key(TemplateRef(template.id, template.version, template.layoutHash), language, dataHash, renderer)
    }

    private suspend fun draw(job: Job): Outcome<ProductImage, ImageError> {
        val saved = runCatching { Json.parseToJsonElement(job.template.layout).jsonObject }.getOrNull()
            ?: return Outcome.Err(ImageError.BadTemplate("the saved layout is not JSON"))
        // The helper gets the words in this language only.
        val layout = when (val r = TemplateWords.resolve(saved, job.language)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> return Outcome.Err(r.error)
        }
        val name = "${job.key}.png"
        val args = buildJsonObject {
            put("template", layout)
            put("language", job.language)
            put("values", JsonObject(job.values.mapValues { JsonPrimitive(it.value) }))
            put("out_dir", imagesDir.toString())
            put("name", name)
            put("templates_dir", templatesDir.toString())
        }
        return when (val reply = helper.call("render_image", args, renderTimeout)) {
            is Outcome.Err -> Outcome.Err(ImageError.RenderFailed(describe(reply.error)))
            is Outcome.Ok -> {
                val sha = reply.value["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val file = imagesDir.resolve(name)
                if (!file.exists()) return Outcome.Err(ImageError.RenderFailed("the helper said it drew the image, but there is no file"))
                val record = images.recordImage(NewImage(job.key, job.product.id, job.template, job.language, job.dataHash, name, sha))
                Outcome.Ok(ProductImage(record, file, reused = false))
            }
        }
    }

    /** Deletes image files not used by a sent post for 30 days, never one being handed out. Returns how many went. */
    fun cleanup(): Int = images.removeStale { imagesDir.resolve(it.fileName).deleteIfExists() }

    /** Copies a product photo with all its metadata (EXIF, GPS, comments) removed. */
    suspend fun cleanPhoto(source: Path, target: Path): Outcome<Path, ImageError> {
        Files.createDirectories(target.parent)
        val args = buildJsonObject {
            put("source", source.toString())
            put("target", target.toString())
        }
        return when (val reply = helper.call("strip_metadata", args, renderTimeout)) {
            is Outcome.Err -> Outcome.Err(ImageError.RenderFailed(describe(reply.error)))
            is Outcome.Ok -> Outcome.Ok(target)
        }
    }

    private fun describe(error: HelperError): String = when (error) {
        HelperError.Timeout -> "the helper took too long"
        is HelperError.Crashed -> "the helper stopped: ${error.detail}"
        is HelperError.Failed -> "${error.code}: ${error.message}"
        is HelperError.StartFailed -> "the helper could not start: ${error.detail}"
        HelperError.Closed -> "the helper is closed"
    }

    private companion object {
        const val RENDER_SECONDS = 60L
        val PLACEHOLDER = Regex("""\{[a-z_]+\}""")
        val PHOTO_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,120}""")
    }
}

/**
 * A template box's words may be one text for every language, or one per language: {"en": "12 MONTHS", "es": "12 MESES"}
 * (Sprint 10). Words drawn on an image are post text too: they are approved with the ready post in each language.
 */
object TemplateWords {
    /** Every text a box holds, or null if its text is neither a string nor an object of strings. */
    fun allTexts(text: kotlinx.serialization.json.JsonElement?): List<String>? = when {
        text is JsonPrimitive && text.isString -> listOf(text.content)
        text is JsonObject && text.isNotEmpty() -> text.values.map { v ->
            (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return null
        }
        else -> null
    }

    /** The words of each box in [language]. A box written per language that lacks this one is an error, never English. */
    fun forLanguage(layout: JsonObject, language: String): Outcome<List<String>, ImageError> {
        val boxes = layout["boxes"] as? JsonArray ?: return Outcome.Err(ImageError.BadTemplate("no boxes"))
        return Outcome.Ok(
            boxes.map { box ->
                when (val text = (box as? JsonObject)?.get("text")) {
                    // One text for every language holds only placeholders, numbers and signs. Real words in it are English
                    // and are never drawn on a post in another language (Sprint 10 review).
                    is JsonPrimitive -> text.content.takeIf { language == ENGLISH || !hasWords(it) }
                        ?: return Outcome.Err(ImageError.TemplateWordsMissing(language))
                    is JsonObject -> (text[language] as? JsonPrimitive)?.content
                        ?: return Outcome.Err(ImageError.TemplateWordsMissing(language))
                    else -> return Outcome.Err(ImageError.BadTemplate("a box has no text"))
                }
            },
        )
    }

    /**
     * Whether the words drawn in [language] (the template's own and the product's values, the price left out) show a
     * link or an @name. Null if the layout cannot be read in that language.
     */
    fun showsLink(layoutJson: String, language: String, values: Map<String, String>): Boolean? {
        val layout = runCatching { Json.parseToJsonElement(layoutJson).jsonObject }.getOrNull() ?: return null
        val words = (forLanguage(layout, language) as? Outcome.Ok)?.value ?: return null
        val drawn = words.joinToString("\n") { t ->
            NAMED.replace(t) { m ->
                if (m.groupValues[1] ==
                    "price"
                ) {
                    " "
                } else {
                    values[m.groupValues[1]].orEmpty()
                }
            }
        }
        return DraftCheck.typedLinks(drawn).isNotEmpty()
    }

    /** Whether the template has words for [language] (every per-language box has that language). */
    fun hasLanguage(layoutJson: String, language: String): Boolean {
        val layout = runCatching { Json.parseToJsonElement(layoutJson).jsonObject }.getOrNull() ?: return false
        // Only a missing language counts here; a layout with no boxes has no words to miss.
        return (forLanguage(layout, language) as? Outcome.Err)?.error !is ImageError.TemplateWordsMissing
    }

    private val NAMED = Regex("""\{([a-z_]+)\}""")
    private const val ENGLISH = "en"

    /** Whether [text] has letters outside its {placeholders}: words that belong to one language. */
    fun hasWords(text: String): Boolean = NAMED.replace(text, " ").any { it.isLetter() }

    /** The layout with every box's text in [language] only, as the helper reads it. */
    fun resolve(layout: JsonObject, language: String): Outcome<JsonObject, ImageError> {
        val words = when (val r = forLanguage(layout, language)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> return r
        }
        val boxes = (layout["boxes"] as JsonArray).mapIndexed { i, box ->
            JsonObject(
                (box as JsonObject) + ("text" to JsonPrimitive(words[i])),
            )
        }
        return Outcome.Ok(JsonObject(layout + ("boxes" to JsonArray(boxes))))
    }
}
