package autopost.desktop

import autopost.core.data.AdminRequestDraft
import autopost.core.data.AdminRequestRecord
import autopost.core.data.AdminRequestSent
import autopost.core.data.JoinAttempt
import autopost.core.data.NewDestinationDefaults
import autopost.core.data.SentAdminRequest
import autopost.core.domain.Action
import autopost.core.domain.AdminRequestGate
import autopost.core.domain.FoundGroup
import autopost.core.domain.FoundGroups
import autopost.core.domain.HealthEventType
import autopost.core.domain.JoinGate
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.SearchBotReplies
import autopost.core.domain.SearchFilter
import autopost.core.domain.SearchSource
import autopost.core.domain.SendAction
import autopost.core.domain.SendErrors
import autopost.core.domain.TeamPermissions
import autopost.telegram.AdminSend
import autopost.telegram.BotPage
import autopost.telegram.GroupFinder
import autopost.telegram.SearchError
import autopost.telegram.TelegramGroupSearch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Why a press on the Find groups page did nothing. */
sealed interface FindProblem {
    data object NotAllowed : FindProblem

    data object NotSignedIn : FindProblem

    data object AccountPaused : FindProblem

    /** Telegram asked this account to wait: nothing goes from it before [until] (guardrail 3). */
    data class Waiting(val until: Instant) : FindProblem

    /** The group belongs to, or was asked to join by, another account. It never moves (guardrail 4). */
    data class OtherAccount(val accountId: Long) : FindProblem

    data class Limit(val gate: JoinGate) : FindProblem

    data class Search(val error: SearchError) : FindProblem

    /** This search bot is off in Settings, or its terms were never checked. */
    data object BotOff : FindProblem

    /** This build does not send messages for real (only a release build does, guardrail 12). */
    data object DryRunBuild : FindProblem
}

/** What one search press found, and the bot pages it can ask for more from. */
data class FindResult(val groups: List<FoundGroup>, val pages: List<BotPage>, val problems: List<FindProblem>)

/** A search bot's switch: on only with the date its terms were checked (PLAN.md Sprint 12). */
data class SearchBotSetting(val source: SearchSource, val on: Boolean, val termsChecked: LocalDate?) {
    val usable: Boolean get() = on && termsChecked != null
}

/** What the admin request card shows for one group. */
data class AdminRequestView(val gate: AdminRequestGate?, val sent: List<SentAdminRequest>, val draft: AdminRequestDraft?)

/**
 * The Find groups page and the admin request card (PLAN.md Sprint 12, CLAUDE.md guardrail 5). Every call is one press by
 * a person whose role allows finding groups: one search (one message to each search bot ticked), one join, one request.
 * Nothing here runs by itself, and a joined group is never a target until a permission record is on file. A flood wait
 * from any press makes the whole account wait, the scheduler included, and no press goes from it until the wait is over.
 * [finderFor] gives an account's Telegram side (a seam for tests); null when it is not signed in.
 */
