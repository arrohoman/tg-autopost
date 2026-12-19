package autopost.telegram

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Instant

/** What TDLib says about posting in one chat for this account. */
data class ChatPostingFacts(val isMember: Boolean, val canSend: Boolean, val canSendPhotos: Boolean, val slowModeUntil: Instant?)

/** How one send ended. */
sealed interface PostingResult {
    data class Sent(val messageId: Long) : PostingResult

    /** Telegram's error, as TDLib reports it. The sender maps it through the error table. */
    data class Failed(val code: Int, val message: String) : PostingResult

    /** No send result came in time. The post must be looked up in the chat before anything else. */
    data object NoAnswer : PostingResult
}

/**
 * Posting for one signed-in account (PLAN.md Sprint 11): chat facts for the pre-flight check, the typing status, the send
 * itself (words, or a photo with the words as its caption) and a look in the chat for a post whose outcome is unknown.
 * Plain text only: no parse mode, so product names can never inject formatting or links.
 */
class TelegramPosting(private val session: TelegramSignIn, private val sendTimeoutMs: Long = SEND_TIMEOUT_MS) {
    private val client get() = session.client

    val onTestDc: Boolean get() = session.onTestDc

    suspend fun facts(chatId: Long, now: Instant): ChatPostingFacts? {
        val chat = (client.send(request("getChat") { put("chat_id", chatId) }) as? TdResponse.Ok)?.body ?: return null
        val me = myId() ?: return null
        val member = client.send(
            request("getChatMember") {
                put("chat_id", chatId)
                put(
                    "member_id",
                    buildJsonObject {
                        put("@type", "messageSenderUser")
                        put("user_id", me)
                    },
                )
            },
        ) as? TdResponse.Ok
        val status = member?.body?.get("status") as? JsonObject
        val chatRights = chat["permissions"] as? JsonObject
        return PostingFacts.of(status, chatRights, slowModeUntil(chat, now))
    }

    /** Shows "typing…" in the chat ([on]) or takes it away. Only ever a few seconds before a send (guardrail 7: honest). */
    suspend fun typing(chatId: Long, on: Boolean) {
        client.send(
            request("sendChatAction") {
                put("chat_id", chatId)
                put("message_thread_id", 0)
                put("action", buildJsonObject { put("@type", if (on) "chatActionTyping" else "chatActionCancel") })
            },
        )
    }

    /** Sends once and waits for TDLib's send result. Never retries by itself. */
    suspend fun send(chatId: Long, text: String, image: Path?, replyTo: Long? = null): PostingResult {
        val content = buildJsonObject {
            if (image == null) {
                put("@type", "inputMessageText")
                put("text", formatted(text))
            } else {
                put("@type", "inputMessagePhoto")
                put(
                    "photo",
                    buildJsonObject {
                        put("@type", "inputFileLocal")
                        put("path", image.toAbsolutePath().toString())
                    },
                )
                put("caption", formatted(text))
            }
        }
        val reply = client.send(
            request("sendMessage") {
                put("chat_id", chatId)
                replyTo?.let { id ->
                    put(
                        "reply_to",
                        buildJsonObject {
                            put("@type", "inputMessageReplyToMessage")
                            put("message_id", id)
                        },
                    )
                }
                put("input_message_content", content)
            },
        )
        val pending = when (reply) {
            is TdResponse.Error -> return PostingResult.Failed(reply.code, reply.message)
            is TdResponse.Ok -> reply.body["id"]?.jsonPrimitive?.longOrNull ?: return PostingResult.NoAnswer
        }
        val result = withTimeoutOrNull(sendTimeoutMs) {
            session.sendUpdates.first { (it["old_message_id"] as? JsonPrimitive)?.longOrNull == pending }
        } ?: return PostingResult.NoAnswer
        return PostingFacts.result(result)
    }

    /**
     * Looks for this account's own post with exactly [text] in the chat's latest messages, sent at or after [since]. True
     * when found, false when the latest messages are read and it is not there, null when the chat cannot be read.
     */
    suspend fun findSent(chatId: Long, text: String, since: Instant): Boolean? {
        val reply = client.send(
            request("getChatHistory") {
                put("chat_id", chatId)
                put("from_message_id", 0)
                put("offset", 0)
                put("limit", HISTORY_LIMIT)
                put("only_local", false)
            },
        ) as? TdResponse.Ok ?: return null
        val messages = reply.body["messages"] as? JsonArray ?: return null
        val matches = messages.mapNotNull { it as? JsonObject }.map { PostingFacts.match(it, text, since) }
        return when {
            SentMatch.SENT in matches -> true
            // Still on its way: it may yet arrive, so nothing can be said (the post stays unknown, never sent again).
            SentMatch.PENDING in matches -> null
            // A failed local copy is TDLib's alone: it never reached the chat.
            else -> false
        }
    }

