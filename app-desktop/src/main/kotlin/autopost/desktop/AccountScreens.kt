package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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

    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.accounts"], Strings["accounts.subtitle"]) {
            OutlinedButton(onClick = { showKeys = true }) {
                Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(Strings["accounts.apiKeys"])
            }
            Button(
                onClick = { if (!telegram.apiKeys.saved()) showKeys = true else addAndOpen() },
                enabled = cards.size < AccountLimits.MAX_ACCOUNTS,
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(Strings["accounts.add"])
            }
        }
        if (telegram.usesTestDc) TestServerWarning()
        problem?.let { Banner(it, tone = Tone.DANGER) }
        ApiKeysStatus(saved = telegram.apiKeys.saved())
        if (cards.isEmpty()) {
            EmptyState(Icons.Outlined.PersonAdd, Strings["accounts.empty.title"], Strings["accounts.empty.body"])
        }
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

/** Says whether the api_id and api_hash are saved, so a person never has to guess. The values are never shown. */
@Composable
private fun ApiKeysStatus(saved: Boolean) {
    if (saved) {
        Banner(Strings["keys.status.saved"], tone = Tone.SUCCESS, icon = Icons.Outlined.CheckCircle)
    } else {
        Banner(Strings["keys.status.missing"], Strings["keys.status.missing.body"], tone = Tone.WARNING, icon = Icons.Outlined.Key)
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
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Initials(account.label, size = 40.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(account.label, style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusBadge(statusText(account.status), statusTone(account.status))
                    StatusBadge(Strings.format("accounts.card.health", card.health), healthTone(card.health))
                    card.pause?.let { StatusBadge(Strings["communities.paused"], Tone.DANGER) }
                }
            }
            PrimaryAction(account.status, onSignIn)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            LabelValue(Strings["accounts.card.groups"], card.groups.toString(), Modifier)
            LabelValue(Strings["accounts.card.postsToday"], card.postsToday.toString(), Modifier)
            LabelValue(
                Strings["accounts.card.warning"],
                card.lastWarning?.let(::lastWarningText) ?: Strings["accounts.card.noWarning"],
                Modifier,
            )
        }
        card.pause?.let { Banner(Strings["accounts.pause.${it.reason.name}"], tone = Tone.DANGER, icon = Icons.Outlined.PauseCircle) }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onAction(AccountDialog.ConfirmRemove(account.id)) }) {
                Text(Strings["accounts.remove"], color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

private fun statusTone(status: String): Tone = when (status) {
    AccountAuthStatus.READY.name -> Tone.SUCCESS
    AccountAuthStatus.STOPPED.name -> Tone.DANGER
    AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name, AccountAuthStatus.SIGNED_OUT.name -> Tone.WARNING
    else -> Tone.INFO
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

private fun healthTone(score: Int): Tone = when {
    score < AccountHealth.PAUSE_BELOW -> Tone.DANGER
    score < HEALTH_WATCH_BELOW -> Tone.WARNING
    else -> Tone.SUCCESS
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
    SectionCard(Strings["accounts.uninstall.heading"], Strings["accounts.uninstall.body"]) {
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
