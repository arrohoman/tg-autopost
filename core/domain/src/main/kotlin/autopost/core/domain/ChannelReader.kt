package autopost.core.domain

/** A message of the owner's channel as intake sees it: its id and its words. */
data class ChannelMessage(val id: Long, val text: String)

sealed interface ChannelReadError {
    /** Telegram said wait. Nothing was changed; the next scheduled check tries again (guardrail 3). */
    data class FloodWait(val seconds: Long) : ChannelReadError

    data class Failed(val reason: String) : ChannelReadError
}

/** Reads the owner's own channel. The Telegram adapter implements this; tests use a fake. It only reads. */
interface ChannelReader {
    /** Messages with an id above [afterMessageId], oldest first, at most [limit]. */
    suspend fun newerThan(chatId: Long, afterMessageId: Long, limit: Int): Outcome<List<ChannelMessage>, ChannelReadError>

    /** The current state of these messages: null for one that was deleted. */
    suspend fun lookup(chatId: Long, ids: List<Long>): Outcome<Map<Long, ChannelMessage?>, ChannelReadError>
}
