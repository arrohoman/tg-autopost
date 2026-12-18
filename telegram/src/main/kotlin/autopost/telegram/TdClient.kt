package autopost.telegram

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** A TDLib reply: the result object, or Telegram's error. */
sealed interface TdResponse {
    data class Ok(val body: JsonObject) : TdResponse

    data class Error(val code: Int, val message: String) : TdResponse
}

/** One TDLib client: one account, one database folder (CLAUDE.md). */
interface TdClient : AutoCloseable {
    /** Updates for this client, in order. One collector. */
    val updates: Flow<JsonObject>

    /** Sends a request (a JSON object with "@type") and waits for its reply. */
    suspend fun send(request: JsonObject): TdResponse
}
