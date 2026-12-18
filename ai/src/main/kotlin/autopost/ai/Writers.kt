package autopost.ai

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** One HTTP POST. A fake stands in for it in tests, so no test ever reaches a model. */
fun interface HttpPost {
    suspend fun post(url: String, headers: Map<String, String>, body: String, timeout: Duration): Outcome<HttpAnswer, String>
}

data class HttpAnswer(val status: Int, val body: String)

/** The real POST, on its own dispatcher. Errors are reported by kind only: a header or body never goes into a message. */
class JdkHttpPost(private val io: CoroutineDispatcher = Dispatchers.IO) : HttpPost {
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

    override suspend fun post(url: String, headers: Map<String, String>, body: String, timeout: Duration): Outcome<HttpAnswer, String> =
        withContext(io) {
            val builder = HttpRequest.newBuilder(URI(url)).timeout(timeout).POST(HttpRequest.BodyPublishers.ofString(body))
            headers.forEach { (k, v) -> builder.header(k, v) }
            try {
                val answer = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
                Outcome.Ok(HttpAnswer(answer.statusCode(), answer.body()))
            } catch (e: IOException) {
                Outcome.Err(e::class.simpleName ?: "IOException")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Outcome.Err(e::class.simpleName ?: "InterruptedException")
            }
        }

    private companion object {
        const val CONNECT_SECONDS = 10L
    }
}

private val TIMEOUT: Duration = Duration.ofSeconds(90)
private const val HTTP_OK = 200

/** Ollama on this PC (free, the offers stay on the machine). */
class OllamaWriter(private val http: HttpPost, private val model: String, private val baseUrl: String = "http://127.0.0.1:11434") :
    DraftWriter {
    override val name: String = "ollama:$model"

    override suspend fun write(request: DraftRequest): Outcome<Draft, WriterError> {
        val body = buildJsonObject {
            put("model", model)
            put("stream", false)
            put("format", "json")
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", PromptRules.system(request))
                        },
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", PromptRules.user(request))
                        },
                    )
                },
            )
        }
        val answer = when (val r = http.post("$baseUrl/api/chat", mapOf("Content-Type" to "application/json"), body.toString(), TIMEOUT)) {
            is Outcome.Err -> return Outcome.Err(WriterError.Unreachable("Ollama: ${r.error}"))
            is Outcome.Ok -> r.value
        }
        if (answer.status != HTTP_OK) return Outcome.Err(WriterError.Unreachable("Ollama answered ${answer.status}"))
        val content =
            runCatching { Json.parseToJsonElement(answer.body).jsonObject["message"]?.jsonObject?.get("content")?.jsonPrimitive?.content }
                .getOrNull() ?: return Outcome.Err(WriterError.BadAnswer("Ollama sent no message"))
        return PromptRules.parse(content, name)
    }
}

/** Gemini Flash-Lite, a cloud fallback. Its key comes only from the secret store (CLAUDE.md guardrail 11). */
class GeminiWriter(private val http: HttpPost, private val key: () -> Secret?, private val model: String = "gemini-2.5-flash-lite") :
    DraftWriter {
    override val name: String = "gemini:$model"

    override suspend fun write(request: DraftRequest): Outcome<Draft, WriterError> {
        val secret = key() ?: return Outcome.Err(WriterError.NoKey)
        val body = buildJsonObject {
            put("systemInstruction", buildJsonObject { put("parts", JsonArray(listOf(text(PromptRules.system(request))))) })
            put(
                "contents",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", JsonArray(listOf(text(PromptRules.user(request)))))
                        },
                    ),
                ),
            )
            put("generationConfig", buildJsonObject { put("responseMimeType", "application/json") })
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val headers = mapOf("Content-Type" to "application/json", "x-goog-api-key" to secret.reveal())
        return when (val r = http.post(url, headers, body.toString(), TIMEOUT)) {
            is Outcome.Err -> Outcome.Err(WriterError.Unreachable("Gemini: ${r.error}"))
            is Outcome.Ok -> read(r.value)
        }
    }

    private fun read(answer: HttpAnswer): Outcome<Draft, WriterError> {
        if (answer.status != HTTP_OK) return Outcome.Err(WriterError.Unreachable("Gemini answered ${answer.status}"))
        val candidate = runCatching {
            Json.parseToJsonElement(answer.body).jsonObject["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
        }.getOrNull()
        val content = candidate?.get(
            "content",
        )?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
        return when {
            candidate?.get(
                "finishReason",
            )?.jsonPrimitive?.contentOrNull == "SAFETY" -> Outcome.Err(WriterError.Refused("Gemini safety filter"))
            content == null -> Outcome.Err(WriterError.BadAnswer("Gemini sent no text"))
            else -> PromptRules.parse(content, name)
        }
    }

    private fun text(value: String): JsonObject = buildJsonObject { put("text", value) }
}

/** What the Claude writer needs from the API: one call, system plus user in, the answer's text out. */
fun interface ClaudeCall {
    suspend fun complete(apiKey: Secret, model: String, system: String, user: String): Outcome<String, WriterError>
}

/** Claude Haiku, a cloud fallback through the Anthropic Java SDK. Its key comes only from the secret store. */
class ClaudeWriter(private val call: ClaudeCall, private val key: () -> Secret?, private val model: String = "claude-haiku-5-5") :
    DraftWriter {
    override val name: String = "claude:$model"

    override suspend fun write(request: DraftRequest): Outcome<Draft, WriterError> {
        val secret = key() ?: return Outcome.Err(WriterError.NoKey)
        return when (val r = call.complete(secret, model, PromptRules.system(request), PromptRules.user(request))) {
            is Outcome.Err -> r
            is Outcome.Ok -> PromptRules.parse(r.value, name)
        }
    }
}
