package autopost.desktop

import autopost.core.data.AccountRecord
import autopost.core.data.AccountRepository
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.BuildProfile
import autopost.core.domain.Outcome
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path

/** Why a sign-in could not start. */
sealed interface SignInStartProblem {
    data object NoApiKeys : SignInStartProblem

    data class TdlibMissing(val reason: String) : SignInStartProblem

    data object SecretStoreFailed : SignInStartProblem
}

enum class ApiKeyProblem { BAD_API_ID, BAD_API_HASH, NOT_SAVED }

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
) : AutoCloseable {
    private val secrets: SecretStore = services.secrets
    private val accounts: AccountRepository = services.accounts
    private val logs: Logs = services.logs
    private val scope: CoroutineScope = services.scope
    private val log = logs.logger(LogChannel.TDLIB, "telegram")
    private var runtime: TdJsonRuntime? = null
    private val sessions = mutableMapOf<Long, TelegramSignIn>()
    private val _accountList = MutableStateFlow(accounts.all())
    val accountList: StateFlow<List<AccountRecord>> = _accountList.asStateFlow()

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

    fun addAccount(): AccountRecord {
        val label = "Account ${accounts.all().size + 1}"
        return accounts.add(label, LOCAL_USER) { id -> AccountFolder.forAccount(telegramRoot, id).root.toString() }
            .also { refresh() }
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
        if (status == AccountAuthStatus.SIGNED_OUT_ELSEWHERE) log.warn("Account $accountId was signed out from elsewhere; paused")
        refresh()
    }

    private fun refresh() {
        _accountList.value = accounts.all()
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
