package autopost.core.domain

import java.net.URI
import java.time.Duration
import java.time.Instant

enum class SourceKind { CHANNEL, WEBSITE, FEED }

sealed interface SourceProblem {
    data object NotAWebAddress : SourceProblem

    data object HasPassword : SourceProblem

    /** Quora, Reddit, Facebook and X are never read by script (CLAUDE.md guardrail 6). */
    data class NeverRead(val host: String) : SourceProblem

    /** An IP address, "localhost" or a network-only name: never a listed shop. */
    data object NotPublic : SourceProblem
}

/** Which web addresses may be listed as product sources. Checks touch only listed sources (PLAN.md Sprint 5). */
object SourcePolicy {
    /** The same list as the Python helper's, which checks it again on every fetch and every redirect. */
    val NEVER_READ: List<String> = listOf(
        "quora.com", "quoracdn.net", "reddit.com", "redd.it", "redditmedia.com", "redditstatic.com", "facebook.com", "fb.com", "fb.me",
        "fb.watch", "m.me", "fbcdn.net", "x.com", "twitter.com", "twimg.com", "t.co", "instagram.com", "threads.net",
    )
    private val localSuffixes = listOf(".localhost", ".local", ".internal")
    private val ipLiteral = Regex("""^(\d{1,3}(\.\d{1,3}){3}|\[.*]|[0-9a-f:]*:[0-9a-f:]*)$""")

    /** The lower-case host of a listable address, or why it cannot be listed. */
    fun hostOf(address: String): Outcome<String, SourceProblem> {
        val uri = runCatching { URI(address.trim()) }.getOrNull()
        // A trailing dot ("reddit.com.") names the same host, so it is removed before any comparison.
        val host = uri?.host?.lowercase()?.trimEnd('.')
        return when {
            uri == null || host.isNullOrEmpty() || uri.scheme?.lowercase() !in listOf("http", "https") ->
                Outcome.Err(SourceProblem.NotAWebAddress)
            uri.userInfo != null -> Outcome.Err(SourceProblem.HasPassword)
            ipLiteral.matches(host) ||
                host == "localhost" ||
                localSuffixes.any {
                    host.endsWith(it)
                } -> Outcome.Err(SourceProblem.NotPublic)
            NEVER_READ.any { host == it || host.endsWith(".$it") } -> Outcome.Err(SourceProblem.NeverRead(host))
            else -> Outcome.Ok(host)
        }
    }
}

/** Every listed source is checked once every [INTERVAL], spread evenly so they do not all load at once. */
object CheckSchedule {
    val INTERVAL: Duration = Duration.ofHours(2)
    const val MAX_SITES_AT_ONCE = 4
    val GAP_PER_SITE: Duration = Duration.ofSeconds(2)

    /** Where source number [index] of [count] sits inside each two-hour window. */
    fun offset(index: Int, count: Int): Duration {
        require(count > 0 && index in 0 until count) { "index $index of $count" }
        return Duration.ofMillis(INTERVAL.toMillis() * index / count)
    }

    /** The first moment at or after [now] that is [offset] into a two-hour window (windows start at the epoch). */
    fun nextRun(now: Instant, offset: Duration): Instant {
        val interval = INTERVAL.toMillis()
        val into = Math.floorMod(now.toEpochMilli() - offset.toMillis(), interval)
        return if (into == 0L) now else now.plusMillis(interval - into)
    }
}
