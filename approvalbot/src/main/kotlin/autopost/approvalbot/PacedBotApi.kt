package autopost.approvalbot

import autopost.core.domain.Outcome
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Obeys Telegram's "retry after" for every call, not only the one that got it (guardrail 3): once any call is told to
 * wait, no call reaches Telegram until the wait is over; each gets [BotError.TooFast] with the time left instead.
 */
class PacedBotApi(private val inner: BotApi, private val clock: Clock) : BotApi {
    @Volatile private var notBefore: Instant = Instant.EPOCH

    override suspend fun me() = paced { inner.me() }

    override suspend fun updates(offset: Long, waitSeconds: Int) = paced { inner.updates(offset, waitSeconds) }

    override suspend fun sendText(chatId: Long, text: String, keys: List<List<BotKey>>) = paced { inner.sendText(chatId, text, keys) }

    override suspend fun sendPhoto(chatId: Long, photo: Path, caption: String, keys: List<List<BotKey>>) =
        paced { inner.sendPhoto(chatId, photo, caption, keys) }

    override suspend fun setKeys(chatId: Long, messageId: Long, keys: List<List<BotKey>>) = paced { inner.setKeys(chatId, messageId, keys) }

    override suspend fun answer(pressId: String, text: String?) = paced { inner.answer(pressId, text) }

    private suspend fun <T> paced(call: suspend () -> Outcome<T, BotError>): Outcome<T, BotError> {
        val now = clock.instant()
        if (now < notBefore) return Outcome.Err(BotError.TooFast(secondsUntil(now)))
        val result = call()
        val wait = (result as? Outcome.Err)?.error as? BotError.TooFast
        if (wait != null) notBefore = clock.instant().plusSeconds(maxOf(1, wait.retryAfterSeconds).toLong())
        return result
    }

    private fun secondsUntil(now: Instant): Int = Duration.between(now, notBefore).seconds.toInt() + 1
}
