package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.core.data.AccountCard
import autopost.core.data.LastWarning
import autopost.core.data.ResumeResult
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.AccountHealth
import autopost.core.domain.AccountLimits
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.domain.PauseTransitions
import autopost.core.domain.SignInState
import autopost.telegram.SignInError
import autopost.telegram.TelegramSignIn
import kotlinx.coroutines.launch
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What the screen does with a sign-in that could not start: ask for the API keys, or say why not. */
private fun startProblemText(problem: SignInStartProblem): String? = when (problem) {
    SignInStartProblem.NoApiKeys -> null
    is SignInStartProblem.TdlibMissing -> Strings.format("accounts.tdlibMissing", problem.reason)
    SignInStartProblem.SecretStoreFailed -> Strings["accounts.secretStoreFailed"]
    SignInStartProblem.AccountRemoved -> Strings["accounts.removed"]
}

/** The accounts on the home screen: a card each, Add account, the API keys button and the uninstall section. */
@Composable
fun AccountsSection(telegram: TelegramService) {
    val cards by telegram.cards.collectAsState()
    var signingIn by remember { mutableStateOf<TelegramSignIn?>(null) }
    var showKeys by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<AccountDialog?>(null) }

    fun open(accountId: Long) {
        when (val r = telegram.signIn(accountId)) {
            is Outcome.Ok -> {
                problem = null
                signingIn = r.value
            }
            is Outcome.Err -> {
                problem = startProblemText(r.error)
                if (problem == null) showKeys = true
            }
        }
    }

    fun addAndOpen() {
        when (val added = telegram.addAccount()) {
            is Outcome.Ok -> open(added.value.id)
            is Outcome.Err -> problem = Strings.format("accounts.limit", AccountLimits.MAX_ACCOUNTS)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Strings["accounts.heading"], style = MaterialTheme.typography.titleMedium)
        if (telegram.usesTestDc) Text(Strings["accounts.testDc"], style = MaterialTheme.typography.bodySmall)
        cards.forEach { card ->
            AccountCardView(
                card = card,
                onSignIn = { open(card.account.id) },
                onAction = { dialog = it },
                onPause = { telegram.pauseAccount(card.account.id) },
                onResume = {
                    // After a Telegram warning the person is asked first; the card already shows why it was paused.
                    dialog = if (card.pause?.reason == PauseReason.WARNING) {
                        AccountDialog.ConfirmResumeAfterWarning(card.account.id)
                    } else {
                        AccountDialog.Resume(card.account.id, telegram.resumeAccount(card.account.id))
                    }
                },
            )
        }
        AddAccountRow(
            canAdd = cards.size < AccountLimits.MAX_ACCOUNTS,
            onAdd = { if (!telegram.apiKeys.saved()) showKeys = true else addAndOpen() },
            onKeys = { showKeys = true },
        )
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        UninstallSection(onRemoveAll = { dialog = AccountDialog.ConfirmRemoveAll })
    }

    AccountOverlays(
        telegram = telegram,
        signingIn = signingIn,
        showKeys = showKeys,
        dialog = dialog,
        cards = cards,
        onCloseSignIn = { signingIn = null },
        onCloseKeys = { showKeys = false },
        onDialog = { dialog = it },
    )
}

/** Whatever dialog is open on top of the accounts list. */
@Composable
private fun AccountOverlays(
    telegram: TelegramService,
    signingIn: TelegramSignIn?,
    showKeys: Boolean,
    dialog: AccountDialog?,
    cards: List<AccountCard>,
    onCloseSignIn: () -> Unit,
    onCloseKeys: () -> Unit,
    onDialog: (AccountDialog?) -> Unit,
) {
    signingIn?.let { SignInDialog(it, usesTestDc = telegram.usesTestDc, onClose = onCloseSignIn) }
    if (showKeys) ApiKeysDialog(telegram, onClose = onCloseKeys)
    dialog?.let { AccountDialogs(telegram, it, cards, onChange = onDialog) }
}

@Composable
private fun AddAccountRow(canAdd: Boolean, onAdd: () -> Unit, onKeys: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onAdd, enabled = canAdd) { Text(Strings["accounts.add"]) }
        OutlinedButton(onClick = onKeys) { Text(Strings["accounts.apiKeys"]) }
    }
}

/** The questions the accounts screen asks before it signs out, removes or resumes anything. */
sealed interface AccountDialog {
    data class ConfirmSignOut(val accountId: Long) : AccountDialog

    data class ConfirmRemove(val accountId: Long) : AccountDialog

    /** Signing the account out on Telegram failed; removing it anyway leaves its session active there. */
    data class RemoveAnyway(val accountId: Long) : AccountDialog

    data object ConfirmRemoveAll : AccountDialog

    data class Info(val message: String) : AccountDialog

