package autopost.desktop

import autopost.core.domain.BuildProfile
import autopost.core.domain.LivePolicy
import autopost.scheduler.ChatFacts
import autopost.scheduler.ChatPosting
import autopost.scheduler.ChatSendResult
import autopost.telegram.PostingResult
import autopost.telegram.TelegramPosting
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** The scheduler's view of one account's TDLib session (PLAN.md Sprint 11). */
class TelegramChatPosting(private val posting: TelegramPosting) : ChatPosting {
    override suspend fun facts(chatId: Long, now: Instant): ChatFacts? = posting.facts(chatId, now)?.let {
        ChatFacts(it.isMember, it.canSend, it.slowModeUntil, it.canSendPhotos)
    }

    override suspend fun typing(chatId: Long, on: Boolean) = posting.typing(chatId, on)

    override suspend fun send(chatId: Long, text: String, image: Path?): ChatSendResult = when (val r = posting.send(chatId, text, image)) {
        is PostingResult.Sent -> ChatSendResult.Sent
        is PostingResult.Failed -> ChatSendResult.Failed(r.code, r.message)
        PostingResult.NoAnswer -> ChatSendResult.NoAnswer
    }

    override suspend fun findSent(chatId: Long, text: String, since: Instant): Boolean? = posting.findSent(chatId, text, since)
}

/**
 * Whether this install may send for real at all (guardrail 12): a release build unless AUTOPOST_DRY_RUN=1, a dev build
 * only on Telegram's test environment. The owner's Go live switch per destination comes on top of this.
 */
class LiveGate(private val profile: BuildProfile, private val telegram: TelegramService?) {
    fun mayGoLive(): Boolean = LivePolicy.mayGoLive(profile, System.getenv(), onTestDc = telegram?.usesTestDc == true)

    /**
     * For one account: its own session must be on the environment the build allows. With no session ready this answers
     * for the build as a whole, and the scheduler holds a live post until the session is back ([sessionReady]).
     */
    fun mayGoLive(accountId: Long): Boolean {
        val session = telegram?.readySession(accountId) ?: return mayGoLive()
        return LivePolicy.mayGoLive(profile, System.getenv(), onTestDc = session.onTestDc)
    }

    fun sessionReady(accountId: Long): Boolean = telegram?.readySession(accountId) != null
}

/**
 * Notices an unexpected stop (PLAN.md Sprint 11): a marker file is written when the app starts and removed when it
 * closes normally, so a marker found at start means the last run ended without closing. The owner is told, and the
 * scheduler's own crash checks (sends left unanswered are looked up in the chat) take care of the posts.
 */
class RunMarker(private val file: Path) {
    /** True when the last run did not close normally. Writes the marker for this run. */
    fun startAndCheck(): Boolean {
        val unclean = Files.exists(file)
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(file, Instant.now().toString())
        }
        return unclean
    }

    fun cleanExit() {
        runCatching { Files.deleteIfExists(file) }
    }
}
