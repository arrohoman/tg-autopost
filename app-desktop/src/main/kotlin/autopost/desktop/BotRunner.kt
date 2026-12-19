package autopost.desktop

import autopost.approvalbot.ApprovalBot
import autopost.approvalbot.BotPlaces
import autopost.approvalbot.BotStatus
import autopost.approvalbot.BotStores
import autopost.approvalbot.HttpBotApi
import autopost.core.domain.BuildProfile
import autopost.core.domain.Outcome
import autopost.core.domain.PairingCodes
import autopost.core.logging.LogChannel
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs the approval bot while a token is saved (PLAN.md Sprint 9). The token lives only in the secret store and is read
 * for each call; saving a new one restarts the bot and keeps every pairing. Dev builds talk to Telegram's test
 * environment, so they need a bot made there.
 */
class BotRunner(private val services: AppServices, approvals: Approvals, profile: BuildProfile) {
    private val log = services.logs.logger(LogChannel.APP, "approval-bot")
    private val codes = PairingCodes()
    private val api = HttpBotApi(token = ::token, io = services.io, testEnvironment = profile == BuildProfile.DEV)
    private val bot = ApprovalBot(
        api,
        BotStores(
            services.bot,
            services.team,
            services.readyPosts,
            BotPlaces(services.destinations, services.accounts, services.health, services.products),
            services.settings,
            services.audit,
        ),
        approvals.readyPosts,
        codes,
        services.clock,
        log = { log.info(it) },
    )
    private var job: Job? = null
    private val _status = MutableStateFlow<BotStatus>(BotStatus.Off)

    /** Off when no token is saved; otherwise what the running bot reports. */
    val status: StateFlow<BotStatus> = _status.asStateFlow()

    fun hasToken(): Boolean = token() != null

    /**
     * Starts the bot when a token is saved. Safe to call again: the old loop is stopped and waited for first, so two
     * loops never poll at once.
     */
    @Synchronized
    fun restart() {
        val old = job
        job = services.scope.launch {
            old?.cancelAndJoin()
            if (!hasToken()) {
                _status.value = BotStatus.Off
                return@launch
            }
            launch { bot.status.collect { _status.value = it } }
            bot.run()
        }
    }

    /** Why a token was not saved. */
    enum class TokenSave { SAVED, NOT_A_TOKEN, FAILED }

    /** Saves a new token (only one that looks like a bot token) and restarts the bot; every pairing stays. */
    fun saveToken(value: String, actor: String): TokenSave {
        val typed = value.trim()
        if (!TOKEN.matches(typed)) return TokenSave.NOT_A_TOKEN
        val ok = services.secrets.put(SecretName.APPROVAL_BOT_TOKEN, Secret.of(typed)) is Outcome.Ok
        if (ok) services.audit.append(actor, "bot.token_saved", "approval-bot")
        restart()
        return if (ok) TokenSave.SAVED else TokenSave.FAILED
    }

    fun removeToken(actor: String) {
        if (services.secrets.delete(
                SecretName.APPROVAL_BOT_TOKEN,
            ) is Outcome.Ok
        ) {
            services.audit.append(actor, "bot.token_removed", "approval-bot")
        }
        restart()
    }

    /** Unpairs a person and forgets anything they had in progress with the bot (an edit). */
    fun unpair(personId: String, actor: String) {
        val pairing = services.bot.byPerson(personId)
        if (services.bot.unpair(personId, actor) && pairing != null) bot.forget(pairing.telegramUserId)
    }

    /** A 6-digit code for [personId], good for 10 minutes. Only the owner calls this, from Settings. */
    fun pairingCode(personId: String): String = bot.pairingCode(personId)

    /** Sends [text] to the owner through the bot, if a token is saved and the owner is paired. Never blocks the caller. */
    fun alertOwner(text: String) {
        if (!hasToken()) return
        services.scope.launch { runCatching { bot.alertOwner(text) } }
    }

    private companion object {
        /** A bot token: the bot's number, a colon, then at least 30 letters, digits, dashes or underscores. */
        val TOKEN = Regex("[0-9]{5,15}:[A-Za-z0-9_-]{30,64}")
    }

    private fun token(): Secret? = (services.secrets.get(SecretName.APPROVAL_BOT_TOKEN) as? Outcome.Ok)?.value
}
