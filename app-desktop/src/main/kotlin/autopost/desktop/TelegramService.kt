package autopost.desktop

import autopost.core.data.AccountCard
import autopost.core.data.AccountHealthRepository
import autopost.core.data.AccountLimitReached
import autopost.core.data.AccountRecord
import autopost.core.data.AccountRepository
import autopost.core.data.LinkResult
import autopost.core.data.ResumeResult
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.AccountStatus
import autopost.core.domain.BuildProfile
import autopost.core.domain.HealthEventType
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.domain.PauseTransitions
import autopost.core.domain.PreviewRules
import autopost.core.domain.SignInStep
import autopost.core.domain.TelegramEnvironment
import autopost.core.domain.flatMap
import autopost.core.domain.getOrNull
import autopost.core.domain.map
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.SecretName
import autopost.core.secrets.SecretStore
import autopost.core.secrets.getOrCreate
import autopost.core.secrets.randomKeySecret
import autopost.telegram.AccountFolder
import autopost.telegram.DeviceInfo
import autopost.telegram.NativeTdJson
import autopost.telegram.TdJsonEngine
import autopost.telegram.TdJsonRuntime
import autopost.telegram.TdLoadError
import autopost.telegram.TdlibConfig
import autopost.telegram.TelegramSignIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Why a sign-in could not start. */
sealed interface SignInStartProblem {
    data object NoApiKeys : SignInStartProblem

    data class TdlibMissing(val reason: String) : SignInStartProblem

    data object SecretStoreFailed : SignInStartProblem

    /** The account was removed. It never signs in again; add a new one. */
    data object AccountRemoved : SignInStartProblem
}

/**
 * The app's Telegram side: one TDLib client per account, each with its own folder and DPAPI-protected
 * database key. Dev builds always use Telegram's test DC (guardrail 12).
 */
