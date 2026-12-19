package autopost.core.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Where a found group came from (PLAN.md Sprint 12). Every result is looked up again through Telegram itself. */
enum class SearchSource(val botUsername: String?) {
    /** TDLib searchPublicChats. */
    TELEGRAM(null),

    /** A typed @username or t.me link, looked up directly. */
    DIRECT(null),
    SEMAGRAM("SemagramBot"),
    EN_SEARCH("en_SearchBot"),
    O_SEARCH("oSearchBot"),
    ;

    val isBot: Boolean get() = botUsername != null

    companion object {
        val bots: List<SearchSource> = entries.filter { it.isBot }
    }
}

/** A public group or channel, as Telegram reported it when it was looked up. */
data class FoundGroup(
    val chatId: Long,
    val title: String,
    val username: String?,
    val kind: CommunityKind,
    val members: Int?,
    val description: String,
    /** Joining sends a request an admin must accept. */
    val joinByRequest: Boolean,
    val sources: Set<SearchSource>,
    val lookedUpAt: Instant,
)

/** What a person asked for. Empty fields mean "any". */
data class SearchFilter(
    val keywords: String = "",
    /** Language codes such as "ru" or "ar". Only a script that names the language rules a group out (see [ScriptGuess]). */
    val languages: Set<String> = emptySet(),
    val kinds: Set<CommunityKind> = CommunityKind.entries.toSet(),
    val minMembers: Int? = null,
    val maxMembers: Int? = null,
    val sources: Set<SearchSource> = setOf(SearchSource.TELEGRAM),
) {
    fun matches(group: FoundGroup): Boolean {
        if (group.kind !in kinds) return false
        if (minMembers != null && (group.members ?: 0) < minMembers) return false
        if (maxMembers != null && group.members != null && group.members > maxMembers) return false
        if (languages.isEmpty()) return true
        val guessed = ScriptGuess.languagesOf(group.title + " " + group.description)
        return guessed == null || guessed.any { it in languages }
    }
}

/**
 * A cheap guess at a group's language from the letters it uses, on this PC (guardrail 10: nothing leaves the PC and
 * nothing is kept but the result on screen). Latin letters say nothing about the language, so they never rule a group out.
 */
object ScriptGuess {
    /** The languages a script points to, or null when it cannot tell. */
    fun languagesOf(text: String): Set<String>? {
        val counts = HashMap<Character.UnicodeScript, Int>()
        for (cp in text.codePoints()) {
            if (!Character.isLetter(cp)) continue
            val script = Character.UnicodeScript.of(cp)
            counts[script] = (counts[script] ?: 0) + 1
        }
        val top = counts.filterKeys { it != Character.UnicodeScript.LATIN && it != Character.UnicodeScript.COMMON }
            .maxByOrNull { it.value } ?: return null
        val latin = counts[Character.UnicodeScript.LATIN] ?: 0
        if (top.value < latin) return null
        return BY_SCRIPT[top.key]
    }

    private val BY_SCRIPT = mapOf(
        Character.UnicodeScript.CYRILLIC to setOf("ru"),
        Character.UnicodeScript.ARABIC to setOf("ar"),
        Character.UnicodeScript.HAN to setOf("zh"),
    )
}

/** How a join ended. */
enum class JoinOutcome {
    JOINED,

    /** The group takes join requests: an admin must accept. Shown as Requested. */
    REQUESTED,

    /** Telegram asked to wait: joining stops for the wait plus a day. */
    FLOOD_WAIT,

    /** CHANNELS_TOO_MUCH: the account is in too many groups. The app suggests leaving some; it never leaves by itself. */
    TOO_MANY_CHANNELS,
    FAILED,
}

/** Whether one more join may happen now, and if not, when. */
sealed interface JoinGate {
    data object Allowed : JoinGate

    /** The day's joins are used up. */
    data class DailyLimit(val nextAt: Instant) : JoinGate

    /** Less than [JoinLimits.GAP] since the last join. */
    data class TooSoon(val nextAt: Instant) : JoinGate

    /** A flood wait stopped joining for the wait plus a day. */
    data class Stopped(val until: Instant) : JoinGate
}

/**
 * Join limits (CLAUDE.md guardrail 5): one press per group, at most [MAX_PER_DAY] a day per account (a calendar day in
 * UTC, like groups per account per day), [GAP] apart, and a flood wait stops joining for the wait plus a day. Every try
 * counts, whether it joined, sent a request or failed, so failures never buy extra tries. These are ceilings: Settings can
 * only lower the daily number.
 */
