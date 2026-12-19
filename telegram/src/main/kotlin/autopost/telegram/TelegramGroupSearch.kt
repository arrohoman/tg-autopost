package autopost.telegram

import autopost.core.domain.CommunityKind
import autopost.core.domain.FoundGroup
import autopost.core.domain.FoundGroups
import autopost.core.domain.JoinLimits
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.SearchBotReplies
import autopost.core.domain.SearchSource
import autopost.core.domain.SignInStep
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant

sealed interface SearchError {
    data object NotSignedIn : SearchError

    /** Telegram asked to wait. Nothing retries by itself (guardrail 3). */
    data class FloodWait(val seconds: Long) : SearchError

    data object NotFound : SearchError

    /** The bot did not answer in time. */
    data object NoReply : SearchError

    /** The @name is not a person (a group, a channel or a bot), so no admin request goes to it. */
    data object NotAPerson : SearchError

    data class Telegram(val code: Int, val message: String) : SearchError
}

/** One page of a search bot's answer: the usernames it named, and whether it offers a next page. */
data class BotPage(
    val bot: SearchSource,
    val chatId: Long,
    val messageId: Long,
    val usernames: List<String>,
    /** The data of the bot's "next page" button, if it has one. */
    val nextButton: String?,
)

data class JoinResult(val outcome: JoinOutcome, val detail: String, val floodSeconds: Long?)

/** How sending one admin request ended. */
sealed interface AdminSend {
    data object Sent : AdminSend

    /** No answer came: it may have arrived, so it counts as sent and is never sent again. */
    data object Unclear : AdminSend

    data class Failed(val code: Int, val message: String) : AdminSend
}

/** One account's presses on the Find groups page, as the app sees them; [TelegramGroupSearch] does them through TDLib. */
interface GroupFinder {
    suspend fun search(query: String): Outcome<List<FoundGroup>, SearchError>

    suspend fun lookUp(username: String, source: SearchSource): Outcome<FoundGroup?, SearchError>

    suspend fun join(chatId: Long): Outcome<JoinResult, SearchError>

    suspend fun startBot(bot: SearchSource): Outcome<Unit, SearchError>

    suspend fun askBot(bot: SearchSource, query: String): Outcome<BotPage, SearchError>

    suspend fun moreFromBot(page: BotPage): Outcome<BotPage, SearchError>

    suspend fun sendAdminRequest(adminUsername: String, text: String): Outcome<AdminSend, SearchError>
}

/**
 * Finding and joining groups for one signed-in account (PLAN.md Sprint 12, CLAUDE.md guardrail 5). Every call is one
 * press by a person: one search, one lookup, one join, one bot message, one admin request. Nothing here runs by itself
 * or repeats, and every name a bot gives is looked up again through Telegram before it is shown.
 */
