package autopost.pipeline

import autopost.core.data.AccountRepository
import autopost.core.data.AuditLog
import autopost.core.data.CatalogSource
import autopost.core.data.ChannelPosts
import autopost.core.data.DatabaseFiles
import autopost.core.data.DestinationRepository
import autopost.core.data.EncryptedDatabase
import autopost.core.data.ImageRepository
import autopost.core.data.OpenDatabase
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.domain.Outcome
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import autopost.core.secrets.SecretRegistry
import autopost.core.secrets.randomKeySecret
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import kotlin.test.fail

/** An open encrypted database with the repositories the pipeline uses. */
class Db(val open: OpenDatabase, val clock: Clock) : AutoCloseable {
    val audit = AuditLog(open.database, clock)
    val repo = ProductRepository(open.database, clock, audit)
    val sources = ProductSources(open.database, clock, audit)
    val posts = ChannelPosts(open.database, repo)
    val images = ImageRepository(open.database, clock, audit)
    val accounts = AccountRepository(open.database, clock, audit)
    val destinations = DestinationRepository(open.database, clock, audit)
    val texts = PostTextRepository(open.database, clock, audit)

    fun website(
        address: String = "https://shop.example/list",
        kind: SourceKind = SourceKind.WEBSITE,
        type: ProductType = ProductType.GAME_COINS,
    ): CatalogSource = (sources.addWebSource(kind, address, type, "", "owner") as Outcome.Ok).value

    fun channel(chatId: Long = -1001L, type: ProductType = ProductType.GIFT_CARDS): CatalogSource {
        val account = (accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        return (sources.addChannel(chatId, account, type, "owner") as Outcome.Ok).value
    }

    override fun close() = open.close()
}

fun openDb(dir: Path, clock: Clock): Db {
    val files = DatabaseFiles(dir.resolve("data").resolve("autopost.db"), dir.resolve("backups"))
    val key = randomKeySecret(registry = SecretRegistry())
    return when (val r = EncryptedDatabase.open(files, key, clock)) {
        is Outcome.Ok -> Db(r.value, clock)
        is Outcome.Err -> fail("open failed: ${r.error}")
    }
}

/** A helper whose answers the test scripts. Records every call. */
class ScriptedHelper(var answer: (String, JsonObject) -> Outcome<JsonObject, HelperError>) : Helper {
    val calls = mutableListOf<Pair<String, JsonObject>>()

    override suspend fun call(job: String, args: JsonObject, timeout: Duration): Outcome<JsonObject, HelperError> {
        calls += job to args
        return answer(job, args)
    }
}

/** A listing as the helper would send it. A price of null sends no price. */
fun item(
    id: String = "coins-500",
    title: String = "Game Coins 500",
    price: Pair<Long, String>? = 499L to "USD",
    inStock: Boolean = true,
    image: String = "https://shop.example/i/$id.png",
): JsonObject = buildJsonObject {
    put("external_id", id)
    put("title", title)
    put("description", "500 coins")
    put("image_url", image)
    put("link", "https://shop.example/p/$id")
    put("price_minor", price?.let { JsonPrimitive(it.first) } ?: JsonNull)
    put("currency", price?.let { JsonPrimitive(it.second) } ?: JsonNull)
    put("in_stock", inStock)
}

fun okPage(vararg items: JsonObject, etag: String? = null): Outcome<JsonObject, HelperError> = Outcome.Ok(
    buildJsonObject {
        put("status", "ok")
        put("items", JsonArray(items.toList()))
        put("etag", etag?.let { JsonPrimitive(it) } ?: JsonNull)
        put("last_modified", JsonNull)
    },
)

fun status(word: String): Outcome<JsonObject, HelperError> = Outcome.Ok(buildJsonObject { put("status", word) })

fun loadFailed(): Outcome<JsonObject, HelperError> = Outcome.Err(HelperError.Failed("load_failed", "HTTP 503"))

/** A source as it is stored, for tests that must not go through the list. */
fun listedSource(location: String, host: String?, profile: String = "", kind: SourceKind = SourceKind.WEBSITE) =
    CatalogSource(1, kind, location, host, ProductType.GAME_COINS, profile, null, true, null, null, null)