object JoinLimits {
    const val MAX_PER_DAY: Int = Defaults.JOINS_PER_DAY
    val GAP: Duration = Duration.ofMinutes(10)
    val AFTER_FLOOD: Duration = Duration.ofDays(1)

    fun check(tries: List<Instant>, stoppedUntil: Instant?, perDay: Int, now: Instant): JoinGate {
        if (stoppedUntil != null && stoppedUntil.isAfter(now)) return JoinGate.Stopped(stoppedUntil)
        val last = tries.filter { !it.isAfter(now) }.maxOrNull()
        val limit = perDay.coerceIn(0, MAX_PER_DAY)
        val today = tries.count { it.utcDay() == now.utcDay() }
        if (today >= limit) return JoinGate.DailyLimit(nextUtcDay(now))
        if (last != null && Duration.between(last, now) < GAP) return JoinGate.TooSoon(last.plus(GAP))
        return JoinGate.Allowed
    }

    /** How long joining stops after Telegram asked to wait [seconds]: the wait in full, plus a day. */
    fun stopAfterFlood(seconds: Long, now: Instant): Instant = now.plusSeconds(seconds.coerceAtLeast(1)).plus(AFTER_FLOOD)

    /** What a join error means. */
    fun outcomeOf(message: String): JoinOutcome = when {
        message.contains("INVITE_REQUEST_SENT", ignoreCase = true) -> JoinOutcome.REQUESTED
        message.contains("CHANNELS_TOO_MUCH", ignoreCase = true) -> JoinOutcome.TOO_MANY_CHANNELS
        FLOOD.containsMatchIn(message) -> JoinOutcome.FLOOD_WAIT
        else -> JoinOutcome.FAILED
    }

    /** The wait in seconds in a flood error, or null. */
    fun floodSeconds(message: String): Long? = FLOOD.find(message)?.groupValues?.get(1)?.toLongOrNull()

    private val FLOOD = Regex("""(?i)(?:FLOOD_WAIT_|retry after\s*)(\d+)""")
}

/** First request or the one follow-up (guardrail 5). */
enum class AdminRequestKind { FIRST, FOLLOW_UP }

/** Whether a request to a group's admin may be sent now. */
sealed interface AdminRequestGate {
    data class Allowed(val kind: AdminRequestKind) : AdminRequestGate

    /** The first request and its one follow-up were both sent. The app never asks again. */
    data object AlreadyAsked : AdminRequestGate

    /** The follow-up waits [AdminRequests.FOLLOW_UP_AFTER] after the first request. */
    data class FollowUpAt(val at: Instant) : AdminRequestGate

    data class DailyLimit(val nextAt: Instant) : AdminRequestGate

    /** PEER_FLOOD stopped admin requests from this account until a person resumes the account. */
    data object StoppedByPeerFlood : AdminRequestGate

    /** The group said no, or already allows posting: there is nothing to ask. */
    data object NotAtThisStage : AdminRequestGate
}

/**
 * Admin requests (guardrail 5): one per group, one follow-up after 7 days, at most [MAX_PER_DAY] a day per account (a UTC
 * calendar day), and PEER_FLOOD stops them. Each is sent by a person pressing Send; nothing is sent in the background.
 */
object AdminRequests {
    const val MAX_PER_DAY: Int = 5
    val FOLLOW_UP_AFTER: Duration = Duration.ofDays(7)

    /** The stages a request may be sent from. A "no" (NOT_ALLOWED) is never asked again. */
    private val FIRST_FROM = setOf(CommunityStage.JOINED, CommunityStage.RULES_BAN_ADS)
    private val FOLLOW_UP_FROM = setOf(CommunityStage.PERMISSION_ASKED, CommunityStage.NO_REPLY)

    fun check(
        stage: CommunityStage,
        sentForGroup: Map<AdminRequestKind, Instant>,
        accountSentAt: List<Instant>,
        peerFloodStop: Boolean,
        now: Instant,
    ): AdminRequestGate {
        val kind = kindFor(stage, sentForGroup, now)
        return when {
            peerFloodStop -> AdminRequestGate.StoppedByPeerFlood
            kind !is AdminRequestGate.Allowed -> kind
            accountSentAt.count { it.utcDay() == now.utcDay() } >= MAX_PER_DAY -> AdminRequestGate.DailyLimit(nextUtcDay(now))
            else -> kind
        }
    }

