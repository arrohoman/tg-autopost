package autopost.desktop

import autopost.core.data.AccountCard
import autopost.core.data.AccountHealthRepository
import autopost.core.data.AccountLimitReached
import autopost.core.data.AccountRecord
import autopost.core.data.AccountRepository
import autopost.core.data.ResumeResult
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.BuildProfile
import autopost.core.domain.HealthEventType
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.domain.SignInStep
import autopost.core.domain.TelegramEnvironment
import autopost.core.domain.flatMap
import autopost.core.domain.getOrNull
import autopost.core.domain.map
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Secret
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists

/** Why a sign-in could not start. */
sealed interface SignInStartProblem {
    data object NoApiKeys : SignInStartProblem

    data class TdlibMissing(val reason: String) : SignInStartProblem

    data object SecretStoreFailed : SignInStartProblem
}

enum class ApiKeyProblem { BAD_API_ID, BAD_API_HASH, NOT_SAVED }

enum class RemoveProblem {
    /** The account could not be signed out on Telegram. Nothing was deleted. */
    LOGOUT_FAILED,

    /** The account's folder is not inside the app's own telegram folder, so it is never touched. */
    UNSAFE_FOLDER,

    /** Files are still in use. Nothing else was changed; try again. */
    FOLDER_NOT_DELETED,
    NOT_FOUND,
}

sealed interface RemoveResult {
    /** [loggedOut] is false when the person chose to remove the account without signing it out on Telegram. */
    data class Removed(val loggedOut: Boolean) : RemoveResult

    data class Failed(val reason: RemoveProblem) : RemoveResult
}

/**
 * The app's Telegram side: one TDLib client per account, each with its own folder and DPAPI-protected
 * database key. Dev builds always use Telegram's test DC (guardrail 12).
 */
