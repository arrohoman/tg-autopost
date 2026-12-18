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

/**
 * Reads a group's latest messages for language detection only (PLAN.md Sprint 7). The words are handed straight to the
 * on-PC detector and dropped: they are never stored, logged or sent anywhere (CLAUDE.md guardrail 10).
 */
interface GroupSampler {
    /** The words of the group's latest messages, newest first, at most [count]. Messages with no words are left out. */
    suspend fun recentTexts(chatId: Long, count: Int): Outcome<List<String>, ChannelReadError>
}
