package autopost.scheduler

import autopost.core.data.DestinationView
import autopost.core.data.Post
import autopost.core.data.PostRepository
import autopost.core.data.SendLogEntry
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

/** What the sender knows about a chat just before a send (membership, rights, slow mode). */
data class ChatFacts(val isMember: Boolean, val canSend: Boolean, val slowModeUntil: Instant?)

sealed interface SendOutcome {
    data object Sent : SendOutcome

    /** The send failed. The post is held for a person; nothing retries blindly. */
    data class Failed(val reason: String) : SendOutcome
}

/** Sends a filled post. Sprint 10 has only [DryRunSender]; live Telegram sending is Sprint 11. */
interface Sender {
    /** "DRY_RUN" or "LIVE", as the send log records it. */
    val mode: String

    suspend fun chatFacts(destination: DestinationView): ChatFacts

    suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?): SendOutcome

    /** After a crash or a time-out: did this post reach the chat? Null when the sender cannot tell yet. */
    suspend fun confirm(post: Post, destination: DestinationView): Boolean?
}

/**
 * Sends nothing. It writes "would send" with the exact words and image to the send log, so the owner sees what a live
 * send would have done (PLAN.md Sprint 10, guardrail 12: new installs, accounts and destinations start in dry run).
 */
class DryRunSender(private val posts: PostRepository, private val clock: Clock, private val log: (String) -> Unit = {}) : Sender {
    override val mode: String = MODE

    override suspend fun chatFacts(destination: DestinationView): ChatFacts =
        ChatFacts(destination.isMember, canSend = true, slowModeUntil = null)

    override suspend fun send(post: Post, destination: DestinationView, text: String, image: Path?): SendOutcome {
        val sha = image?.takeIf { Files.isRegularFile(it) }?.let { file ->
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }
        }
        posts.logSend(SendLogEntry(post.id, clock.instant(), MODE, text, image?.toString(), sha))
        log(
            "Dry run: would send post ${post.id} to destination ${destination.id} (${text.length} characters${image?.let {
                ", with an image"
            }.orEmpty()})",
        )
        return SendOutcome.Sent
    }

    /** In dry run the send log is the chat: a post is there if its "would send" line is. */
    override suspend fun confirm(post: Post, destination: DestinationView): Boolean = posts.sendLog(post.id).isNotEmpty()

    companion object {
        const val MODE: String = "DRY_RUN"
    }
}
