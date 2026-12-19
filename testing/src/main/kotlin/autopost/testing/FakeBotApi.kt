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

    /** When set, every call fails with this error. */
    var failWith: BotError? = null

    /** The next getUpdates calls throw (a bug somewhere below the bot), this many times. */
    var throwOnUpdates: Int = 0

    /** The next getUpdates call answers with this error once (for example Telegram's "retry after"). */
    var nextUpdatesError: BotError? = null

    /** Every getUpdates call, with the offset and wait it asked for. */
    val polls: MutableList<Pair<Long, Int>> = java.util.Collections.synchronizedList(mutableListOf())
    private val ids = AtomicLong(100)

    override suspend fun me(): Outcome<String, BotError> = failWith?.let { Outcome.Err(it) } ?: Outcome.Ok(username)

    override suspend fun updates(offset: Long, waitSeconds: Int): Outcome<List<BotUpdate>, BotError> {
        polls += offset to waitSeconds
        if (throwOnUpdates > 0) {
            throwOnUpdates--
            error("a test failure below the bot")
        }
        nextUpdatesError?.let {
            nextUpdatesError = null
            return Outcome.Err(it)
        }
        failWith?.let { return Outcome.Err(it) }
        val out = synchronized(pending) { pending.filter { it.updateId >= offset }.also { pending.clear() } }
        // A long poll with nothing new waits, as Telegram does (in virtual time under runTest).
        if (out.isEmpty() && waitSeconds > 0) kotlinx.coroutines.delay(waitSeconds * MS)
        return Outcome.Ok(out)
    }

    fun queue(update: BotUpdate) {
        synchronized(pending) { pending.addLast(update) }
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

    private companion object {
        const val MS = 1_000L
    }

    fun answers(): List<String> = synchronized(sent) { sent.filter { it.kind == "answer" }.map { it.text } }
}
