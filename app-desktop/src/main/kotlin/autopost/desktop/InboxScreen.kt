package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.data.ContactView
import autopost.core.data.InquiryView
import autopost.core.domain.InquiryKind
import autopost.core.domain.InquiryOutcome
import autopost.core.domain.Person
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class InboxTab { MESSAGES, CONTACTS }

/**
 * Inbox (PLAN.md Sprint 13): replies to our posts and private messages from people. A person reads, answers (typed by
 * them, sent on one press), closes it as sold, no sale or spam, and may keep the sender as a contact. The owner assigns
 * each inquiry by hand; others see only theirs. Everything stays on this PC and is deleted on request (guardrail 10).
 */
@Composable
fun InboxSection(services: AppServices, telegram: TelegramService, person: Person, gate: LiveGate) {
    val service = remember(person) { InboxService(services, telegram, { person }) { gate.buildMaySend() } }
    var tab by remember { mutableStateOf(InboxTab.MESSAGES) }
    var version by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf(emptyList<InquiryView>()) }
    var contacts by remember { mutableStateOf(emptyList<ContactView>()) }
    var open by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(person, version) {
        withContext(services.io) {
            items = service.list()
            contacts = service.contacts()
        }
    }
    Column(modifier = Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PageHeader(Strings["tabs.inbox"], Strings["inbox.subtitle"]) {
            TextButton(onClick = { version++ }) { Text(Strings["inbox.refresh"]) }
        }
        // Contacts are the owner's alone.
        if (service.isOwner()) SegmentedTabs(InboxTab.entries, tab, { Strings["inbox.tab.${it.name}"] }) { tab = it }
        when (tab) {
            InboxTab.MESSAGES -> Messages(service, services, items, open, { open = it }) { version++ }
            InboxTab.CONTACTS -> Contacts(service, services, contacts) { version++ }
        }
    }
}

@Composable
private fun Messages(
    service: InboxService,
    services: AppServices,
    items: List<InquiryView>,
    open: Long?,
    onOpen: (Long) -> Unit,
    onChanged: () -> Unit,
) {
    if (items.isEmpty()) {
        EmptyState(Icons.Outlined.Inbox, Strings["inbox.empty"], Strings["inbox.empty.body"])
        return
    }
    val chosen = items.firstOrNull { it.id == open } ?: items.first()
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxSize()) {
        SectionCard(modifier = Modifier.width(340.dp).fillMaxHeight()) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                items.forEach { q ->
                    ListRow(q.fromName, q.text.lineSequence().first().take(PREVIEW), selected = q.id == chosen.id, onClick = {
                        onOpen(q.id)
                    }) {
                        StatusBadge(Strings["inbox.kind.${q.kind.name}"], if (q.kind == InquiryKind.REPLY) Tone.INFO else Tone.NEUTRAL)
                        q.outcome?.let { StatusBadge(Strings["inbox.outcome.${it.name}"], outcomeTone(it)) }
                    }
                }
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            key(chosen.id) { Detail(service, services, chosen, onChanged) }
        }
    }
}

