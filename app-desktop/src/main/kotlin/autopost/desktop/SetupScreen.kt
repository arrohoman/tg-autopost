package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import autopost.core.data.BackupError
import autopost.core.domain.BackupFile
import autopost.core.domain.ChecklistItem
import autopost.core.domain.FirstRunChecklist
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * Setup (PLAN.md Sprint 14): the first-run checklist, the EULA and privacy notice, the AI model's license, and a support
 * bundle. Posting for real stays off until every item passes; everything still starts in dry run (guardrail 12).
 */
@Composable
internal fun SetupPage(services: AppServices, person: Person, paths: AppPaths, telegram: TelegramService?) {
    val scope = rememberCoroutineScope()
    val backups = remember { BackupSettings(services, paths) }
    var version by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<Map<ChecklistItem, Boolean>>(emptyMap()) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(version) {
        status =
            withContext(services.io) { FirstRunChecklist.status(Readiness.facts(services, telegram, backups, HelperFiles.present())) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(Strings["setup.help"])
        status.forEach { (item, done) ->
            ListRow(
                Strings["setup.item.${item.name}"],
                Strings["setup.item.${item.name}.how"],
                leading = if (done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            ) { StatusBadge(Strings[if (done) "setup.done" else "setup.todo"], if (done) Tone.SUCCESS else Tone.WARNING) }
        }
        if (status.isNotEmpty() && status.values.all { it }) Banner(Strings["setup.complete"], tone = Tone.SUCCESS)
        Terms(services, person) { version++ }
        UpdateAddress(services, person)
        ModelLicense(services, person) { version++ }
        OutlinedButton(onClick = {
            val out = chooseFile("autopost-support.zip", ".zip") ?: return@OutlinedButton
            scope.launch {
                withContext(services.io) { SupportBundle.make(services, paths, out) { autopost.core.secrets.Redactor().redact(it) } }
                message = Strings.format("setup.bundle.done", out.fileName.toString())
            }
        }) { Text(Strings["setup.bundle"]) }
        Text(Strings["setup.bundle.help"], style = MaterialTheme.typography.bodySmall)
        message?.let { Banner(it, tone = Tone.SUCCESS) }
    }
}

@Composable
private fun Terms(services: AppServices, person: Person, onChanged: () -> Unit) {
    val accepted = services.settings.get(ReadyKeys.TERMS_ACCEPTED) == ReadyKeys.TERMS_VERSION
    Text(Strings["setup.terms"], style = MaterialTheme.typography.titleSmall)
    listOf("EULA.txt", "PRIVACY.txt").forEach { name ->
        val text = remember(name) { Docs.read(name) }
        OutlinedTextField(
            text,
            {},
            readOnly = true,
            label = { Text(name) },
            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
        )
    }
    if (accepted) {
        StatusBadge(Strings["setup.terms.accepted"], Tone.SUCCESS)
    } else {
        Button(onClick = {
            if (person.role != autopost.core.domain.Role.OWNER) return@Button
            services.settings.set(ReadyKeys.TERMS_ACCEPTED, ReadyKeys.TERMS_VERSION, person.id)
            onChanged()
        }) { Text(Strings["setup.terms.accept"]) }
    }
}

@Composable
private fun UpdateAddress(services: AppServices, person: Person) {
    var url by remember { mutableStateOf(services.settings.get(UpdateRunner.URL).orEmpty()) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    Text(Strings["setup.updates"], style = MaterialTheme.typography.titleSmall)
    Text(Strings[if (UpdateKey.publicKey() == null) "setup.updates.noKey" else "setup.updates.help"])
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(url, { url = it }, label = { Text(Strings["setup.updates.url"]) }, singleLine = true)
        OutlinedButton(onClick = {
            val ok = person.role == autopost.core.domain.Role.OWNER && (url.isBlank() || url.trim().startsWith("https://"))
            if (ok) services.settings.set(UpdateRunner.URL, url.trim(), person.id)
            saved = ok
        }) { Text(Strings["setup.updates.save"]) }
    }
    saved?.let { Banner(Strings[if (it) "setup.updates.saved" else "setup.updates.https"], tone = if (it) Tone.SUCCESS else Tone.WARNING) }
}

@Composable
private fun ModelLicense(services: AppServices, person: Person, onChanged: () -> Unit) {
    val model = services.appSettings.read().ollamaModel
    if (model.isBlank()) return
    val confirmed = services.settings.get(ReadyKeys.MODEL_LICENSE) == model
    Text(Strings.format("setup.model", model), style = MaterialTheme.typography.titleSmall)
    Text(Strings["setup.model.help"])
    if (confirmed) {
        StatusBadge(Strings["setup.model.confirmed"], Tone.SUCCESS)
    } else {
        OutlinedButton(onClick = {
            if (person.role != autopost.core.domain.Role.OWNER) return@OutlinedButton
            services.settings.set(ReadyKeys.MODEL_LICENSE, model, person.id)
            onChanged()
        }) { Text(Strings["setup.model.confirm"]) }
    }
}

/** Backups (PLAN.md Sprint 14): the folder, the password, back up now, test restore, restore. Owner only. */
@Composable
internal fun BackupsPage(services: AppServices, person: Person, paths: AppPaths) {
    val scope = rememberCoroutineScope()
    val backups = remember { BackupSettings(services, paths) }
    var version by remember { mutableStateOf(0) }
    var list by remember { mutableStateOf(emptyList<BackupFile>()) }
    var message by remember { mutableStateOf<Pair<String, Tone>?>(null) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var hasPassword by remember { mutableStateOf(false) }
    LaunchedEffect(version) {
        withContext(services.io) {
            list = backups.backups()
            hasPassword = backups.hasPassword()
        }
    }

    fun run(block: () -> Pair<String, Tone>) {
        busy = true
        scope.launch {
            message = withContext(services.io) { block() }
            busy = false
            version++
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(Strings["backups.help"])
        LabelValue(Strings["backups.folder"], backups.folder()?.toString() ?: Strings["backups.folder.none"], Modifier.fillMaxWidth())
        OutlinedButton(onClick = {
            val chosen = chooseFolder() ?: return@OutlinedButton
            backups.setFolder(person, chosen)
            version++
        }) { Text(Strings["backups.chooseFolder"]) }
        Text(if (hasPassword) Strings["backups.password.set"] else Strings["backups.password.none"])
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                password,
                { password = it },
                label = { Text(Strings["backups.password"]) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
            )
            OutlinedButton(enabled = !busy, onClick = {
                val chars = password.toCharArray()
                password = ""
                run {
                    try {
                        if (backups.setPassword(person, chars)) {
                            Strings["backups.password.saved"] to Tone.SUCCESS
                        } else {
                            Strings["backups.password.weak"] to
                                Tone.WARNING
                        }
                    } finally {
                        chars.fill(' ')
                    }
                }
            }) { Text(Strings["backups.password.save"]) }
        }
        Text(Strings["backups.password.help"], style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = {
                run { describe(backups.backUpNow(person), "backups.made") }
            }) { Text(Strings["backups.now"]) }
            OutlinedButton(enabled = !busy, onClick = { run { describe(backups.testRestore(person), "backups.tested") } }) {
                Text(Strings["backups.test"])
            }
        }
        backups.lastTest()?.let { (at, ok) ->
            StatusBadge(
                Strings.format(if (ok) "backups.lastTest.ok" else "backups.lastTest.failed", shownAt(at)),
                if (ok) Tone.SUCCESS else Tone.DANGER,
            )
        }
        message?.let { (m, t) -> Banner(m, tone = t) }
        Text(Strings["backups.list"], style = MaterialTheme.typography.titleSmall)
        if (list.isEmpty()) Text(Strings["backups.list.empty"])
        list.sortedByDescending { it.at }.forEach { b -> ListRow(shownAt(b.at), Strings["backups.kind.${b.kind.name}"]) }
        Restore(backups, person, busy) { run(it) }
    }
}

@Composable
private fun Restore(backups: BackupSettings, person: Person, busy: Boolean, run: (() -> Pair<String, Tone>) -> Unit) {
    var file by remember { mutableStateOf<Path?>(null) }
    var password by remember { mutableStateOf("") }
    Text(Strings["backups.restore"], style = MaterialTheme.typography.titleSmall)
    Text(Strings["backups.restore.help"])
    OutlinedButton(onClick = { file = chooseOpenFile() }) { Text(file?.fileName?.toString() ?: Strings["backups.restore.choose"]) }
    OutlinedTextField(
        password,
        { password = it },
        label = { Text(Strings["backups.restore.password"]) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
    )
    Button(enabled = !busy && file != null && password.isNotEmpty(), onClick = {
        val chosen = file ?: return@Button
        val chars = password.toCharArray()
        password = ""
        run {
            try {
                when (val r = backups.stageRestore(person, chosen, chars)) {
                    is Outcome.Ok -> Strings["backups.restore.staged"] to Tone.SUCCESS
                    is Outcome.Err -> problem(r.error) to Tone.WARNING
                }
            } finally {
                chars.fill(' ')
            }
        }
    }) { Text(Strings["backups.restore.button"]) }
}

private fun describe(r: Outcome<BackupFile, BackupError>, ok: String): Pair<String, Tone> = when (r) {
    is Outcome.Ok -> Strings[ok] to Tone.SUCCESS
    is Outcome.Err -> problem(r.error) to Tone.WARNING
}

private fun problem(e: BackupError): String = when (e) {
    BackupError.NoPassword -> Strings["backups.problem.password"]
    BackupError.NotAllowed -> Strings["refusal.OWNER_ONLY"]
    BackupError.NoBackup -> Strings["backups.problem.none"]
    is BackupError.Read -> Strings["backups.problem.read"]
    is BackupError.BadDatabase -> Strings["backups.problem.bad"]
    is BackupError.TooNew -> Strings["backups.problem.tooNew"]
    is BackupError.Io -> Strings.format("backups.problem.io", e.reason)
}

/** The EULA, privacy notice and third-party notices shipped with the app. */
object Docs {
    fun read(name: String): String = Docs::class.java.getResourceAsStream("/docs/$name")?.use { String(it.readAllBytes(), Charsets.UTF_8) }
        ?: Strings["setup.docMissing"]
}

private fun chooseFolder(): Path? {
    val chooser = javax.swing.JFileChooser().apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY }
    return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
}

private fun chooseOpenFile(): Path? {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, Strings["backups.restore.choose"], java.awt.FileDialog.LOAD)
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val f = dialog.file ?: return null
    return Path.of(dir, f)
}
