package autopost.core.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** What a backup holds: the (still SQLCipher-encrypted) database file, its key and the app's other secrets. */
class BackupContents(val manifest: Map<String, String>, val database: ByteArray, val secrets: Map<String, String>) {
    override fun toString(): String = "BackupContents(${manifest["kind"]}, ${database.size} bytes, ${secrets.size} secrets)"
}

sealed interface BackupReadError {
    /** The password is wrong, or the file was changed. AES-GCM cannot tell the two apart. */
    data object WrongPasswordOrDamaged : BackupReadError

    data object NotABackup : BackupReadError

    data class Unreadable(val reason: String) : BackupReadError
}

/**
 * The backup file format (PLAN.md Sprint 14, guardrail 11): a header, then AES-256-GCM over a zip of the manifest, the
 * database file and the secrets. The key comes from the owner's backup password through PBKDF2-HMAC-SHA256 with a random
 * salt. The header is authenticated too, so no part can be changed unnoticed. Nothing in the file is readable without the
 * password; the password itself is never stored in it.
 */
object BackupArchive {
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'P'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private const val FORMAT: Byte = 1
    const val ITERATIONS: Int = 600_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val HEADER_BYTES = 4 + 1 + SALT_BYTES + 4 + IV_BYTES

    fun seal(
        contents: BackupContents,
        password: CharArray,
        iterations: Int = ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put(FORMAT).put(salt).putInt(iterations).put(iv).array()
        val plain = zip(contents)
        try {
            val cipher = cipher(Cipher.ENCRYPT_MODE, password, salt, iterations, iv)
            cipher.updateAAD(header)
            return header + cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
    }

    fun open(sealed: ByteArray, password: CharArray): autopost.core.domain.Outcome<BackupContents, BackupReadError> {
        if (sealed.size < HEADER_BYTES || !sealed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) || sealed[MAGIC.size] != FORMAT) {
            return autopost.core.domain.Outcome.Err(BackupReadError.NotABackup)
        }
        val header = sealed.copyOfRange(0, HEADER_BYTES)
        val buffer = ByteBuffer.wrap(header, MAGIC.size + 1, HEADER_BYTES - MAGIC.size - 1)
        val salt = ByteArray(SALT_BYTES).also { buffer.get(it) }
        val iterations = buffer.getInt()
        val iv = ByteArray(IV_BYTES).also { buffer.get(it) }
        if (iterations !in 1..MAX_ITERATIONS) return autopost.core.domain.Outcome.Err(BackupReadError.NotABackup)
        return try {
            val cipher = cipher(Cipher.DECRYPT_MODE, password, salt, iterations, iv)
            cipher.updateAAD(header)
            val plain = cipher.doFinal(sealed, HEADER_BYTES, sealed.size - HEADER_BYTES)
            try {
                autopost.core.domain.Outcome.Ok(unzip(plain))
            } finally {
                plain.fill(0)
            }
        } catch (_: AEADBadTagException) {
            autopost.core.domain.Outcome.Err(BackupReadError.WrongPasswordOrDamaged)
        } catch (e: GeneralSecurityException) {
            autopost.core.domain.Outcome.Err(BackupReadError.Unreadable(e.javaClass.simpleName))
        } catch (e: IOException) {
            autopost.core.domain.Outcome.Err(BackupReadError.Unreadable(e.javaClass.simpleName))
        }
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iterations: Int, iv: ByteArray): Cipher {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        val raw = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        try {
            return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(raw, "AES"), GCMParameterSpec(TAG_BITS, iv)) }
        } finally {
            raw.fill(0)
        }
    }

    private fun zip(c: BackupContents): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry(MANIFEST))
            z.write(lines(c.manifest))
            z.putNextEntry(ZipEntry(DATABASE))
            z.write(c.database)
            z.putNextEntry(ZipEntry(SECRETS))
            z.write(lines(c.secrets.mapValues { (_, v) -> Base64.getEncoder().encodeToString(v.toByteArray(Charsets.UTF_8)) }))
        }
        return out.toByteArray()
    }

    private fun unzip(bytes: ByteArray): BackupContents {
        val parts = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                if (entry.name in PARTS) parts[entry.name] = DataInputStream(z).readAllBytes()
            }
        }
        if (!parts.keys.containsAll(PARTS)) throw IOException("a part is missing")
        val manifest = parse(parts.getValue(MANIFEST))
        // A part that does not read as expected is a damaged backup, reported as such rather than thrown on.
        val secrets = try {
            parse(parts.getValue(SECRETS)).mapValues { (_, v) -> String(Base64.getDecoder().decode(v), Charsets.UTF_8) }
                .filterValues { it.isNotEmpty() }
        } catch (_: IllegalArgumentException) {
            throw IOException("a secret does not read")
        }
        return BackupContents(manifest, parts.getValue(DATABASE), secrets)
    }

    private fun lines(map: Map<String, String>): ByteArray = map.entries.joinToString("\n") {
        "${it.key}\t${it.value}"
    }.toByteArray(Charsets.UTF_8)

    private fun parse(bytes: ByteArray): Map<String, String> = String(bytes, Charsets.UTF_8).lines().filter { '\t' in it }
        .associate { it.substringBefore('\t') to it.substringAfter('\t') }

    private const val MANIFEST = "manifest.txt"
    private const val DATABASE = "database.db"
    private const val SECRETS = "secrets.txt"
    private val PARTS = setOf(MANIFEST, DATABASE, SECRETS)
    private const val MAX_ITERATIONS = 10_000_000
}
