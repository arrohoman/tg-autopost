package autopost.approvalbot

import autopost.core.domain.Outcome
import java.nio.file.Path

/** Who sent something to the bot. */
data class BotUser(val id: Long, val isBot: Boolean)

/** A message to the bot. Only [privateChat] messages are ever answered. */
data class BotMessage(val messageId: Long, val chatId: Long, val privateChat: Boolean, val from: BotUser?, val text: String?)

/** A press on one of the bot's buttons. */
data class BotPress(val id: String, val from: BotUser, val chatId: Long?, val messageId: Long?, val data: String?)

data class BotUpdate(val updateId: Long, val message: BotMessage? = null, val press: BotPress? = null)

/** One button: its label and the data it sends back (see [autopost.core.domain.BotButton]). */
data class BotKey(val text: String, val data: String)

sealed interface BotError {
    /** The token is wrong or was revoked. */
    data object Unauthorized : BotError

    /** The person blocked the bot or never started it. */
    data object Blocked : BotError

    /** Telegram asked the bot to wait this long; it waits the whole time (guardrail 3). */
    data class TooFast(val retryAfterSeconds: Int) : BotError

    /** No token is saved. */
    data object NoToken : BotError

    data class Network(val kind: String) : BotError

    data class Api(val code: Int, val description: String) : BotError
}

/**
 * The few Bot API methods the approval bot uses, with long polling (getUpdates) from inside the app: no webhook, no
 * open port. Every result is typed; the token never appears in a result or an error.
 */
interface BotApi {
    /** The bot's @username, which also checks the token. */
    suspend fun me(): Outcome<String, BotError>

    suspend fun updates(offset: Long, waitSeconds: Int): Outcome<List<BotUpdate>, BotError>

    suspend fun sendText(chatId: Long, text: String, keys: List<List<BotKey>> = emptyList()): Outcome<Long, BotError>

    suspend fun sendPhoto(chatId: Long, photo: Path, caption: String, keys: List<List<BotKey>> = emptyList()): Outcome<Long, BotError>

    /** Replaces a message's buttons; an empty list takes them all away. */
    suspend fun setKeys(chatId: Long, messageId: Long, keys: List<List<BotKey>>): Outcome<Unit, BotError>

    /** Ends the press's spinner, with a short note when [text] is given. */
    suspend fun answer(pressId: String, text: String? = null): Outcome<Unit, BotError>
}