    private suspend fun myId(): Long? = ((client.send(request("getMe")) as? TdResponse.Ok)?.body?.get("id") as? JsonPrimitive)?.longOrNull

    /** In a supergroup with slow mode, when this account may post there again (TDLib's slow_mode_delay_expires_in). */
    private suspend fun slowModeUntil(chat: JsonObject, now: Instant): Instant? {
        val type = chat["type"] as? JsonObject ?: return null
        if (type.type != "chatTypeSupergroup") return null
        val id = type["supergroup_id"]?.jsonPrimitive?.longOrNull ?: return null
        val info = (client.send(request("getSupergroupFullInfo") { put("supergroup_id", id) }) as? TdResponse.Ok)?.body ?: return null
        return PostingFacts.slowModeUntil(info, now)
    }

    private fun formatted(text: String) = buildJsonObject {
        put("@type", "formattedText")
        put("text", text)
    }

    private companion object {
        const val SEND_TIMEOUT_MS = 60_000L
        const val HISTORY_LIMIT = 30
    }
}

/** What a message in the chat says about a post being looked for. */
enum class SentMatch { NO, SENT, PENDING }

/** Reading TDLib's answers about posting. Pure, so it is tested without TDLib. */
object PostingFacts {
    private val CAN_POST = setOf("chatMemberStatusCreator", "chatMemberStatusAdministrator", "chatMemberStatusMember")

    fun of(status: JsonObject?, chatRights: JsonObject?, slowModeUntil: Instant?): ChatPostingFacts {
        val kind = status?.type
        val restricted = kind == "chatMemberStatusRestricted"
        val isMember = kind in CAN_POST || (restricted && status.get("is_member")?.jsonPrimitive?.contentOrNull == "true")
        val rights = if (restricted) status.get("permissions") as? JsonObject else chatRights
        val admin = kind == "chatMemberStatusCreator" || kind == "chatMemberStatusAdministrator"
        fun right(name: String) = admin || rights?.get(name)?.jsonPrimitive?.contentOrNull == "true"
        return ChatPostingFacts(
            isMember = isMember,
            canSend = isMember && right("can_send_basic_messages"),
            canSendPhotos = isMember && right("can_send_photos"),
            slowModeUntil = if (admin) null else slowModeUntil,
        )
    }

    fun slowModeUntil(fullInfo: JsonObject, now: Instant): Instant? {
        val seconds = fullInfo["slow_mode_delay_expires_in"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: return null
        return if (seconds > 0) now.plusMillis((seconds * MS).toLong()).plusSeconds(1) else null
    }

    fun result(update: JsonObject): PostingResult = when (update.type) {
        "updateMessageSendSucceeded" -> PostingResult.Sent((update["message"] as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull ?: 0)
        else -> {
            // Newer TDLib sends an error object; older ones error_code and error_message.
            val error = update["error"] as? JsonObject
            val code = error?.get("code")?.jsonPrimitive?.intOrNull ?: update["error_code"]?.jsonPrimitive?.intOrNull ?: 0
            val message =
                error?.get("message")?.jsonPrimitive?.contentOrNull ?: update["error_message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            PostingResult.Failed(code, message)
        }
    }

    /**
     * Whether [message] is this account's own post of [text] since [since]. Telegram trims the words it keeps, so both
     * sides are compared trimmed. TDLib keeps a local copy of a message that is still being sent or that failed: the
     * first is [SentMatch.PENDING] (it may yet arrive), the second never reached the chat ([SentMatch.NO]).
     */
    fun match(message: JsonObject, text: String, since: Instant): SentMatch {
        if (message["is_outgoing"]?.jsonPrimitive?.contentOrNull != "true") return SentMatch.NO
        val date = message["date"]?.jsonPrimitive?.longOrNull ?: return SentMatch.NO
        if (date < since.epochSecond - CLOCK_SLACK_SECONDS) return SentMatch.NO
        val content = message["content"] as? JsonObject ?: return SentMatch.NO
        val words = (if (content.type == "messageText") content["text"] else content["caption"]) as? JsonObject
        if (words?.get("text")?.jsonPrimitive?.contentOrNull?.trim() != text.trim()) return SentMatch.NO
        return when ((message["sending_state"] as? JsonObject)?.type) {
            null -> SentMatch.SENT
            "messageSendingStatePending" -> SentMatch.PENDING
            else -> SentMatch.NO
        }
    }

    private const val CLOCK_SLACK_SECONDS = 120L
    private const val MS = 1000.0
}
