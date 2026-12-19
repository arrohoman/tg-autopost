package autopost.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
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

    Column(modifier = keys, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Strings["queue.keys"], style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !busy, onClick = {
                run {
                    when (val r = withContext(services.io) { service.refreshFor(person) }) {
                        is Outcome.Ok -> Strings.format("queue.refreshed", r.value)
                        is Outcome.Err -> errorText(r.error)
                    }
                }
            }) { Text(Strings["queue.refresh"]) }
            if (can(Action.EDIT)) {
                OutlinedButton(enabled = !busy, onClick = {
                    run {
                        val report = withContext(services.io) {
                            approvals.postTexts.draftMissing(person.id).also { service.refresh(person.id) }
                        }
                        Strings.format("queue.drafted", report.drafted, report.failed.size)
                    }
                }) { Text(Strings["queue.draftMissing"]) }
            }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        if (items.isEmpty()) Text(Strings["queue.empty"])
        PausedProducts(service, services, person, version) { version++ }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(modifier = Modifier.width(300.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items.forEach { item -> QueueRow(item, item.post.id == selected) { selected = item.post.id } }
            }
            preview?.let { p ->
                PreviewPanel(
                    p,
                    actions = {
                        if (can(Action.APPROVE)) Button(enabled = !busy, onClick = ::approve) { Text(Strings["queue.approve"]) }
                        if (can(Action.REJECT)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                dialog = QueueDialog.REJECT
                            }) { Text(Strings["queue.reject"]) }
                        }
                        if (can(Action.EDIT)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                dialog = QueueDialog.EDIT
                            }) { Text(Strings["queue.edit"]) }
                        }
                        if (mayRedraft(::can)) {
                            OutlinedButton(enabled = !busy, onClick = { dialog = QueueDialog.REDRAFT }) {
                                Text(if (can(Action.REJECT)) Strings["queue.redraft"] else Strings["queue.askRedraft"])
                            }
                        }
                    },
                    batch = {
                        if (can(Action.APPROVE)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                run { batchText(withContext(services.io) { service.approveBatch(p.product.id, null, person) }) }
                            }) { Text(Strings["queue.batch.product"]) }
                            OutlinedButton(enabled = !busy, onClick = {
                                run { batchText(withContext(services.io) { service.approveBatch(null, p.post.language, person) }) }
                            }) { Text(Strings.format("queue.batch.language", languageName(p.post.language))) }
                        }
                    },
                )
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
    Text(Strings["queue.paused"], style = MaterialTheme.typography.titleSmall)
    paused.forEach { p ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(p.title)
            TextButton(onClick = { offUi.run({ service.resumeProduct(p.id, person) }) { onChanged() } }) { Text(Strings["queue.resume"]) }
        }
    }
}

private fun mayRedraft(can: (Action) -> Boolean) = can(Action.REJECT) || can(Action.REQUEST_REDRAFT)

@Composable
private fun QueueRow(item: QueueItem, chosen: Boolean, onClick: () -> Unit) {
    val border = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = Modifier.fillMaxWidth().border(1.dp, border).clickable(onClick = onClick).padding(8.dp),
    ) {
        Text(item.productTitle, style = MaterialTheme.typography.titleSmall)
        Text(languageName(item.post.language) + " · " + writerText(item.writer), style = MaterialTheme.typography.bodySmall)
        if (item.redraftAsked) Text(Strings["queue.redraftAsked"], color = MaterialTheme.colorScheme.tertiary)
    }
}

@Composable
private fun PreviewPanel(p: Preview, actions: @Composable () -> Unit, batch: @Composable () -> Unit) {
    var platform by remember(p.post.id) { mutableStateOf(Platform.TELEGRAM) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.width(560.dp)) {
        Text(p.product.title, style = MaterialTheme.typography.titleMedium)
        Text(
            Strings.format(
                "preview.header",
                languageName(p.post.language),
                Strings["readyState.${p.post.state.name}"],
                writerText(p.text.writer),
                p.post.template?.let { "${it.id} v${it.version}" } ?: Strings["preview.noTemplate"],
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { batch() }
        p.warnings.forEach { w ->
            val color = if (w.blocks) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
            Text((if (w.blocks) Strings["preview.blocks"] else "") + Strings["warning.${w.name}"], color = color)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Platform.entries.forEach { pl ->
                if (pl == platform) {
                    Button(onClick = {}) { Text(Strings["platform.${pl.name}"]) }
                } else {
                    OutlinedButton(onClick = { platform = pl }) { Text(Strings["platform.${pl.name}"]) }
                }
            }
        }
        p.platforms.firstOrNull { it.platform == platform }?.let { shown ->
            p.image?.let { PostImage(it) } ?: Text(Strings["preview.noImage"], style = MaterialTheme.typography.bodySmall)
            Text(shown.text, modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(8.dp))
            Text(
                shown.limit?.let { Strings.format("preview.length.limit", shown.length, it) }
                    ?: Strings.format("preview.length", shown.length),
                style = MaterialTheme.typography.bodySmall,
            )
            if (platform != Platform.TELEGRAM) Text(Strings["preview.v11"], style = MaterialTheme.typography.bodySmall)
        }
        Text(Strings["preview.back"], style = MaterialTheme.typography.titleSmall)
        Text(p.text.backTranslation)
        Text(Strings["preview.checks"], style = MaterialTheme.typography.titleSmall)
        Text(
            Strings.format(
                "preview.checks.line",
                p.lastCheckedAt?.let(::utc) ?: Strings["preview.never"],
                p.failedLoads,
                p.notFoundLoads,
                Strings["productState.${p.product.state.name}"],
            ),
        )
        Text(Strings["preview.destinations"], style = MaterialTheme.typography.titleSmall)
        if (p.destinations.isEmpty()) Text(Strings["preview.noDestinations"])
        p.destinations.forEach { d ->
            Text(
                Strings.format(
                    "preview.destination",
                    d.title,
                    d.rules.maxPostsPerDay,
                    d.rules.maxPostsPerWeek,
                    if (d.rules.linksAllowed) Strings["preview.links.on"] else Strings["preview.links.off"],
                    Strings["approval.${d.rules.approvalMode.name}"],
                ),
            )
        }
        Text(Strings["preview.languages"], style = MaterialTheme.typography.titleSmall)
        Text(
            p.languages.entries.sortedBy {
                it.key
            }.joinToString("   ") { (l, s) -> "${languageName(l)}: ${Strings["readyState.${s.name}"]}" },
        )
        if (p.events.isNotEmpty()) {
            Text(Strings["preview.events"], style = MaterialTheme.typography.titleSmall)
            p.events.forEach { e ->
                Text(
                    listOfNotNull(
                        utc(e.at),
                        e.actor,
                        Strings["decision.${e.kind.name}"],
                        e.reason?.let {
                            Strings["reason.${it.name}"]
                        },
                        e.note.ifBlank { null },
                    )
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun PostImage(file: Path) {
    val bitmap: ImageBitmap? = remember(file) {
        runCatching { org.jetbrains.skia.Image.makeFromEncoded(file.toFile().readBytes()).toComposeImageBitmap() }.getOrNull()
    }
    if (bitmap == null) {
        Text(Strings["preview.noImage"], style = MaterialTheme.typography.bodySmall)
    } else {
        Image(bitmap, contentDescription = Strings["preview.image"], modifier = Modifier.width(360.dp).heightIn(max = 360.dp))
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
