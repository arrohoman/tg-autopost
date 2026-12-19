package autopost.telegram

import autopost.core.domain.ChatRead
import autopost.core.domain.JoinLimits
import autopost.core.domain.MessageFacts
import autopost.core.domain.MetricRead
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant

/** A group's member count read, or a wait Telegram asked for. */
sealed interface MembersAnswer {
    data class Count(val members: Int) : MembersAnswer

    data class Wait(val seconds: Long) : MembersAnswer

    data object Unavailable : MembersAnswer
}

/**
 * Reads the results of our own posts for one signed-in account (PLAN.md Sprint 13): views, reactions and replies, whether
 * a message is gone, and a group's member count. It only reads. The caller paces it (`MetricsPacing`).
 */
class TelegramResults(private val session: TelegramSignIn) {
    private val client get() = session.client

    /** One getMessages request for [messageIds] of [chatId]: a missing message is gone. */
    suspend fun read(chatId: Long, messageIds: List<Long>): ChatRead {
        val reply = client.send(
            request("getMessages") {
                put("chat_id", chatId)
                put("message_ids", buildJsonArray { messageIds.forEach { add(JsonPrimitive(it)) } })
            },
        )
        return when (reply) {
            is TdResponse.Error -> waitOf(reply)?.let { ChatRead.Wait(it) } ?: ChatRead.Unavailable
            is TdResponse.Ok -> {
                val messages = (reply.body["messages"] as? JsonArray).orEmpty()
                if (messages.size != messageIds.size) return ChatRead.Unavailable
                ChatRead.Read(messageIds.zip(messages).associate { (id, m) -> id to ResultFacts.read(m as? JsonObject) })
            }
        }
    }

    /**
     * The member count of a group or channel. getChat is answered by TDLib from its own store without asking Telegram, so
     * this is one request to Telegram: the full-info one.
     */
    suspend fun members(chatId: Long): MembersAnswer {
        val chat = when (val r = client.send(request("getChat") { put("chat_id", chatId) })) {
            is TdResponse.Ok -> r.body
            is TdResponse.Error -> return waitOf(r)?.let { MembersAnswer.Wait(it) } ?: MembersAnswer.Unavailable
        }
        val full = fullInfoRequest(chat["type"] as? JsonObject) ?: return MembersAnswer.Unavailable
        return when (val r = client.send(full)) {
            is TdResponse.Ok -> ResultFacts.members(r.body)?.let { MembersAnswer.Count(it) } ?: MembersAnswer.Unavailable
            is TdResponse.Error -> waitOf(r)?.let { MembersAnswer.Wait(it) } ?: MembersAnswer.Unavailable
        }
    }

    private fun fullInfoRequest(type: JsonObject?): JsonObject? = when (type?.type) {
        "chatTypeSupergroup" -> request("getSupergroupFullInfo") { put("supergroup_id", type.long("supergroup_id") ?: 0) }
        "chatTypeBasicGroup" -> request("getBasicGroupFullInfo") { put("basic_group_id", type.long("basic_group_id") ?: 0) }
        else -> null
    }

    private fun waitOf(error: TdResponse.Error): Long? =
        JoinLimits.floodSeconds(error.message) ?: if (error.code == TOO_MANY) DEFAULT_WAIT else null

    private companion object {
        const val TOO_MANY = 429
        const val DEFAULT_WAIT = 60L
    }
}

