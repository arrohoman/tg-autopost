package autopost.ai

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The real SDK call against a fake server on this PC: no request ever reaches Anthropic. */
class ClaudeSdkCallTest {
    private val key = Secret.of("sk-test-secret-456", SecretRegistry())
    private var status = 200
    private var body = ""
    private val seenKeys = mutableListOf<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { exchange ->
            // The SDK sends the key as x-api-key or as a Bearer token; either way it must be the stored key.
            val bearer = exchange.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Bearer ")
            seenKeys += exchange.requestHeaders.getFirst("x-api-key") ?: bearer
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val call = ClaudeSdkCall(baseUrl = "http://127.0.0.1:${server.address.port}")

    @AfterTest
    fun stop() = server.stop(0)

    private fun message(stop: String, text: String?) = """
        {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5",
         "content":[${text?.let { """{"type":"text","text":${kotlinx.serialization.json.JsonPrimitive(it)}}""" } ?: ""}],
         "stop_reason":"$stop","stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":5}}
    """.trimIndent()

    private fun complete() = runBlocking { call.complete(key, "claude-haiku-5-5", "system", "user") }

    @Test
    fun `the answer's text comes back, sent with the key from the secret store`() {
        body = message("end_turn", """{"text":"a","back_translation":"b"}""")
        assertEquals("""{"text":"a","back_translation":"b"}""", (complete() as Outcome.Ok).value)
        assertEquals(listOf("sk-test-secret-456"), seenKeys)
    }

    @Test
    fun `a refusal is a typed refusal`() {
        body = message("refusal", null)
        assertIs<WriterError.Refused>((complete() as Outcome.Err).error)
    }

    @Test
    fun `a cut-off answer is reported as cut off`() {
        body = message("max_tokens", """{"text":"a""")
        assertEquals(WriterError.BadAnswer("Claude's answer was cut off"), (complete() as Outcome.Err).error)
    }

    @Test
    fun `an error never carries the key, and is retried at most once`() {
        status = 401
        body = """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key sk-test-secret-456"}}"""
        val error = (complete() as Outcome.Err).error
        assertIs<WriterError.Unreachable>(error)
        assertFalse("sk-test-secret-456" in error.toString())
        assertTrue(seenKeys.size <= 2)
        status = 500
        body = "{}"
        seenKeys.clear()
        assertIs<WriterError.Unreachable>((complete() as Outcome.Err).error)
        assertEquals(2, seenKeys.size) // the first try and one retry
    }
}
