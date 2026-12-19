package autopost.desktop

import autopost.core.data.DestinationRulesView
import autopost.core.data.DestinationView
import autopost.core.data.NewDestinationDefaults
import autopost.core.data.PermissionSaveError
import autopost.core.data.SyncReport
import autopost.core.domain.Action
import autopost.core.domain.ApprovalMode
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.DestinationResume
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionState
import autopost.core.domain.Person
import autopost.core.domain.RuleSet
import autopost.core.domain.RulesToSave
import autopost.core.domain.StageMove
import autopost.core.domain.TeamPermissions
import autopost.telegram.ChatsError
import autopost.telegram.joinedChats
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DateTimeException
import java.time.ZoneId

sealed interface RefreshProblem {
    data object NotSignedIn : RefreshProblem

    /** Telegram asked to wait this long. Nothing retries by itself (CLAUDE.md guardrail 3). */
    data class FloodWait(val seconds: Int) : RefreshProblem

    data class Telegram(val message: String) : RefreshProblem
}

/**
 * The Communities screen's side: reads an account's groups on one press, keeps destinations, permission records,
 * stages, pauses and rules, and pauses every destination whose permission review date has passed.
 */
/** What the Go live switch did. */
enum class LiveSwitch { Done, NotFound, OwnerOnly, BuildIsDryRun, NeedsPermission }

/** What saving a destination's rules did. */
sealed interface RulesSave {
    data class Saved(val saved: RulesToSave) : RulesSave

    /** The rules ask to turn on auto-approve, which only the owner can do. Nothing was saved. */
    data object AutoApproveOwnerOnly : RulesSave

    data object NotFound : RulesSave
}

