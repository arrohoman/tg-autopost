package autopost.telegram

import autopost.core.domain.ChannelMessage
import autopost.core.domain.ChannelReadError
import autopost.core.domain.ChannelReader
import autopost.core.domain.GroupSampler
import autopost.core.domain.Outcome
import autopost.core.domain.SignInStep
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Reads the owner's own channel for product intake (Sprint 5). It only reads: getChat, getChatHistory and getMessages,
 * nothing that joins, writes or marks anything. A flood wait stops the read and is reported, never retried
 * (CLAUDE.md guardrail 3). Message words stay on this PC and go only to the product parser (guardrail 10).
 */
class TelegramChannelReader(private val client: TdClient) :
    ChannelReader,
    GroupSampler {
    /** Language sampling: reads only, through the account that is a member. The words go to the detector and are dropped. */
    override suspend fun recentTexts(chatId: Long, count: Int): Outcome<List<String>, ChannelReadError> {
        openChat(chatId)?.let { return Outcome.Err(it) }
        val found = linkedMapOf<Long, ChannelMessage>()
        var from = 0L
        var pages = 0
        while (found.size < count && pages < MAX_PAGES) {
            val page = when (val reply = history(chatId, from)) {
                is Outcome.Err -> return reply
                is Outcome.Ok -> reply.value
            }
            if (page.isEmpty()) break
            page.forEach { found[it.id] = it }
            from = page.minOf { it.id }
            pages++
        }
        return Outcome.Ok(found.values.sortedByDescending { it.id }.map { it.text }.filter { it.isNotBlank() }.take(count))
    }

    override suspend fun newerThan(chatId: Long, afterMessageId: Long, limit: Int): Outcome<List<ChannelMessage>, ChannelReadError> {
        openChat(chatId)?.let { return Outcome.Err(it) }
        val found = mutableListOf<ChannelMessage>()
        var from = 0L
        var reachedEnd = false
        var pages = 0
        while (!reachedEnd && pages < MAX_PAGES) {
            val page = when (val reply = history(chatId, from)) {
                is Outcome.Err -> return reply
                is Outcome.Ok -> reply.value
            }
            // TDLib may return fewer than asked, so only an empty page, or one that reaches a message already read, ends the read.
            reachedEnd = page.isEmpty() || page.any { it.id <= afterMessageId }
            found += page.filter { it.id > afterMessageId }
            from = page.minOfOrNull { it.id } ?: from
            pages++
        }
        return Outcome.Ok(found.sortedBy { it.id }.take(limit))
    }

    private suspend fun history(chatId: Long, fromMessageId: Long): Outcome<List<ChannelMessage>, ChannelReadError> {
        val reply = client.send(
            request("getChatHistory") {
                put("chat_id", chatId)
                put("from_message_id", fromMessageId)
                put("offset", 0)
                put("limit", PAGE)
                put("only_local", false)
            },
        )
        return when (reply) {
            is TdResponse.Ok -> Outcome.Ok(
                (reply.body["messages"] as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonObject)?.let(::messageOf)
                },
            )
            is TdResponse.Error -> Outcome.Err(errorOf(reply))
        }
    }

    override suspend fun lookup(chatId: Long, ids: List<Long>): Outcome<Map<Long, ChannelMessage?>, ChannelReadError> {
        if (ids.isEmpty()) return Outcome.Ok(emptyMap())
        openChat(chatId)?.let { return Outcome.Err(it) }
        val reply = client.send(
            request("getMessages") {
                put("chat_id", chatId)
                put("message_ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
            },
        )
        val body = when (reply) {
            is TdResponse.Ok -> reply.body
            is TdResponse.Error -> return Outcome.Err(errorOf(reply))
        }
        return matchReply(body["messages"] as? JsonArray, ids)
    }

    /**
     * A reply that does not line up with the question is an error. It must never read as "these posts were deleted":
     * only an explicit null is a deletion, and every message must be the one that was asked for.
     */
    private fun matchReply(messages: JsonArray?, ids: List<Long>): Outcome<Map<Long, ChannelMessage?>, ChannelReadError> {
        if (messages == null || messages.size != ids.size) return Outcome.Err(UNEXPECTED)
        val found = mutableMapOf<Long, ChannelMessage?>()
        for (i in ids.indices) {
            val element = messages[i]
            val message = if (element is JsonNull) null else (element as? JsonObject)?.let(::messageOf) ?: return Outcome.Err(UNEXPECTED)
            if (message != null && message.id != ids[i]) return Outcome.Err(UNEXPECTED)
            found[ids[i]] = message
        }
        return Outcome.Ok(found)
    }

    private suspend fun openChat(chatId: Long): ChannelReadError? = when (
        val reply = client.send(
            request("getChat") {
                put("chat_id", chatId)
            },
        )
    ) {
        is TdResponse.Ok -> null
        is TdResponse.Error -> errorOf(reply)
    }

    private fun messageOf(message: JsonObject): ChannelMessage? {
        val id = (message["id"] as? JsonPrimitive)?.longOrNull ?: return null
        val content = message["content"] as? JsonObject
        val words = when (content?.type) {
            "messageText" -> content["text"]
            null -> null
            else -> content["caption"]
        }
        return ChannelMessage(id, ((words as? JsonObject)?.get("text") as? JsonPrimitive)?.content.orEmpty())
    }

    private fun errorOf(error: TdResponse.Error): ChannelReadError {
        val wait = FLOOD.find(error.message)?.groupValues?.get(1)?.toLongOrNull()
        return if (error.code == TOO_MANY_REQUESTS || wait != null) {
            ChannelReadError.FloodWait(wait ?: UNNUMBERED_WAIT_SECONDS)
        } else {
            ChannelReadError.Failed("Telegram: ${error.code} ${error.message}")
        }
    }

    private companion object {
        const val PAGE = 100
        const val MAX_PAGES = 50
        const val TOO_MANY_REQUESTS = 429

        /** A 429 that names no number is treated as a long wait, not as no wait. */
        const val UNNUMBERED_WAIT_SECONDS = 6L * 60 * 60
        val UNEXPECTED = ChannelReadError.Failed("Telegram sent an unexpected answer")
        val FLOOD = Regex("(?:retry after|FLOOD_WAIT_)\\s*(\\d+)", RegexOption.IGNORE_CASE)
    }
}

/** The channel reader for a signed-in account, or null while the account is not signed in. */
fun TelegramSignIn.channelReader(): ChannelReader? = if (view.value.state.step == SignInStep.READY) TelegramChannelReader(client) else null
