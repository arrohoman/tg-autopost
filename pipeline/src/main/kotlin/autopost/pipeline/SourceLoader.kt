package autopost.pipeline

import autopost.core.data.CatalogSource
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.core.domain.SourceKind
import autopost.core.domain.SourcePolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.time.Duration

/** What one load of one listed source gave. [Failed] says nothing about any product in it. */
sealed interface SourceLoad {
    data class Items(val items: List<ProductListing>, val etag: String?, val lastModified: String?) : SourceLoad

    /** The server said nothing changed since the validators we sent. */
    data object NotModified : SourceLoad

    /** The source itself answered 404 or 410. */
    data object Gone : SourceLoad

    data class Failed(val reason: String) : SourceLoad
}

/** Asks the helper to read one listed website page or feed. It only ever asks about the source's own host. */
class SourceLoader(private val helper: Helper, private val fetchTimeout: Duration = Duration.ofSeconds(FETCH_SECONDS)) {
    suspend fun load(source: CatalogSource): SourceLoad {
        require(source.kind != SourceKind.CHANNEL) { "a channel is read through its account, not the helper" }
        // Checked again here, not only when the source was listed: the helper must never be handed an address outside the list.
        val host = (SourcePolicy.hostOf(source.location) as? Outcome.Ok)?.value
        if (host == null || host != source.host) return SourceLoad.Failed("the address is not a listable source")
        val profile = parseProfile(source.profile) ?: return SourceLoad.Failed("the page profile is not valid JSON")
        val args = buildJsonObject {
            put("url", source.location)
            put("kind", if (source.kind == SourceKind.FEED) "feed" else "html")
            put("allowed_hosts", JsonArray(listOf(JsonPrimitive(host))))
            put("timeout_s", fetchTimeout.seconds)
            source.etag?.let { put("etag", it) }
            source.lastModified?.let { put("last_modified", it) }
            if (profile.isNotEmpty()) put("profile", profile)
        }
        return when (val reply = helper.call("check_source", args, fetchTimeout.plusSeconds(MARGIN_SECONDS))) {
            is Outcome.Err -> SourceLoad.Failed(describe(reply.error))
            is Outcome.Ok -> read(reply.value)
        }
    }

    private fun parseProfile(text: String): JsonObject? =
        if (text.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()

    private fun read(result: JsonObject): SourceLoad = when (result["status"]?.jsonPrimitive?.contentOrNull) {
        "ok" -> SourceLoad.Items(
            (result["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::listing) },
            result["etag"].stringOrNull(),
            result["last_modified"].stringOrNull(),
        )
        "not_modified" -> SourceLoad.NotModified
        "not_found" -> SourceLoad.Gone
        else -> SourceLoad.Failed("the helper sent an answer that was not understood")
    }

    private fun listing(item: JsonObject): ProductListing? {
        val id = item["external_id"].stringOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val title = item["title"].stringOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return ProductListing(
            id,
            title,
            item["description"].stringOrNull().orEmpty(),
            item["image_url"].stringOrNull().orEmpty(),
            item["link"].stringOrNull().orEmpty(),
            Money.orNull(item["price_minor"].longOrNull(), item["currency"].stringOrNull()),
            (item["in_stock"] as? JsonPrimitive)?.let { runCatching { it.boolean }.getOrNull() } ?: true,
        )
    }

    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonElement?.longOrNull(): Long? = (this as? JsonPrimitive)?.takeIf {
        it !is JsonNull
    }?.let { runCatching { it.long }.getOrNull() }

    private fun describe(error: HelperError): String = when (error) {
        HelperError.Timeout -> "the helper took too long"
        is HelperError.Crashed -> "the helper stopped: ${error.detail}"
        is HelperError.Failed -> "${error.code}: ${error.message}"
        is HelperError.StartFailed -> "the helper could not start: ${error.detail}"
        HelperError.Closed -> "the helper is closed"
    }

    private companion object {
        const val FETCH_SECONDS = 20L
        const val MARGIN_SECONDS = 15L
    }
}
