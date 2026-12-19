package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.approvalbot.BotStatus
import autopost.core.domain.Action
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.Person
import autopost.core.domain.TeamPermissions
import kotlinx.coroutines.withContext

/**
 * The approval bot in Settings (owner only): the token (typed here, kept with DPAPI, never shown again), the bot's state,
 * a pairing code for each person and one-click unpairing. Pairings stay when the token changes.
 */
@Composable
fun BotPage(services: AppServices, owner: Person, bot: BotRunner) {
    // Only the owner gets here; the page checks again, as every Settings page does.
    if (!TeamPermissions.allows(owner, Action.EDIT_SETTINGS, PermissionOverrides.NONE)) return
    val offUi = rememberOffUi(services)
    val status by bot.status.collectAsState()
    var typed by remember { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var hasToken by remember { mutableStateOf(false) }
    // Reading the secret store is DPAPI work: off the UI thread.
    LaunchedEffect(version) { hasToken = withContext(services.io) { bot.hasToken() } }
    var code by remember { mutableStateOf<Pair<String, String>?>(null) }
    val pairings = remember(version) { services.bot.pairings().associateBy { it.personId } }
    val people = remember(version) { listOf(Person.owner()) + services.team.members().filter { it.active }.map { it.asPerson() } }

    Text(Strings["bot.help"], style = MaterialTheme.typography.bodySmall)
    Text(statusText(status), style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            typed,
            { typed = it.trim() },
            label = { Text(Strings["bot.token.type"]) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.width(380.dp),
        )
        Button(enabled = typed.isNotEmpty(), onClick = {
            val value = typed
            typed = ""
            offUi.run({ bot.saveToken(value, owner.id) }) { result ->
                message = when (result) {
                    BotRunner.TokenSave.SAVED -> null
                    BotRunner.TokenSave.NOT_A_TOKEN -> Strings["bot.token.bad"]
                    BotRunner.TokenSave.FAILED -> Strings["ai.key.failed"]
                }
                version++
            }
        }) { Text(Strings["bot.token.save"]) }
        if (hasToken) {
            TextButton(onClick = { offUi.run({ bot.removeToken(owner.id) }) { version++ } }) { Text(Strings["bot.token.remove"]) }
        }
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Text(Strings["bot.people"], style = MaterialTheme.typography.titleSmall)
    people.forEach { p ->
        val pairing = pairings[p.id]
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                Strings.format("bot.person", p.name, Strings["role.${p.role.name}"]) + " · " +
                    (if (pairing != null) Strings["bot.paired"] else Strings["bot.notPaired"]),
                modifier = Modifier.width(320.dp),
            )
            OutlinedButton(enabled = hasToken, onClick = { code = p.name to bot.pairingCode(p.id) }) { Text(Strings["bot.pair"]) }
            if (pairing != null) {
                TextButton(onClick = { offUi.run({ bot.unpair(p.id, owner.id) }) { version++ } }) { Text(Strings["bot.unpair"]) }
                TextButton(onClick = {
                    offUi.run({ services.bot.setAlerts(p.id, !pairing.alerts, owner.id) }) { version++ }
                }) { Text(if (pairing.alerts) Strings["bot.alerts.off"] else Strings["bot.alerts.on"]) }
            }
        }
    }
    code?.let { (name, digits) ->
        Text(
            Strings.format("bot.code", name, digits, (status as? BotStatus.Running)?.username ?: Strings["bot.yourBot"]),
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

private fun statusText(status: BotStatus): String = when (status) {
    BotStatus.Off -> Strings["bot.status.off"]
    is BotStatus.Running -> Strings.format("bot.status.running", status.username)
    BotStatus.BadToken -> Strings["bot.status.badToken"]
    is BotStatus.Problem -> Strings.format("bot.status.problem", status.kind)
}
