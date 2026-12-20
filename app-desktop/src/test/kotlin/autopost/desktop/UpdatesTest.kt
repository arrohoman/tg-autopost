package autopost.desktop

import autopost.core.domain.Outcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The update check refuses anything not signed by the owner's key, not newer, not HTTPS or not matching its hash. */
class UpdatesTest {
    @TempDir
    lateinit var dir: Path

    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun sign(bytes: ByteArray, key: PrivateKey = pair.private): String = Base64.getEncoder().encodeToString(
        Signature.getInstance("Ed25519").run {
            initSign(key)
            update(bytes)
            sign()
        },
    )

    private val sha = "a".repeat(64)
    private fun manifest(version: String = "1.1.0", url: String = "https://updates.example/autopost-1.1.0.msi") =
        "version=$version\nurl=$url\nsha256=$sha\n".toByteArray()

    @Test
    fun `a manifest signed by the owner's key for a newer version is accepted`() {
        val m = manifest()
        assertEquals(
            Outcome.Ok(UpdateManifest("1.1.0", "https://updates.example/autopost-1.1.0.msi", sha)),
            UpdateVerifier.verify(m, sign(m), pair.public, "1.0.0"),
        )
    }

    @Test
    fun `a wrong signature, another key, a changed manifest or no signature is refused`() {
        val m = manifest()
        assertEquals(Outcome.Err(UpdateProblem.NotSigned), UpdateVerifier.verify(m, null, pair.public, "1.0.0"))
        assertEquals(Outcome.Err(UpdateProblem.BadSignature), UpdateVerifier.verify(m, sign(m, other.private), pair.public, "1.0.0"))
        val changed = manifest(url = "https://evil.example/x.msi")
        assertEquals(Outcome.Err(UpdateProblem.BadSignature), UpdateVerifier.verify(changed, sign(m), pair.public, "1.0.0"))
        assertEquals(Outcome.Err(UpdateProblem.BadSignature), UpdateVerifier.verify(m, "not-base64!", pair.public, "1.0.0"))
    }

    @Test
    fun `an older or equal version, or a plain http address, is refused even when signed`() {
        val same = manifest(version = "1.0.0")
        assertEquals(Outcome.Err(UpdateProblem.NotNewer), UpdateVerifier.verify(same, sign(same), pair.public, "1.0.0"))
        val http = manifest(url = "http://updates.example/a.msi")
        assertEquals(Outcome.Err(UpdateProblem.NotHttps), UpdateVerifier.verify(http, sign(http), pair.public, "1.0.0"))
    }

    @Test
    fun `the installer must match the signed hash`() {
        val file = dir.resolve("a.msi")
        Files.writeString(file, "installer")
        val real = UpdateVerifier.sha256Of(file)
        assertTrue(UpdateVerifier.matches(file, real))
        assertFalse(UpdateVerifier.matches(file, sha))
        assertFalse(UpdateVerifier.matches(dir.resolve("missing.msi"), real))
    }

    @Test
    fun `versions compare part by part, and a dev build is older than any release`() {
        assertTrue(UpdateVerifier.isNewer("1.10.0", "1.9.3"))
        assertFalse(UpdateVerifier.isNewer("1.0", "1.0.0"))
        assertTrue(UpdateVerifier.isNewer("1.0.1", "dev"))
        assertFalse(UpdateVerifier.isNewer("1.0.1", "1.0.0-rc1"), "an unreadable version is never offered an old manifest")
        assertFalse(UpdateVerifier.isNewer("1.0.1", "unspecified"))
        assertFalse(UpdateVerifier.isNewer("abc", "1.0.0"))
    }

    @Test
    fun `the public key round-trips, and an empty key leaves updates off`() {
        val encoded = Base64.getEncoder().encodeToString(pair.public.encoded)
        assertEquals(pair.public, UpdateVerifier.publicKey(encoded))
        assertEquals(null, UpdateVerifier.publicKey("nope"))
        assertEquals(null, UpdateKey.publicKey(), "no key is built in yet")
    }
}
