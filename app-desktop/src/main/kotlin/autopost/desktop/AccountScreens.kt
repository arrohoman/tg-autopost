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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.core.data.AccountRecord
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.Outcome
import autopost.core.domain.SignInState
import autopost.telegram.SignInError
import autopost.telegram.TelegramSignIn
import kotlinx.coroutines.launch

/** The accounts list on the home screen, with Add account and the API keys button. */
@Composable
fun AccountsSection(telegram: TelegramService) {
    val accounts by telegram.accountList.collectAsState()
    var signingIn by remember { mutableStateOf<TelegramSignIn?>(null) }
    var showKeys by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf<AccountRecord?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun open(accountId: Long) {
        when (val r = telegram.signIn(accountId)) {
            is Outcome.Ok -> {
                problem = null
                signingIn = r.value
            }
            is Outcome.Err -> when (val p = r.error) {
                SignInStartProblem.NoApiKeys -> showKeys = true
                is SignInStartProblem.TdlibMissing -> problem = Strings.format("accounts.tdlibMissing", p.reason)
                SignInStartProblem.SecretStoreFailed -> problem = Strings["accounts.secretStoreFailed"]
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Strings["accounts.heading"], style = MaterialTheme.typography.titleMedium)
        if (telegram.usesTestDc) Text(Strings["accounts.testDc"], style = MaterialTheme.typography.bodySmall)
        accounts.forEach { account ->
            AccountRow(
                account = account,
                onSignIn = { open(account.id) },
                onSignOut = { confirmSignOut = account },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (!telegram.apiKeysSaved()) showKeys = true else open(telegram.addAccount().id)
            }) { Text(Strings["accounts.add"]) }
            OutlinedButton(onClick = { showKeys = true }) { Text(Strings["accounts.apiKeys"]) }
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }

    signingIn?.let { SignInDialog(it, usesTestDc = telegram.usesTestDc, onClose = { signingIn = null }) }
    if (showKeys) ApiKeysDialog(telegram, onClose = { showKeys = false })
    confirmSignOut?.let { account ->
        AlertDialog(
            onDismissRequest = { confirmSignOut = null },
            title = { Text(Strings["accounts.signOut.title"]) },
            text = { Text(Strings.format("accounts.signOut.body", account.label)) },
            confirmButton = {
                Button(onClick = {
                    confirmSignOut = null
                    scope.launch { telegram.signOut(account.id) }
                }) { Text(Strings["accounts.signOut"]) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = null }) { Text(Strings["pin.dialog.cancel"]) } },
        )
    }
}

@Composable
private fun AccountRow(account: AccountRecord, onSignIn: () -> Unit, onSignOut: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(account.label, style = MaterialTheme.typography.bodyLarge)
                Text(statusText(account.status), style = MaterialTheme.typography.bodySmall)
            }
            when (account.status) {
                AccountAuthStatus.READY.name -> OutlinedButton(onClick = onSignOut) { Text(Strings["accounts.signOut"]) }
                AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name, AccountAuthStatus.SIGNED_OUT.name ->
                    Button(onClick = onSignIn) { Text(Strings["accounts.signInAgain"]) }
                AccountAuthStatus.STOPPED.name -> OutlinedButton(onClick = onSignIn) { Text(Strings["accounts.tryAgain"]) }
                else -> Button(onClick = onSignIn) { Text(Strings["accounts.continue"]) }
            }
        }
    }
}

private fun statusText(status: String): String = when (status) {
    AccountAuthStatus.READY.name -> Strings["accounts.status.ready"]
    AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name -> Strings["accounts.status.elsewhere"]
    AccountAuthStatus.SIGNED_OUT.name -> Strings["accounts.status.signedOut"]
    AccountAuthStatus.STOPPED.name -> Strings["accounts.status.stopped"]
    else -> Strings["accounts.status.signingIn"]
}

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
                if (telegram.apiKeysSaved()) Text(Strings["keys.saved"], style = MaterialTheme.typography.bodySmall)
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
                when (telegram.saveApiKeys(apiId, apiHash)) {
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
