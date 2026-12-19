package autopost.approvalbot

import autopost.core.domain.Outcome
import autopost.core.domain.map
import autopost.core.secrets.Secret
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * The Bot API over HTTPS. The token is read from the secret store for each call and goes only into the request address;
 * no address, header or body is ever logged or put into an error. Messages are plain text (no parse mode), so product
 * names can never inject markup.
 */
class HttpBotApi(
    private val token: () -> Secret?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val baseUrl: String = "https://api.telegram.org",
    /** Dev builds use Telegram's test environment (a bot made there), like their TDLib accounts (guardrail 12). */
    private val testEnvironment: Boolean = false,
) : BotApi {
    private fun address(secret: Secret, method: String) =
        "$baseUrl/bot${secret.reveal()}/" + (if (testEnvironment) "test/" else "") + method

    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

    override suspend fun me(): Outcome<String, BotError> = call("getMe", JsonObject(emptyMap())).map { result ->
        result.jsonObject["username"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    override suspend fun updates(offset: Long, waitSeconds: Int): Outcome<List<BotUpdate>, BotError> {
        val body = buildJsonObject {
            put("offset", offset)
            put("timeout", waitSeconds)
            put(
                "allowed_updates",
                buildJsonArray {
                    add(JsonPrimitive("message"))
                    add(JsonPrimitive("callback_query"))
                },
            )
        }
        return call("getUpdates", body, Duration.ofSeconds(waitSeconds + POLL_MARGIN_SECONDS)).map { result ->
            result.jsonArray.mapNotNull { BotJson.update(it.jsonObject) }
        }
    }

    override suspend fun sendText(chatId: Long, text: String, keys: List<List<BotKey>>): Outcome<Long, BotError> {
        val body = buildJsonObject {
            put("chat_id", chatId)
            put("text", text)
            if (keys.isNotEmpty()) put("reply_markup", BotJson.keyboard(keys))
        }
        return call("sendMessage", body).map { messageId(it) }
    }

    override suspend fun sendPhoto(chatId: Long, photo: Path, caption: String, keys: List<List<BotKey>>): Outcome<Long, BotError> {
        val secret = token() ?: return Outcome.Err(BotError.NoToken)
        val boundary = "autopost-" + UUID.randomUUID()
        return send {
            val bytes = ByteArrayOutputStream().apply {
                field(boundary, "chat_id", chatId.toString())
                field(boundary, "caption", caption)
                if (keys.isNotEmpty()) field(boundary, "reply_markup", BotJson.keyboard(keys).toString())
                write("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"post.png\"\r\n".toByteArray())
                write("Content-Type: image/png\r\n\r\n".toByteArray())
                write(Files.readAllBytes(photo))
                write("\r\n--$boundary--\r\n".toByteArray())
            }.toByteArray()
            HttpRequest.newBuilder(URI(address(secret, "sendPhoto")))
                .timeout(Duration.ofSeconds(SEND_SECONDS))
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build()
        }.map { messageId(it) }
    }

    override suspend fun setKeys(chatId: Long, messageId: Long, keys: List<List<BotKey>>): Outcome<Unit, BotError> {
        val body = buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("reply_markup", BotJson.keyboard(keys))
        }
        return call("editMessageReplyMarkup", body).map { }
    }

    override suspend fun answer(pressId: String, text: String?): Outcome<Unit, BotError> {
        val body = buildJsonObject {
            put("callback_query_id", pressId)
            text?.let { put("text", it.take(ANSWER_MAX)) }
        }
        return call("answerCallbackQuery", body).map { }
    }

    private suspend fun call(
        method: String,
        body: JsonObject,
        timeout: Duration = Duration.ofSeconds(SEND_SECONDS),
    ): Outcome<JsonElement, BotError> {
        val secret = token() ?: return Outcome.Err(BotError.NoToken)
        return send {
            HttpRequest.newBuilder(URI(address(secret, method)))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build()
        }
    }

    /**
     * Builds and sends one request. Nothing escapes as an exception: a token that makes a bad address, an image that cannot
     * be read and a network failure all become typed errors that name only their kind, never a message that could hold
     * the address and so the token. The request is cancellable: stopping the bot ends it at once.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun send(build: () -> HttpRequest): Outcome<JsonElement, BotError> = try {
        val request = withContext(io) { build() }
        val reply = client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        BotJson.result(reply.statusCode(), reply.body())
    } catch (e: CancellationException) {
        throw e
    } catch (_: URISyntaxException) {
        // A token that cannot be part of an address is not a token Telegram would take.
        Outcome.Err(BotError.Unauthorized)
    } catch (e: IOException) {
        Outcome.Err(BotError.Network(e::class.simpleName ?: "IOException"))
    } catch (e: Exception) {
        Outcome.Err(BotError.Network(e::class.simpleName.orEmpty()))
    }

    private fun messageId(result: JsonElement): Long = result.jsonObject["message_id"]?.jsonPrimitive?.longOrNull ?: 0L

    private fun ByteArrayOutputStream.field(boundary: String, name: String, value: String) {
        write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
        write(value.toByteArray(Charsets.UTF_8))
        write("\r\n".toByteArray())
    }

    private companion object {
        const val CONNECT_SECONDS = 10L
        const val SEND_SECONDS = 30L
        const val POLL_MARGIN_SECONDS = 10L
        const val ANSWER_MAX = 190
    }
}

/** Reading and writing the Bot API's JSON. Pure, so it is tested without a network. */
object BotJson {
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_TOO_MANY = 429

    fun keyboard(keys: List<List<BotKey>>): JsonObject = buildJsonObject {
        put(
            "inline_keyboard",
            JsonArray(
                keys.map { row ->
                    JsonArray(
                        row.map { k ->
                            buildJsonObject {
                                put("text", k.text)
                                put("callback_data", k.data)
                            }
                        },
                    )
                },
            ),
        )
    }

    /** The `result` of a reply, or the error it stands for. A reply that is not the Bot API's shape is an error too. */
    fun result(status: Int, body: String): Outcome<JsonElement, BotError> {
        val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return Outcome.Err(BotError.Api(status, "not a Bot API reply"))
        if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            return json["result"]?.let { Outcome.Ok(it) } ?: Outcome.Err(BotError.Api(status, "no result"))
        }
        val code = json["error_code"]?.jsonPrimitive?.intOrNull ?: status
        val retry = json["parameters"]?.jsonObject?.get("retry_after")?.jsonPrimitive?.intOrNull
        val description = json["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(DESCRIPTION_MAX)
        return Outcome.Err(
            when {
                code == HTTP_TOO_MANY -> BotError.TooFast(retry ?: DEFAULT_RETRY)
                code == HTTP_UNAUTHORIZED -> BotError.Unauthorized
                code == HTTP_FORBIDDEN -> BotError.Blocked
                else -> BotError.Api(code, description)
            },
        )
    }

    fun update(o: JsonObject): BotUpdate? {
        val id = o["update_id"]?.jsonPrimitive?.longOrNull ?: return null
        val message = o["message"]?.let { runCatching { it.jsonObject }.getOrNull() }?.let(::message)
        val press = o["callback_query"]?.let { runCatching { it.jsonObject }.getOrNull() }?.let(::press)
        return BotUpdate(id, message, press)
    }

    private fun message(m: JsonObject): BotMessage? {
        val chat = m["chat"]?.jsonObject ?: return null
        return BotMessage(
            messageId = m["message_id"]?.jsonPrimitive?.longOrNull ?: return null,
            chatId = chat["id"]?.jsonPrimitive?.longOrNull ?: return null,
            privateChat = chat["type"]?.jsonPrimitive?.contentOrNull == "private",
            from = m["from"]?.jsonObject?.let(::user),
            text = m["text"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun press(c: JsonObject): BotPress? {
        val message = c["message"]?.let { runCatching { it.jsonObject }.getOrNull() }
        return BotPress(
            id = c["id"]?.jsonPrimitive?.contentOrNull ?: return null,
            from = c["from"]?.jsonObject?.let(::user) ?: return null,
            chatId = message?.get("chat")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull,
            messageId = message?.get("message_id")?.jsonPrimitive?.longOrNull,
            data = c["data"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun user(u: JsonObject): BotUser? {
        val id = u["id"]?.jsonPrimitive?.longOrNull ?: return null
        return BotUser(id, u["is_bot"]?.jsonPrimitive?.booleanOrNull ?: false)
    }

    private const val DEFAULT_RETRY = 30
    private const val DESCRIPTION_MAX = 200
}
