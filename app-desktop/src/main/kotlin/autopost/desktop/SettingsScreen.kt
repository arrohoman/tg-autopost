package autopost.desktop

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.ai.WriterSetup
import autopost.core.data.GlossaryKind
import autopost.core.data.TeamChange
import autopost.core.data.TeamMember
import autopost.core.domain.Action
import autopost.core.domain.AuditCsv
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.Person
import autopost.core.domain.ProductType
import autopost.core.domain.Role
import autopost.core.domain.TeamPermissions
import autopost.core.domain.WorkScope
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Files
import java.nio.file.Path

private enum class SettingsPage { SETUP, TEAM, PERMISSIONS, DEFAULTS, POSTS, AI, GLOSSARY, BOT, BACKUPS }

/**
 * The owner's Settings (PLAN.md Sprint 8): the team and their PINs, the permission table per role and per person, the
 * defaults for new destinations, the price-jump threshold and join limit, the post links and sample, the AI writer and the
 * glossary. Every change is in the audit log. Only the owner sees this tab, and each save checks again.
 */
@Composable
internal fun SettingsSection(
    services: AppServices,
    person: Person,
    ownerPinSet: Boolean,
    bot: BotRunner?,
    install: InstallParts,
    onChanged: () -> Unit,
) {
    if (!TeamPermissions.allows(person, Action.EDIT_SETTINGS, PermissionOverrides.NONE)) {
        Text(Strings["refusal.OWNER_ONLY"])
        return
    }
    var page by remember { mutableStateOf(SettingsPage.SETUP) }
    val pages = SettingsPage.entries.filter { it != SettingsPage.BOT || bot != null }
    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.settings"], Strings["settings.subtitle"])
        SegmentedTabs(pages, page, { Strings["settings.page.${it.name}"] }) { page = it }
        SectionCard(Strings["settings.page.${page.name}"]) {
            when (page) {
                SettingsPage.TEAM -> TeamPage(services, person, ownerPinSet, onChanged)
                SettingsPage.PERMISSIONS -> PermissionsPage(services, person, onChanged)
                SettingsPage.DEFAULTS -> DefaultsPage(services, person)
                SettingsPage.POSTS -> PostsPage(services, person)
                SettingsPage.AI -> AiPage(services, person)
                SettingsPage.GLOSSARY -> GlossaryPage(services, person)
                SettingsPage.BOT -> if (bot != null) BotPage(services, person, bot)
                SettingsPage.SETUP -> SetupPage(services, person, install.paths, install.telegram)
                SettingsPage.BACKUPS -> BackupsPage(services, person, install.paths)
            }
        }
    }
}

/** What the Setup and Backups pages need from the running app. */
internal class InstallParts(val paths: AppPaths, val telegram: TelegramService?)

// ---- team

@Composable
private fun TeamPage(services: AppServices, owner: Person, ownerPinSet: Boolean, onChanged: () -> Unit) {
    var version by remember { mutableStateOf(0) }
    val members = remember(version) { services.team.members() }
    var message by remember { mutableStateOf<String?>(null) }
    var pinFor by remember { mutableStateOf<TeamMember?>(null) }
    var adding by remember { mutableStateOf(false) }
    fun changed(result: TeamChange) {
        message = teamText(result)
        version++
        onChanged()
    }

    Text(Strings["team.help"], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!ownerPinSet) Banner(Strings["team.ownerPinFirst"], tone = Tone.WARNING)
    message?.let { Banner(it, tone = Tone.INFO) }
    members.forEach { m -> MemberCard(m, services, owner, onPin = { pinFor = m }, onChange = ::changed) }
    Button(enabled = ownerPinSet, onClick = { adding = true }) { Text(Strings["team.add"]) }
    if (adding) {
        MemberPinDialog(
            services,
            title = Strings["team.add"],
            askName = true,
            onClose = { adding = false },
            save = { name, role, pin -> services.team.add(name, role, pin, owner.id) },
        ) {
            if (it is TeamChange.Done) adding = false
            changed(it)
        }
    }
    pinFor?.let { m ->
        MemberPinDialog(
            services,
            title = Strings.format("team.pin.title", m.name),
            askName = false,
            onClose = { pinFor = null },
            save = { _, _, pin -> services.team.setPin(m.id, pin, owner.id) },
        ) {
            if (it is TeamChange.Done) pinFor = null
            changed(it)
        }
    }
}

