package autopost.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import autopost.core.data.RejectNote
import autopost.core.domain.Action
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.Platform
import autopost.core.domain.RejectReason
import autopost.core.domain.TeamPermissions
import autopost.pipeline.Preview
import autopost.pipeline.QueueItem
import autopost.pipeline.ReadyError
import autopost.pipeline.ReadyPostService
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private enum class QueueDialog { REJECT, REDRAFT, EDIT }

/**
 * The approval queue (PLAN.md Sprint 8): waiting posts on the left, the preview of the chosen one on the right.
 * Keys: A approve, R reject, E edit, D redraft, J next, K previous. Buttons a person's role does not allow are not shown,
 * and every press is checked again in the service.
 */
@Composable
fun QueueSection(approvals: Approvals, services: AppServices, person: Person) {
    val service = approvals.readyPosts
    var version by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf(emptyList<QueueItem>()) }
    var selected by remember { mutableStateOf<Long?>(null) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<QueueDialog?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val overrides = remember(version, person) { services.team.overrides() }
    fun can(action: Action) = TeamPermissions.allows(person, action, overrides)

    LaunchedEffect(version, person) {
        items = withContext(services.io) { service.queue(person) }
        if (items.none { it.post.id == selected }) selected = items.firstOrNull()?.post?.id
    }
    LaunchedEffect(selected, version) {
        preview = selected?.let { id -> withContext(services.io) { (service.preview(id, person) as? Outcome.Ok)?.value } }
    }

    fun run(block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            message = block()
            busy = false
            version++
            focus.requestFocus()
        }
    }

    fun approve() = selected?.let { id -> run { withContext(services.io) { service.approve(id, person) }.let { describe(it) } } }

    fun move(step: Int) {
        val i = items.indexOfFirst { it.post.id == selected }
        items.getOrNull((i + step).coerceIn(0, (items.size - 1).coerceAtLeast(0)))?.let { selected = it.post.id }
    }

    val keys = Modifier.focusRequester(focus).focusable().onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown || dialog != null || busy) return@onPreviewKeyEvent false
        when (e.key) {
            Key.A -> can(Action.APPROVE).also { if (it) approve() }
            Key.R -> can(Action.REJECT).also { if (it && selected != null) dialog = QueueDialog.REJECT }
            Key.E -> can(Action.EDIT).also { if (it && selected != null) dialog = QueueDialog.EDIT }
            Key.D -> mayRedraft(::can).also { if (it && selected != null) dialog = QueueDialog.REDRAFT }
            Key.J -> true.also { move(1) }
            Key.K -> true.also { move(-1) }
            else -> false
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Column(modifier = keys.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PageHeader(Strings["tabs.queue"], Strings.format("queue.subtitle", items.size)) {
            if (can(Action.EDIT)) {
                OutlinedButton(enabled = !busy, onClick = {
                    run {
                        val report = withContext(services.io) {
                            approvals.postTexts.draftMissing(person.id).also { service.refresh(person.id) }
                        }
                        Strings.format("queue.drafted", report.drafted, report.failed.size)
                    }
                }) {
                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(Strings["queue.draftMissing"])
                }
            }
            OutlinedButton(enabled = !busy, onClick = {
                run {
                    when (val r = withContext(services.io) { service.refreshFor(person) }) {
                        is Outcome.Ok -> Strings.format("queue.refreshed", r.value)
                        is Outcome.Err -> errorText(r.error)
                    }
                }
            }) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(Strings["queue.refresh"])
            }
        }
        message?.let { Banner(it, tone = Tone.INFO) }
        PausedProducts(service, services, person, version) { version++ }
        if (items.isEmpty()) {
            EmptyState(Icons.Outlined.Inbox, Strings["queue.empty"], Strings["queue.empty.body"])
        } else {
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SectionCard(modifier = Modifier.width(LIST_WIDTH).fillMaxHeight()) {
                    ScrollingColumn(modifier = Modifier.fillMaxSize(), padding = 0.dp, spacing = 2.dp) {
                        items.forEach { item -> QueueRow(item, item.post.id == selected) { selected = item.post.id } }
                    }
                    Text(
                        Strings["queue.keys"],
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                preview?.let { p ->
                    ScrollingColumn(modifier = Modifier.weight(1f).fillMaxHeight(), padding = 0.dp, spacing = 12.dp) {
                        PreviewPanel(
                            p,
                            actions = {
                                if (can(Action.APPROVE)) {
                                    Button(enabled = !busy, onClick = ::approve) {
                                        Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(Strings["queue.approve"])
                                    }
                                }
                                if (can(Action.EDIT)) {
                                    OutlinedButton(enabled = !busy, onClick = {
                                        dialog = QueueDialog.EDIT
                                    }) { Text(Strings["queue.edit"]) }
                                }
                                if (can(Action.REJECT)) {
                                    OutlinedButton(enabled = !busy, onClick = {
                                        dialog = QueueDialog.REJECT
                                    }) { Text(Strings["queue.reject"]) }
                                }
                                if (mayRedraft(::can)) {
                                    TextButton(enabled = !busy, onClick = { dialog = QueueDialog.REDRAFT }) {
                                        Text(if (can(Action.REJECT)) Strings["queue.redraft"] else Strings["queue.askRedraft"])
                                    }
                                }
                            },
                            batch = {
                                if (can(Action.APPROVE)) {
                                    TextButton(enabled = !busy, onClick = {
                                        run { batchText(withContext(services.io) { service.approveBatch(p.product.id, null, person) }) }
                                    }) { Text(Strings["queue.batch.product"]) }
                                    TextButton(enabled = !busy, onClick = {
                                        run { batchText(withContext(services.io) { service.approveBatch(null, p.post.language, person) }) }
                                    }) { Text(Strings.format("queue.batch.language", languageName(p.post.language))) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    val current = preview
    when (dialog) {
        QueueDialog.REJECT, QueueDialog.REDRAFT -> ReasonDialog(
            redraft = dialog == QueueDialog.REDRAFT,
            onClose = { dialog = null },
        ) { note ->
            val id = selected
            val redraft = dialog == QueueDialog.REDRAFT
            dialog = null
            if (id != null) {
                run {
                    if (redraft) {
                        when (val r = withContext(services.io) { service.redraft(id, person, note) }) {
                            is Outcome.Ok -> Strings["queue.redraft.done"]
                            is Outcome.Err -> errorText(r.error)
                        }
                    } else {
                        describe(withContext(services.io) { service.reject(id, person, note) })
                    }
                }
            }
        }
        QueueDialog.EDIT -> if (current != null) {
            EditDialog(current.text.text, current.text.backTranslation, onClose = { dialog = null }) { text, back ->
                dialog = null
                run { describe(withContext(services.io) { service.edit(current.post.id, person, text, back) }) }
            }
        }
        null -> Unit
    }
}

/** Products whose posting someone paused from the bot, each with Resume for those allowed to pause. */
@Composable
private fun PausedProducts(service: ReadyPostService, services: AppServices, person: Person, version: Int, onChanged: () -> Unit) {
    val offUi = rememberOffUi(services)
    var paused by remember { mutableStateOf(emptyList<autopost.core.data.CatalogProduct>()) }
    LaunchedEffect(version, person) { paused = withContext(services.io) { service.pausedProducts(person) } }
    if (paused.isEmpty()) return
    SectionCard(Strings["queue.paused"], Strings["queue.paused.body"]) {
        paused.forEach { p ->
            ListRow(p.title, leading = Icons.Outlined.PauseCircle) {
                TextButton(onClick = {
                    offUi.run({ service.resumeProduct(p.id, person) }) { onChanged() }
                }) { Text(Strings["queue.resume"]) }
            }
        }
    }
}

private fun mayRedraft(can: (Action) -> Boolean) = can(Action.REJECT) || can(Action.REQUEST_REDRAFT)

@Composable
private fun QueueRow(item: QueueItem, chosen: Boolean, onClick: () -> Unit) {
    ListRow(
        title = item.productTitle,
        subtitle = languageName(item.post.language) + " · " + writerText(item.writer),
        selected = chosen,
        onClick = onClick,
    ) {
        if (item.redraftAsked) StatusBadge(Strings["queue.redraftAsked.short"], Tone.WARNING)
    }
}

@Composable
private fun PreviewPanel(p: Preview, actions: @Composable () -> Unit, batch: @Composable () -> Unit) {
    var platform by remember(p.post.id) { mutableStateOf(Platform.TELEGRAM) }
    SectionCard {
        Text(p.product.title, style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusBadge(languageName(p.post.language), Tone.INFO)
            StatusBadge(writerText(p.text.writer))
            StatusBadge(
                p.post.template?.let { Strings.format("preview.template", it.id, it.version) } ?: Strings["preview.noTemplate.badge"],
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { batch() }
    }
    p.warnings.forEach { w ->
        Banner(
            title = Strings["warning.${w.name}"],
            body = if (w.blocks) Strings["preview.blocks.body"] else null,
            tone = if (w.blocks) Tone.DANGER else Tone.WARNING,
            icon = if (w.blocks) Icons.Outlined.Block else Icons.Outlined.Info,
        )
    }
    SectionCard(Strings["preview.post"], trailing = {
        SegmentedTabs(Platform.entries, platform, { Strings["platform.${it.name}"] }) { platform = it }
    }) {
        p.platforms.firstOrNull { it.platform == platform }?.let { shown ->
            p.image?.let { PostImage(it) }
            Text(
                shown.text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxWidth().clip(
                    MaterialTheme.shapes.large,
                ).background(MaterialTheme.colorScheme.surfaceVariant).padding(14.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    shown.limit?.let { Strings.format("preview.length.limit", shown.length, it) }
                        ?: Strings.format("preview.length", shown.length),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (p.image ==
                    null
                ) {
                    Text(
                        Strings["preview.noImage"],
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (platform !=
                Platform.TELEGRAM
            ) {
                Text(
                    Strings["preview.v11"],
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    SectionCard(Strings["preview.back"]) { Text(p.text.backTranslation, style = MaterialTheme.typography.bodyLarge) }
    SectionCard(Strings["preview.details"]) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            LabelValue(Strings["preview.checks"], p.lastCheckedAt?.let(::utc) ?: Strings["preview.never"])
            LabelValue(Strings["preview.state"], Strings["productState.${p.product.state.name}"])
            LabelValue(Strings["preview.failed"], Strings.format("preview.failed.value", p.failedLoads, p.notFoundLoads))
        }
        Text(Strings["preview.destinations"], style = MaterialTheme.typography.titleSmall)
        if (p.destinations.isEmpty()) Text(Strings["preview.noDestinations"], style = MaterialTheme.typography.bodySmall)
        p.destinations.forEach { d ->
            ListRow(
                d.title,
                Strings.format("preview.destination.line", d.rules.maxPostsPerDay, d.rules.maxPostsPerWeek),
                leading = Icons.Outlined.Groups,
            ) {
                StatusBadge(if (d.rules.linksAllowed) Strings["preview.links.on"] else Strings["preview.links.off"])
            }
        }
        Text(Strings["preview.languages"], style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            p.languages.entries.sortedBy { it.key }.forEach { (l, state) ->
                StatusBadge("${languageName(l)} · ${Strings["readyState.${state.name}"]}", toneOf(state))
            }
        }
    }
    if (p.events.isNotEmpty()) {
        SectionCard(Strings["preview.events"]) {
            p.events.forEach { e ->
                ListRow(
                    Strings["decision.${e.kind.name}"] + (e.reason?.let { " · " + Strings["reason.${it.name}"] } ?: ""),
                    listOfNotNull(utc(e.at), e.actor, e.note.ifBlank { null }).joinToString(" · "),
                    leading = Icons.Outlined.History,
                )
            }
        }
    }
}

private fun toneOf(state: autopost.core.domain.ReadyPostState): Tone = when (state) {
    autopost.core.domain.ReadyPostState.APPROVED -> Tone.SUCCESS
    autopost.core.domain.ReadyPostState.WAITING -> Tone.WARNING
    autopost.core.domain.ReadyPostState.REJECTED -> Tone.DANGER
    autopost.core.domain.ReadyPostState.STALE -> Tone.NEUTRAL
}

@Composable
private fun PostImage(file: Path) {
    val bitmap: ImageBitmap? = remember(file) {
        runCatching { org.jetbrains.skia.Image.makeFromEncoded(file.toFile().readBytes()).toComposeImageBitmap() }.getOrNull()
    }
    if (bitmap == null) {
        Text(Strings["preview.noImage"], style = MaterialTheme.typography.bodySmall)
    } else {
        Image(
            bitmap,
            contentDescription = Strings["preview.image"],
            modifier = Modifier.width(420.dp).heightIn(max = 420.dp).clip(MaterialTheme.shapes.large),
        )
    }
}

/** The reason chip every reject and redraft carries, with an optional note. */
@Composable
private fun ReasonDialog(redraft: Boolean, onClose: () -> Unit, onDone: (RejectNote) -> Unit) {
    var reason by remember { mutableStateOf<RejectReason?>(null) }
    var note by remember { mutableStateOf("") }
    val reasons = if (redraft) RejectReason.entries.filter { it.blamesWords } else RejectReason.entries
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (redraft) Strings["queue.redraft"] else Strings["queue.reject"]) },
        text = {
            Column {
                Text(Strings["reason.pick"])
                reasons.forEach { r -> Choice(Strings["reason.${r.name}"], reason == r) { reason = r } }
                Field(Strings["reason.note"], note) { note = it.take(MAX_NOTE) }
            }
        },
        confirmButton = {
            Button(enabled = reason != null, onClick = {
                reason?.let { onDone(RejectNote(it, note.trim())) }
            }) { Text(Strings["reason.send"]) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

/** A person's own words. They still carry {price} and are checked and approved like any draft. */
@Composable
private fun EditDialog(text: String, back: String, onClose: () -> Unit, onSave: (String, String) -> Unit) {
    var words by remember { mutableStateOf(text) }
    var english by remember { mutableStateOf(back) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Strings["queue.edit"]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(Strings["edit.help"], style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(words, {
                    words = it
                }, label = { Text(Strings["edit.words"]) }, modifier = Modifier.width(520.dp).heightIn(min = 140.dp))
                OutlinedTextField(english, {
                    english = it
                }, label = { Text(Strings["edit.back"]) }, modifier = Modifier.width(520.dp).heightIn(min = 100.dp))
            }
        },
        confirmButton = {
            Button(enabled = words.isNotBlank() && english.isNotBlank(), onClick = {
                onSave(words, english)
            }) { Text(Strings["edit.save"]) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

private fun describe(result: Outcome<*, ReadyError>): String = when (result) {
    is Outcome.Ok -> Strings["queue.done"]
    is Outcome.Err -> errorText(result.error)
}

private fun errorText(error: ReadyError): String = when (error) {
    is ReadyError.Refused -> Strings["refusal.${error.refusal.name}"]
    ReadyError.NotFound -> Strings["queue.error.notFound"]
    is ReadyError.AlreadyDecided -> Strings.format("queue.error.decided", Strings["readyState.${error.state.name}"])
    ReadyError.OutOfDate -> Strings["queue.error.outOfDate"]
    is ReadyError.Blocked -> Strings.format("queue.error.blocked", error.warnings.joinToString("; ") { Strings["warning.${it.name}"] })
    ReadyError.RedraftNeedsWordsReason -> Strings["queue.error.redraftReason"]
    is ReadyError.Words -> Strings.format("queue.error.words", error.error.toString())
    ReadyError.ProductNotPostable -> Strings["queue.error.notPostable"]
}

private fun batchText(results: Map<Long, Outcome<*, ReadyError>>): String =
    Strings.format("queue.batch.done", results.values.count { it is Outcome.Ok }, results.values.count { it is Outcome.Err })

private fun languageName(code: String) = LaunchLanguages.byCode(code)?.name ?: code

private fun writerText(writer: String): String = when {
    writer.startsWith("person:") -> Strings.format("writer.person", writer.removePrefix("person:"))
    else -> Strings.format("writer.ai", writer.substringBefore(":"))
}

private fun utc(instant: Instant): String = UTC_TIME.format(instant.atOffset(ZoneOffset.UTC))

private val UTC_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
private const val MAX_NOTE = 500
private val LIST_WIDTH = 320.dp
