package autopost.telegram

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.SignInMachine
import autopost.core.domain.SignInMove
import autopost.core.domain.SignInState
import autopost.core.domain.SignInStep
import autopost.core.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** What the sign-in screen shows. */
data class SignInView(
    val state: SignInState = SignInState.Starting,
    val status: AccountAuthStatus = AccountAuthStatus.SIGNING_IN,
    /** Telegram's error for the last thing the person typed, e.g. PHONE_CODE_INVALID. */
    val lastError: String? = null,
    /** Something the app did not expect; the client was closed and the account held. */
    val fault: String? = null,
)

/** Why a sign-in action was not sent or was refused. */
sealed interface SignInError {
    data class Telegram(val code: Int, val message: String) : SignInError

    /** The action does not fit the current step, e.g. a code while waiting for the phone number. */
    data class WrongStep(val step: SignInStep) : SignInError
}

/**
 * Signs one account in on its own TDLib client. Phone numbers, codes and passwords pass straight to
 * TDLib and are never stored or logged. Registration and Premium purchase stop the sign-in: the app
 * does not create Telegram accounts or buy anything (guardrail 9).
 */
class TelegramSignIn(
    internal val client: TdClient,
    private val config: TdlibConfig,
    private val scope: CoroutineScope,
    private val log: Logger,
    private val onReady: suspend (telegramUserId: Long) -> Unit = {},
    private val onStatus: suspend (AccountAuthStatus) -> Unit = {},
) {
    private val machine = SignInMachine()
    private val mutex = Mutex()
    private val _view = MutableStateFlow(SignInView())
    val view: StateFlow<SignInView> = _view.asStateFlow()
    private val _captionLimit = MutableStateFlow<Int?>(null)

    /** Telegram's caption limit for this account, as TDLib reports it (`message_caption_length_max`). */
    val captionLimit: StateFlow<Int?> = _captionLimit.asStateFlow()

    /** Whether this account runs on Telegram's test environment (dev and CI builds always do). */
    val onTestDc: Boolean get() = config.useTestDc

    /**
     * Send results (updateMessageSendSucceeded and updateMessageSendFailed), passed on from the one collector of this
     * client's updates. Recent ones are replayed, so a sender that subscribes just after its send still sees the result.
     */
    internal val sendUpdates = kotlinx.coroutines.flow.MutableSharedFlow<kotlinx.serialization.json.JsonObject>(
        replay = SEND_UPDATES_KEPT,
        extraBufferCapacity = SEND_UPDATES_KEPT,
    )
    private var collector: Job? = null

    /**
     * New and changed messages, only from chats a search-bot press is waiting on ([watchedChats]); no other chat's
     * messages are passed on (guardrail 10). Not replayed: a press subscribes before it sends, so it sees only its own answer.
     */
    internal val botUpdates = kotlinx.coroutines.flow.MutableSharedFlow<kotlinx.serialization.json.JsonObject>(
        extraBufferCapacity = SEND_UPDATES_KEPT,
    )
    internal val watchedChats: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Incoming messages the inbox asked for (Sprint 13): [inboxWants] decides from the chat and the message it replies to,
     * so only private chats and replies to our own posts are ever passed on (guardrail 10). Null means none.
     */
    @Volatile
    var inboxWants: ((chatId: Long, replyToMessageId: Long?) -> Boolean)? = null
    internal val inboxUpdates = kotlinx.coroutines.flow.MutableSharedFlow<kotlinx.serialization.json.JsonObject>(
        extraBufferCapacity = SEND_UPDATES_KEPT,
    )

    fun start() {
        if (collector != null) return
        collector = scope.launch {
            client.updates.collect { update ->
                if (update.type == "updateAuthorizationState") {
                    update["authorization_state"]?.jsonObject?.let { onAuthorizationState(it) }
                }
                TdOptions.captionLimit(update)?.let { _captionLimit.value = it }
                if (update.type == "updateMessageSendSucceeded" || update.type == "updateMessageSendFailed") sendUpdates.tryEmit(update)
                if (update.type in BOT_UPDATE_TYPES && BotUpdates.chatOf(update) in watchedChats) botUpdates.tryEmit(update)
                if (update.type == "updateNewMessage") inboxWants?.let { wants -> InboxUpdates.offer(update, wants, inboxUpdates) }
            }
        }
        // TDLib starts a client on its first request; the reply is not needed.
        scope.launch { client.send(request("getOption") { put("name", "version") }) }
    }

    suspend fun submitPhoneNumber(phoneNumber: String): SignInError? = act(SignInStep.WAIT_PHONE_NUMBER) {
        request("setAuthenticationPhoneNumber") {
            put("phone_number", phoneNumber.trim())
            put("settings", buildJsonObject { put("@type", "phoneNumberAuthenticationSettings") })
        }
    }

    suspend fun submitCode(code: String): SignInError? = act(SignInStep.WAIT_CODE) {
        request("checkAuthenticationCode") { put("code", code.trim()) }
    }

    suspend fun submitPassword(password: String): SignInError? = act(SignInStep.WAIT_PASSWORD) {
        request("checkAuthenticationPassword") { put("password", password) }
    }

    suspend fun submitEmailAddress(email: String): SignInError? = act(SignInStep.WAIT_EMAIL_ADDRESS) {
        request("setAuthenticationEmailAddress") { put("email_address", email.trim()) }
    }

    suspend fun submitEmailCode(code: String): SignInError? = act(SignInStep.WAIT_EMAIL_CODE) {
        request("checkAuthenticationEmailCode") {
            put(
                "code",
                buildJsonObject {
                    put("@type", "emailAddressAuthenticationCode")
                    put("code", code.trim())
                },
            )
        }
    }

    /** Sign in by confirming on another signed-in device instead of a code. */
    suspend fun requestQrCode(): SignInError? = act(SignInStep.WAIT_PHONE_NUMBER) {
        request("requestQrCodeAuthentication") { put("other_user_ids", JsonArray(emptyList())) }
    }

    /** Signs the account out on Telegram (ends this session). Only the owner does this. */
    suspend fun logOut(): SignInError? {
        machine.markLogOutRequested()
        return toError(client.send(request("logOut")))
    }

    /**
     * True once TDLib reported that the session is being logged out (authorizationStateLoggingOut). A client that was only
     * closed never passes through that state, so this is the proof that the session is really over on Telegram's side.
     */
    @Volatile var sawLoggingOut: Boolean = false
        private set

    /** True once the client's handle is closed. A disposed session is never used again; sign in starts a new one. */
    @Volatile var disposed: Boolean = false
        private set

    /**
     * Closes the client without signing out; the session stays for the next start. True when TDLib confirmed it is
     * closed, so its files are no longer in use. False when it did not answer within [waitMs]: do not delete its files
     * then. Closing again does nothing and gives the same answer, so it can never wait on a client that is gone.
     */
    suspend fun close(waitMs: Long = CLOSE_TIMEOUT_MS): Boolean {
        if (disposed) return view.value.state.step == SignInStep.CLOSED
        machine.markCloseRequested()
        var closed = view.value.state.step == SignInStep.CLOSED
        if (!closed) {
            client.send(request("close"))
            closed = withTimeoutOrNull(waitMs) { view.first { it.state.step == SignInStep.CLOSED } } != null
        }
        disposed = true
        collector?.cancel()
        client.close()
        return closed
    }

    private suspend fun act(step: SignInStep, build: () -> JsonObject): SignInError? = mutex.withLock {
        val current = machine.state.step
        if (current != step) return SignInError.WrongStep(current)
        val error = toError(client.send(build()))
        _view.value = _view.value.copy(lastError = (error as? SignInError.Telegram)?.message)
        error
    }

    private suspend fun onAuthorizationState(json: JsonObject) {
        val next = parseAuthorizationState(json) ?: return fault("unknown authorization state ${json.type}")
        when (val move = machine.offer(next)) {
            is SignInMove.Rejected -> fault("unexpected sign-in step ${move.from} -> ${move.to}")
            is SignInMove.Accepted -> {
                log.info("Sign-in step ${move.from} -> ${move.to.step}, status ${move.status}")
                if (move.to.step == SignInStep.LOGGING_OUT) sawLoggingOut = true
                _view.value = SignInView(move.to, move.status, lastError = null, fault = _view.value.fault)
                onStatus(move.status)
                react(move.to)
            }
        }
    }

    private suspend fun react(state: SignInState) {
        when (state.step) {
            SignInStep.STARTING -> sendParameters()
            SignInStep.READY -> fetchMe()
            // Stops: close the client. The person has to act in an official Telegram app.
            SignInStep.REGISTRATION_REQUIRED, SignInStep.PREMIUM_REQUIRED -> client.send(request("close"))
            else -> Unit
        }
    }

    private suspend fun sendParameters() {
        config.folder.create()
        val reply = client.send(
            request("setTdlibParameters") {
                put("use_test_dc", config.useTestDc)
                put("database_directory", config.folder.database.toAbsolutePath().toString())
                put("files_directory", config.folder.files.toAbsolutePath().toString())
                put("database_encryption_key", config.databaseKeyBase64().reveal())
                put("use_file_database", true)
                put("use_chat_info_database", true)
                put("use_message_database", true)
                put("use_secret_chats", false)
                put("api_id", config.apiId)
                put("api_hash", config.apiHash.reveal())
                put("system_language_code", config.device.languageCode)
                put("device_model", config.device.deviceModel)
                put("system_version", config.device.systemVersion)
                put("application_version", config.device.applicationVersion)
            },
        )
        // Only the error code: the request itself carries secrets.
        if (reply is TdResponse.Error) fault("TDLib refused the parameters (code ${reply.code})")
    }

    private suspend fun fetchMe() {
        val reply = client.send(request("getMe"))
        if (reply is TdResponse.Ok) reply.body["id"]?.jsonPrimitive?.long?.let { onReady(it) }
    }

    private suspend fun fault(reason: String) {
        log.warn("Sign-in held: $reason")
        _view.value = _view.value.copy(fault = reason)
        machine.markCloseRequested()
        if (machine.state.step != SignInStep.CLOSED) client.send(request("close"))
    }

    private fun toError(response: TdResponse): SignInError? = (response as? TdResponse.Error)?.let {
        SignInError.Telegram(it.code, it.message)
    }

    private companion object {
        const val CLOSE_TIMEOUT_MS = 10_000L
        const val SEND_UPDATES_KEPT = 64
        val BOT_UPDATE_TYPES = setOf("updateNewMessage", "updateMessageContent")
    }
}

