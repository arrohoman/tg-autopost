package autopost.testing

import autopost.core.secrets.DataProtector
import autopost.core.secrets.ProtectionException

/**
 * Stand-in for DPAPI in tests that run on any OS. It scrambles bytes so plain text never appears in
 * files, but it is NOT encryption. Never use it outside tests.
 */
class TestProtector(private val mask: Byte = 0x5A) : DataProtector {
    override fun protect(plain: ByteArray): ByteArray = MAGIC + plain.map { (it.toInt() xor mask.toInt()).toByte() }

    override fun unprotect(sealed: ByteArray): ByteArray {
        if (sealed.size < MAGIC.size || !sealed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw ProtectionException("Not sealed by this protector.")
        }
        return sealed.copyOfRange(MAGIC.size, sealed.size).map { (it.toInt() xor mask.toInt()).toByte() }.toByteArray()
    }

    private companion object {
        val MAGIC = byteArrayOf(0x54, 0x45, 0x53, 0x54) // "TEST"
    }
}
