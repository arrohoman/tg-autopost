package autopost.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.core.data.PinLock
import autopost.core.data.SetPinResult
import autopost.core.data.TeamMember
import autopost.core.data.UnlockResult
import autopost.core.domain.Person
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Shown at start (when a PIN is set) and after Lock now. Each person picks their name and types their own PIN, so the
 * app opens as that person and logs what they do under their name (PLAN.md Sprint 8).
 */
@Composable
fun LockScreen(services: AppServices, onUnlocked: (Person) -> Unit) {
    val members = remember { services.team.canUnlock() }
    var who by remember { mutableStateOf<TeamMember?>(null) }
    var pin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy || pin.isEmpty()) return
        busy = true
        val attempt = pin.toCharArray()
        val member = who
        pin = ""
        scope.launch {
            // PIN hashing is deliberately slow; keep it off the UI thread.
            val result = withContext(services.io) {
                (
                    if (member ==
                        null
                    ) {
                        services.pinLock.unlock(attempt)
                    } else {
                        services.team.unlock(member.id, attempt)
                    }
                    ).also { attempt.fill(' ') }
            }
            busy = false
            when (result) {
                UnlockResult.Unlocked -> onUnlocked(member?.asPerson() ?: Person.owner())
                // No owner PIN means the owner is the only person; a member without one cannot open the app.
                UnlockResult.NoPinSet -> if (member == null) onUnlocked(Person.owner()) else message = Strings["lock.memberUnavailable"]
                is UnlockResult.WrongPin -> message = wrongPinMessage(result.triesBeforeWait)
                is UnlockResult.MustWait -> message = Strings.format("lock.wait", localTime(result.until))
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(LocalStatusColors.current.canvas), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.width(400.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(modifier = Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(32.dp),
                )
                Text(Strings["lock.title"], style = MaterialTheme.typography.headlineSmall)
                if (members.isNotEmpty()) {
                    Text(
                        Strings["lock.who"],
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        ListRow(Strings["lock.owner"], selected = who == null, onClick = { who = null })
                        members.forEach { m ->
                            ListRow(m.name, Strings["role.${m.role.name}"], selected = who?.id == m.id, onClick = { who = m })
                        }
                    }
                }
                Text(
                    Strings["lock.prompt"],
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PinField(Strings["lock.pin"], pin, onChange = { pin = it }, onDone = ::submit)
                Button(onClick = ::submit, enabled = !busy && pin.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) Strings["lock.checking"] else Strings["lock.unlock"])
                }
                message?.let { Banner(it, tone = Tone.DANGER) }
            }
        }
    }
}

/** Set a first PIN, or change it (which needs the current one). */
@Composable
fun PinDialog(pinLock: PinLock, io: CoroutineDispatcher, changing: Boolean, onClose: (saved: Boolean) -> Unit) {
    var current by remember { mutableStateOf("") }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun save() {
        if (busy) return
        if (first != second) {
            message = Strings["pin.dialog.mismatch"]
            return
        }
        busy = true
        val newPin = first.toCharArray()
        val currentPin = current.takeIf { changing }?.toCharArray()
        scope.launch {
            val result = withContext(io) {
                pinLock.setPin(newPin, currentPin).also {
                    newPin.fill(' ')
                    currentPin?.fill(' ')
                }
            }
            busy = false
            when (result) {
                SetPinResult.Done -> onClose(true)
                is SetPinResult.Refused -> message = Strings["pin.problem.${result.problem.name}"]
                is SetPinResult.CurrentPinWrong -> message = when (val u = result.unlock) {
                    is UnlockResult.MustWait -> Strings.format("lock.wait", localTime(u.until))
                    else -> Strings["pin.current.wrong"]
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { onClose(false) },
        title = { Text(if (changing) Strings["pin.dialog.title.change"] else Strings["pin.dialog.title.set"]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (changing) PinField(Strings["pin.dialog.current"], current, { current = it }, onDone = {})
                PinField(Strings["pin.dialog.new"], first, { first = it }, onDone = {})
                PinField(Strings["pin.dialog.repeat"], second, { second = it }, onDone = ::save)
                message?.let { Banner(it, tone = Tone.DANGER) }
            }
        },
        confirmButton = { Button(onClick = ::save, enabled = !busy && first.isNotEmpty()) { Text(Strings["pin.dialog.save"]) } },
        dismissButton = { TextButton(onClick = { onClose(false) }) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

@Composable
fun StartupErrorScreen(messageKey: String, logsDir: String) {
    Box(modifier = Modifier.fillMaxSize().background(LocalStatusColors.current.canvas).padding(40.dp)) {
        SectionCard(Strings["startup.title"]) {
            Banner(Strings[messageKey], tone = Tone.DANGER)
            Text(Strings.format("startup.logs", logsDir), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun PinField(label: String, value: String, onChange: (String) -> Unit, onDone: () -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(MAX_PIN_INPUT)) },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { e ->
            // Enter unlocks or saves, so a PIN can be typed without reaching for the mouse.
            if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                onDone()
                true
            } else {
                false
            }
        },
    )
}

private fun wrongPinMessage(triesBeforeWait: Int): String =
    if (triesBeforeWait > 0) Strings.format("lock.wrong.some", triesBeforeWait) else Strings["lock.wrong.last"]

// Display only: shows the wait in the PC's own time. Logic stays in UTC.
private fun localTime(instant: Instant): String = TIME.format(instant.atZone(ZoneId.systemDefault()))

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
private const val MAX_PIN_INPUT = 12
