package autopost.desktop

import autopost.core.domain.BackupKind
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.logging.LogChannel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat

/** A verified update: its version, where its installer is, and the installer's SHA-256. */
data class UpdateManifest(val version: String, val url: String, val sha256: String)

sealed interface UpdateProblem {
    data object NotSigned : UpdateProblem

    data object BadSignature : UpdateProblem

    data object Malformed : UpdateProblem

    data object NotHttps : UpdateProblem

    data object NotNewer : UpdateProblem

    data object HashMismatch : UpdateProblem
}

/**
 * Checking an update (PLAN.md Sprint 14). The manifest is three lines (version, url, sha256) signed with Ed25519 by the
 * owner's update key; the app holds only the public key. Nothing is downloaded or installed unless the signature checks,
 * the version is newer, the address is HTTPS, and the installer's SHA-256 matches the signed one.
 */
object UpdateVerifier {
    fun publicKey(base64: String): PublicKey? = runCatching {
        KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64.trim())))
    }.getOrNull()

    fun verify(
        manifest: ByteArray,
        signatureBase64: String?,
        key: PublicKey,
        currentVersion: String,
    ): Outcome<UpdateManifest, UpdateProblem> {
        if (signatureBase64.isNullOrBlank()) return Outcome.Err(UpdateProblem.NotSigned)
        val signed = runCatching {
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(manifest)
                verify(Base64.getDecoder().decode(signatureBase64.trim()))
            }
        }.getOrDefault(false)
        if (!signed) return Outcome.Err(UpdateProblem.BadSignature)
        return read(manifest, currentVersion)
    }

    /** The signed manifest's fields, checked: all three there, an https address, a newer version. */
    private fun read(manifest: ByteArray, currentVersion: String): Outcome<UpdateManifest, UpdateProblem> {
        val fields = String(manifest, Charsets.UTF_8).lines().filter { '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        val version = fields["version"]
        val url = fields["url"]
        val sha = fields["sha256"]?.lowercase()?.takeIf { SHA.matches(it) }
        return when {
            version == null || url == null || sha == null -> Outcome.Err(UpdateProblem.Malformed)
            !url.startsWith("https://") -> Outcome.Err(UpdateProblem.NotHttps)
            !isNewer(version, currentVersion) -> Outcome.Err(UpdateProblem.NotNewer)
            else -> Outcome.Ok(UpdateManifest(version, url, sha))
        }
    }

    fun matches(file: Path, sha256: String): Boolean = Files.exists(file) && sha256Of(file) == sha256.lowercase()

    fun sha256Of(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /**
     * True when [candidate] is a later version than [current], numbers compared part by part. Only "dev" counts as older
     * than any release; any other version that cannot be read is never offered an update, so an old signed manifest can
     * never be replayed onto it.
     */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate) ?: return false
        val b = if (current.trim() == "dev") emptyList() else parts(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(v: String): List<Int>? = v.trim().split('.').map { it.toIntOrNull() ?: return null }

    private val SHA = Regex("[0-9a-f]{64}")
    private const val BUFFER = 64 * 1024
}

/**
 * The weekly update check (PLAN.md Sprint 14). Off until the owner sets the update address and the build carries the
 * owner's public update key. A verified installer waits in the updates folder and is installed at the next start, after a
 * backup; nothing is installed while the app runs.
 */
class UpdateRunner(private val services: AppServices, private val paths: AppPaths) {
    private val log = services.logs.logger(LogChannel.APP, "updates")
    private var job: Job? = null
    private val folder: Path = paths.base.resolve("updates")

    @Synchronized
    fun start() {
        if (job != null) return
        job = services.scope.launch {
            delay(START_DELAY_MS)
            while (isActive) {
                if (due()) runCatching { check() }.onFailure { log.warn("Update check failed: ${it::class.simpleName}") }
                delay(LOOP_MS)
            }
        }
    }

    private fun due(): Boolean {
        val last = services.settings.get(LAST_CHECK)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return last == null || !services.clock.instant().isBefore(last.plus(EVERY))
    }

    private fun check() {
        val address = services.settings.get(URL)?.takeIf { it.startsWith("https://") } ?: return
        val key = UpdateKey.publicKey() ?: return
        services.settings.set(LAST_CHECK, services.clock.instant().toString(), "app")
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(TIMEOUT).build()
        val manifest = get(client, address) ?: return
        val signature = get(client, "$address.sig")?.let { String(it, Charsets.UTF_8).trim() }
        val update = when (val r = UpdateVerifier.verify(manifest, signature, key, appVersion())) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> {
                if (r.error != UpdateProblem.NotNewer) log.warn("Update refused: ${r.error}")
                return
            }
        }
        Files.createDirectories(folder)
        val file = pendingFile(folder, update.version)
        if (!download(update.url, file) || !UpdateVerifier.matches(file, update.sha256)) {
            Files.deleteIfExists(file)
            log.warn("Update download refused: the installer is too big or does not match the signed hash")
            return
        }
        // The signed manifest itself is kept, so the install at the next start checks the signature again.
        val encoder = Base64.getEncoder()
        services.settings.set(PENDING, encoder.encodeToString(manifest) + "|" + checkNotNull(signature), "app")
        log.info("Update ${update.version} downloaded and verified; it installs at the next start")
    }

    /** The installer may sit behind a redirect (release hosts, CDNs); its signed SHA-256 protects it. Capped in size. */
    private fun download(url: String, file: Path): Boolean {
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(TIMEOUT).build()
        val r = client.send(HttpRequest.newBuilder(URI(url)).timeout(DOWNLOAD_TIMEOUT).build(), HttpResponse.BodyHandlers.ofInputStream())
        if (r.statusCode() != OK || !r.uri().scheme.equals("https", ignoreCase = true)) return false
        return r.body().use { input -> Files.newOutputStream(file).use { out -> copyCapped(input, out) } }
    }

    /** Copies at most [MAX_INSTALLER] bytes; false when there were more. */
    private fun copyCapped(input: java.io.InputStream, out: java.io.OutputStream): Boolean {
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        var n = input.read(buffer)
        while (n >= 0) {
            total += n
            if (total > MAX_INSTALLER) return false
            out.write(buffer, 0, n)
            n = input.read(buffer)
        }
        return true
    }

    private fun get(client: HttpClient, address: String): ByteArray? {
        val r = client.send(HttpRequest.newBuilder(URI(address)).timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofByteArray())
        return r.body().takeIf { r.statusCode() == OK && it.size <= MAX_MANIFEST }
    }

    companion object {
        const val URL = "update.url"
        const val LAST_CHECK = "update.last_check"
        const val PENDING = "update.pending"
        private val EVERY: Duration = Duration.ofDays(7)
        private val TIMEOUT: Duration = Duration.ofSeconds(30)
        private val DOWNLOAD_TIMEOUT: Duration = Duration.ofMinutes(10)
        private const val START_DELAY_MS = 300_000L
        private const val LOOP_MS = 6L * 60 * 60 * 1000
        private const val OK = 200
        private const val MAX_MANIFEST = 4_096
        private const val COPY_BUFFER = 64 * 1024
        private const val MAX_INSTALLER = 1L shl 30

        /** Where a verified installer waits: always this name in the updates folder, never a path from settings. */
        fun pendingFile(folder: Path, version: String): Path = folder.resolve("autopost-$version.msi")

        /**
         * At start: the waiting update's signed manifest is verified again with the built-in key, the installer must be the
         * one the manifest names in the updates folder, and it is copied to a fresh folder and its SHA-256 checked there,
         * so the file that runs is the file that was checked. A backup is made first when backups are set up; if it fails,
         * the update waits. True when the installer was started and the app should close now.
         */
        fun installPending(
            services: AppServices,
            paths: AppPaths,
            backups: BackupSettings?,
            key: PublicKey? = UpdateKey.publicKey(),
            launch: (Path) -> Unit = { ProcessBuilder("msiexec", "/i", it.toAbsolutePath().toString(), "/passive").start() },
        ): Boolean {
            val pending = services.settings.get(PENDING)?.takeIf { it.isNotBlank() } ?: return false
            val log = services.logs.logger(LogChannel.APP, "updates")
            val update = verifiedPending(pending, key)
            val run = update?.let { checkedCopy(paths, it) }
            if (update == null || run == null) {
                // Failed its checks, or the installer is gone or changed: dropped, and the app starts as usual.
                services.settings.set(PENDING, "", "app")
                log.warn("A waiting update failed its checks or could not be read, and was dropped")
                return false
            }
            val backup = backups?.takeIf {
                it.folder() != null && it.hasPassword()
            }?.backUpNow(Person.owner("updater"), BackupKind.PRE_UPDATE)
            if (backup is Outcome.Err) {
                log.warn("The backup before the update failed; the update waits until a backup works")
                return false
            }
            services.settings.set(PENDING, "", "app")
            services.audit.append("updater", "update.installing", "app", update.version)
            launch(run)
            return true
        }

        /** The waiting installer copied to a fresh folder, or null if it cannot be read or does not match its signed hash. */
        private fun checkedCopy(paths: AppPaths, update: UpdateManifest): Path? {
            val waiting = pendingFile(paths.base.resolve("updates"), update.version)
            val run = try {
                Files.createTempDirectory(paths.base, "update-").resolve(waiting.fileName.toString()).also { Files.copy(waiting, it) }
            } catch (_: java.io.IOException) {
                return null
            }
            return run.takeIf { UpdateVerifier.matches(it, update.sha256) }
        }

        private fun verifiedPending(pending: String, key: PublicKey?): UpdateManifest? {
            if (key == null) return null
            val manifest = runCatching { Base64.getDecoder().decode(pending.substringBefore('|')) }.getOrNull() ?: return null
            val signature = pending.substringAfter('|', "")
            return (UpdateVerifier.verify(manifest, signature, key, appVersion()) as? Outcome.Ok)?.value
        }
    }
}

/** The owner's public update key, built into the app. Empty until the owner makes one: then updates stay off. */
object UpdateKey {
    fun publicKey(): PublicKey? = UpdateKey::class.java.getResourceAsStream("/update-key.txt")
        ?.use { String(it.readAllBytes(), Charsets.UTF_8) }?.takeIf { it.isNotBlank() }?.let(UpdateVerifier::publicKey)
}