class TelegramService(
    private val profile: BuildProfile,
    private val telegramRoot: Path,
    services: AppServices,
    private val appVersion: String,
    private val loadEngine: () -> Outcome<TdJsonEngine, TdLoadError> = ::loadBundledTdjson,
    private val logoutWaitMs: Long = LOGOUT_WAIT_MS,
) : AutoCloseable {
    private val secrets: SecretStore = services.secrets
    private val accounts: AccountRepository = services.accounts
    private val health: AccountHealthRepository = services.health
    private val logs: Logs = services.logs
    private val scope: CoroutineScope = services.scope
    private val log = logs.logger(LogChannel.TDLIB, "telegram")
    private var runtime: TdJsonRuntime? = null
    private val sessions = mutableMapOf<Long, TelegramSignIn>()
    private val _cards = MutableStateFlow(health.cards())

    /** What the account cards show: status, health, groups, posts today and the last warning. */
    val cards: StateFlow<List<AccountCard>> = _cards.asStateFlow()

    /** The same accounts without their cards. Always in step with [cards]: both come from one snapshot. */
    val accountList: Flow<List<AccountRecord>> = cards.map { list -> list.map { it.account } }

    val usesTestDc: Boolean get() = TelegramEnvironment.useTestDc(profile, wantsTestDc = false)

    fun apiKeysSaved(): Boolean = secret(SecretName.TELEGRAM_API_ID) != null && secret(SecretName.TELEGRAM_API_HASH) != null

    fun saveApiKeys(apiId: String, apiHash: String): ApiKeyProblem? {
        val id = apiId.trim()
        val hash = apiHash.trim().lowercase()
        if (id.toIntOrNull()?.takeIf { it > 0 } == null) return ApiKeyProblem.BAD_API_ID
        if (!API_HASH.matches(hash)) return ApiKeyProblem.BAD_API_HASH
        val saved = secrets.put(SecretName.TELEGRAM_API_ID, Secret.of(id)) is Outcome.Ok &&
            secrets.put(SecretName.TELEGRAM_API_HASH, Secret.of(hash)) is Outcome.Ok
        return if (saved) null else ApiKeyProblem.NOT_SAVED
    }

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
     * removed. If it cannot be signed out, nothing is deleted unless [allowWithoutLogout] says the person accepts that
     * the session then stays active on Telegram until they end it in an official app (Settings, Devices).
     */
    suspend fun removeAccount(accountId: Long, allowWithoutLogout: Boolean = false): RemoveResult {
        val account = accounts.byId(accountId) ?: return RemoveResult.Failed(RemoveProblem.NOT_FOUND)
        val folder = Path.of(account.sessionFolder).toAbsolutePath().normalize()
        val root = telegramRoot.toAbsolutePath().normalize()
        // Never delete anything that is not an account folder under our own telegram folder.
        if (folder == root || !folder.startsWith(root)) return RemoveResult.Failed(RemoveProblem.UNSAFE_FOLDER)

        val loggedOut = endSession(account)
        return when {
            !loggedOut && !allowWithoutLogout -> RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED)
            !deleteFolder(folder) -> RemoveResult.Failed(RemoveProblem.FOLDER_NOT_DELETED)
            else -> {
                secrets.delete(SecretName.tdlibDatabaseKey(accountId))
                accounts.markRemoved(accountId, LOCAL_USER)
                log.info("Account $accountId removed (signed out on Telegram: $loggedOut)")
                refresh()
                RemoveResult.Removed(loggedOut)
            }
        }
    }

    /** Removes every account, for uninstalling. Goes on past a failure; the result says what happened to each. */
    suspend fun removeAllAccounts(allowWithoutLogout: Boolean): Map<Long, RemoveResult> =
        accounts.all().associate { it.id to removeAccount(it.id, allowWithoutLogout) }

    /** True when the account's session is over on Telegram's side, or never existed. */
    private suspend fun endSession(account: AccountRecord): Boolean {
        val wasSignedIn = account.status == AccountAuthStatus.READY.name
        val session = sessions[account.id] ?: if (wasSignedIn) (signIn(account.id) as? Outcome.Ok)?.value else null
        if (wasSignedIn && session == null) return false
        if (session == null) return true
        if (wasSignedIn) {
            session.logOut()
            return withTimeoutOrNull(logoutWaitMs) { session.view.first { it.state.step == SignInStep.CLOSED } } != null
        }
        session.close()
        return true
    }

    /** The account's live sign-in, or a new one on a fresh client. */
    fun signIn(accountId: Long): Outcome<TelegramSignIn, SignInStartProblem> {
        sessions[accountId]?.let { return Outcome.Ok(it) }
        val prepared = configFor(accountId).flatMap { config -> runtime().map { rt -> config to rt } }
        return prepared.map { (config, rt) -> startSession(accountId, config, rt) }
    }

    private fun configFor(accountId: Long): Outcome<TdlibConfig, SignInStartProblem> {
        val apiId = secret(SecretName.TELEGRAM_API_ID)?.reveal()?.toIntOrNull()
        val apiHash = secret(SecretName.TELEGRAM_API_HASH)
        if (apiId == null || apiHash == null) return Outcome.Err(SignInStartProblem.NoApiKeys)
        val dbKey = secrets.getOrCreate(SecretName.tdlibDatabaseKey(accountId)) { randomKeySecret() }.getOrNull()
            ?: return Outcome.Err(SignInStartProblem.SecretStoreFailed)
        val account = checkNotNull(accounts.byId(accountId)) { "No account $accountId" }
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
            onReady = { userId ->
                accounts.setTelegramUserId(accountId, userId)
                refresh()
            },
            onStatus = { status -> onStatus(accountId, status) },
        )
        sessions[accountId] = session
        session.start()
        // A closed client is never reused: forget it so the next sign-in starts a new one.
        scope.launch {
            session.view.first { it.state.step == SignInStep.CLOSED }
            session.close()
            sessions.remove(accountId)
        }
        return session
    }

    /** Reconnects accounts that were signed in, so a session ended elsewhere is noticed at start. */
    fun resumeSignedInAccounts() {
        if (!apiKeysSaved()) return
        accounts.all().filter { it.status == AccountAuthStatus.READY.name }.forEach { account ->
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

    private fun refresh() {
        _cards.value = health.cards()
    }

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

    private fun secret(name: SecretName): Secret? = (secrets.get(name) as? Outcome.Ok)?.value

    override fun close() {
        runtime?.close()
    }

    private companion object {
        const val LOCAL_USER = "local-user"
        val API_HASH = Regex("[0-9a-f]{32}")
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

/** True when the folder is gone afterwards. A folder that was never there counts as gone. */
internal fun deleteFolder(folder: Path): Boolean = try {
    if (folder.exists()) folder.toFile().deleteRecursively() && !folder.exists() else true
} catch (_: IOException) {
    false
}