@Composable
private fun MemberCard(m: TeamMember, services: AppServices, owner: Person, onPin: () -> Unit, onChange: (TeamChange) -> Unit) {
    val offUi = rememberOffUi(services)
    var languages by remember(m.id, m.scope) { mutableStateOf(m.scope.languages?.sorted()?.joinToString(", ").orEmpty()) }
    var types by remember(m.id, m.scope) { mutableStateOf(m.scope.productTypes ?: ProductType.entries.toSet()) }
    Column(
        modifier = Modifier.fillMaxWidth().border(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant,
            MaterialTheme.shapes.medium,
        ).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Initials(m.name)
            Text(m.name, style = MaterialTheme.typography.titleSmall)
            StatusBadge(Strings["role.${m.role.name}"], Tone.INFO)
            StatusBadge(if (m.active) Strings["team.active"] else Strings["team.inactive"], if (m.active) Tone.SUCCESS else Tone.NEUTRAL)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(Role.MODERATOR, Role.STAFF).forEach { r ->
                Choice(Strings["role.${r.name}"], m.role == r) {
                    if (m.role !=
                        r
                    ) {
                        offUi.run({ services.team.setRole(m.id, r, owner.id) }, onChange)
                    }
                }
            }
            TextButton(onClick = { offUi.run({ services.team.setActive(m.id, !m.active, owner.id) }, onChange) }) {
                Text(if (m.active) Strings["team.deactivate"] else Strings["team.activate"])
            }
            TextButton(onClick = onPin) { Text(Strings["team.resetPin"]) }
        }
        Field(Strings["team.scope.languages"], languages) { languages = it }
        Row {
            ProductType.entries.forEach { t ->
                Tick(Strings["productType.${t.name}"], t in types) { types = if (it) types + t else types - t }
            }
        }
        OutlinedButton(onClick = {
            val codes = languages.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val scope = WorkScope(
                languages = codes.takeIf { it.isNotEmpty() },
                productTypes = types.takeIf { it != ProductType.entries.toSet() },
            )
            offUi.run({ services.team.setScope(m.id, scope, owner.id) }, onChange)
        }) { Text(Strings["team.scope.save"]) }
    }
}

/** The member types their own PIN here, with the owner beside them. It is never shown, logged or kept in plain text. */
@Composable
private fun MemberPinDialog(
    services: AppServices,
    title: String,
    askName: Boolean,
    onClose: () -> Unit,
    /** Runs off the UI thread: PIN hashing is slow on purpose. */
    save: (String, Role, CharArray) -> TeamChange,
    onResult: (TeamChange) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(Role.STAFF) }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(Strings["team.pin.help"], style = MaterialTheme.typography.bodySmall)
                if (askName) {
                    Field(Strings["team.name"], name) { name = it.take(MAX_NAME) }
                    listOf(Role.MODERATOR, Role.STAFF).forEach { r -> Choice(Strings["role.${r.name}"], role == r) { role = r } }
                }
                PinField(Strings["pin.dialog.new"], first, { first = it }, onDone = {})
                PinField(Strings["pin.dialog.repeat"], second, { second = it }, onDone = {})
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(enabled = !busy && first.isNotEmpty(), onClick = {
                if (first != second) {
                    message = Strings["pin.dialog.mismatch"]
                } else {
                    busy = true
                    val pin = first.toCharArray()
                    first = ""
                    second = ""
                    scope.launch {
                        val r = withContext(services.io) { save(name, role, pin).also { pin.fill(' ') } }
                        busy = false
                        if (r !is TeamChange.Done) message = teamText(r)
                        onResult(r)
                    }
                }
            }) { Text(Strings["pin.dialog.save"]) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(Strings["pin.dialog.cancel"]) } },
    )
}

private fun teamText(r: TeamChange): String = when (r) {
    is TeamChange.Done -> Strings.format("team.saved", r.member.name)
    TeamChange.NotFound -> Strings["queue.error.notFound"]
    TeamChange.OneOwnerOnly -> Strings["team.oneOwner"]
    TeamChange.OwnerPinFirst -> Strings["team.ownerPinFirst"]
    TeamChange.NameNeeded -> Strings["team.nameNeeded"]
    is TeamChange.BadPin -> Strings["pin.problem.${r.problem.name}"]
}