@Suppress("TooManyFunctions") // One function per action the screen offers.
class CommunityService(
    private val services: AppServices,
    private val telegram: TelegramService,
    /** The person using the app now: every change is logged under them (Sprint 8). */
    private val person: () -> Person = { Person.owner() },
    /** Whether this build may send for real at all ([LiveGate], guardrail 12). */
    private val buildMayGoLive: () -> Boolean = { false },
) {
    private val repo = services.destinations
    private val log = services.logs.logger(autopost.core.logging.LogChannel.APP, "communities")
    private val _destinations = MutableStateFlow(repo.list())
    val destinations: StateFlow<List<DestinationView>> = _destinations.asStateFlow()

    /** Reads the account's groups and channels from Telegram once, and brings the list in line. */
    suspend fun refresh(accountId: Long): Outcome<SyncReport, RefreshProblem> = withContext(services.io) {
        val session = telegram.readySession(accountId) ?: return@withContext Outcome.Err(RefreshProblem.NotSignedIn)
        val knownBasic = repo.list(accountId).filter { it.kind == CommunityKind.BASIC_GROUP }.map { it.chatId }
        when (val read = session.joinedChats(knownBasic)) {
            is Outcome.Err -> Outcome.Err(problemOf(read.error)).also {
                log.warn("Group list not read for account $accountId: ${read.error}")
            }
            is Outcome.Ok -> {
                val report = repo.sync(
                    accountId,
                    read.value.chats,
                    read.value.complete,
                    NewDestinationDefaults(services.appSettings.read().newDestinationRules, defaultZone()),
                    actor(),
                )
                refreshList()
                Outcome.Ok(report)
            }
        }
    }

    /** Pauses destinations past their review date now, then once an hour while the app runs. */
    fun watchReviewDates() {
        services.scope.launch {
            while (isActive) {
                val paused = repo.pauseReviewsDue(actor = "app")
                if (paused > 0) {
                    log.info("$paused destinations paused: permission review date passed")
                    refreshList()
                }
                delay(REVIEW_CHECK_MS)
            }
        }
    }

    fun recordPermission(id: Long, record: PermissionRecord): Outcome<Unit, PermissionSaveError> =
        repo.recordPermission(id, record, actor()).also { refreshList() }

    fun latestPermission(id: Long): PermissionRecord? = repo.latestPermission(id)

    fun setStage(id: Long, stage: CommunityStage): StageMove = repo.setStage(id, stage, actor()).also { refreshList() }

    fun pause(id: Long) = repo.pause(id, actor()).also { refreshList() }

    fun resume(id: Long): DestinationResume = repo.resume(id, actor()).also { refreshList() }

    fun rules(id: Long): DestinationRulesView? = repo.rules(id)

    /** Auto-approve is the owner's alone, per destination (guardrail 8): anyone else gets null and nothing is saved. */
    /**
     * Saves a destination's own rules. Turning on auto-approve is the owner's alone (guardrail 8); anyone allowed to manage
     * destinations may still change other rules where the owner already turned it on.
     */
    fun saveRules(id: Long, own: RuleSet): RulesSave {
        val current = repo.rules(id) ?: return RulesSave.NotFound
        if (!mayUse(own) && current.own.approvalMode != ApprovalMode.AUTO_FROM_TEMPLATES) return RulesSave.AutoApproveOwnerOnly
        val saved = repo.saveOwnRules(id, own, actor()) ?: return RulesSave.NotFound
        refreshList()
        return RulesSave.Saved(saved)
    }

    fun presets(): Map<String, RuleSet> = repo.presets()

    fun savePreset(name: String, rules: RuleSet): RulesToSave? = if (mayUse(rules)) repo.savePreset(name, rules, actor()) else null

    fun usePreset(id: Long, name: String?, clearOwn: Boolean): Boolean {
        val preset = name?.let { presets()[it] } ?: RuleSet()
        if (!mayUse(preset)) return false
        repo.usePreset(id, name, clearOwn, actor())
        refreshList()
        return true
    }

    /** Only someone who may turn on auto-approve can save rules that ask for it. */
    fun mayUse(rules: RuleSet): Boolean = rules.approvalMode != ApprovalMode.AUTO_FROM_TEMPLATES ||
        TeamPermissions.allows(person(), Action.AUTO_APPROVE, services.team.overrides())

    private fun actor(): String = person().id

    /** Only the owner sees the Go live switch (guardrail 12: only the owner switches a destination live). */
    fun maySwitchLive(): Boolean = TeamPermissions.allows(person(), Action.SWITCH_LIVE, services.team.overrides())

    /**
     * Switches a destination live or back to dry run. Going live needs the owner, a build allowed to send for real, the
     * Posting stage and a valid permission record (guardrails 1 and 12). Back to dry run is always allowed to the owner.
     */
    fun setLive(id: Long, live: Boolean): LiveSwitch {
        val d = repo.byId(id) ?: return LiveSwitch.NotFound
        val refusal = when {
            !maySwitchLive() -> LiveSwitch.OwnerOnly
            !live -> null
            !buildMayGoLive() -> LiveSwitch.BuildIsDryRun
            d.stage != CommunityStage.POSTING || d.permission !is PermissionState.Valid -> LiveSwitch.NeedsPermission
            else -> null
        }
        if (refusal != null) return refusal
        repo.setLive(id, live, actor())
        refreshList()
        return LiveSwitch.Done
    }

    /** False when [zone] is not a time zone name such as Asia/Dhaka. */
    fun setTimeZone(id: Long, zone: String): Boolean {
        val parsed = parseZone(zone) ?: return false
        repo.setTimeZone(id, parsed, actor())
        refreshList()
        return true
    }

    /**
     * The time zone new destinations start with. Taken from the PC once, when the first group arrives, and kept as a
     * setting from then on; each destination can then be set to its own zone. Logic never reads the PC's zone again.
     */
    fun defaultZone(): ZoneId {
        services.settings.get(ZONE_SETTING)?.let { stored -> parseZone(stored)?.let { return it } }
        val captured = ZoneId.systemDefault()
        services.settings.set(ZONE_SETTING, captured.id, actor = "first-run")
        return captured
    }

    /** Reads the list again, after a change made elsewhere (an admin request moved a group's stage). */
    fun reload() = refreshList()

    private fun refreshList() {
        _destinations.value = repo.list()
    }

    private fun problemOf(error: ChatsError): RefreshProblem = when (error) {
        ChatsError.NotSignedIn -> RefreshProblem.NotSignedIn
        is ChatsError.FloodWait -> RefreshProblem.FloodWait(error.seconds)
        is ChatsError.Telegram -> RefreshProblem.Telegram(error.message)
    }

    private fun parseZone(text: String): ZoneId? = try {
        ZoneId.of(text.trim())
    } catch (_: DateTimeException) {
        null
    }

    private companion object {
        const val ZONE_SETTING = "defaults.time_zone"
        const val REVIEW_CHECK_MS = 60L * 60 * 1000
    }
}