class TelegramGroupSearch(
    private val session: TelegramSignIn,
    private val clock: Clock = Clock.systemUTC(),
    private val botReplyTimeoutMs: Long = BOT_REPLY_TIMEOUT_MS,
) : GroupFinder {
    private val client get() = session.client

    /** TDLib's search of public groups and channels by title and @username. */
    override suspend fun search(query: String): Outcome<List<FoundGroup>, SearchError> = guarded {
        val reply = ask(request("searchPublicChats") { put("query", query.trim()) })
        val ids = (reply["chat_ids"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.longOrNull }
        ids.take(FoundGroups.PAGE).mapNotNull { details(it, SearchSource.TELEGRAM) }
    }

    /** Looks one @username up directly. Null when it is a person, a bot or a private chat, not a group or channel. */
    override suspend fun lookUp(username: String, source: SearchSource): Outcome<FoundGroup?, SearchError> = guarded {
        val chat = ask(request("searchPublicChat") { put("username", username) })
        chat.long("id")?.let { details(it, source) }
    }

    /** One join, pressed by a person. Never retried: the caller records the try, whatever it ended in. */
    override suspend fun join(chatId: Long): Outcome<JoinResult, SearchError> {
        if (!ready()) return Outcome.Err(SearchError.NotSignedIn)
        return when (val reply = client.send(request("joinChat") { put("chat_id", chatId) })) {
            is TdResponse.Ok -> Outcome.Ok(JoinResult(JoinOutcome.JOINED, "", null))
            is TdResponse.Error -> {
                val outcome = if (reply.code == TOO_MANY) JoinOutcome.FLOOD_WAIT else JoinLimits.outcomeOf(reply.message)
                Outcome.Ok(JoinResult(outcome, reply.message, JoinLimits.floodSeconds(reply.message)))
            }
        }
    }

    /** Starts a search bot once (sends /start), as its terms ask before the first query. One message. */
    override suspend fun startBot(bot: SearchSource): Outcome<Unit, SearchError> = guarded {
        val chatId = botChat(bot)
        sendText(chatId, "/start")
    }

    /** Sends one query to a search bot and reads its answer. One message per press, nothing in the background. */
    override suspend fun askBot(bot: SearchSource, query: String): Outcome<BotPage, SearchError> = guarded {
        val chatId = botChat(bot)
        val since = clock.instant()
        session.watchedChats += chatId
        try {
            // The bot answers with a new message, or edits its "searching…" message into the results.
            awaitBotMessage(bot, chatId, since, action = { sendText(chatId, query.trim()) }) { update ->
                incoming(update, chatId) || update.type == "updateMessageContent"
            }
        } finally {
            session.watchedChats -= chatId
        }
    }

    /** Presses the bot's "next page" button once. */
    override suspend fun moreFromBot(page: BotPage): Outcome<BotPage, SearchError> = guarded {
        val data = page.nextButton ?: throw Stop(SearchError.NotFound)
        val since = clock.instant()
        session.watchedChats += page.chatId
        try {
            // The bot answers by editing its message or by sending a new one. Only updates after the press count.
            val press: suspend () -> Unit = {
                val answer = client.send(
                    request("getCallbackQueryAnswer") {
                        put("chat_id", page.chatId)
                        put("message_id", page.messageId)
                        put(
                            "payload",
                            buildJsonObject {
                                put("@type", "callbackQueryPayloadData")
                                put("data", data)
                            },
                        )
                    },
                )
                // A bot that is slow to answer the button may still edit its message; a wait or a refusal stops here.
                if (answer is TdResponse.Error && answer.message.contains("BOT_RESPONSE_TIMEOUT").not()) throw Stop(errorOf(answer))
            }
            awaitBotMessage(page.bot, page.chatId, since, action = press) { update ->
                incoming(update, page.chatId) ||
                    (update.type == "updateMessageContent" && update.long("message_id") == page.messageId)
            }
        } finally {
            session.watchedChats -= page.chatId
        }
    }

    /**
     * Sends one admin request, typed or checked by a person, to [adminUsername] (a person, never a group or a bot). Plain
     * text, no formatting. The caller records it and moves the group to Permission asked.
     */
    override suspend fun sendAdminRequest(adminUsername: String, text: String): Outcome<AdminSend, SearchError> = guarded {
        val chat = ask(request("searchPublicChat") { put("username", adminUsername.trim().removePrefix("@")) })
        val type = chat["type"] as? JsonObject
        if (type?.type != "chatTypePrivate") throw Stop(SearchError.NotAPerson)
        val userId = type.long("user_id") ?: throw Stop(SearchError.NotAPerson)
        val user = ask(request("getUser") { put("user_id", userId) })
        if ((user["type"] as? JsonObject)?.type == "userTypeBot") throw Stop(SearchError.NotAPerson)
        val chatId = chat.long("id") ?: throw Stop(SearchError.NotFound)
        when (val r = TelegramPosting(session).send(chatId, text, image = null)) {
            is PostingResult.Sent -> AdminSend.Sent
            PostingResult.NoAnswer -> AdminSend.Unclear
            is PostingResult.Failed -> AdminSend.Failed(r.code, r.message)
        }
    }

    /**
     * Subscribes to the bot's chat first, then runs [action] (the one message or button press), and reads the answer:
     * only updates that arrive after the subscription, in [chatId] and matching [matches]. A bot may first say
     * "searching…" and then edit in the results, so it waits for names and keeps the last answer.
     */
    private suspend fun awaitBotMessage(
        bot: SearchSource,
        chatId: Long,
        since: Instant,
        action: suspend () -> Unit,
        matches: (JsonObject) -> Boolean,
    ): BotPage = coroutineScope {
        var last: BotPage? = null
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(botReplyTimeoutMs) {
                session.botUpdates.filter { BotUpdates.chatOf(it) == chatId && matches(it) && BotUpdates.dateOf(it, since) }
                    .firstOrNull { update ->
                        val page = pageOf(bot, chatId, update)
                        if (page != null) last = page
                        page != null && page.usernames.isNotEmpty()
                    }
            }
        }
        action()
        waiting.await()
        last ?: throw Stop(SearchError.NoReply)
    }

    private suspend fun pageOf(bot: SearchSource, chatId: Long, update: JsonObject): BotPage? {
        val message = when (update.type) {
            "updateNewMessage" -> update["message"] as? JsonObject
            else -> update.long("message_id")?.let { id ->
                (
                    client.send(
                        request("getMessage") {
                            put("chat_id", chatId)
                            put("message_id", id)
                        },
                    ) as? TdResponse.Ok
                    )?.body
            }
        } ?: return null
        return BotUpdates.page(bot, chatId, message)
    }

    private fun incoming(update: JsonObject, chatId: Long): Boolean {
        val message = update["message"] as? JsonObject ?: return false
        return update.type == "updateNewMessage" &&
            message.long("chat_id") == chatId &&
            (message["is_outgoing"] as? JsonPrimitive)?.booleanOrNull != true
    }

    private suspend fun botChat(bot: SearchSource): Long {
        val username = bot.botUsername ?: throw Stop(SearchError.NotFound)
        return ask(request("searchPublicChat") { put("username", username) }).long("id") ?: throw Stop(SearchError.NotFound)
    }

    private suspend fun sendText(chatId: Long, text: String) {
        when (val r = TelegramPosting(session).send(chatId, text, image = null)) {
            is PostingResult.Failed -> throw Stop(errorOf(TdResponse.Error(r.code, r.message)))
            else -> Unit
        }
    }

    /** What Telegram says about a public supergroup or channel; null for anything else. */
    private suspend fun details(chatId: Long, source: SearchSource): FoundGroup? {
        val chat = ask(request("getChat") { put("chat_id", chatId) })
        val type = (chat["type"] as? JsonObject)?.takeIf { it.type == "chatTypeSupergroup" }
        val supergroupId = type?.long("supergroup_id") ?: return null
        val group = ask(request("getSupergroup") { put("supergroup_id", supergroupId) })
        val info = (client.send(request("getSupergroupFullInfo") { put("supergroup_id", supergroupId) }) as? TdResponse.Ok)?.body
        return BotUpdates.foundGroup(chatId, GroupReplies(chat, type, group, info), source, clock.instant())
    }

    private fun ready() = session.view.value.state.step == SignInStep.READY

    private suspend fun <T> guarded(block: suspend () -> T): Outcome<T, SearchError> {
        if (!ready()) return Outcome.Err(SearchError.NotSignedIn)
        return try {
            Outcome.Ok(block())
        } catch (stop: Stop) {
            Outcome.Err(stop.error)
        }
    }

    private suspend fun ask(request: JsonObject): JsonObject = when (val reply = client.send(request)) {
        is TdResponse.Ok -> reply.body
        is TdResponse.Error -> throw Stop(errorOf(reply))
    }

    private fun errorOf(error: TdResponse.Error): SearchError {
        val wait = JoinLimits.floodSeconds(error.message)
        return when {
            wait != null || error.code == TOO_MANY -> SearchError.FloodWait(wait ?: DEFAULT_WAIT)
            error.code == NOT_FOUND_CODE ||
                error.message.contains("USERNAME_NOT_OCCUPIED") ||
                error.message.contains("USERNAME_INVALID") -> SearchError.NotFound
            else -> SearchError.Telegram(error.code, error.message)
        }
    }

    private class Stop(val error: SearchError) : RuntimeException()

    private companion object {
        const val BOT_REPLY_TIMEOUT_MS = 20_000L
        const val TOO_MANY = 429
        const val NOT_FOUND_CODE = 404
        const val DEFAULT_WAIT = 60L
    }
}