class GroupSearchService(
    private val services: AppServices,
    private val telegram: TelegramService,
    private val person: () -> Person,
    private val finderFor: (accountId: Long) -> GroupFinder? = { id ->
        telegram.readySession(id)?.let { TelegramGroupSearch(it, services.clock) }
    },
    /** Whether a message to a person may go out for real: a release build only (guardrail 12). */
    private val buildMaySend: () -> Boolean = { false },
) {
    private val repo = services.groupSearch
    private val access = AccountAccess(services, telegram, person, finderFor) { mayUse() }
    private val log = services.logs.logger(autopost.core.logging.LogChannel.APP, "groupsearch")

    /** The search bots' switches (owner only to change). */
    val botSettings = SearchBotSettings(services, person)

    fun mayUse(): Boolean = TeamPermissions.allows(person(), Action.FIND_GROUPS, services.team.overrides())

    /** Signed-in accounts that are not paused: the only ones that search, join or ask. */
    fun usableAccounts(): List<Long> = telegram.cards.value.map { it.account.id }
        .filter { telegram.readySession(it) != null && !services.health.isPaused(it) }

    fun recent(filter: SearchFilter): List<FoundGroup> = repo.recent().filter { filter.matches(it) }

    fun joinGate(accountId: Long): JoinGate = repo.joinGate(accountId, services.appSettings.read().joinsPerDay)

    fun lastTry(chatId: Long) = repo.lastJoinTry(chatId)

    fun ownerOf(chatId: Long): Long? = services.destinations.ownerOf(chatId)

    /**
     * One search press: TDLib's search for the keywords (and a direct lookup when they are an @name or a t.me link), and
     * one message to each search bot ticked. At most [FoundGroups.PAGE] names from each answer are looked up; each is
     * looked up again through Telegram unless it was looked up within 7 days.
     */
    suspend fun search(accountId: Long, filter: SearchFilter): Outcome<FindResult, FindProblem> = withContext(services.io) {
        val tg = access.finder(accountId) ?: return@withContext Outcome.Err(access.problemFor(accountId))
        val press = Press(tg)
        val keywords = filter.keywords.trim()
        if (keywords.isNotEmpty()) {
            SearchBotReplies.usernameOf(keywords)?.takeIf { '@' in keywords || "t.me" in keywords }
                ?.let { press.lookUp(it, SearchSource.DIRECT) }
            if (SearchSource.TELEGRAM in filter.sources) press.add(tg.search(keywords)) { press.found += it }
            val usable = usableBots()
            filter.sources.filter { it.isBot }.forEach { bot -> press.askBot(bot, keywords, usable) }
        }
        Outcome.Ok(finish(accountId, press, filter, "groups.searched"))
    }

    /** Presses a bot's next-page button once, and looks the new names up. */
    suspend fun more(accountId: Long, page: BotPage, filter: SearchFilter): Outcome<FindResult, FindProblem> = withContext(services.io) {
        val tg = access.finder(accountId) ?: return@withContext Outcome.Err(access.problemFor(accountId))
        if (page.bot !in usableBots()) return@withContext Outcome.Err(FindProblem.BotOff)
        val press = Press(tg)
        press.add(tg.moreFromBot(page)) { next ->
            press.pages += next
            next.usernames.take(FoundGroups.PAGE).forEach { press.lookUp(it, page.bot) }
        }
        Outcome.Ok(finish(accountId, press, filter, "groups.searched_more"))
    }

    /** Starts a search bot once for this account (sends /start). */
    suspend fun startBot(accountId: Long, bot: SearchSource): Outcome<Unit, FindProblem> = withContext(services.io) {
        val tg = access.finder(accountId) ?: return@withContext Outcome.Err(access.problemFor(accountId))
        if (bot !in usableBots()) return@withContext Outcome.Err(FindProblem.BotOff)
        when (val r = tg.startBot(bot)) {
            is Outcome.Ok -> Outcome.Ok(Unit).also {
                services.audit.append(person().id, "searchbot.started", "account:$accountId", bot.name)
                services.settings.set(ReadyKeys.botStarted(bot, accountId), "1", person().id)
            }
            is Outcome.Err -> Outcome.Err(access.searchProblem(accountId, r.error))
        }
    }

    /**
     * One join, pressed by a person, with [accountId] (guardrail 5): the day's limit, the 10-minute gap and a flood stop
     * are checked first; a group another account keeps or asked to join is refused (guardrail 4). Every try is recorded.
     */
    suspend fun join(accountId: Long, group: FoundGroup): Outcome<JoinOutcome, FindProblem> =
        pressLock.withLock { withContext(services.io) { joinLocked(accountId, group) } }

    private suspend fun joinLocked(accountId: Long, group: FoundGroup): Outcome<JoinOutcome, FindProblem> {
        val tg = access.finder(accountId)
        val refusal = joinRefusal(accountId, group.chatId, tg)
        if (refusal != null || tg == null) return Outcome.Err(refusal ?: access.problemFor(accountId))
        val result = when (val r = tg.join(group.chatId)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> return Outcome.Err(access.searchProblem(accountId, r.error))
        }
        val defaults = NewDestinationDefaults(services.appSettings.read().newDestinationRules, newDestinationZone(services))
        repo.recordJoin(accountId, group, JoinAttempt(result.outcome, result.detail, result.floodSeconds), person().id, defaults)
        if (result.outcome == JoinOutcome.FLOOD_WAIT) access.waitAccount(accountId, result.floodSeconds)
        log.info("Join by account $accountId: ${result.outcome}")
        return Outcome.Ok(result.outcome)
    }

    /** Why this account may not join this group now: another account's group (guardrail 4), or the limits (guardrail 5). */
    private fun joinRefusal(accountId: Long, chatId: Long, tg: GroupFinder?): FindProblem? {
        val other = otherAccount(accountId, chatId)
        val gate = if (tg == null) null else joinGate(accountId)
        return when {
            other != null -> FindProblem.OtherAccount(other)
            tg == null -> access.problemFor(accountId)
            gate != JoinGate.Allowed -> FindProblem.Limit(checkNotNull(gate))
            else -> null
        }
    }

    fun adminRequest(communityId: Long): AdminRequestView? {
        val group = services.destinations.byId(communityId) ?: return null
        return AdminRequestView(
            repo.adminRequestGate(communityId, services.health.isPaused(group.accountId)),
            repo.adminRequests(communityId),
            repo.draft(communityId),
        )
    }

    fun saveDraft(communityId: Long, draft: AdminRequestDraft): Boolean {
        if (!mayUse()) return false
        repo.saveDraft(communityId, draft)
        return true
    }

    /**
     * Sends one admin request, pressed by a person, from the account that keeps the group. The limits are checked first,
     * under the same lock as every other request. A message Telegram took, or may have taken, is always recorded, so it is
     * never sent twice. A flood wait makes the account wait; PEER_FLOOD pauses it (guardrail 3).
     */
    suspend fun sendAdminRequest(communityId: Long, adminUsername: String, text: String): Outcome<AdminRequestRecord, FindProblem> =
        pressLock.withLock { withContext(services.io) { sendLocked(communityId, adminUsername.trim().removePrefix("@"), text.trim()) } }

    private suspend fun sendLocked(communityId: Long, admin: String, text: String): Outcome<AdminRequestRecord, FindProblem> {
        if (!buildMaySend()) return Outcome.Err(FindProblem.DryRunBuild)
        val group = services.destinations.byId(communityId) ?: return Outcome.Err(FindProblem.Search(SearchError.NotFound))
        val tg = access.finder(group.accountId) ?: return Outcome.Err(access.problemFor(group.accountId))
        val gate = repo.adminRequestGate(communityId, accountPaused = false) ?: AdminRequestGate.NotAtThisStage
        val kind = (gate as? AdminRequestGate.Allowed)?.kind ?: return Outcome.Ok(AdminRequestRecord.Refused(gate))
        return when (val r = tg.sendAdminRequest(admin, text)) {
            is Outcome.Err -> Outcome.Err(access.searchProblem(group.accountId, r.error))
            is Outcome.Ok -> when (val sent = r.value) {
                is AdminSend.Failed -> Outcome.Err(access.failedSend(group.accountId, sent))
                // Sent, or perhaps sent: recorded either way, so it is never sent twice.
                else -> Outcome.Ok(repo.recordAdminRequest(communityId, AdminRequestSent(kind, admin, text), person().id))
            }
        }
    }

    /** A group another account keeps, or that another account joined or asked to join. */
    private fun otherAccount(accountId: Long, chatId: Long): Long? = ownerOf(chatId)?.takeIf { it != accountId }
        ?: lastTry(chatId)?.takeIf { it.accountId != accountId && it.outcome in KEPT_TRIES }?.accountId

    private fun usableBots(): Set<SearchSource> = botSettings.all().filter { it.usable }.map { it.source }.toSet()

    private fun finish(accountId: Long, press: Press, filter: SearchFilter, event: String): FindResult {
        press.problems.firstNotNullOfOrNull { (it as? FindProblem.Search)?.error as? SearchError.FloodWait }
            ?.let { access.waitAccount(accountId, it.seconds) }
        val kept = repo.keep(press.found.distinctBy { it.chatId })
        services.audit.append(person().id, event, "account:$accountId", "${kept.size} found; sources ${filter.sources}")
        return FindResult(kept.filter { filter.matches(it) }.take(FoundGroups.PAGE), press.pages, press.problems.distinct())
    }

    /** What one press gathers: groups found, bot pages, and problems. After a flood wait it asks nothing more (guardrail 3). */
    private inner class Press(private val tg: GroupFinder) {
        val found = mutableListOf<FoundGroup>()
        val pages = mutableListOf<BotPage>()
        val problems = mutableListOf<FindProblem>()

        private fun flooded() = problems.any { it is FindProblem.Search && it.error is SearchError.FloodWait }

        inline fun <T> add(r: Outcome<T, SearchError>, ok: (T) -> Unit) {
            when (r) {
                is Outcome.Ok -> ok(r.value)
                is Outcome.Err -> if (r.error != SearchError.NotFound) problems += FindProblem.Search(r.error)
            }
        }

        suspend fun askBot(bot: SearchSource, keywords: String, usable: Set<SearchSource>) {
            when {
                flooded() -> Unit
                bot !in usable -> problems += FindProblem.BotOff
                else -> add(tg.askBot(bot, keywords)) { page ->
                    pages += page
                    page.usernames.take(FoundGroups.PAGE).forEach { lookUp(it, bot) }
                }
            }
        }

        suspend fun lookUp(username: String, source: SearchSource) {
            if (flooded()) return
            val kept = repo.freshByUsername(username)
            if (kept != null) {
                found += kept.copy(sources = kept.sources + source)
            } else {
                add(tg.lookUp(username, source)) { g -> g?.let { found += it } }
            }
        }
    }

    private companion object {
        val KEPT_TRIES = setOf(JoinOutcome.JOINED, JoinOutcome.REQUESTED)

        /** One join or admin request at a time in the whole app, so two quick presses never both pass the limits (guardrail 5). */
        val pressLock = kotlinx.coroutines.sync.Mutex()
    }
}