// ---- permissions

@Composable
private fun PermissionsPage(services: AppServices, owner: Person, onChanged: () -> Unit) {
    val offUi = rememberOffUi(services)
    var version by remember { mutableStateOf(0) }
    val overrides = remember(version) { services.team.overrides() }
    val members = remember { services.team.members() }
    val subjects = listOf(Role.MODERATOR, Role.STAFF).map { PermissionOverrides.roleSubject(it) to Strings["role.${it.name}"] } +
        members.map { Person.memberId(it.id) to Strings.format("permissions.person", it.name) }
    var subject by remember { mutableStateOf(subjects.first().first) }
    val sample: Person = members.firstOrNull { Person.memberId(it.id) == subject }?.asPerson()
        ?: Person("member:0", "", Role.valueOf(subject.removePrefix("role:")))
    val roleOnly = subject.startsWith("role:")
    val view = if (roleOnly) overrides.copy(byPerson = emptyMap()) else overrides

    Text(Strings["permissions.help"], style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        subjects.forEach { (s, label) -> Choice(label, s == subject) { subject = s } }
    }
    Action.grantable.forEach { action ->
        val (allowed, source) = TeamPermissions.lookup(sample, action, view)
        val stored = if (roleOnly) overrides.byRole[sample.role]?.get(action) else overrides.byPerson[subject]?.get(action)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(Strings["action.${action.name}"], modifier = Modifier.width(220.dp))
            Text(
                (if (allowed) Strings["permissions.yes"] else Strings["permissions.no"]) + " (" + Strings["source.${source.name}"] + ")",
                modifier = Modifier.width(200.dp),
            )
            fun set(value: Boolean?) = offUi.run({ services.team.setOverride(subject, action, value, owner.id) }) {
                version++
                onChanged()
            }
            Choice(Strings["permissions.default"], stored == null) { set(null) }
            Choice(Strings["permissions.allow"], stored == true) { set(true) }
            Choice(Strings["permissions.deny"], stored == false) { set(false) }
        }
    }
    Text(Strings["permissions.ownerOnly"], style = MaterialTheme.typography.bodySmall)
    Text(
        Action.entries.filter {
            it.ownerOnly
        }.joinToString(", ") { Strings["action.${it.name}"] },
        style = MaterialTheme.typography.bodySmall,
    )
}

// ---- defaults for new destinations, price jump, joins