@Composable
private fun Detail(service: InboxService, services: AppServices, q: InquiryView, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var reply by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<Pair<String, Tone>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var replies by remember { mutableStateOf(emptyList<autopost.core.data.InquiryReply>()) }
    LaunchedEffect(q.id, busy) { replies = withContext(services.io) { service.replies(q.id) } }
    ScrollingColumn(padding = 0.dp, spacing = 12.dp) {
        SectionCard(q.fromName, listOfNotNull(q.fromUsername?.let { "@$it" }, shownAt(q.receivedAt)).joinToString(" · ")) {
            Text(q.text)
            replies.forEach { r ->
                Text(Strings.format("inbox.replied", shownAt(r.sentAt), r.text), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SectionCard(Strings["inbox.answer"], Strings["inbox.answer.help"]) {
            OutlinedTextField(reply, {
                reply = it
            }, label = { Text(Strings["inbox.reply"]) }, modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp))
            Button(enabled = !busy && reply.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    val problem = service.reply(q.id, reply)
                    message =
                        if (problem ==
                            null
                        ) {
                            Strings["inbox.sent"] to Tone.SUCCESS
                        } else {
                            Strings["inbox.problem.${problem.name}"] to Tone.WARNING
                        }
                    if (problem == null) reply = ""
                    busy = false
                    onChanged()
                }
            }) { Text(Strings["inbox.send"]) }
            message?.let { (m, t) -> Banner(m, tone = t) }
        }
        SectionCard(Strings["inbox.close"]) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InquiryOutcome.entries.forEach { o ->
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(services.io) { service.setOutcome(q.id, if (q.outcome == o) null else o) }
                            onChanged()
                        }
                    }) { Text((if (q.outcome == o) "✓ " else "") + Strings["inbox.outcome.${o.name}"]) }
                }
            }
            if (service.isOwner()) Assign(service, services, q, onChanged)
        }
        if (service.isOwner()) {
            SectionCard(Strings["inbox.privacy"], Strings["inbox.privacy.help"]) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(services.io) { service.saveContact(q.id) }
                            message = Strings["inbox.contactSaved"] to Tone.SUCCESS
                            onChanged()
                        }
                    }) { Text(Strings["inbox.saveContact"]) }
                    ConfirmDelete(Strings["inbox.forget"]) {
                        scope.launch {
                            withContext(services.io) { service.forgetSender(q.id) }
                            onChanged()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Assign(service: InboxService, services: AppServices, q: InquiryView, onChanged: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var members by remember { mutableStateOf(emptyList<autopost.core.data.TeamMember>()) }
    LaunchedEffect(Unit) { members = withContext(services.io) { service.assignable() } }
    fun pick(to: String?) {
        open = false
        scope.launch {
            withContext(services.io) { service.assign(q.id, to) }
            onChanged()
        }
    }
    val current = members.firstOrNull { Person.memberId(it.id) == q.assignedTo }?.name ?: Strings["inbox.assign.nobody"]
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Strings.format("inbox.assigned", current))
        Box {
            TextButton(onClick = { open = true }) { Text(Strings["inbox.assign"]) }
            DropdownMenu(open, { open = false }) {
                DropdownMenuItem({ Text(Strings["inbox.assign.nobody"]) }, onClick = { pick(null) })
                members.forEach { m -> DropdownMenuItem({ Text(m.name) }, onClick = { pick(Person.memberId(m.id)) }) }
            }
        }
    }
}

@Composable
private fun Contacts(service: InboxService, services: AppServices, contacts: List<ContactView>, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    fun run(action: () -> Unit) {
        scope.launch {
            withContext(services.io) { action() }
            onChanged()
        }
    }
    if (contacts.isEmpty()) {
        EmptyState(Icons.Outlined.Person, Strings["contacts.empty"], Strings["contacts.empty.body"])
        return
    }
    ScrollingColumn(padding = 0.dp, spacing = 12.dp) {
        Banner(Strings["contacts.privacy"], tone = Tone.INFO)
        contacts.forEach { c ->
            var notes by remember(c.id) { mutableStateOf(c.notes) }
            SectionCard(c.name, c.username?.let { "@$it" }) {
                OutlinedTextField(notes, { notes = it }, label = { Text(Strings["contacts.notes"]) }, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { run { service.setNotes(c.id, notes) } }) { Text(Strings["contacts.saveNotes"]) }
                    ConfirmDelete(Strings["contacts.delete"]) { run { service.deleteContact(c.id) } }
                }
            }
        }
    }
}

/** A delete that cannot be undone: the first press asks, the second deletes. */
@Composable
private fun ConfirmDelete(label: String, onConfirm: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    TextButton(onClick = {
        if (armed) onConfirm() else armed = true
    }) { Text(if (armed) Strings["inbox.confirm"] else label, color = MaterialTheme.colorScheme.error) }
}

private fun outcomeTone(o: InquiryOutcome): Tone = when (o) {
    InquiryOutcome.SOLD -> Tone.SUCCESS
    InquiryOutcome.NO_SALE -> Tone.NEUTRAL
    InquiryOutcome.SPAM -> Tone.DANGER
}

private const val PREVIEW = 80
