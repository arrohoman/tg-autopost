package autopost.telegram

import autopost.core.domain.CommunityKind
import autopost.core.domain.JoinedChat
import autopost.core.domain.Outcome
import autopost.core.domain.SignInStep
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

sealed interface ChatsError {
    data object NotSignedIn : ChatsError

    /** Telegram asked to wait. The read stops; nothing retries before the wait is over (CLAUDE.md guardrail 3). */
    data class FloodWait(val seconds: Int) : ChatsError

    data class Telegram(val code: Int, val message: String) : ChatsError
}

/** The account's groups and channels. [complete] is false when the list may be missing some, so none is marked as left. */
data class JoinedChats(val chats: List<JoinedChat>, val complete: Boolean)

/**
 * Reads the groups and channels the account is a member of, from the main and the archived chat lists, on one press.
 * It only reads: it never joins, leaves or posts. [knownBasicGroups] are basic-group chats the app already keeps; each is
 * checked for an upgrade to a supergroup even if it has dropped out of the lists, so its record can move.
 */
suspend fun TelegramSignIn.joinedChats(knownBasicGroups: Collection<Long> = emptyList()): Outcome<JoinedChats, ChatsError> {
    if (view.value.state.step != SignInStep.READY) return Outcome.Err(ChatsError.NotSignedIn)
    val reader = ChatReader(client)
    return try {
        Outcome.Ok(reader.read(knownBasicGroups))
    } catch (stop: ReadStopped) {
        Outcome.Err(stop.error)
    }
}

private class ReadStopped(val error: ChatsError) : RuntimeException()

private class ChatReader(private val client: TdClient) {
    suspend fun read(knownBasicGroups: Collection<Long>): JoinedChats {
        var complete = true
        val ids = linkedSetOf<Long>()
        for (list in CHAT_LISTS) {
            complete = loadAll(list) && complete
            val reply = ask(
                request("getChats") {
                    put("chat_list", buildJsonObject { put("@type", list) })
                    put("limit", GET_CHATS_LIMIT)
                },
            )
            reply["chat_ids"]?.jsonArray?.mapNotNullTo(ids) { it.jsonPrimitive.longOrNull }
        }
        val chats = ids.mapNotNull { chat(it) }.toMutableList()
        val seen = chats.map { it.chatId }.toSet()
        for (basicChatId in knownBasicGroups.filter { it !in seen }) upgradeOf(basicChatId, title = null)?.let { chats += it }
        return JoinedChats(chats, complete)
    }

    /** Loads the list in pages until TDLib says there is no more (404). False when it gave up early. */
    private suspend fun loadAll(list: String): Boolean {
        repeat(MAX_PAGES) {
            val reply = client.send(
                request("loadChats") {
                    put("chat_list", buildJsonObject { put("@type", list) })
                    put("limit", PAGE)
                },
            )
            when {
                reply is TdResponse.Error && reply.code == NOT_FOUND -> return true
                reply is TdResponse.Error -> throw ReadStopped(errorOf(reply))
            }
        }
        return false
    }

    private suspend fun chat(chatId: Long): JoinedChat? {
        val chat = ask(request("getChat") { put("chat_id", chatId) })
        val title = (chat["title"] as? JsonPrimitive)?.content.orEmpty()
        val type = chat["type"]?.jsonObject ?: return null
        return when (type.type) {
            "chatTypeBasicGroup" -> type.long("basic_group_id")?.let { basicGroup(chatId, title, it) }
            "chatTypeSupergroup" -> type.long("supergroup_id")?.let {
                supergroup(chatId, title, it, isChannel = (type["is_channel"] as? JsonPrimitive)?.booleanOrNull == true)
            }
            else -> null
        }
    }

    private suspend fun basicGroup(chatId: Long, title: String, basicGroupId: Long): JoinedChat? {
        val group = ask(request("getBasicGroup") { put("basic_group_id", basicGroupId) })
        val upgradedTo = group["upgraded_to_supergroup_id"]?.jsonPrimitive?.longOrNull?.takeIf { it != 0L }
        if (upgradedTo != null) return JoinedChat(chatId, title, null, CommunityKind.BASIC_GROUP, supergroupChatId(upgradedTo))
        return if (isMember(group["status"]?.jsonObject)) JoinedChat(chatId, title, null, CommunityKind.BASIC_GROUP) else null
    }

    private suspend fun upgradeOf(basicChatId: Long, title: String?): JoinedChat? {
        val reply = client.send(request("getBasicGroup") { put("basic_group_id", -basicChatId) })
        if (reply !is TdResponse.Ok) return null
        val upgradedTo = reply.body["upgraded_to_supergroup_id"]?.jsonPrimitive?.longOrNull?.takeIf { it != 0L } ?: return null
        return JoinedChat(basicChatId, title.orEmpty(), null, CommunityKind.BASIC_GROUP, supergroupChatId(upgradedTo))
    }

    private suspend fun supergroup(chatId: Long, title: String, supergroupId: Long, isChannel: Boolean): JoinedChat? {
        val group = ask(request("getSupergroup") { put("supergroup_id", supergroupId) })
        if (!isMember(group["status"]?.jsonObject)) return null
        val username = group["usernames"]?.jsonObject?.get("active_usernames")?.jsonArray?.firstOrNull()?.jsonPrimitive?.content
        return JoinedChat(chatId, title, username, if (isChannel) CommunityKind.CHANNEL else CommunityKind.SUPERGROUP)
    }

    private fun isMember(status: JsonObject?): Boolean = when (status?.type) {
        "chatMemberStatusCreator", "chatMemberStatusAdministrator", "chatMemberStatusMember" -> true
        "chatMemberStatusRestricted" -> status["is_member"]?.jsonPrimitive?.booleanOrNull == true
        else -> false
    }

    private suspend fun ask(request: JsonObject): JsonObject = when (val reply = client.send(request)) {
        is TdResponse.Ok -> reply.body
        is TdResponse.Error -> throw ReadStopped(errorOf(reply))
    }

    private fun errorOf(error: TdResponse.Error): ChatsError {
        val wait = FLOOD.find(error.message)?.groupValues?.get(1)?.toIntOrNull()
        return if (error.code == TOO_MANY_REQUESTS ||
            wait != null
        ) {
            ChatsError.FloodWait(wait ?: 0)
        } else {
            ChatsError.Telegram(error.code, error.message)
        }
    }

    companion object {
        val CHAT_LISTS = listOf("chatListMain", "chatListArchive")
        const val PAGE = 100
        const val MAX_PAGES = 100
        const val GET_CHATS_LIMIT = 10_000
        const val NOT_FOUND = 404
        const val TOO_MANY_REQUESTS = 429
        val FLOOD = Regex("(?:retry after|FLOOD_WAIT_)\\s*(\\d+)", RegexOption.IGNORE_CASE)

        /** TDLib numbers supergroup and channel chats as -1000000000000 minus the supergroup id. */
        const val SUPERGROUP_CHAT_ID_BASE = -1_000_000_000_000L

        fun supergroupChatId(supergroupId: Long): Long = SUPERGROUP_CHAT_ID_BASE - supergroupId
    }
}

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
