package autopost.scheduler

import autopost.core.data.DestinationView
import autopost.core.data.Post
import autopost.core.data.PostRepository
import autopost.core.data.SendLogEntry
import autopost.core.domain.SendAction
import autopost.core.domain.SendErrors
import kotlinx.coroutines.delay
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Random

/** How a send through one account's Telegram session ended. */
sealed interface ChatSendResult {
    /** Sent; [messageId] is the Telegram message it became, when TDLib said (results are read with it, Sprint 13). */
    data class Sent(val messageId: Long? = null) : ChatSendResult

    data class Failed(val code: Int, val message: String) : ChatSendResult

    data object NoAnswer : ChatSendResult
}

/** One account's Telegram session, as the sender needs it. The app adapts TDLib to this; tests use a fake. */
interface ChatPosting {
    suspend fun facts(chatId: Long, now: Instant): ChatFacts?

    suspend fun typing(chatId: Long, on: Boolean)

    suspend fun send(chatId: Long, text: String, image: Path?): ChatSendResult

    /** True when this account's own post with exactly [text] is in the chat since [since]; null when it cannot tell. */
    suspend fun findSent(chatId: Long, text: String, since: Instant): Boolean?
}

/**
 * Live sending through TDLib (PLAN.md Sprint 11). Every error goes through the error table; a network error is tried
 * again at most [SendErrors.NETWORK_TRIES] times in all, and before each new try the chat is read, so a post that did
 * arrive is never sent twice. The typing status lasts 3 to 6 seconds and is always taken away when a send does not go.
 */
class TelegramSender(
    private val postingFor: (accountId: Long) -> ChatPosting?,
    private val posts: PostRepository,
    private val clock: Clock,
    private val random: Random = Random(),
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : Sender {
    override val mode: String = MODE

    override suspend fun chatFacts(post: Post, destination: DestinationView): ChatFacts? =
        postingFor(post.accountId)?.facts(destination.chatId, clock.instant())

    override suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?, typing: Boolean): SendOutcome {
        val chat = postingFor(post.accountId) ?: return SendOutcome.Refused(SendAction.HoldAndAlert, "the account is not connected")
        val started = clock.instant()
        if (typing) {
            chat.typing(destination.chatId, on = true)
            pause(TYPING_MIN_MS + random.nextInt(TYPING_SPREAD_MS))
        }
        val outcome = sendWithRetries(Attempt(chat, destination.chatId, text, started), image) { id ->
            posts.rememberMessage(post.id, destination.chatId, id)
        }
        if (outcome != SendOutcome.Sent && typing) chat.typing(destination.chatId, on = false)
        if (outcome == SendOutcome.Sent) posts.logSend(SendLogEntry(post.id, clock.instant(), MODE, text, image?.toString(), sha256(image)))
        return outcome
    }

    private suspend fun sendWithRetries(attempt: Attempt, image: Path?, remember: (messageId: Long) -> Unit): SendOutcome {
        var outcome: SendOutcome? = null
        var tries = 0
        while (outcome == null) {
            tries++
            outcome = when (val result = attempt.chat.send(attempt.chatId, attempt.text, image)) {
                is ChatSendResult.Sent -> {
                    result.messageId?.let(remember)
                    SendOutcome.Sent
                }
                ChatSendResult.NoAnswer -> SendOutcome.NoAnswer
                is ChatSendResult.Failed -> afterError(attempt, result, tries)
            }
        }
        return outcome
    }

    /** The error table's action, or null to try again (a network error, under the limit, and the post is not in the chat). */
    /** One post's send: where it goes, the exact words, and when the first try began. */
    private class Attempt(val chat: ChatPosting, val chatId: Long, val text: String, val started: Instant)

    /** The error table's action, or null to try again (a network error, under the limit, and the post is not in the chat). */
    private suspend fun afterError(attempt: Attempt, failed: ChatSendResult.Failed, tries: Int): SendOutcome? {
        val action = SendErrors.map(failed.code, failed.message)
        if (action != SendAction.RetryNetwork || tries >= SendErrors.NETWORK_TRIES) {
            return SendOutcome.Refused(action, "${failed.code} ${failed.message}".take(DETAIL_MAX))
        }
        pause(SendErrors.NETWORK_BACKOFF_SECONDS[tries - 1] * MS)
        // Before a new try the chat is read: a post that did arrive is never sent twice.
        return when (attempt.chat.findSent(attempt.chatId, attempt.text, attempt.started)) {
            true -> SendOutcome.Sent
            null -> SendOutcome.NoAnswer
            false -> null
        }
    }

    override suspend fun confirm(post: Post, destination: DestinationView): Boolean? {
        val text = post.filledText ?: return false
        val chat = postingFor(post.accountId) ?: return null
        return chat.findSent(destination.chatId, text, post.slot.minus(LOOK_BACK))
    }

    companion object {
        const val MODE: String = "LIVE"
        private const val TYPING_MIN_MS = 3_000L
        private const val TYPING_SPREAD_MS = 3_001
        private const val MS = 1_000L
        private const val DETAIL_MAX = 200
        private val LOOK_BACK: Duration = Duration.ofMinutes(15)
    }
}
