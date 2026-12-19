package autopost.core.domain

/**
 * What a send's error means and what happens next (PLAN.md Sprint 11, CLAUDE.md guardrail 3). Every Telegram error maps
 * to exactly one action; an error not in the table holds the post and alerts the owner. Nothing ever retries past a
 * limit: a wait Telegram asks for is obeyed in full.
 */
sealed interface SendAction {
    /** FLOOD_WAIT_X (or "Too Many Requests: retry after X"): the whole account waits X seconds. Nothing was sent. */
    data class WaitAccount(val seconds: Long) : SendAction

    /** SLOWMODE_WAIT_X: this post waits X seconds in that group. Nothing was sent. */
    data class WaitPost(val seconds: Long) : SendAction

    /** PEER_FLOOD, a spam warning or a limit: the account is paused and the owner is pointed to @SpamBot. */
    data object PauseAccount : SendAction

    /** No right to write there any more, or banned: the group is paused; a person checks it. */
    data object PauseDestination : SendAction

    /** Photos are not allowed there: the post is held and a person decides whether to send the words alone. */
    data object HoldMediaForbidden : SendAction

    /** A network error: tried again, at most [SendErrors.NETWORK_TRIES] times in all, after checking the chat each time. */
    data object RetryNetwork : SendAction

    /** Anything else: the post is held and the owner is alerted. */
    data object HoldAndAlert : SendAction
}

object SendErrors {
    const val NETWORK_TRIES: Int = 3

    /** Waits before the 2nd and 3rd network try, in seconds. */
    val NETWORK_BACKOFF_SECONDS: List<Long> = listOf(5L, 30L)

    private val FLOOD = Regex("""FLOOD_WAIT_(\d+)""")
    private val SLOW = Regex("""SLOWMODE_WAIT_(\d+)""")
    private val RETRY_AFTER = Regex("""(?i)retry after (\d+)""")
    private val ACCOUNT =
        listOf("PEER_FLOOD", "USER_RESTRICTED", "USER_DEACTIVATED", "USER_DEACTIVATED_BAN", "AUTH_KEY_UNREGISTERED", "SESSION_REVOKED")
    private val GROUP = listOf(
        "CHAT_WRITE_FORBIDDEN", "Have no write access", "USER_BANNED_IN_CHANNEL", "CHANNEL_PRIVATE", "CHAT_RESTRICTED",
        "CHAT_ADMIN_REQUIRED", "USER_KICKED", "Chat not found", "CHANNEL_INVALID", "CHAT_GUEST_SEND_FORBIDDEN",
    )
    private val MEDIA = listOf("CHAT_SEND_MEDIA_FORBIDDEN", "CHAT_SEND_PHOTOS_FORBIDDEN", "Not enough rights to send photos")
    private val NETWORK = listOf("Timeout", "NETWORK", "Connection", "Request aborted")

    /**
     * The action for a TDLib error. Waits come first (a wait is never ignored), then the account, the group, media and
     * the network; everything else holds and alerts. A wait of zero or less is read as a short wait, never as "go now".
     */
    fun map(code: Int, message: String): SendAction {
        FLOOD.find(message)?.let { return SendAction.WaitAccount(seconds(it)) }
        SLOW.find(message)?.let { return SendAction.WaitPost(seconds(it)) }
        if (code == HTTP_TOO_MANY) return SendAction.WaitAccount(RETRY_AFTER.find(message)?.let(::seconds) ?: DEFAULT_WAIT)
        return when {
            ACCOUNT.any { message.contains(it, ignoreCase = true) } -> SendAction.PauseAccount
            GROUP.any { message.contains(it, ignoreCase = true) } -> SendAction.PauseDestination
            MEDIA.any { message.contains(it, ignoreCase = true) } -> SendAction.HoldMediaForbidden
            code >= HTTP_SERVER || NETWORK.any { message.contains(it, ignoreCase = true) } -> SendAction.RetryNetwork
            else -> SendAction.HoldAndAlert
        }
    }

    private fun seconds(m: MatchResult): Long = m.groupValues[1].toLongOrNull()?.coerceAtLeast(1) ?: DEFAULT_WAIT

    private const val HTTP_TOO_MANY = 429
    private const val HTTP_SERVER = 500
    private const val DEFAULT_WAIT = 60L
}

/**
 * Who may switch a destination live, and when a live send may really reach Telegram (guardrail 12). Only the owner
 * switches live, per destination. A release build sends for real unless `AUTOPOST_DRY_RUN=1`; a dev or CI build sends
 * only on Telegram's test environment, never to real Telegram.
 */
object LivePolicy {
    fun mayGoLive(profile: BuildProfile, environment: Map<String, String>, onTestDc: Boolean): Boolean = when (profile) {
        BuildProfile.RELEASE -> !DryRunPolicy.isForced(profile, environment)
        BuildProfile.DEV -> onTestDc && environment[DryRunPolicy.ENV_VAR]?.trim() != "1"
    }
}
