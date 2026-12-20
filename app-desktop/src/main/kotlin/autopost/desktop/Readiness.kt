package autopost.desktop

import autopost.core.data.BackupError
import autopost.core.data.BackupService
import autopost.core.domain.BackupKind
import autopost.core.domain.BackupPasswords
import autopost.core.domain.BackupRotation
import autopost.core.domain.ChecklistFacts
import autopost.core.domain.FirstRunChecklist
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.SearchSource
import autopost.core.logging.LogChannel
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Settings keys for Sprint 14. */
object ReadyKeys {
    const val BACKUP_FOLDER = "backup.folder"
    const val LAST_TEST = "backup.last_test"
    const val LAST_TEST_OK = "backup.last_test_ok"
    const val TERMS_ACCEPTED = "terms.accepted_version"
    const val MODEL_LICENSE = "model.license_confirmed"
    const val TERMS_VERSION = "2026-12-20"

    fun botStarted(bot: SearchSource, accountId: Long) = "searchbot.${bot.name.lowercase()}.started.$accountId"
}

/** Backups as the owner sets them: the folder and the password (kept with DPAPI, guardrail 11). */
class BackupSettings(private val services: AppServices, paths: AppPaths) {
    val service = BackupService(paths.database, services.secrets, services.clock, services.audit)
    private val scratch: Path = paths.base.resolve("monthly-test-check")

    fun folder(): Path? = services.settings.get(ReadyKeys.BACKUP_FOLDER)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

    fun hasPassword(): Boolean = password() != null

    /** Owner only. A weak password is refused. */
    fun setPassword(person: Person, password: CharArray): Boolean {
        if (person.role != Role.OWNER || !BackupPasswords.isStrongEnough(password)) return false
        if (services.secrets.put(SecretName.BACKUP_PASSWORD, Secret.of(String(password))) is Outcome.Err) return false
        services.audit.append(person.id, "backup.password_set", "backup")
        // Older backups keep the old password; a new one now means the monthly test opens one made with this password.
        if (folder() != null) backUpNow(person)
        return true
    }

    fun setFolder(person: Person, folder: Path): Boolean {
        if (person.role != Role.OWNER) return false
        services.settings.set(ReadyKeys.BACKUP_FOLDER, folder.toAbsolutePath().toString(), person.id)
        return true
    }

    fun backUpNow(person: Person, kind: BackupKind = BackupKind.MANUAL): Outcome<autopost.core.domain.BackupFile, BackupError> {
        val folder = folder() ?: return Outcome.Err(BackupError.NoBackup)
        val pw = password() ?: return Outcome.Err(BackupError.NoPassword)
        val made = withChars(pw) { service.make(folder, it, kind, person.id) }
        if (made is Outcome.Ok) service.rotate(folder)
        return made
    }

    fun testRestore(person: Person): Outcome<autopost.core.domain.BackupFile, BackupError> {
        val folder = folder() ?: return Outcome.Err(BackupError.NoBackup)
        val pw = password() ?: return Outcome.Err(BackupError.NoPassword)
        val r = withChars(pw) { service.testRestore(folder, it, scratch) }
        services.settings.set(ReadyKeys.LAST_TEST, services.clock.instant().toString(), person.id)
        services.settings.set(ReadyKeys.LAST_TEST_OK, if (r is Outcome.Ok) "1" else "0", person.id)
        return r
    }

    /** Owner only: checks a backup and stages it for the next start. */
    fun stageRestore(person: Person, file: Path, password: CharArray): Outcome<Unit, BackupError> {
        if (person.role != Role.OWNER) return Outcome.Err(BackupError.NotAllowed)
        return service.stageRestore(file, password, person.id)
    }

    fun backups() = folder()?.let { service.list(it) }.orEmpty()

    fun lastTest(): Pair<Instant, Boolean>? = services.settings.get(ReadyKeys.LAST_TEST)?.let {
        runCatching { Instant.parse(it) }.getOrNull()?.let { at -> at to (services.settings.get(ReadyKeys.LAST_TEST_OK) == "1") }
    }

    private fun password(): Secret? = (services.secrets.get(SecretName.BACKUP_PASSWORD) as? Outcome.Ok)?.value

    private fun <T> withChars(secret: Secret, block: (CharArray) -> T): T {
        val chars = secret.reveal().toCharArray()
        try {
            return block(chars)
        } finally {
            chars.fill(' ')
        }
    }
}

/**
 * Daily backups and the monthly test restore (PLAN.md Sprint 14), checked once an hour while the app runs. A failed test
 * restore or backup alerts the owner.
 */
class BackupRunner(private val services: AppServices, private val backups: BackupSettings, private val alertOwner: (String) -> Unit) {
    private val log = services.logs.logger(LogChannel.APP, "backups")
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job != null) return
        job = services.scope.launch {
            delay(START_DELAY_MS)
            while (isActive) {
                runCatching { tick() }.onFailure { log.warn("Backup check failed: ${it::class.simpleName}") }
                delay(LOOP_MS)
            }
        }
    }

    internal fun tick() {
        if (backups.folder() == null || !backups.hasPassword()) return
        val now = services.clock.instant()
        val last = backups.backups().filter { it.kind != BackupKind.PRE_UPDATE }.maxOfOrNull { it.at }
        if (BackupRotation.dailyDue(last, now)) {
            when (val r = backups.backUpNow(Person.owner("app"), BackupKind.DAILY)) {
                is Outcome.Ok -> log.info("Daily backup made")
                is Outcome.Err -> {
                    log.warn("Daily backup failed: ${r.error}")
                    alertOncePerDay(Strings.format("backup.alert.failed", r.error.toString()))
                }
            }
        }
        if (BackupRotation.testRestoreDue(backups.lastTest()?.first, now)) {
            when (val r = backups.testRestore(Person.owner("app"))) {
                is Outcome.Ok -> log.info("Monthly test restore passed")
                is Outcome.Err -> {
                    log.warn("Test restore failed: ${r.error}")
                    alertOncePerDay(Strings.format("backup.alert.testFailed", r.error.toString()))
                }
            }
        }
    }

    /** A failing backup is checked every hour; the owner hears about it at most once a day. */
    private fun alertOncePerDay(text: String) {
        val now = services.clock.instant()
        val last = services.settings.get(LAST_ALERT)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (last != null && now.isBefore(last.plus(java.time.Duration.ofDays(1)))) return
        services.settings.set(LAST_ALERT, now.toString(), "app")
        alertOwner(text)
    }

    private companion object {
        const val LAST_ALERT = "backup.last_alert"
        const val START_DELAY_MS = 120_000L
        const val LOOP_MS = 60L * 60 * 1000
    }
}

