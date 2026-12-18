package autopost.core.secrets

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** A stored PIN: salted PBKDF2-HMAC-SHA256. The PIN itself is never stored. */
class PinHash(val salt: ByteArray, val hash: ByteArray, val iterations: Int) {
    override fun toString(): String = "PinHash(****)"
}

object PinHasher {
    const val ITERATIONS: Int = 310_000
    private const val SALT_BYTES = 16
    private const val HASH_BITS = 256

    fun hash(pin: CharArray, iterations: Int = ITERATIONS): PinHash {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        return PinHash(salt, derive(pin, salt, iterations), iterations)
    }

    fun verify(pin: CharArray, stored: PinHash): Boolean = MessageDigest.isEqual(derive(pin, stored.salt, stored.iterations), stored.hash)

    private fun derive(pin: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin, salt, iterations, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
