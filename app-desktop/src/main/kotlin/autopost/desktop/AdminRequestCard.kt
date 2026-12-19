package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.data.AdminRequestDraft
import autopost.core.data.AdminRequestRecord
import autopost.core.data.DestinationView
import autopost.core.domain.AdminRequestGate
import autopost.core.domain.AdminRequestKind
import autopost.core.domain.Outcome
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The admin request side of the Groups page, given only to people whose role allows finding groups. */
internal val LocalAdminRequests = staticCompositionLocalOf<GroupSearchService?> { null }

/**
 * Asking a group's admin for permission (PLAN.md Sprint 12, guardrail 5): a person writes or checks the words and presses
 * Send. One request per group, one follow-up after 7 days, at most 5 a day per account, none while the account is paused.
 * The answer is saved as a permission record on this tab; only that record lets the group be posted to.
 */
@Composable
internal fun AdminRequestCard(d: DestinationView, service: GroupSearchService, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    val view = remember(d.id, d.stage, version) { service.adminRequest(d.id) } ?: return
    var admin by remember(d.id) { mutableStateOf(view.draft?.adminUsername.orEmpty()) }
    var text by remember(d.id) { mutableStateOf(view.draft?.text ?: Strings.format("adminRequest.template", d.title)) }
    var message by remember(d.id) { mutableStateOf<Pair<String, Tone>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val gate = view.gate

    SectionCard(Strings["adminRequest.title"], gateText(gate)) {
        view.sent.forEach { s ->
            Text(
                Strings.format(
                    "adminRequest.sent",
                    Strings["adminRequest.kind.${s.kind.name}"],
                    "@${s.adminUsername}",
                    TIME.format(s.sentAt.atZone(ZoneId.systemDefault())),
                ),
            )
        }
        if (gate is AdminRequestGate.Allowed) {
            OutlinedTextField(admin, { admin = it }, label = { Text(Strings["adminRequest.admin"]) }, singleLine = true)
            OutlinedTextField(
                text,
                { text = it },
                label = { Text(Strings["adminRequest.words"]) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
            Text(Strings["adminRequest.help"])
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = {
                    service.saveDraft(d.id, AdminRequestDraft(admin, text))
                    message = Strings["adminRequest.draftSaved"] to Tone.SUCCESS
                }) { Text(Strings["adminRequest.saveDraft"]) }
                Button(enabled = !busy && admin.isNotBlank() && text.isNotBlank(), onClick = {
                    busy = true
                    scope.launch {
                        message = when (val r = service.sendAdminRequest(d.id, admin, text)) {
                            is Outcome.Ok -> when (val rec = r.value) {
                                is AdminRequestRecord.Recorded -> Strings["adminRequest.done"] to Tone.SUCCESS
                                is AdminRequestRecord.Refused -> gateText(rec.gate) to Tone.WARNING
                                AdminRequestRecord.NotFound -> Strings["find.problem.notFound"] to Tone.WARNING
                            }
                            is Outcome.Err -> describe(r.error) to Tone.WARNING
                        }
                        busy = false
                        version++
                        onChanged()
                    }
                }) {
                    Text(Strings[if (gate.kind == AdminRequestKind.FOLLOW_UP) "adminRequest.sendFollowUp" else "adminRequest.send"])
                }
            }
        }
        message?.let { (m, tone) -> Banner(m, tone = tone) }
    }
}

private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun gateText(gate: AdminRequestGate?): String = when (gate) {
    null -> Strings["find.problem.notFound"]
    is AdminRequestGate.Allowed -> Strings["adminRequest.gate.${gate.kind.name}"]
    AdminRequestGate.AlreadyAsked -> Strings["adminRequest.gate.asked"]
    is AdminRequestGate.FollowUpAt -> Strings.format("adminRequest.gate.followUpAt", TIME.format(gate.at.atZone(ZoneId.systemDefault())))
    is AdminRequestGate.DailyLimit -> Strings["adminRequest.gate.daily"]
    AdminRequestGate.StoppedByPeerFlood -> Strings["adminRequest.gate.paused"]
    AdminRequestGate.NotAtThisStage -> Strings["adminRequest.gate.stage"]
}
