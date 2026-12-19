package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import autopost.core.data.DestinationView
import autopost.core.data.PermissionSaveError
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.CommunityStages
import autopost.core.domain.DestinationResume
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionState
import autopost.core.domain.PermissionStatus
import autopost.core.domain.RuleSet
import autopost.core.domain.StageMove
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** The Communities tab: a Refresh button per signed-in account, then one card per destination. */
@Composable
fun CommunitiesSection(communities: CommunityService, telegram: TelegramService) {
    val accounts by telegram.cards.collectAsState()
    val destinations by communities.destinations.collectAsState()
    var open by remember { mutableStateOf<Long?>(null) }
    val labels = accounts.associate { it.account.id to it.account.label }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Strings["communities.heading"], style = MaterialTheme.typography.titleMedium)
        Text(Strings["communities.body"], style = MaterialTheme.typography.bodySmall)
        accounts.filter {
            it.account.status == AccountAuthStatus.READY.name
        }.forEach { RefreshRow(it.account.id, it.account.label, communities) }
        if (destinations.isEmpty()) Text(Strings["communities.empty"], style = MaterialTheme.typography.bodyMedium)
        destinations.forEach { d -> DestinationCard(d, labels[d.accountId].orEmpty(), onOpen = { open = d.id }) }
    }
    open?.let { id -> destinations.firstOrNull { it.id == id }?.let { DestinationWindow(it, communities, onClose = { open = null }) } }
}

@Composable
private fun RefreshRow(accountId: Long, label: String, communities: CommunityService) {
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                message = when (val r = communities.refresh(accountId)) {
                    is Outcome.Ok -> Strings.format(
                        "communities.refreshed",
                        r.value.added,
                        r.value.updated,
                        r.value.moved,
                        r.value.notAMember,
                    )
                    is Outcome.Err -> refreshProblemText(r.error)
                }
                busy = false
            }
        }) { Text(Strings.format("communities.refresh", label)) }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun refreshProblemText(problem: RefreshProblem): String = when (problem) {
    RefreshProblem.NotSignedIn -> Strings["communities.refresh.notSignedIn"]
    is RefreshProblem.FloodWait -> Strings.format("communities.refresh.flood", problem.seconds)
    is RefreshProblem.Telegram -> Strings.format("signin.telegramError", problem.message)
}

@Composable
private fun DestinationCard(d: DestinationView, accountLabel: String, onOpen: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(d.title + (d.username?.let { "  @$it" } ?: ""), style = MaterialTheme.typography.bodyLarge)
                Text(
                    Strings.format("communities.card.line", Strings["kind.${d.kind.name}"], accountLabel, Strings["stage.${d.stage.name}"]),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(permissionText(d.permission, d.timeZone), style = MaterialTheme.typography.bodySmall)
                d.pause?.let {
                    Text(
                        Strings["destination.pause.${it.reason.name}"],
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            TextButton(onClick = onOpen) { Text(Strings["communities.open"]) }
        }
    }
}

private fun permissionText(state: PermissionState, zone: ZoneId): String = when (state) {
    PermissionState.None -> Strings["permission.state.none"]
    is PermissionState.Valid -> Strings.format("permission.state.valid", date(state.record.reviewAt, zone))
    is PermissionState.ReviewDue -> Strings.format("permission.state.due", date(state.record.reviewAt, zone))
    is PermissionState.NotAllowed -> Strings["permission.state.no"]
}

private val DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

private fun date(instant: Instant, zone: ZoneId): String = DATE.format(instant.atZone(zone))

private enum class DestinationTab { OVERVIEW, PERMISSION, RULES }

/** One destination: its stage and pause, its permission record, its rules. */
@Composable
private fun DestinationWindow(d: DestinationView, communities: CommunityService, onClose: () -> Unit) {
    var tab by remember { mutableStateOf(DestinationTab.OVERVIEW) }
    DialogWindow(onCloseRequest = onClose, state = rememberDialogState(size = DpSize(780.dp, 760.dp)), title = d.title) {
        MaterialTheme {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DestinationTab.entries.forEach { t ->
                        if (t == tab) {
                            Button(onClick = {}) { Text(Strings["destination.tab.${t.name}"]) }
                        } else {
                            OutlinedButton(onClick = { tab = t }) { Text(Strings["destination.tab.${t.name}"]) }
                        }
                    }
                }
                when (tab) {
                    DestinationTab.OVERVIEW -> OverviewTab(d, communities)
                    DestinationTab.PERMISSION -> PermissionTab(d, communities)
                    DestinationTab.RULES -> RulesTab(d, communities)
                }
                TextButton(onClick = onClose) { Text(Strings["signin.close"]) }
            }
        }
    }
}