/** TDLib's answers about one supergroup: getChat, its type, getSupergroup and getSupergroupFullInfo (if it came). */
data class GroupReplies(val chat: JsonObject, val type: JsonObject, val group: JsonObject, val info: JsonObject?)

/** Reading a search bot's messages. Pure, so it is tested without TDLib. */
object BotUpdates {
    private val NEXT = Regex("""(?i)(»|›|→|➡|▶|next|more|далее|вперёд|вперед|след)""")

    fun chatOf(update: JsonObject): Long? = when (update.type) {
        "updateNewMessage" -> (update["message"] as? JsonObject)?.long("chat_id")
        else -> update.long("chat_id")
    }

    /** True when the update's message was sent at or after [since] (with a little slack), or it is an edit. */
    fun dateOf(update: JsonObject, since: Instant): Boolean {
        val message = update["message"] as? JsonObject ?: return true
        val date = message.long("date") ?: return false
        return date >= since.epochSecond - SLACK_SECONDS
    }

    /** The usernames in a bot's message (text, links behind words and link buttons) and its next-page button. */
    fun page(bot: SearchSource, chatId: Long, message: JsonObject): BotPage? {
        val id = message.long("id") ?: return null
        val content = message["content"] as? JsonObject ?: return null
        val formatted = (if (content.type == "messageText") content["text"] else content["caption"]) as? JsonObject
        val text = (formatted?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val entityUrls = (formatted?.get("entities") as? JsonArray).orEmpty().mapNotNull { e ->
            ((e as? JsonObject)?.get("type") as? JsonObject)?.takeIf { it.type == "textEntityTypeTextUrl" }
                ?.get("url")?.jsonPrimitive?.contentOrNull
        }
        val buttons = ((message["reply_markup"] as? JsonObject)?.get("rows") as? JsonArray).orEmpty()
            .flatMap { row -> (row as? JsonArray).orEmpty() }.mapNotNull { it as? JsonObject }
        val buttonUrls = buttons.mapNotNull { b ->
            val type = b["type"] as? JsonObject
            if (type?.type == "inlineKeyboardButtonTypeUrl" &&
                !SearchBotReplies.isAd(b.text())
            ) {
                type["url"]?.jsonPrimitive?.contentOrNull
            } else {
                null
            }
        }
        val next = buttons.firstOrNull { b ->
            (b["type"] as? JsonObject)?.type == "inlineKeyboardButtonTypeCallback" && NEXT.containsMatchIn(b.text())
        }?.let { ((it["type"] as? JsonObject)?.get("data") as? JsonPrimitive)?.contentOrNull }
        return BotPage(bot, chatId, id, SearchBotReplies.usernames(text, entityUrls + buttonUrls), next)
    }

    private fun JsonObject.text(): String = (this["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** A public supergroup or channel from TDLib's chat, supergroup and full info; null when it has no public @name. */
    fun foundGroup(chatId: Long, replies: GroupReplies, source: SearchSource, now: Instant): FoundGroup? {
        val chat = replies.chat
        val type = replies.type
        val group = replies.group
        val info = replies.info
        val username = ((group["usernames"] as? JsonObject)?.get("active_usernames") as? JsonArray)
            ?.firstOrNull()?.jsonPrimitive?.contentOrNull ?: return null
        return FoundGroup(
            chatId = chatId,
            title = (chat["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            username = username,
            kind = if ((type["is_channel"] as? JsonPrimitive)?.booleanOrNull == true) CommunityKind.CHANNEL else CommunityKind.SUPERGROUP,
            members =
            info?.get("member_count")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: group["member_count"]?.jsonPrimitive?.intOrNull,
            description = (info?.get("description") as? JsonPrimitive)?.contentOrNull.orEmpty().take(DESCRIPTION_MAX),
            joinByRequest = (group["join_by_request"] as? JsonPrimitive)?.booleanOrNull == true,
            sources = setOf(source),
            lookedUpAt = now,
        )
    }

    private const val SLACK_SECONDS = 5L
    private const val DESCRIPTION_MAX = 500
}

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