internal fun request(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("@type", type)
    fields()
}

/** Maps TDLib's authorizationState* object to the app's state. Null for a type this build does not know. */
@Suppress("CyclomaticComplexMethod") // One branch per TDLib authorization state.
fun parseAuthorizationState(json: JsonObject): SignInState? = when (json.type) {
    "authorizationStateWaitTdlibParameters" -> SignInState.Starting
    "authorizationStateWaitPhoneNumber" -> SignInState.WaitPhoneNumber
    "authorizationStateWaitCode" -> {
        val info = json["code_info"]?.jsonObject
        SignInState.WaitCode(
            codeType = info?.get("type")?.jsonObject?.type.orEmpty(),
            timeoutSeconds = (info?.get("timeout") as? JsonPrimitive)?.int ?: 0,
        )
    }
    "authorizationStateWaitPassword" -> SignInState.WaitPassword((json["password_hint"] as? JsonPrimitive)?.content.orEmpty())
    "authorizationStateWaitEmailAddress" -> SignInState.WaitEmailAddress
    "authorizationStateWaitEmailCode" -> SignInState.WaitEmailCode(
        json["code_info"]?.jsonObject?.get("email_address_pattern")?.jsonPrimitive?.content.orEmpty(),
    )
    "authorizationStateWaitOtherDeviceConfirmation" -> SignInState.WaitOtherDevice((json["link"] as? JsonPrimitive)?.content.orEmpty())
    "authorizationStateWaitRegistration" -> SignInState.RegistrationRequired
    "authorizationStateWaitPremiumPurchase" -> SignInState.PremiumRequired
    "authorizationStateReady" -> SignInState.Ready
    "authorizationStateLoggingOut" -> SignInState.LoggingOut
    "authorizationStateClosing" -> SignInState.Closing
    "authorizationStateClosed" -> SignInState.Closed
    else -> null
}
