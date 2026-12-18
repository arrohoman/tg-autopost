package autopost.telegram

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the TDLib JSON engine for the whole process. TDLib allows only one td_receive caller, so one
 * thread receives for every client and hands each message to its client: replies by "@extra", the
 * rest as updates. Close it on shutdown.
 */
class TdJsonRuntime(private val engine: TdJsonEngine, logSink: ((Int, String) -> Unit)? = null) : AutoCloseable {
    private val clients = ConcurrentHashMap<Int, TdJsonClient>()
    private val nextExtra = AtomicLong()

    @Volatile private var running = true
    private val receiver: Thread

    init {
        // TDLib's own log goes only to our redacting log, never to stderr.
        engine.execute("""{"@type":"setLogStream","log_stream":{"@type":"logStreamEmpty"}}""")
        engine.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":$TDLIB_LOG_VERBOSITY}""")
        logSink?.let { engine.setLogSink(TDLIB_LOG_VERBOSITY, it) }
        receiver = Thread(::receiveLoop, "tdjson-receive").apply {
            isDaemon = true
            start()
        }
    }

    /** A new client. TDLib starts it on the first request; the first update asks for parameters. */
    fun newClient(): TdClient {
        check(running) { "TDLib runtime is closed" }
        val id = engine.createClientId()
        return TdJsonClient(this, id).also { clients[id] = it }
    }

    internal fun send(clientId: Int, request: JsonObject) = engine.send(clientId, request.toString())

    internal fun nextExtra(): String = "r${nextExtra.incrementAndGet()}"

    internal fun forget(clientId: Int) {
        clients.remove(clientId)
    }

    private fun receiveLoop() {
        while (running) {
            engine.receive(RECEIVE_TIMEOUT_SECONDS)?.let(::dispatch)
        }
    }

    private fun dispatch(raw: String) {
        val message = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (_: SerializationException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        val clientId = message["@client_id"]?.jsonPrimitive?.intOrNull ?: return
        clients[clientId]?.deliver(message)
    }

    override fun close() {
        running = false
        receiver.join(JOIN_TIMEOUT_MS)
        clients.values.forEach { it.failPending() }
        clients.clear()
    }

    private companion object {
        const val RECEIVE_TIMEOUT_SECONDS = 1.0
        const val JOIN_TIMEOUT_MS = 3_000L

        // 1 = errors only. Higher levels can include request contents.
        const val TDLIB_LOG_VERBOSITY = 1
    }
}

internal class TdJsonClient(private val runtime: TdJsonRuntime, val clientId: Int) : TdClient {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<TdResponse>>()
    private val updateChannel = Channel<JsonObject>(Channel.UNLIMITED)

    override val updates: Flow<JsonObject> = updateChannel.receiveAsFlow()

    @Volatile private var closed = false

    override suspend fun send(request: JsonObject): TdResponse {
        if (closed) return CLOSED_REPLY
        val extra = runtime.nextExtra()
        val reply = CompletableDeferred<TdResponse>()
        pending[extra] = reply
        // Closed between the check and now: nobody will ever answer this one.
        if (closed) {
            pending.remove(extra)
            return CLOSED_REPLY
        }
        runtime.send(clientId, JsonObject(request + ("@extra" to JsonPrimitive(extra))))
        return try {
            withTimeoutOrNull(REPLY_TIMEOUT_MS) { reply.await() } ?: TdResponse.Error(TIMEOUT_CODE, "TDLib did not answer in time")
        } finally {
            pending.remove(extra)
        }
    }

    fun deliver(message: JsonObject) {
        val extra = (message["@extra"] as? JsonPrimitive)?.content
        val waiter = extra?.let { pending.remove(it) }
        if (waiter != null) waiter.complete(toResponse(message)) else updateChannel.trySend(message)
    }

    fun failPending() {
        closed = true
        pending.values.forEach { it.complete(CLOSED_REPLY) }
        pending.clear()
        updateChannel.close()
    }

    override fun close() {
        runtime.forget(clientId)
        failPending()
    }

    private fun toResponse(message: JsonObject): TdResponse = if (message.type == "error") {
        TdResponse.Error(message["code"]?.jsonPrimitive?.int ?: 0, message["message"]?.jsonPrimitive?.content.orEmpty())
    } else {
        TdResponse.Ok(message)
    }

    private companion object {
        const val CLOSED_CODE = 500
        const val TIMEOUT_CODE = 408
        const val REPLY_TIMEOUT_MS = 60_000L
        val CLOSED_REPLY = TdResponse.Error(CLOSED_CODE, "TDLib client closed")
    }
}

/** The TDLib type name of a JSON object, e.g. "updateAuthorizationState". */
val JsonObject.type: String? get() = (this["@type"] as? JsonPrimitive)?.content