@Composable
private fun OverviewTab(d: DestinationView, communities: CommunityService) {
    var message by remember(d.id) { mutableStateOf<String?>(null) }
    var zone by remember(d.id) { mutableStateOf(d.timeZone.id) }
    Text(Strings.format("destination.stage", Strings["stage.${d.stage.name}"]), style = MaterialTheme.typography.titleSmall)
    Text(if (d.dryRun) Strings["destination.dryRun"] else Strings["destination.live"], style = MaterialTheme.typography.bodySmall)
    if (communities.maySwitchLive()) {
        OutlinedButton(onClick = {
            message = when (communities.setLive(d.id, live = d.dryRun)) {
                LiveSwitch.Done -> null
                LiveSwitch.NotFound -> Strings["queue.error.notFound"]
                LiveSwitch.OwnerOnly -> Strings["refusal.OWNER_ONLY"]
                LiveSwitch.BuildIsDryRun -> Strings["destination.live.buildDryRun"]
                LiveSwitch.NeedsPermission -> Strings["destination.live.needsPermission"]
            }
        }) { Text(if (d.dryRun) Strings["destination.goLive"] else Strings["destination.backToDryRun"]) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CommunityStages.allowed.getValue(d.stage).forEach { next ->
            OutlinedButton(onClick = {
                message = when (communities.setStage(d.id, next)) {
                    StageMove.Allowed -> null
                    StageMove.NeedsPermission -> Strings["destination.stage.needsPermission"]
                    StageMove.NotInTable -> Strings["destination.stage.notAllowed"]
                }
            }) { Text(Strings["stage.${next.name}"]) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (d.pause == null) {
            OutlinedButton(onClick = { communities.pause(d.id) }) { Text(Strings["accounts.pause"]) }
        } else {
            Button(onClick = { message = resumeText(communities.resume(d.id)) }) { Text(Strings["accounts.resume"]) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(zone, {
            zone = it
        }, label = { Text(Strings["destination.timeZone"]) }, singleLine = true, modifier = Modifier.width(280.dp))
        OutlinedButton(onClick = {
            message =
                if (communities.setTimeZone(d.id, zone)) Strings["destination.saved"] else Strings["destination.timeZone.bad"]
        }) {
            Text(Strings["pin.dialog.save"])
        }
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

private fun resumeText(result: DestinationResume): String? = when (result) {
    DestinationResume.Allowed, DestinationResume.NotPaused -> null
    DestinationResume.NeedsValidPermission -> Strings["destination.resume.needsPermission"]
    DestinationResume.NeedsPostingStage -> Strings["destination.resume.needsStage"]
    DestinationResume.NotAMember -> Strings["destination.resume.notMember"]
}

/** The current record, then a form for a new version. A record is never edited: a change is a new version. */
@Composable
private fun PermissionTab(d: DestinationView, communities: CommunityService) {
    val latest = remember(d.id, d.permission) { communities.latestPermission(d.id) }
    latest?.let { PermissionSummary(it, d.timeZone) } ?: Text(Strings["permission.state.none"])
    Text(Strings["permission.form.heading"], style = MaterialTheme.typography.titleSmall)
    PermissionForm(d, communities)
}

@Composable
private fun PermissionSummary(r: PermissionRecord, zone: ZoneId) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            Strings.format("permission.summary.status", Strings["permission.status.${r.status.name}"]),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(Strings.format("permission.summary.who", r.grantedBy, date(r.grantedAt, zone)))
        Text(Strings.format("permission.summary.proof", r.proof))
        if (r.content.isNotBlank()) Text(Strings.format("permission.summary.content", r.content))
        Text(Strings.format("permission.summary.terms", termsText(r.terms)))
        Text(Strings.format("permission.summary.review", date(r.reviewAt, zone)))
    }
}

private fun termsText(terms: RuleSet): String = listOfNotNull(
    terms.maxPostsPerDay?.let { Strings.format("terms.perDay", it) },
    terms.maxPostsPerWeek?.let { Strings.format("terms.perWeek", it) },
    terms.linksAllowed?.let { if (it) Strings["terms.links.yes"] else Strings["terms.links.no"] },
).joinToString(", ").ifEmpty { Strings["terms.none"] }

@Composable
private fun PermissionForm(d: DestinationView, communities: CommunityService) {
    val today = remember { LocalDate.now(d.timeZone) }
    var allowed by remember { mutableStateOf(true) }
    var who by remember { mutableStateOf("") }
    var given by remember { mutableStateOf(DATE.format(today)) }
    var proof by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var perDay by remember { mutableStateOf("") }
    var perWeek by remember { mutableStateOf("") }
    var links by remember { mutableStateOf<Boolean?>(null) }
    var review by remember { mutableStateOf(DATE.format(today.plusDays(autopost.core.domain.Defaults.PERMISSION_REVIEW_DAYS))) }
    var message by remember { mutableStateOf<String?>(null) }

    Choice(Strings["permission.status.ALLOWED"], allowed) { allowed = true }
    Choice(Strings["permission.status.NOT_ALLOWED"], !allowed) { allowed = false }
    Field(Strings["permission.form.who"], who) { who = it }
    Field(Strings["permission.form.given"], given) { given = it }
    Field(Strings["permission.form.proof"], proof) { proof = it }
    if (allowed) {
        Field(Strings["permission.form.content"], content) { content = it }
        Field(Strings["permission.form.perDay"], perDay) { perDay = it.filter(Char::isDigit) }
        Field(Strings["permission.form.perWeek"], perWeek) { perWeek = it.filter(Char::isDigit) }
        Text(Strings["permission.form.links"], style = MaterialTheme.typography.bodySmall)
        Choice(Strings["terms.links.unsaid"], links == null) { links = null }
        Choice(Strings["terms.links.yes"], links == true) { links = true }
        Choice(Strings["terms.links.no"], links == false) { links = false }
    }
    Field(Strings["permission.form.review"], review) { review = it }
    Button(onClick = {
        val givenAt = parseDay(given, d.timeZone)
        val reviewAt = parseDay(review, d.timeZone)
        message = if (givenAt == null || reviewAt == null) {
            Strings["permission.form.badDate"]
        } else {
            val terms = if (allowed) RuleSet(perDay.toIntOrNull(), perWeek.toIntOrNull(), linksAllowed = links) else RuleSet()
            val record = PermissionRecord(
                if (allowed) PermissionStatus.ALLOWED else PermissionStatus.NOT_ALLOWED,
                who,
                givenAt,
                proof,
                if (allowed) content else "",
                reviewAt,
                terms,
            )
            when (val r = communities.recordPermission(d.id, record)) {
                is Outcome.Ok -> Strings["permission.form.saved"]
                is Outcome.Err -> when (val e = r.error) {
                    is PermissionSaveError.Invalid -> e.problems.joinToString(" ") { Strings["permission.problem.${it.name}"] }
                    PermissionSaveError.NotFound -> Strings["accounts.remove.failed.NOT_FOUND"]
                }
            }
        }
    }) { Text(Strings["permission.form.save"]) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

/** The start of [text]'s day in the destination's own time zone. */
private fun parseDay(text: String, zone: ZoneId): Instant? = try {
    LocalDate.parse(text.trim(), DATE).atStartOfDay(zone).toInstant()
} catch (_: DateTimeParseException) {
    null
}

@Composable
internal fun Field(label: String, value: String, enabled: Boolean = true, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, enabled = enabled, modifier = Modifier.width(420.dp))
}

@Composable
internal fun Choice(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Text(label)
    }
}

@Composable
internal fun Tick(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(label)
    }
}

@Composable
private fun RulesTab(d: DestinationView, communities: CommunityService) {
    var version by remember { mutableStateOf(0) }
    val view = remember(d.id, d.permission, version) { communities.rules(d.id) } ?: return
    val form = remember(d.id, version) { RulesForm.from(view.effective) }
    var message by remember(d.id) { mutableStateOf<String?>(null) }
    val presets = remember(version) { communities.presets() }
    val chosenPreset = remember(d.id, version) { mutableStateMapOf("name" to d.presetName.orEmpty()) }
    var newPreset by remember { mutableStateOf("") }

    Text(Strings["rules.ceilings"], style = MaterialTheme.typography.bodySmall)
    if (view.locked.isNotEmpty()) Text(Strings["rules.lockedNote"], style = MaterialTheme.typography.bodySmall)
    RulesFields(form, view.locked)
    Button(onClick = {
        message = when (val own = form.toRuleSet()) {
            is Outcome.Err -> own.error
            is Outcome.Ok -> when (val result = communities.saveRules(d.id, own.value)) {
                is RulesSave.Saved -> {
                    version++
                    result.saved.changes.entries.joinToString(" ") { (field, change) ->
                        Strings.format("rules.change.${change.name}", Strings["rule.${field.key}"])
                    }.ifEmpty { Strings["destination.saved"] }
                }
                RulesSave.AutoApproveOwnerOnly -> Strings["rules.autoApproveOwnerOnly"]
                RulesSave.NotFound -> Strings["queue.error.notFound"]
            }
        }
    }) { Text(Strings["rules.save"]) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }

    Text(Strings["rules.presets"], style = MaterialTheme.typography.titleSmall)
    Choice(Strings["rules.preset.none"], chosenPreset["name"].isNullOrEmpty()) { chosenPreset["name"] = "" }
    presets.keys.forEach { name -> Choice(name, chosenPreset["name"] == name) { chosenPreset["name"] = name } }
    OutlinedButton(onClick = {
        if (communities.usePreset(d.id, chosenPreset["name"]?.ifEmpty { null }, clearOwn = true)) {
            version++
        } else {
            message = Strings["rules.autoApproveOwnerOnly"]
        }
    }) { Text(Strings["rules.preset.use"]) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Field(Strings["rules.preset.name"], newPreset) { newPreset = it }
        OutlinedButton(enabled = newPreset.isNotBlank(), onClick = {
            (form.toRuleSet() as? Outcome.Ok)?.let {
                if (communities.savePreset(newPreset, it.value) == null) message = Strings["rules.autoApproveOwnerOnly"] else version++
            }
        }) { Text(Strings["rules.preset.save"]) }
    }
}
