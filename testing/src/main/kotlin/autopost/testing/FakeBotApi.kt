package autopost.testing

import autopost.approvalbot.BotApi
import autopost.approvalbot.BotError
import autopost.approvalbot.BotKey
import autopost.approvalbot.BotUpdate
import autopost.core.domain.Outcome
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

/** A Bot API that records everything the bot sends and never reaches Telegram. Tests feed it updates by hand. */
class FakeBotApi(var username: String = "autopost_test_bot") : BotApi {
    /** One thing the bot sent: a message (text or photo), new buttons or an answer to a press. */
    data class Sent(
        val kind: String,
        val chatId: Long,
        val text: String,
        val keys: List<List<BotKey>> = emptyList(),
        val messageId: Long = 0,
    )

    val sent: MutableList<Sent> = java.util.Collections.synchronizedList(mutableListOf())
    val pending: ArrayDeque<BotUpdate> = ArrayDeque()

    /** When set, every send fails with this error. */
    var failWith: BotError? = null
    private val ids = AtomicLong(100)

    override suspend fun me(): Outcome<String, BotError> = failWith?.let { Outcome.Err(it) } ?: Outcome.Ok(username)

    override suspend fun updates(offset: Long, waitSeconds: Int): Outcome<List<BotUpdate>, BotError> {
        failWith?.let { return Outcome.Err(it) }
        val out = synchronized(pending) { pending.filter { it.updateId >= offset }.also { pending.clear() } }
        return Outcome.Ok(out)
    }

    override suspend fun sendText(chatId: Long, text: String, keys: List<List<BotKey>>): Outcome<Long, BotError> =
        record("text", chatId, text, keys)

    override suspend fun sendPhoto(chatId: Long, photo: Path, caption: String, keys: List<List<BotKey>>): Outcome<Long, BotError> =
        record("photo", chatId, caption, keys)

    override suspend fun setKeys(chatId: Long, messageId: Long, keys: List<List<BotKey>>): Outcome<Unit, BotError> {
        failWith?.let { return Outcome.Err(it) }
        sent += Sent("keys", chatId, "", keys, messageId)
        return Outcome.Ok(Unit)
    }

    override suspend fun answer(pressId: String, text: String?): Outcome<Unit, BotError> {
        failWith?.let { return Outcome.Err(it) }
        sent += Sent("answer", 0, text.orEmpty(), messageId = 0)
        return Outcome.Ok(Unit)
    }

    private fun record(kind: String, chatId: Long, text: String, keys: List<List<BotKey>>): Outcome<Long, BotError> {
        failWith?.let { return Outcome.Err(it) }
        val id = ids.incrementAndGet()
        sent += Sent(kind, chatId, text, keys, id)
        return Outcome.Ok(id)
    }

    fun to(chatId: Long): List<Sent> = synchronized(sent) { sent.filter { it.chatId == chatId } }

    fun answers(): List<String> = synchronized(sent) { sent.filter { it.kind == "answer" }.map { it.text } }
}