/** What the first-run checklist sees now (PLAN.md Sprint 14). */
object Readiness {
    fun facts(services: AppServices, telegram: TelegramService?, backups: BackupSettings, helperPresent: Boolean): ChecklistFacts {
        val settings = services.appSettings.read()
        val signedIn = telegram?.cards?.value?.map { it.account.id }?.filter { telegram.readySession(it) != null }.orEmpty()
        val bots = SearchBotSettings(services) { Person.owner() }.all().filter { it.usable }
        val cloudKey = listOf("gemini", "claude").any { (services.secrets.get(SecretName.cloudAiKey(it)) as? Outcome.Ok)?.value != null }
        // Images are drawn only for posts with a template; without one, no font or helper is needed.
        val imagesNeeded = settings.defaultTemplateId.isNotBlank()
        return ChecklistFacts(
            apiKeysSaved = telegram?.apiKeys?.saved() == true,
            accountSignedIn = signedIn.isNotEmpty(),
            writerReady = settings.ollamaModel.isNotBlank() || cloudKey,
            fontsPresent = !imagesNeeded || helperPresent,
            helperPresent = !imagesNeeded || helperPresent,
            ownerBotPaired = services.bot.byPerson(Person.OWNER_ID) != null,
            searchBotsStarted = bots.all { b -> signedIn.all { a -> services.settings.get(ReadyKeys.botStarted(b.source, a)) == "1" } },
            backupsReady = backups.folder() != null && backups.hasPassword() && backups.backups().isNotEmpty(),
            termsAccepted = services.settings.get(ReadyKeys.TERMS_ACCEPTED) == ReadyKeys.TERMS_VERSION,
            modelLicenseChecked = settings.ollamaModel.isBlank() || services.settings.get(ReadyKeys.MODEL_LICENSE) == settings.ollamaModel,
        )
    }

    fun complete(services: AppServices, telegram: TelegramService?, backups: BackupSettings, helperPresent: Boolean): Boolean =
        FirstRunChecklist.complete(facts(services, telegram, backups, helperPresent))
}

/**
 * A support bundle (PLAN.md Sprint 14): the app's logs and a short description of this install, zipped for the owner to
 * send. Every text goes through the redactor again, and no secret, database, phone number or message text is included.
 */
object SupportBundle {
    fun make(services: AppServices, paths: AppPaths, out: Path, redact: (String) -> String) {
        ZipOutputStream(Files.newOutputStream(out)).use { z ->
            z.putNextEntry(ZipEntry("about.txt"))
            z.write(redact(about(services)).toByteArray(Charsets.UTF_8))
            if (Files.isDirectory(paths.logs)) {
                Files.list(paths.logs).use { it.toList() }.filter { Files.isRegularFile(it) }.forEach { f ->
                    z.putNextEntry(ZipEntry("logs/" + f.fileName))
                    // Read leniently: a log with a broken character must not stop the bundle.
                    z.write(redact(String(Files.readAllBytes(f), Charsets.UTF_8)).toByteArray(Charsets.UTF_8))
                }
            }
        }
        services.audit.append("owner", "support_bundle.made", "app")
    }

    private fun about(services: AppServices): String = buildString {
        appendLine("autopost ${appVersion()}, schema v${autopost.core.data.EncryptedDatabase.schemaVersion}")
        appendLine(
            "Windows: ${System.getProperty("os.name")} ${System.getProperty("os.version")}, Java ${System.getProperty("java.version")}",
        )
        appendLine("Accounts: " + services.health.cards().joinToString { "#${it.account.id} ${it.account.status} health ${it.health}" })
        appendLine("Groups: ${services.destinations.list().size}, live: ${services.destinations.list().count { !it.dryRun }}")
        appendLine("Products: ${services.products.products().size}")
    }
}

/** The bundled Python helper and its fonts (the installer puts them in the app's resources). */
object HelperFiles {
    fun present(): Boolean {
        val resources = System.getProperty("compose.application.resources.dir")?.let { Path.of(it) } ?: return false
        return Files.exists(resources.resolve("helper").resolve("python.exe")) && Files.isDirectory(resources.resolve("fonts"))
    }
}

/**
 * A yes/no answer worked out at most once per [ttlMs], for checks asked on every send. A "yes" may stay for up to [ttlMs]
 * after the answer changes; an error gives "no", so it fails closed.
 */
class CachedFlag(private val ttlMs: Long = 60_000L, private val compute: () -> Boolean) {
    @Volatile private var value = false

    @Volatile private var at = 0L

    fun get(): Boolean {
        val now = System.currentTimeMillis()
        if (at == 0L || now - at > ttlMs) {
            value = runCatching(compute).getOrDefault(false)
            at = now
        }
        return value
    }
}