/** The search bots' switches (PLAN.md Sprint 12): each on only by the owner, and only with the date its terms were checked. */
class SearchBotSettings(private val services: AppServices, private val person: () -> Person) {
    fun mayEdit(): Boolean = TeamPermissions.allows(person(), Action.EDIT_SETTINGS, services.team.overrides())

    fun all(): List<SearchBotSetting> = SearchSource.bots.map { s ->
        SearchBotSetting(
            s,
            on = services.settings.get(key(s, "on")) == "1",
            termsChecked = services.settings.get(key(s, "terms"))?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        )
    }

    /** Owner only. False when not allowed, or when switching on without a terms date. */
    fun save(setting: SearchBotSetting): Boolean {
        if (!mayEdit() || (setting.on && setting.termsChecked == null)) return false
        services.settings.set(key(setting.source, "on"), if (setting.on) "1" else "0", person().id)
        setting.termsChecked?.let { services.settings.set(key(setting.source, "terms"), it.toString(), person().id) }
        return true
    }

    private fun key(source: SearchSource, field: String) = "searchbot.${source.name.lowercase()}.$field"
}

/**
 * Whether an account may press anything now, and what Telegram's answers mean for it: a role without Find groups, a paused
 * account or one Telegram asked to wait gets no press (guardrail 3). A wait makes the whole account wait, the scheduler
 * too; PEER_FLOOD pauses the account.
 */
