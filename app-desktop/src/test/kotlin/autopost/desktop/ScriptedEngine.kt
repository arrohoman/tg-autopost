package autopost.desktop

import autopost.telegram.TdJsonEngine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * td_json stand-in. A client with a saved session goes from parameters straight to ready, "logOut" and "close"
 * end it the way TDLib does, and every request is recorded with the client that sent it.
 */
internal class ScriptedEngine : TdJsonEngine {
    val requests = CopyOnWriteArrayList<Pair<Int, String>>()

    /** When false, logOut is accepted but the session never ends, as with a network that is down. */
    @Volatile var logOutEnds: Boolean = true
    private val ids = AtomicInteger()
    private val started = mutableSetOf<Int>()
    private val out = LinkedBlockingQueue<String>()

    override fun createClientId() = ids.incrementAndGet()

    override fun send(clientId: Int, request: String) {
        requests += clientId to request
        val req = Json.parseToJsonElement(request).jsonObject
        val type = req["@type"]!!.jsonPrimitive.content
        val extra = req["@extra"]!!.jsonPrimitive.content
        when (type) {
            "getMe" -> out.put("""{"@type":"user","id":${9000 + clientId},"@extra":"$extra","@client_id":$clientId}""")
            else -> out.put("""{"@type":"ok","@extra":"$extra","@client_id":$clientId}""")
        }
        if (started.add(clientId)) auth(clientId, "authorizationStateWaitTdlibParameters")
        when {
            type == "setTdlibParameters" -> auth(clientId, "authorizationStateReady")
            type == "close" -> listOf("Closing", "Closed").forEach { auth(clientId, "authorizationState$it") }
            type == "logOut" && logOutEnds -> listOf("LoggingOut", "Closing", "Closed").forEach { auth(clientId, "authorizationState$it") }
        }
    }

    fun auth(clientId: Int, state: String) =
        out.put("""{"@type":"updateAuthorizationState","authorization_state":{"@type":"$state"},"@client_id":$clientId}""")

    fun sentTypes(clientId: Int): List<String> =
        requests.filter { it.first == clientId }.map { Json.parseToJsonElement(it.second).jsonObject["@type"]!!.jsonPrimitive.content }

    override fun receive(timeoutSeconds: Double): String? = out.poll((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    override fun execute(request: String): String? = """{"@type":"ok"}"""

    override fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit) = Unit
}