    /** Which request this group may get next, before the account's own limits. */
    private fun kindFor(stage: CommunityStage, sent: Map<AdminRequestKind, Instant>, now: Instant): AdminRequestGate {
        val first = sent[AdminRequestKind.FIRST]
        return when {
            first == null && stage in FIRST_FROM -> AdminRequestGate.Allowed(AdminRequestKind.FIRST)
            first == null -> AdminRequestGate.NotAtThisStage
            AdminRequestKind.FOLLOW_UP in sent -> AdminRequestGate.AlreadyAsked
            stage !in FOLLOW_UP_FROM -> AdminRequestGate.NotAtThisStage
            now.isBefore(first.plus(FOLLOW_UP_AFTER)) -> AdminRequestGate.FollowUpAt(first.plus(FOLLOW_UP_AFTER))
            else -> AdminRequestGate.Allowed(AdminRequestKind.FOLLOW_UP)
        }
    }

    /** The stage a group moves to once a request is sent, or null when it is already there. */
    fun stageAfterSend(stage: CommunityStage): CommunityStage? =
        CommunityStage.PERMISSION_ASKED.takeIf { stage != CommunityStage.PERMISSION_ASKED }
}

/**
 * Reads a search bot's reply (PLAN.md Sprint 12): keeps only @usernames and t.me links to public chats, drops ads and
 * the bots' own links, and never keeps any other text. Each name is looked up again through Telegram before it is shown.
 */
object SearchBotReplies {
    private val LINK = Regex("""(?i)(?:https?://)?(?:t|telegram)\.me/(?:s/)?([A-Za-z][A-Za-z0-9_]{3,31})(?![A-Za-z0-9_/+])""")
    private val MENTION = Regex("""(?<![A-Za-z0-9_@/.])@([A-Za-z][A-Za-z0-9_]{3,31})(?![A-Za-z0-9_])""")
    private val AD_MARKERS = listOf("#ad", "#ads", "#реклама", "реклама", "sponsored", "advertis", "promo", "[ad]", "(ad)")
    private val RESERVED = setOf("joinchat", "addstickers", "share", "proxy", "socks", "addlist", "iv", "c", "s", "setlanguage")

    /** Lowercased usernames in the order they appear, without duplicates. */
    fun usernames(reply: String, entityUrls: List<String> = emptyList()): List<String> {
        val found = LinkedHashSet<String>()
        for (line in reply.lines()) {
            if (isAd(line)) continue
            LINK.findAll(line).forEach { found += it.groupValues[1].lowercase() }
            MENTION.findAll(line).forEach { found += it.groupValues[1].lowercase() }
        }
        entityUrls.forEach { url -> LINK.find(url)?.let { found += it.groupValues[1].lowercase() } }
        return found.filter { it !in RESERVED && !it.endsWith("bot") }
    }

    fun isAd(line: String): Boolean = AD_MARKERS.any { line.contains(it, ignoreCase = true) }

    /** A typed @name, a t.me link or a bare name, as a username; null when it is none of those. */
    fun usernameOf(typed: String): String? {
        val text = typed.trim()
        LINK.matchEntire(text)?.let { return it.groupValues[1].lowercase() }
        val bare = text.removePrefix("@")
        return if (Regex("[A-Za-z][A-Za-z0-9_]{3,31}").matches(bare)) bare.lowercase() else null
    }
}

/** Found groups are kept this long; older ones are looked up again (PLAN.md Sprint 12). */
object FoundGroups {
    val KEEP: Duration = Duration.ofDays(7)

    /** At most this many results get their details on screen at once. */
    const val PAGE: Int = 20

    fun isFresh(group: FoundGroup, now: Instant): Boolean = group.lookedUpAt.plus(KEEP).isAfter(now)

    /** Merges a new lookup into what was kept: the newest details, and every source that found it. */
    fun merge(kept: FoundGroup?, fresh: FoundGroup): FoundGroup = if (kept ==
        null
    ) {
        fresh
    } else {
        fresh.copy(sources = kept.sources + fresh.sources)
    }
}

private fun Instant.utcDay(): LocalDate = atZone(ZoneOffset.UTC).toLocalDate()

private fun nextUtcDay(now: Instant): Instant = now.utcDay().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