/** Reading TDLib's messages for results. Pure, so it is tested without TDLib. */
object ResultFacts {
    fun read(message: JsonObject?): MetricRead {
        if (message == null) return MetricRead.Gone
        val info = message["interaction_info"] as? JsonObject
        val views = (info?.get("view_count") as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        val replies = ((info?.get("reply_info") as? JsonObject)?.get("reply_count") as? JsonPrimitive)?.intOrNull ?: 0
        val reactions = ((info?.get("reactions") as? JsonObject)?.get("reactions") as? JsonArray).orEmpty()
            .sumOf { ((it as? JsonObject)?.get("total_count") as? JsonPrimitive)?.intOrNull ?: 0 }
        val autoDelete = ((message["auto_delete_in"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) > 0.0 ||
            message["self_destruct_type"].let { it != null && it !is JsonNull }
        return MetricRead.Seen(MessageFacts(views, reactions, replies, autoDelete))
    }

    fun members(fullInfo: JsonObject): Int? =
        (fullInfo["member_count"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: (fullInfo["members"] as? JsonArray)?.size
}

/** An incoming message the inbox was given, read from TDLib. */
data class IncomingMessage(
    val chatId: Long,
    val messageId: Long,
    val fromUserId: Long?,
    val fromName: String,
    val fromUsername: String?,
    val fromBot: Boolean,
    val outgoing: Boolean,
    val isPrivate: Boolean,
    val replyToMessageId: Long?,
    val text: String,
    val date: Instant,
)

/** Passing new messages to the inbox: only those [wants] accepts (private chats, replies to our posts). */
internal object InboxUpdates {
    fun offer(update: JsonObject, wants: (Long, Long?) -> Boolean, out: MutableSharedFlow<JsonObject>) {
        val message = update["message"] as? JsonObject ?: return
        val chatId = message.long("chat_id") ?: return
        if (wants(chatId, replyTo(message))) out.tryEmit(message)
    }

    fun replyTo(message: JsonObject): Long? =
        (message["reply_to"] as? JsonObject)?.takeIf { it.type == "messageReplyToMessage" }?.long("message_id")
}

/**
 * The inbox of one signed-in account (PLAN.md Sprint 13): the messages the app asked for, with who sent them, and a reply
 * typed by a person, sent once per press as a reply to their message.
 */
class TelegramInbox(private val session: TelegramSignIn) {
    private val client get() = session.client

    /** Which chats and replies to pass on. Private chats have positive ids in TDLib. */
    fun want(repliesToOurs: (chatId: Long, messageId: Long) -> Boolean) {
        session.inboxWants = { chatId, replyTo -> chatId > 0 || (replyTo != null && repliesToOurs(chatId, replyTo)) }
    }

    fun stop() {
        session.inboxWants = null
    }

    val messages: Flow<IncomingMessage> get() = session.inboxUpdates.mapNotNull { incoming(it) }

    /** Sends one reply a person typed, as a reply to [messageId]. */
    suspend fun reply(chatId: Long, messageId: Long, text: String): PostingResult =
        TelegramPosting(session).send(chatId, text, image = null, replyTo = messageId)

    private suspend fun incoming(message: JsonObject): IncomingMessage? {
        val chatId = message.long("chat_id") ?: return null
        val id = message.long("id") ?: return null
        val sender = message["sender_id"] as? JsonObject
        val userId = sender?.takeIf { it.type == "messageSenderUser" }?.long("user_id")
        val user = userId?.let { (client.send(request("getUser") { put("user_id", it) }) as? TdResponse.Ok)?.body }
        val content = message["content"] as? JsonObject
        val words = (if (content?.type == "messageText") content["text"] else content?.get("caption")) as? JsonObject
        return IncomingMessage(
            chatId = chatId,
            messageId = id,
            fromUserId = userId,
            fromName = listOfNotNull(user?.text("first_name"), user?.text("last_name")).joinToString(" ").ifBlank { "?" },
            fromUsername = ((user?.get("usernames") as? JsonObject)?.get("active_usernames") as? JsonArray)
                ?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull },
            fromBot = (user?.get("type") as? JsonObject)?.type == "userTypeBot",
            outgoing = (message["is_outgoing"] as? JsonPrimitive)?.booleanOrNull == true,
            isPrivate = chatId > 0,
            replyToMessageId = InboxUpdates.replyTo(message),
            text = (words?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            date = Instant.ofEpochSecond(message.long("date") ?: 0),
        )
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