    data class Resume(val accountId: Long, val result: ResumeResult) : AccountDialog

    data class ConfirmResumeAfterWarning(val accountId: Long) : AccountDialog
}

@Composable
private fun AccountCardView(
    card: AccountCard,
    onSignIn: () -> Unit,
    onAction: (AccountDialog) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
) {
    val account = card.account
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(account.label, style = MaterialTheme.typography.bodyLarge)
                Text(statusText(account.status), style = MaterialTheme.typography.bodySmall)
                Text(
                    Strings.format("accounts.card.health", card.health),
                    style = MaterialTheme.typography.bodySmall,
                    color = healthColor(card.health),
                )
                Text(Strings.format("accounts.card.counts", card.groups, card.postsToday), style = MaterialTheme.typography.bodySmall)
                card.lastWarning?.let { Text(lastWarningText(it), style = MaterialTheme.typography.bodySmall) }
                card.pause?.let {
                    Text(
                        Strings["accounts.pause.${it.reason.name}"],
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PrimaryAction(account.status, onSignIn)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (card.pause == null) {
                        TextButton(onClick = onPause) { Text(Strings["accounts.pause"]) }
                    } else {
                        TextButton(onClick = onResume) { Text(Strings["accounts.resume"]) }
                    }
                    val stopped = card.pause?.reason?.let(PauseTransitions::isAccountConflict) == true
                    if (account.status == AccountAuthStatus.READY.name && !stopped) {
                        TextButton(onClick = { onAction(AccountDialog.ConfirmSignOut(account.id)) }) { Text(Strings["accounts.signOut"]) }
                    }
                    TextButton(onClick = { onAction(AccountDialog.ConfirmRemove(account.id)) }) { Text(Strings["accounts.remove"]) }
                }
            }
        }
    }
}

@Composable
private fun PrimaryAction(status: String, onSignIn: () -> Unit) {
    when (status) {
        AccountAuthStatus.READY.name -> Unit
        AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name, AccountAuthStatus.SIGNED_OUT.name ->
            Button(onClick = onSignIn) { Text(Strings["accounts.signInAgain"]) }
        AccountAuthStatus.STOPPED.name -> OutlinedButton(onClick = onSignIn) { Text(Strings["accounts.tryAgain"]) }
        else -> Button(onClick = onSignIn) { Text(Strings["accounts.continue"]) }
    }
}

@Composable
private fun healthColor(score: Int): Color = when {
    score < AccountHealth.PAUSE_BELOW -> MaterialTheme.colorScheme.error
    score < HEALTH_WATCH_BELOW -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurface
}

private fun lastWarningText(warning: LastWarning): String = Strings.format(
    "accounts.card.lastWarning",
    Strings["accounts.warning.${warning.type.name}"],
    DATE.format(warning.at.atZone(ZoneOffset.UTC)),
)

private fun statusText(status: String): String = when (status) {
    AccountAuthStatus.READY.name -> Strings["accounts.status.ready"]
    AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name -> Strings["accounts.status.elsewhere"]
    AccountAuthStatus.SIGNED_OUT.name -> Strings["accounts.status.signedOut"]
    AccountAuthStatus.STOPPED.name -> Strings["accounts.status.stopped"]
    else -> Strings["accounts.status.signingIn"]
}

/** Uninstalling does not sign accounts out by itself. This is where the person can end every session first. */
@Composable
private fun UninstallSection(onRemoveAll: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(Strings["accounts.uninstall.heading"], style = MaterialTheme.typography.titleSmall)
        Text(Strings["accounts.uninstall.body"], style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onRemoveAll) { Text(Strings["accounts.uninstall.button"]) }
    }
}