internal class AccountAccess(
    private val services: AppServices,
    private val telegram: TelegramService,
    private val person: () -> Person,
    private val finderFor: (accountId: Long) -> GroupFinder?,
    private val mayUse: () -> Boolean,
) {
    /** An account's Telegram side for one press, or null: not allowed, paused, waiting or not signed in. */
    fun finder(accountId: Long): GroupFinder? {
        if (!mayUse() || services.health.isPaused(accountId) || waitingUntil(accountId) != null) return null
        return finderFor(accountId)
    }

    fun problemFor(accountId: Long): FindProblem {
        val waiting = waitingUntil(accountId)
        return when {
            !mayUse() -> FindProblem.NotAllowed
            services.health.isPaused(accountId) -> FindProblem.AccountPaused
            waiting != null -> FindProblem.Waiting(waiting)
            else -> FindProblem.NotSignedIn
        }
    }

    /** Telegram asked to wait: the whole account waits in full, the scheduler too (guardrail 3). */
    fun waitAccount(accountId: Long, seconds: Long?) {
        val until = services.clock.instant().plusSeconds((seconds ?: DEFAULT_WAIT).coerceAtLeast(1))
        services.posts.waitAccount(accountId, until, person().id)
    }

    fun searchProblem(accountId: Long, error: SearchError): FindProblem {
        if (error is SearchError.FloodWait) waitAccount(accountId, error.seconds)
        return FindProblem.Search(error)
    }

    fun failedSend(accountId: Long, sent: AdminSend.Failed): FindProblem {
        when (val action = SendErrors.map(sent.code, sent.message)) {
            is SendAction.WaitAccount -> waitAccount(accountId, action.seconds)
            SendAction.PauseAccount -> telegram.recordWarning(accountId, HealthEventType.SPAM_LIMIT, sent.message)
            else -> Unit
        }
        return FindProblem.Search(SearchError.Telegram(sent.code, sent.message))
    }

    private fun waitingUntil(accountId: Long): Instant? =
        services.posts.accountWaitUntil(accountId)?.takeIf { it.isAfter(services.clock.instant()) }

    private companion object {
        const val DEFAULT_WAIT = 60L
    }
}

/** The zone new destinations start with: the one kept in settings, taken from the PC once (as the Groups page does). */
internal fun newDestinationZone(services: AppServices): ZoneId {
    services.settings.get(ZONE_SETTING)?.let { stored -> runCatching { ZoneId.of(stored) }.getOrNull()?.let { return it } }
    val captured = ZoneId.systemDefault()
    services.settings.set(ZONE_SETTING, captured.id, actor = "first-run")
    return captured
}

private const val ZONE_SETTING = "defaults.time_zone"
