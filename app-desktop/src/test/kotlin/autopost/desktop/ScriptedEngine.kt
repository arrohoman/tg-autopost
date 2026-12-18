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

    /** When true a logOut gets as far as "logging out" and no further, as with a network that is down. */
    @Volatile var logOutStopsAtLoggingOut: Boolean = false

    /** When true a logOut makes the client close without ever reporting that it is logging out (so nothing proves a logout). */
    @Volatile var logOutSkipsLoggingOut: Boolean = false

    /** When true TDLib refuses the parameters, as with a lost or replaced database key: the client faults and closes. */
    @Volatile var parametersFail: Boolean = false

    /** When true a close request is accepted but the client never reports Closing and Closed (a slow or stuck client). */
    @Volatile var ignoreClose: Boolean = false

    /** The state a client reaches after its parameters: ready for a saved session, or waiting for a phone number. */
    @Volatile var afterParameters: String = "authorizationStateReady"

    /** Groups every client is a member of: chat id to title and username. Read by loadChats, getChats, getChat, getSupergroup. */
    @Volatile var groups: Map<Long, Pair<String, String?>> = emptyMap()

    /** Which Telegram user a client turns out to be (answer to getMe). */
    @Volatile var userIdFor: (clientId: Int) -> Long = { 9000L + it }
    private val parametersSet = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val ids = AtomicInteger()
    private val started = mutableSetOf<Int>()
    private val out = LinkedBlockingQueue<String>()

    override fun createClientId() = ids.incrementAndGet()

    override fun send(clientId: Int, request: String) {
        requests += clientId to request
        val req = Json.parseToJsonElement(request).jsonObject
        val type = req["@type"]!!.jsonPrimitive.content
        out.put(reply(clientId, type, req["@extra"]!!.jsonPrimitive.content, req))
        if (started.add(clientId)) auth(clientId, "authorizationStateWaitTdlibParameters")
        changeState(clientId, type)
    }

    private fun reply(clientId: Int, type: String, extra: String, req: kotlinx.serialization.json.JsonObject): String = when {
        // As in real TDLib, almost nothing works until the parameters are set.
        type !in BEFORE_PARAMETERS && clientId !in parametersSet ->
            error(clientId, extra, "Initialization parameters are needed: call setTdlibParameters first")
        type == "setTdlibParameters" && parametersFail -> error(clientId, extra, "Wrong database encryption key")
        type == "getMe" -> """{"@type":"user","id":${userIdFor(clientId)},"@extra":"$extra","@client_id":$clientId}"""
        else -> chatReply(clientId, type, extra, req) ?: """{"@type":"ok","@extra":"$extra","@client_id":$clientId}"""
    }

    /** Just enough of TDLib's chat list for the Communities refresh. */
    private fun chatReply(clientId: Int, type: String, extra: String, req: kotlinx.serialization.json.JsonObject): String? {
        val tail = ""","@extra":"$extra","@client_id":$clientId}"""
        return when (type) {
            "loadChats" -> error(clientId, extra, "Not Found", code = 404)
            "getChats" -> {
                val main = req["chat_list"]!!.jsonObject["@type"]!!.jsonPrimitive.content == "chatListMain"
                val ids = if (main) groups.keys.joinToString(",") else ""
                """{"@type":"chats","chat_ids":[$ids]$tail"""
            }
            "getChat" -> {
                val id = req["chat_id"]!!.jsonPrimitive.content.toLong()
                val title = groups[id]?.first ?: return error(clientId, extra, "Chat not found")
                val type = """{"@type":"chatTypeSupergroup","supergroup_id":${-id},"is_channel":false}"""
                """{"@type":"chat","id":$id,"title":"$title","type":$type$tail"""
            }
            "getSupergroup" -> {
                val chatId = -req["supergroup_id"]!!.jsonPrimitive.content.toLong()
                val username = groups[chatId]?.second
                val names = username?.let { "\"$it\"" }.orEmpty()
                """{"@type":"supergroup","status":{"@type":"chatMemberStatusMember"},"usernames":{"active_usernames":[$names]}$tail"""
            }
            else -> null
        }
    }

    private fun changeState(clientId: Int, type: String) {
        when {
            type == "setTdlibParameters" && !parametersFail -> {
                parametersSet += clientId
                auth(clientId, afterParameters)
            }
            type == "close" && !ignoreClose -> listOf("Closing", "Closed").forEach { auth(clientId, "authorizationState$it") }
            type == "logOut" && logOutEnds && clientId in parametersSet -> {
                val steps = when {
                    logOutStopsAtLoggingOut -> listOf("LoggingOut")
                    logOutSkipsLoggingOut -> listOf("Closing", "Closed")
                    else -> listOf("LoggingOut", "Closing", "Closed")
                }
                steps.forEach { auth(clientId, "authorizationState$it") }
            }
        }
    }

    fun auth(clientId: Int, state: String) =
        out.put("""{"@type":"updateAuthorizationState","authorization_state":{"@type":"$state"},"@client_id":$clientId}""")

    fun sentTypes(clientId: Int): List<String> =
        requests.filter { it.first == clientId }.map { Json.parseToJsonElement(it.second).jsonObject["@type"]!!.jsonPrimitive.content }

    override fun receive(timeoutSeconds: Double): String? = out.poll((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    override fun execute(request: String): String? = """{"@type":"ok"}"""

    override fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit) = Unit

    private fun error(clientId: Int, extra: String, message: String, code: Int = 400) =
        """{"@type":"error","code":$code,"message":"$message","@extra":"$extra","@client_id":$clientId}"""

    private companion object {
        val BEFORE_PARAMETERS = setOf("getOption", "setTdlibParameters", "close")
    }
}