@Suppress("TooManyFunctions") // One function per action on an account or its session.
class TelegramService(
    private val profile: BuildProfile,
    private val telegramRoot: Path,
    services: AppServices,
    private val appVersion: String,
    private val loadEngine: () -> Outcome<TdJsonEngine, TdLoadError> = ::loadBundledTdjson,
    private val logoutWaitMs: Long = LOGOUT_WAIT_MS,
) : AutoCloseable {
    private val secrets: SecretStore = services.secrets

    /** The Telegram api_id and api_hash, kept in the secret store. */
    val apiKeys: TelegramApiKeys = TelegramApiKeys(services.secrets)
    private val accounts: AccountRepository = services.accounts
    private val health: AccountHealthRepository = services.health
    private val logs: Logs = services.logs
    private val scope: CoroutineScope = services.scope
    private val log = logs.logger(LogChannel.TDLIB, "telegram")
    private var runtime: TdJsonRuntime? = null
    private val sessions = ConcurrentHashMap<Long, TelegramSignIn>()
    private val removing: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val signInLock = ReentrantLock()
    private val refreshLock = ReentrantLock()
    private val remover = AccountRemover(
        services,
        telegramRoot,
        object : SessionAccess {
            override fun live(accountId: Long): TelegramSignIn? = sessions[accountId]

            override fun open(accountId: Long): Outcome<TelegramSignIn, SignInStartProblem> = openSession(accountId, forRemoval = true)

            // Under the sign-in lock, so a sign-in that has passed its check cannot overlap the start of a removal.
            override fun beginRemoval(accountId: Long): Boolean = signInLock.withLock { removing.add(accountId) }

            override fun endRemoval(accountId: Long) {
                removing.remove(accountId)
            }
        },
        logoutWaitMs,
        ::refresh,
    )
    private val _cards = MutableStateFlow(health.cards())

    /** What the account cards show: status, health, groups, posts today and the last warning. */
    val cards: StateFlow<List<AccountCard>> = _cards.asStateFlow()

    /** The same accounts without their cards. Always in step with [cards]: both come from one snapshot. */
    val accountList: Flow<List<AccountRecord>> = cards.map { list -> list.map { it.account } }

    val usesTestDc: Boolean get() = TelegramEnvironment.useTestDc(profile, wantsTestDc = false)

    fun addAccount(): Outcome<AccountRecord, AccountLimitReached> {
        val label = "Account ${accounts.all().size + 1}"
        return accounts.add(label, LOCAL_USER) { id -> AccountFolder.forAccount(telegramRoot, id).root.toString() }
            .also { refresh() }
    }

    fun pauseAccount(accountId: Long) {
        health.pause(accountId, PauseReason.OWNER, LOCAL_USER)
        refresh()
    }

    /** Only a person resumes an account, and not while its health score is below the pause line. */
    fun resumeAccount(accountId: Long): ResumeResult = health.resume(accountId, LOCAL_USER).also { refresh() }

    /** Records a warning (a limit, a removal, an admin deletion). It may pause the account. */
    fun recordWarning(accountId: Long, type: HealthEventType, detail: String) {
        health.record(accountId, type, detail, actor = "telegram")
        refresh()
    }

    /**
     * Signs the account out on Telegram, closes its client, deletes its folder and its database key, and marks it
     * removed. See [AccountRemover] for what happens when it cannot be signed out.
     */
    suspend fun removeAccount(accountId: Long, allowWithoutLogout: Boolean = false): RemoveResult =
        remover.remove(accountId, allowWithoutLogout)

    /** Removes every account, for uninstalling. Goes on past a failure; the result says what happened to each. */
    suspend fun removeAllAccounts(allowWithoutLogout: Boolean): Map<Long, RemoveResult> = remover.removeAll(allowWithoutLogout)

    /** The account's live, signed-in session, if it has one. Never starts a client. */
    /** The strictest caption limit TDLib reported for any open account, or Telegram's usual limit when none has. */
    fun captionLimit(): Int = sessions.values.mapNotNull { it.captionLimit.value }.minOrNull() ?: PreviewRules.TELEGRAM_CAPTION_LIMIT

    fun readySession(accountId: Long): TelegramSignIn? =
        sessions[accountId]?.takeUnless { it.disposed }?.takeIf { it.view.value.state.step == SignInStep.READY }

    /** The account's live sign-in, or a new one on a fresh client. Refused while the account is being removed. */
    fun signIn(accountId: Long): Outcome<TelegramSignIn, SignInStartProblem> = openSession(accountId, forRemoval = false)

    /** [forRemoval] is the remover's own way in: it needs the client to sign the account out, so it may pass the removing mark. */
    private fun openSession(accountId: Long, forRemoval: Boolean): Outcome<TelegramSignIn, SignInStartProblem> = signInLock.withLock {
        // A session being removed, or one whose client has been closed, is never handed out.
        if (!forRemoval && accountId in removing) return@withLock Outcome.Err(SignInStartProblem.AccountRemoved)
        sessions[accountId]?.takeUnless { it.disposed }?.let { return@withLock Outcome.Ok(it) }
        val prepared = configFor(accountId).flatMap { config -> runtime().map { rt -> config to rt } }
        prepared.map { (config, rt) -> startSession(accountId, config, rt) }
    }

    private fun configFor(accountId: Long): Outcome<TdlibConfig, SignInStartProblem> {
        val apiId = apiKeys.apiId()
        val apiHash = apiKeys.apiHash()
        if (apiId == null || apiHash == null) return Outcome.Err(SignInStartProblem.NoApiKeys)
        // A removed account never comes back: no key, no folder, no client.
        val account = accounts.byId(accountId)?.takeIf { it.status != AccountStatus.REMOVED.name }
            ?: return Outcome.Err(SignInStartProblem.AccountRemoved)
        val dbKey = secrets.getOrCreate(SecretName.tdlibDatabaseKey(accountId)) { randomKeySecret() }.getOrNull()
            ?: return Outcome.Err(SignInStartProblem.SecretStoreFailed)
        return Outcome.Ok(
            TdlibConfig(
                useTestDc = usesTestDc,
                folder = AccountFolder(Path.of(account.sessionFolder)),
                databaseKey = dbKey,
                apiId = apiId,
                apiHash = apiHash,
                device = DeviceInfo.honest(appVersion),
            ),
        )
    }

    private fun startSession(accountId: Long, config: TdlibConfig, rt: TdJsonRuntime): TelegramSignIn {
        val session = TelegramSignIn(
            client = rt.newClient(),
            config = config,
            scope = scope,
            log = logs.logger(LogChannel.TDLIB, "account-$accountId"),
            onReady = { userId -> onReady(accountId, userId) },
            onStatus = { status -> onStatus(accountId, status) },
        )
        sessions[accountId] = session
        session.start()
        // A closed client is never reused: forget it so the next sign-in starts a new one.
        scope.launch {
            session.view.first { it.state.step == SignInStep.CLOSED }
            session.close()
            sessions.remove(accountId, session)
        }
        return session
    }

    /** Reconnects accounts that were signed in, so a session ended elsewhere is noticed at start. */
    fun resumeSignedInAccounts() {
        if (!apiKeys.saved()) return
        // A duplicate or wrong-account slot is not reconnected at start: it stays stopped until it is removed.
        val conflicting = health.cards().filter {
            it.pause?.reason?.let(PauseTransitions::isAccountConflict) == true
        }.map { it.account.id }.toSet()
        accounts.all().filter { it.status == AccountAuthStatus.READY.name && it.id !in conflicting }.forEach { account ->
            val result = signIn(account.id)
            if (result is Outcome.Err) log.warn("Could not resume account ${account.id}: ${result.error}")
        }
    }

    suspend fun signOut(accountId: Long) {
        sessions[accountId]?.logOut()
    }

    private fun onStatus(accountId: Long, status: AccountAuthStatus) {
        accounts.setStatus(accountId, status.name, actor = if (status == AccountAuthStatus.SIGNED_OUT_ELSEWHERE) "telegram" else LOCAL_USER)
        if (status == AccountAuthStatus.SIGNED_OUT_ELSEWHERE) {
            health.pause(accountId, PauseReason.SESSION_ENDED, "telegram")
            log.warn("Account $accountId was signed out from elsewhere; paused")
        }
        refresh()
    }

    /** Ties the Telegram user to its slot. The same Telegram account in a second slot is paused, not linked. */
    private fun onReady(accountId: Long, telegramUserId: Long) {
        when (val link = health.linkTelegramUser(accountId, telegramUserId, LOCAL_USER)) {
            is LinkResult.Duplicate -> stopConflicting(accountId, "is the same Telegram account as account ${link.existingAccountId}")
            is LinkResult.DifferentUser -> stopConflicting(accountId, "was signed in as a different Telegram account than it belongs to")
            is LinkResult.Linked, LinkResult.AccountRemoved -> Unit
        }
        refresh()
    }

    /** The slot is paused for good reason; its client is closed too, so nothing runs for an account that conflicts. */
    private fun stopConflicting(accountId: Long, why: String) {
        // The remover is signing this account out and needs its client; it closes it itself.
        if (accountId in removing) return
        log.warn("Account $accountId $why; paused and its client closed")
        scope.launch { sessions[accountId]?.close() }
    }

    /** Computes the cards and publishes them under one lock, so an older snapshot can never overwrite a newer one. */
    private fun refresh() = refreshLock.withLock { _cards.value = health.cards() }

    private fun runtime(): Outcome<TdJsonRuntime, SignInStartProblem> {
        runtime?.let { return Outcome.Ok(it) }
        return when (val engine = loadEngine()) {
            is Outcome.Err -> Outcome.Err(SignInStartProblem.TdlibMissing(engine.error.reason))
            is Outcome.Ok -> {
                val tdLog = logs.logger(LogChannel.TDLIB, "tdlib")
                Outcome.Ok(TdJsonRuntime(engine.value) { level, message -> tdLog.info("[$level] $message") }.also { runtime = it })
            }
        }
    }

    override fun close() {
        runtime?.close()
    }

    private companion object {
        // Accounts are the owner's alone (MANAGE_ACCOUNTS is owner-only, Sprint 8).
        const val LOCAL_USER = "owner"
    }
}

/** Loads the tdjson.dll bundled in the app's resources folder (or found on jna.library.path). */
fun loadBundledTdjson(): Outcome<TdJsonEngine, TdLoadError> {
    System.getProperty("compose.application.resources.dir")
        ?.let { Path.of(it) }
        ?.takeIf { Files.isRegularFile(it.resolve("tdjson.dll")) || Files.isRegularFile(it.resolve("libtdjson.so")) }
        ?.let { System.setProperty("jna.library.path", it.toAbsolutePath().toString()) }
    return when (val loaded = NativeTdJson.load()) {
        is Outcome.Ok -> Outcome.Ok(loaded.value)
        is Outcome.Err -> loaded
    }
}

private const val LOGOUT_WAIT_MS = 15_000L
