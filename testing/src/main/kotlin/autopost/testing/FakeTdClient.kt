package autopost.testing

import autopost.telegram.TdClient
import autopost.telegram.TdResponse
import autopost.telegram.type
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

/** A scripted TDLib client: records requests, answers with [handler], and lets tests push updates. */
class FakeTdClient(var handler: (JsonObject) -> TdResponse = { ok() }) : TdClient {
    val sent: MutableList<JsonObject> = CopyOnWriteArrayList()
    var closed: Boolean = false
        private set
    private val channel = Channel<JsonObject>(Channel.UNLIMITED)

    override val updates: Flow<JsonObject> = channel.receiveAsFlow()

    override suspend fun send(request: JsonObject): TdResponse {
        sent += request
        return handler(request)
    }

    fun sentTypes(): List<String> = sent.mapNotNull { it.type }

    fun lastSent(type: String): JsonObject? = sent.lastOrNull { it.type == type }

    /** Pushes updateAuthorizationState with an authorizationState of [stateType]. */
    fun pushAuthState(stateType: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        channel.trySend(
            buildJsonObject {
                put("@type", "updateAuthorizationState")
                put(
                    "authorization_state",
                    buildJsonObject {
                        put("@type", stateType)
                        fields()
                    },
                )
            },
        )
    }

    /** Pushes any update, as TDLib would (for example a send result). */
    fun push(update: JsonObject) {
        channel.trySend(update)
    }

    override fun close() {
        closed = true
        channel.close()
    }

    companion object {
        fun ok(): TdResponse = TdResponse.Ok(buildJsonObject { put("@type", "ok") })
    }
}