@Composable
private fun DefaultsPage(services: AppServices, owner: Person) {
    val offUi = rememberOffUi(services)
    var version by remember { mutableStateOf(0) }
    val current = remember(version) { services.appSettings.read() }
    val form = remember(version) {
        RulesForm.from(autopost.core.domain.RulesEngine.resolve(current.newDestinationRules, adminTerms = null))
    }
    var jump by remember(version) { mutableStateOf(current.priceJumpPercent.toString()) }
    var joins by remember(version) { mutableStateOf(current.joinsPerDay.toString()) }
    var message by remember { mutableStateOf<String?>(null) }

    Text(Strings["defaults.help"], style = MaterialTheme.typography.bodySmall)
    RulesFields(form, locked = emptySet())
    Field(Strings["defaults.priceJump"], jump) { jump = it.filter(Char::isDigit).take(MAX_DIGITS) }
    Field(Strings["defaults.joins"], joins) { joins = it.filter(Char::isDigit).take(MAX_DIGITS) }
    Button(onClick = {
        when (val rules = form.toRuleSet()) {
            is Outcome.Err -> message = rules.error
            is Outcome.Ok -> {
                val wanted = current.copy(
                    newDestinationRules = rules.value,
                    priceJumpPercent = jump.toIntOrNull() ?: current.priceJumpPercent,
                    joinsPerDay = joins.toIntOrNull() ?: current.joinsPerDay,
                )
                offUi.run({ services.appSettings.save(wanted, owner.id) }) { saved ->
                    version++
                    message = settingsText(saved.problems.values.map { it.name })
                }
            }
        }
    }) { Text(Strings["settings.save"]) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
}

private fun settingsText(problems: List<String>): String = if (problems.isEmpty()) {
    Strings["settings.saved"]
} else {
    Strings.format(
        "settings.savedWith",
        problems.distinct().joinToString("; ") {
            Strings["setting.$it"]
        },
    )
}

// ---- posts

@Composable
private fun PostsPage(services: AppServices, owner: Person) {
    val offUi = rememberOffUi(services)
    var version by remember { mutableStateOf(0) }
    val current = remember(version) { services.appSettings.read() }
    var order by remember(version) { mutableStateOf(current.orderLinks) }
    var support by remember(version) { mutableStateOf(current.supportLink) }
    var sample by remember(version) { mutableStateOf(current.samplePost) }
    var template by remember(version) { mutableStateOf(current.defaultTemplateId) }
    var noSelf by remember(version) { mutableStateOf(current.noSelfApproval) }
    var message by remember { mutableStateOf<String?>(null) }

    Text(Strings["posts.help"], style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(order, {
        order = it
    }, label = { Text(Strings["posts.orderLinks"]) }, modifier = Modifier.width(520.dp).heightIn(min = 90.dp))
    Field(Strings["posts.support"], support) { support = it }
    OutlinedTextField(sample, {
        sample = it
    }, label = { Text(Strings["posts.sample"]) }, modifier = Modifier.width(520.dp).heightIn(min = 140.dp))
    Field(Strings["posts.template"], template) { template = it }
    Tick(Strings["posts.noSelfApproval"], noSelf) { noSelf = it }
    Button(onClick = {
        val wanted = current.copy(
            orderLinks = order,
            supportLink = support,
            samplePost = sample,
            defaultTemplateId = template,
            noSelfApproval = noSelf,
        )
        offUi.run({ services.appSettings.save(wanted, owner.id) }) { saved ->
            version++
            message = settingsText(saved.problems.values.map { it.name })
        }
    }) { Text(Strings["settings.save"]) }
    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
}

// ---- AI writer

@Composable
private fun AiPage(services: AppServices, owner: Person) {
    val offUi = rememberOffUi(services)
    var version by remember { mutableStateOf(0) }
    val current = remember(version) { services.appSettings.read() }
    var model by remember(version) { mutableStateOf(current.ollamaModel) }
    var message by remember { mutableStateOf<String?>(null) }

    Text(Strings["ai.help"], style = MaterialTheme.typography.bodySmall)
    Field(Strings["ai.ollamaModel"], model) { model = it }
    Button(onClick = {
        val wanted = current.copy(ollamaModel = model)
        offUi.run({ services.appSettings.save(wanted, owner.id) }) { saved ->
            version++
            message = settingsText(saved.problems.values.map { it.name })
        }
    }) { Text(Strings["settings.save"]) }
    listOf(WriterSetup.GEMINI, WriterSetup.CLAUDE).forEach { provider -> KeyRow(services, owner, provider) { message = it } }
    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
}

/** A cloud key is typed here, kept with DPAPI and never shown again: only whether one is saved. */
@Composable
private fun KeyRow(services: AppServices, owner: Person, provider: String, onMessage: (String) -> Unit) {
    val name = SecretName.cloudAiKey(provider)
    val offUi = rememberOffUi(services)
    var saved by remember { mutableStateOf(false) }
    // DPAPI work stays off the UI thread, even only to say whether a key is saved.
    LaunchedEffect(name) { saved = withContext(services.io) { (services.secrets.get(name) as? Outcome.Ok)?.value != null } }
    var typed by remember { mutableStateOf("") }
    Text(Strings["ai.key.$provider"], style = MaterialTheme.typography.titleSmall)
    Text(if (saved) Strings["ai.key.saved"] else Strings["ai.key.none"], style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            typed,
            { typed = it.trim() },
            label = { Text(Strings["ai.key.type"]) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.width(360.dp),
        )
        Button(enabled = typed.isNotEmpty(), onClick = {
            val value = typed
            typed = ""
            offUi.run({
                (services.secrets.put(name, Secret.of(value)) is Outcome.Ok).also { ok ->
                    if (ok) services.audit.append(owner.id, "ai.key_saved", provider)
                }
            }) { ok ->
                saved = saved || ok
                onMessage(if (ok) Strings["ai.key.done"] else Strings["ai.key.failed"])
            }
        }) { Text(Strings["ai.key.save"]) }
        if (saved) {
            TextButton(onClick = {
                offUi.run({
                    (services.secrets.delete(name) is Outcome.Ok).also { ok ->
                        if (ok) services.audit.append(owner.id, "ai.key_removed", provider)
                    }
                }) { ok -> if (ok) saved = false }
            }) { Text(Strings["ai.key.remove"]) }
        }
    }
}

// ---- glossary

@Composable
private fun GlossaryPage(services: AppServices, owner: Person) {
    val offUi = rememberOffUi(services)
    var language by remember { mutableStateOf(LaunchLanguages.ALL[1].code) }
    var version by remember { mutableStateOf(0) }
    val terms = remember(language, version) { services.texts.glossary(language) }
    var term by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(GlossaryKind.KEEP) }

    Text(Strings["glossary.help"], style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LaunchLanguages.ALL.forEach { l -> Choice(l.code, language == l.code) { language = l.code } }
    }
    GlossaryKind.entries.forEach { k ->
        Text(Strings["glossary.${k.name}"], style = MaterialTheme.typography.titleSmall)
        terms[k].orEmpty().forEach { t ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t)
                TextButton(onClick = {
                    val lang = language
                    offUi.run({ services.texts.removeTerm(lang, t, k, owner.id) }) { version++ }
                }) { Text(Strings["glossary.remove"]) }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Field(Strings["glossary.term"], term) { term = it.take(MAX_TERM) }
        GlossaryKind.entries.forEach { k -> Choice(Strings["glossary.${k.name}"], kind == k) { kind = k } }
        Button(enabled = term.isNotBlank(), onClick = {
            val (lang, words, k) = Triple(language, term, kind)
            term = ""
            offUi.run({ services.texts.addTerm(lang, words, k, owner.id) }) { version++ }
        }) { Text(Strings["glossary.add"]) }
    }
}

// ---- audit log

/** The newest audit entries, and a CSV export for those allowed to take one. */
@Composable
fun AuditSection(services: AppServices, person: Person) {
    val overrides = remember(person) { services.team.overrides() }
    if (!TeamPermissions.allows(person, Action.VIEW_AUDIT, overrides)) return
    val entries = remember { services.audit.recent(AUDIT_SHOWN) }
    var message by remember { mutableStateOf<String?>(null) }
    val offUi = rememberOffUi(services)
    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.audit"], Strings.format("audit.subtitle", entries.size)) {
            if (TeamPermissions.allows(person, Action.EXPORT_AUDIT, overrides)) {
                OutlinedButton(onClick = {
                    val target = chooseCsvFile() ?: return@OutlinedButton
                    offUi.run({
                        runCatching {
                            Files.writeString(target, AuditCsv.write(services.audit.all()))
                            services.audit.append(person.id, "audit.exported", "audit_log", target.fileName.toString())
                            Strings.format("audit.exported", target.toString())
                        }.getOrElse { Strings["audit.exportFailed"] }
                    }) { message = it }
                }) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(Strings["audit.export"])
                }
            }
        }
        message?.let { Banner(it, tone = Tone.INFO) }
        SectionCard {
            AuditHeaderRow()
            entries.forEach { e ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        AUDIT_TIME.format(e.at.atZone(java.time.ZoneId.systemDefault())),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(140.dp),
                    )
                    Text(e.actor, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(120.dp))
                    Text(e.action, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(220.dp))
                    Text(
                        listOf(e.subject, e.detail).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun AuditHeaderRow() {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf("audit.col.when" to 140.dp, "audit.col.who" to 120.dp, "audit.col.what" to 220.dp).forEach { (k, w) ->
            Text(
                Strings[k],
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(w),
            )
        }
        Text(Strings["audit.col.detail"], style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// Display only: the PC's own zone. Stored times stay in UTC.
private val AUDIT_TIME: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private fun chooseCsvFile(): Path? {
    val dialog = FileDialog(null as Frame?, Strings["audit.export"], FileDialog.SAVE).apply { file = "autopost-audit.csv" }
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val file = dialog.file ?: return null
    return Path.of(dir, if (file.endsWith(".csv")) file else "$file.csv")
}

private const val AUDIT_SHOWN = 200L
private const val MAX_NAME = 60
private const val MAX_DIGITS = 3
private const val MAX_TERM = 80