@Composable
private fun AccountDialogs(telegram: TelegramService, dialog: AccountDialog, cards: List<AccountCard>, onChange: (AccountDialog?) -> Unit) {
    val scope = rememberCoroutineScope()
    val label = { id: Long -> cards.firstOrNull { it.account.id == id }?.account?.label.orEmpty() }
    fun remove(id: Long, anyway: Boolean) {
        onChange(null)
        scope.launch {
            when (val r = telegram.removeAccount(id, allowWithoutLogout = anyway)) {
                is RemoveResult.Removed -> if (!r.loggedOut) onChange(AccountDialog.Info(Strings["accounts.remove.notLoggedOut"]))
                is RemoveResult.Failed -> onChange(
                    if (r.reason ==
                        RemoveProblem.LOGOUT_FAILED
                    ) {
                        AccountDialog.RemoveAnyway(id)
                    } else {
                        AccountDialog.Info(Strings["accounts.remove.failed.${r.reason.name}"])
                    },
                )
            }
        }
    }
    when (dialog) {
        is AccountDialog.ConfirmSignOut -> Confirm(
            title = Strings["accounts.signOut.title"],
            body = Strings.format("accounts.signOut.body", label(dialog.accountId)),
            confirmLabel = Strings["accounts.signOut"],
            onConfirm = {
                onChange(null)
                scope.launch { telegram.signOut(dialog.accountId) }
            },
            onDismiss = { onChange(null) },
        )
        is AccountDialog.ConfirmRemove -> Confirm(
            title = Strings["accounts.remove.title"],
            body = Strings.format("accounts.remove.body", label(dialog.accountId)),
            confirmLabel = Strings["accounts.remove"],
            onConfirm = { remove(dialog.accountId, anyway = false) },
            onDismiss = { onChange(null) },
        )
        is AccountDialog.RemoveAnyway -> Confirm(
            title = Strings["accounts.removeAnyway.title"],
            body = Strings.format("accounts.removeAnyway.body", label(dialog.accountId)),
            confirmLabel = Strings["accounts.removeAnyway"],
            onConfirm = { remove(dialog.accountId, anyway = true) },
            onDismiss = { onChange(null) },
        )
        AccountDialog.ConfirmRemoveAll -> Confirm(
            title = Strings["accounts.uninstall.confirm.title"],
            body = Strings["accounts.uninstall.confirm.body"],
            confirmLabel = Strings["accounts.uninstall.button"],
            onConfirm = {
                onChange(null)
                scope.launch {
                    val results = telegram.removeAllAccounts(allowWithoutLogout = false)
                    val stuck = results.values.count { it is RemoveResult.Failed }
                    onChange(
                        AccountDialog.Info(
                            if (stuck ==
                                0
                            ) {
                                Strings["accounts.uninstall.done"]
                            } else {
                                Strings.format("accounts.uninstall.partial", stuck)
                            },
                        ),
                    )
                }
            },
            onDismiss = { onChange(null) },
        )
        is AccountDialog.Info -> Confirm(
            title = Strings["accounts.heading"],
            body = dialog.message,
            confirmLabel = Strings["signin.close"],
            onConfirm = { onChange(null) },
            onDismiss = null,
        )
        is AccountDialog.Resume -> ResumeNotice(dialog.result, onClose = { onChange(null) })
        is AccountDialog.ConfirmResumeAfterWarning -> Confirm(
            title = Strings["accounts.resume.warning.title"],
            body = Strings["accounts.resume.warning.body"],
            confirmLabel = Strings["accounts.resume.warning.confirm"],
            onConfirm = { onChange(AccountDialog.Resume(dialog.accountId, telegram.resumeAccount(dialog.accountId))) },
            onDismiss = { onChange(null) },
        )
    }
}

@Composable
private fun ResumeNotice(result: ResumeResult, onClose: () -> Unit) {
    when (result) {
        is ResumeResult.RefusedLowHealth -> Confirm(
            title = Strings["accounts.resume.refused.title"],
            body = Strings.format("accounts.resume.refused.body", result.score, AccountHealth.PAUSE_BELOW),
            confirmLabel = Strings["signin.close"],
            onConfirm = onClose,
            onDismiss = null,
        )
        is ResumeResult.RefusedAccountConflict -> Confirm(
            title = Strings["accounts.resume.conflict.title"],
            body = Strings["accounts.resume.conflict.body"],
            confirmLabel = Strings["signin.close"],
            onConfirm = onClose,
            onDismiss = null,
        )
        ResumeResult.Resumed, ResumeResult.NotPaused -> onClose()
    }
}

