package autopost.core.secrets

import autopost.core.domain.Outcome
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/** Why the secret store could not do what was asked. Messages never contain the secret. */
sealed interface SecretStoreError {
    data class Unreadable(val name: SecretName, val reason: String) : SecretStoreError

    data class WriteFailed(val name: SecretName, val reason: String) : SecretStoreError
}

/** Keeps the app's secrets encrypted at rest. */
interface SecretStore {
    /** Ok(null) when the secret was never stored. */
    fun get(name: SecretName): Outcome<Secret?, SecretStoreError>

    fun put(name: SecretName, secret: Secret): Outcome<Unit, SecretStoreError>

    fun delete(name: SecretName): Outcome<Unit, SecretStoreError>

    /** The names of every secret kept, for backups (Sprint 14). */
    fun names(): List<SecretName>
}

/** Returns the stored secret, or makes one with [create], stores it and returns it. */
fun SecretStore.getOrCreate(name: SecretName, create: () -> Secret): Outcome<Secret, SecretStoreError> = when (val existing = get(name)) {
    is Outcome.Err -> existing
    is Outcome.Ok -> existing.value?.let { Outcome.Ok(it) } ?: create().let { fresh ->
        when (val stored = put(name, fresh)) {
            is Outcome.Err -> stored
            is Outcome.Ok -> Outcome.Ok(fresh)
        }
    }
}

/** A new random key of [bytes] bytes, as hex. */
fun randomKeySecret(bytes: Int = 32, registry: SecretRegistry = SecretRegistry.process): Secret {
    val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
    return Secret.of(HexFormat.of().formatHex(raw), registry)
}

/**
 * One file per secret in [dir], each sealed by [protector] (DPAPI in the app).
 * Writes go to a temporary file first and are then moved in place, so a crash never leaves half a secret.
 */
class FileSecretStore(
    private val dir: Path,
    private val protector: DataProtector,
    private val registry: SecretRegistry = SecretRegistry.process,
) : SecretStore {
    override fun get(name: SecretName): Outcome<Secret?, SecretStoreError> {
        val file = fileFor(name)
        if (!file.exists()) return Outcome.Ok(null)
        return try {
            val plain = protector.unprotect(file.readBytes())
            try {
                Outcome.Ok(Secret.of(String(plain, Charsets.UTF_8), registry))
            } finally {
                plain.fill(0)
            }
        } catch (e: IOException) {
            Outcome.Err(SecretStoreError.Unreadable(name, e.javaClass.simpleName))
        } catch (e: ProtectionException) {
            Outcome.Err(SecretStoreError.Unreadable(name, e.message.orEmpty()))
        }
    }

    override fun put(name: SecretName, secret: Secret): Outcome<Unit, SecretStoreError> {
        val plain = secret.reveal().toByteArray(Charsets.UTF_8)
        return try {
            Files.createDirectories(dir)
            val sealed = protector.protect(plain)
            val temp = Files.createTempFile(dir, name.value, ".tmp")
            Files.write(temp, sealed)
            moveIntoPlace(temp, fileFor(name))
            Outcome.Ok(Unit)
        } catch (e: IOException) {
            Outcome.Err(SecretStoreError.WriteFailed(name, e.javaClass.simpleName))
        } catch (e: ProtectionException) {
            Outcome.Err(SecretStoreError.WriteFailed(name, e.message.orEmpty()))
        } finally {
            plain.fill(0)
        }
    }

    override fun delete(name: SecretName): Outcome<Unit, SecretStoreError> = try {
        fileFor(name).deleteIfExists()
        Outcome.Ok(Unit)
    } catch (e: IOException) {
        Outcome.Err(SecretStoreError.WriteFailed(name, e.javaClass.simpleName))
    }

    override fun names(): List<SecretName> = if (!Files.isDirectory(dir)) {
        emptyList()
    } else {
        Files.list(dir).use { files ->
            files.map { it.fileName.toString() }.filter { it.endsWith(SUFFIX) }
                .map { it.removeSuffix(SUFFIX) }.toList().sorted().mapNotNull { runCatching { SecretName(it) }.getOrNull() }
        }
    }

    private fun fileFor(name: SecretName): Path = dir.resolve("${name.value}$SUFFIX")

    private fun moveIntoPlace(temp: Path, target: Path) {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.deleteIfExists()
        }
    }

    private companion object {
        const val SUFFIX = ".sealed"
    }
}
