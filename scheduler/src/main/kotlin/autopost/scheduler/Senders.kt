package autopost.scheduler

import autopost.core.data.DestinationView
import autopost.core.data.Post
import autopost.core.data.PostRepository
import autopost.core.data.SendLogEntry
import autopost.core.domain.SendAction
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

/** What the sender knows about a chat just before a send (membership, rights, slow mode). */
data class ChatFacts(val isMember: Boolean, val canSend: Boolean, val slowModeUntil: Instant?, val canSendPhotos: Boolean = canSend)

sealed interface SendOutcome {
    data object Sent : SendOutcome

    /** No answer came: the post is checked in the chat before anything else, never sent again blindly (guardrail 13). */
    data object NoAnswer : SendOutcome

    /** Telegram refused the send; [action] says what happens next (the error table, guardrail 3). */
    data class Refused(val action: SendAction, val detail: String) : SendOutcome
}

/** Sends a filled post: [DryRunSender] for dry run, [TelegramSender] for a live destination (Sprint 11). */
interface Sender {
    /** "DRY_RUN" or "LIVE", as the send log records it. */
    val mode: String

    /** Null when the account's Telegram session is not connected: the post is held, nothing is guessed. */
    suspend fun chatFacts(post: Post, destination: DestinationView): ChatFacts?

    /** [typing] shows "typing…" for a few seconds first, when the destination's rules ask for it. */
    suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?, typing: Boolean): SendOutcome

    /** After a crash or a time-out: did this post reach the chat? Null when the sender cannot tell yet. */
    suspend fun confirm(post: Post, destination: DestinationView): Boolean?
}

/**
 * Sends nothing. It writes "would send" with the exact words and image to the send log, so the owner sees what a live
 * send would have done (PLAN.md Sprint 10, guardrail 12: new installs, accounts and destinations start in dry run).
 */
class DryRunSender(private val posts: PostRepository, private val clock: Clock, private val log: (String) -> Unit = {}) : Sender {
    override val mode: String = MODE

    override suspend fun chatFacts(post: Post, destination: DestinationView): ChatFacts =
        ChatFacts(destination.isMember, canSend = true, slowModeUntil = null)

    override suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?, typing: Boolean): SendOutcome {
        posts.logSend(SendLogEntry(post.id, clock.instant(), MODE, text, image?.toString(), sha256(image)))
        log(
            "Dry run: would send post ${post.id} to destination ${destination.id} (${text.length} characters${image?.let {
                ", with an image"
            }.orEmpty()})",
        )
        return SendOutcome.Sent
    }

    /** In dry run the send log is the chat: a post is there if its "would send" line is. */
    override suspend fun confirm(post: Post, destination: DestinationView): Boolean = posts.sendLog(post.id).any { it.mode == MODE }

    companion object {
        const val MODE: String = "DRY_RUN"
    }
}

/** Each post goes to the sender its own dry-run mark names, fixed when it was filled; a dry-run post never reaches Telegram. */
class RoutingSender(private val dryRun: Sender, private val live: Sender) : Sender {
    override val mode: String = "ROUTED"

    private fun of(post: Post) = if (post.dryRun) dryRun else live

    override suspend fun chatFacts(post: Post, destination: DestinationView) = of(post).chatFacts(post, destination)

    override suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?, typing: Boolean) =
        of(post).send(post, destination, text, image, typing)

    override suspend fun confirm(post: Post, destination: DestinationView) = of(post).confirm(post, destination)
}

internal fun sha256(image: Path?): String? = image?.takeIf { Files.isRegularFile(it) }?.let { file ->
    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }
}