@Composable
private fun Confirm(title: String, body: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: (() -> Unit)?) {
    AlertDialog(
        onDismissRequest = { onDismiss?.invoke() ?: onConfirm() },
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { Button(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = onDismiss?.let { { TextButton(onClick = it) { Text(Strings["pin.dialog.cancel"]) } } },
    )
}

private const val HEALTH_WATCH_BELOW = 80
private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

/** api_id and api_hash from my.telegram.org, kept in the DPAPI secret store. The hash is never shown. */
@Composable
fun ApiKeysDialog(telegram: TelegramService, onClose: () -> Unit) {
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Strings["keys.title"]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.width(420.dp)) {
                Text(Strings["keys.body"])
                if (telegram.apiKeys.saved()) Text(Strings["keys.saved"], style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(apiId, { apiId = it.filter(Char::isDigit) }, label = { Text("api_id") }, singleLine = true)
                OutlinedTextField(
                    apiHash,
                    { apiHash = it.trim() },
                    label = { Text("api_hash") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = {
                when (telegram.apiKeys.save(apiId, apiHash)) {
                    null -> onClose()
                    ApiKeyProblem.BAD_API_ID -> message = Strings["keys.badId"]
                    ApiKeyProblem.BAD_API_HASH -> message = Strings["keys.badHash"]
                    ApiKeyProblem.NOT_SAVED -> message = Strings["accounts.secretStoreFailed"]
                }
            }) { Text(Strings["pin.dialog.save"]) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

/** Walks one account through Telegram's sign-in steps. */
@Composable
fun SignInDialog(signIn: TelegramSignIn, usesTestDc: Boolean, onClose: () -> Unit) {
    val view by signIn.view.collectAsState()
    var input by remember(view.state.step) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var stepError by remember(view.state.step) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy || input.isBlank()) return
        busy = true
        val value = input
        scope.launch {
            val error = submitFor(signIn, view.state, value)
            busy = false
            stepError = when (error) {
                is SignInError.Telegram -> Strings.format("signin.telegramError", error.message)
                is SignInError.WrongStep, null -> null
            }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Strings["signin.title"]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.width(440.dp)) {
                // Guardrail 9: the person is told plainly what this app is.
                Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(Strings["signin.notice"], modifier = Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                }
                if (usesTestDc) Text(Strings["signin.testDc"], style = MaterialTheme.typography.bodySmall)
                SignInStepContent(view.state, input, onInput = { input = it })
                stepError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                view.fault?.let { Text(Strings["signin.fault"], color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (stepNeedsInput(view.state)) {
                Button(onClick = ::submit, enabled = !busy && input.isNotBlank()) { Text(Strings["signin.next"]) }
            } else {
                Button(onClick = onClose) { Text(Strings["signin.close"]) }
            }
        },
        dismissButton = { if (stepNeedsInput(view.state)) TextButton(onClick = onClose) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

@Composable
private fun SignInStepContent(state: SignInState, input: String, onInput: (String) -> Unit) {
    when (state) {
        SignInState.Starting -> Text(Strings["signin.starting"])
        SignInState.WaitPhoneNumber -> {
            Text(Strings["signin.phone.prompt"])
            OutlinedTextField(input, onInput, label = { Text(Strings["signin.phone"]) }, singleLine = true)
        }
        is SignInState.WaitCode -> {
            Text(Strings[codePrompt(state.codeType)])
            OutlinedTextField(input, { onInput(it.filter(Char::isDigit)) }, label = { Text(Strings["signin.code"]) }, singleLine = true)
        }
        is SignInState.WaitPassword -> {
            Text(Strings["signin.password.prompt"])
            if (state.hint.isNotBlank()) {
                Text(
                    Strings.format("signin.password.hint", state.hint),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedTextField(
                input,
                onInput,
                label = { Text(Strings["signin.password"]) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
            )
        }
        SignInState.WaitEmailAddress -> {
            Text(Strings["signin.email.prompt"])
            OutlinedTextField(input, onInput, label = { Text(Strings["signin.email"]) }, singleLine = true)
        }
        is SignInState.WaitEmailCode -> {
            Text(Strings.format("signin.emailCode.prompt", state.emailPattern))
            OutlinedTextField(input, onInput, label = { Text(Strings["signin.code"]) }, singleLine = true)
        }
        is SignInState.WaitOtherDevice -> {
            Text(Strings["signin.otherDevice"])
            Text(state.link, style = MaterialTheme.typography.bodySmall)
        }
        SignInState.RegistrationRequired -> Text(Strings["signin.stop.registration"])
        SignInState.PremiumRequired -> Text(Strings["signin.stop.premium"])
        SignInState.Ready -> Text(Strings["signin.ready"])
        SignInState.LoggingOut, SignInState.Closing -> Text(Strings["signin.closing"])
        SignInState.Closed -> Text(Strings["signin.closed"])
    }
}

private suspend fun submitFor(signIn: TelegramSignIn, state: SignInState, value: String): SignInError? = when (state) {
    SignInState.WaitPhoneNumber -> signIn.submitPhoneNumber(value)
    is SignInState.WaitCode -> signIn.submitCode(value)
    is SignInState.WaitPassword -> signIn.submitPassword(value)
    SignInState.WaitEmailAddress -> signIn.submitEmailAddress(value)
    is SignInState.WaitEmailCode -> signIn.submitEmailCode(value)
    else -> null
}

private fun stepNeedsInput(state: SignInState): Boolean = when (state) {
    SignInState.WaitPhoneNumber, is SignInState.WaitCode, is SignInState.WaitPassword,
    SignInState.WaitEmailAddress, is SignInState.WaitEmailCode,
    -> true
    else -> false
}

private fun codePrompt(codeType: String): String = when (codeType) {
    "authenticationCodeTypeTelegramMessage" -> "signin.code.telegram"
    "authenticationCodeTypeSms", "authenticationCodeTypeSmsWord", "authenticationCodeTypeSmsPhrase" -> "signin.code.sms"
    "authenticationCodeTypeCall", "authenticationCodeTypeFlashCall", "authenticationCodeTypeMissedCall" -> "signin.code.call"
    "authenticationCodeTypeFragment" -> "signin.code.fragment"
    else -> "signin.code.other"
}
