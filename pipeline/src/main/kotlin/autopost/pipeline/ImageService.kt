package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.ImageRecord
import autopost.core.data.ImageRepository
import autopost.core.data.NewImage
import autopost.core.data.TemplateVersion
import autopost.core.domain.ImageKeys
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.PriceText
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
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

sealed interface ImageError {
    data object NoSuchTemplate : ImageError

    data class NotALaunchLanguage(val language: String) : ImageError

    /** The template shows the price and the product has no confirmed price: nothing is drawn rather than a wrong price. */
    data object NoPrice : ImageError

    data class BadTemplate(val reason: String) : ImageError

    data class RenderFailed(val reason: String) : ImageError
}

/** An image ready to post: the file, and whether it was drawn now or reused. */
data class ProductImage(val record: ImageRecord, val file: Path, val reused: Boolean)

/**
 * Draws each product's image per template and language through the helper (PLAN.md Sprint 6). The image key covers the
 * template version, the language and only the values the template shows, so the same data reuses the same file and a
 * price change re-draws only templates that show the price. Files not used by a sent post go after 30 days.
 */
class ImageService(
    private val helper: Helper,
    private val images: ImageRepository,
    private val imagesDir: Path,
    private val templatesDir: Path,
    private val renderTimeout: Duration = Duration.ofSeconds(RENDER_SECONDS),
) {
    /** Reads a template's layout and saves it as the next version if it changed. */
    fun saveTemplate(id: String, layout: String, actor: String): Outcome<TemplateVersion, ImageError> {
        val json = runCatching { Json.parseToJsonElement(layout).jsonObject }.getOrNull()
            ?: return Outcome.Err(ImageError.BadTemplate("the layout is not a JSON object"))
        val boxes = (json["boxes"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
        if (boxes.isNullOrEmpty()) return Outcome.Err(ImageError.BadTemplate("the layout has no text boxes"))
        return Outcome.Ok(images.saveTemplate(id, layout, ImageKeys.placeholders(boxes), actor))
    }

    /** The values a product gives a template. The price is the confirmed one, written the usual way ("$4.99"). */
    fun valuesFor(product: CatalogProduct): Map<String, String> = buildMap {
        put("title", product.title)
        put("description", product.description)
        product.price?.let { put("price", PriceText.show(it)) }
    }

    suspend fun imageFor(product: CatalogProduct, templateId: String, language: String): Outcome<ProductImage, ImageError> {
        val template = images.latestTemplate(templateId)
        val values = valuesFor(product)
        val problem = when {
            LaunchLanguages.byCode(language) == null -> ImageError.NotALaunchLanguage(language)
            template == null -> ImageError.NoSuchTemplate
            else -> problemWith(template, values)
        }
        if (problem != null || template == null) return Outcome.Err(problem ?: ImageError.NoSuchTemplate)
        val dataHash = ImageKeys.dataHash(template.placeholders, values)
        val job = Job(product, template, language, values.filterKeys { it in template.placeholders }, dataHash)
        val existing = images.image(job.key)
        if (existing != null) {
            val file = imagesDir.resolve(existing.fileName)
            if (file.exists()) {
                images.touch(job.key)
                return Outcome.Ok(ProductImage(existing, file, reused = true))
            }
            images.forget(job.key) // the file went missing: draw it again
        }
        return draw(job)
    }

    private fun problemWith(template: TemplateVersion, values: Map<String, String>): ImageError? {
        val missing = template.placeholders - values.keys
        // Words drawn on an image are post text too: a typed price outside {price} is refused (guardrail 14).
        val typed = template.placeholders.filter { it != "price" && it in values }.flatMap { PriceRules.typedPrices(values.getValue(it)) }
        return when {
            template.showsPrice && "price" !in values -> ImageError.NoPrice
            missing.isNotEmpty() -> ImageError.BadTemplate("the template shows ${missing.sorted()}, which products do not have")
            typed.isNotEmpty() -> ImageError.BadTemplate("a typed price would be drawn outside {price}: $typed")
            else -> null
        }
    }

    private class Job(
        val product: CatalogProduct,
        val template: TemplateVersion,
        val language: String,
        val values: Map<String, String>,
        val dataHash: String,
    ) {
        val key: String = ImageKeys.key(template.id, template.version, template.layoutHash, language, dataHash)
    }

    private suspend fun draw(job: Job): Outcome<ProductImage, ImageError> {
        val layout = runCatching { Json.parseToJsonElement(job.template.layout).jsonObject }.getOrNull()
            ?: return Outcome.Err(ImageError.BadTemplate("the saved layout is not JSON"))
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

    /** Deletes image files not used by a sent post for 30 days. Returns how many went. */
    fun cleanup(): Int = images.stale().count { record ->
        imagesDir.resolve(record.fileName).deleteIfExists()
        images.forget(record.key)
        true
    }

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
    }
}
