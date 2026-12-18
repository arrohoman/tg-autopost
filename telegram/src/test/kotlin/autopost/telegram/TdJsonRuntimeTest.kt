package autopost.telegram

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** In-memory td_json: answers each request, and can push updates for a client. */
private class FakeEngine : TdJsonEngine {
    val executed = mutableListOf<String>()
    private val nextId = AtomicInteger()
    private val outbox = LinkedBlockingQueue<String>()

    override fun createClientId(): Int = nextId.incrementAndGet()

    override fun send(clientId: Int, request: String) {
        val req = Json.parseToJsonElement(request).jsonObject
        val extra = req["@extra"]!!.jsonPrimitive.content
        val reply = when (req["@type"]!!.jsonPrimitive.content) {
            "fail" -> """{"@type":"error","code":400,"message":"BAD_REQUEST","@extra":"$extra","@client_id":$clientId}"""
            else -> """{"@type":"ok","@extra":"$extra","@client_id":$clientId}"""
        }
        outbox.put(reply)
    }

    fun pushUpdate(clientId: Int, type: String) = outbox.put("""{"@type":"$type","@client_id":$clientId}""")

    override fun receive(timeoutSeconds: Double): String? = outbox.poll((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    override fun execute(request: String): String? {
        executed += request
        return """{"@type":"ok"}"""
    }

    override fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit) = Unit
}

class TdJsonRuntimeTest {
    @Test
    fun `tdlib logging is sent nowhere but our log, before any client exists`() {
        val engine = FakeEngine()
        TdJsonRuntime(engine).close()
        assertEquals(2, engine.executed.size)
        assertEquals(true, engine.executed[0].contains("logStreamEmpty"))
        assertEquals(true, engine.executed[1].contains("\"new_verbosity_level\":1"))
    }

    @Test
    fun `replies reach the request that asked and updates reach their own client`(): Unit = runBlocking {
        val engine = FakeEngine()
        TdJsonRuntime(engine).use { runtime ->
            val a = runtime.newClient()
            val b = runtime.newClient()
            withTimeout(5_000) {
                val replies = (1..20).map { i -> async { (if (i % 2 == 0) a else b).send(buildJsonObject { put("@type", "ping") }) } }
                replies.forEach { assertIs<TdResponse.Ok>(it.await()) }
                assertEquals(TdResponse.Error(400, "BAD_REQUEST"), a.send(buildJsonObject { put("@type", "fail") }))

                engine.pushUpdate(2, "updateForB")
                engine.pushUpdate(1, "updateForA")
                assertEquals("updateForA", a.updates.first().type)
                assertEquals("updateForB", b.updates.first().type)
            }
        }
    }

    @Test
    fun `a closed client answers at once and never waits for a reply that cannot come`(): Unit = runBlocking {
        TdJsonRuntime(FakeEngine()).use { runtime ->
            val client = runtime.newClient()
            assertIs<TdResponse.Ok>(withTimeout(5_000) { client.send(buildJsonObject { put("@type", "ping") }) })
            client.close()
            val after = withTimeout(5_000) { client.send(buildJsonObject { put("@type", "ping") }) }
            assertEquals(TdResponse.Error(500, "TDLib client closed"), after)
        }
    }
}
