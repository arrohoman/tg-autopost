package autopost.core.secrets

import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.Win32Exception
import com.sun.jna.platform.win32.WinCrypt

/** Encrypts small blobs with a key the app itself never holds. */
interface DataProtector {
    fun protect(plain: ByteArray): ByteArray

    /** Throws [ProtectionException] when the blob cannot be decrypted by this user on this PC. */
    fun unprotect(sealed: ByteArray): ByteArray
}

class ProtectionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Windows DPAPI for the current user (CryptProtectData). Only this Windows user on this PC can
 * decrypt; copying the files to another PC or user gives nothing usable.
 */
class DpapiProtector : DataProtector {
    override fun protect(plain: ByteArray): ByteArray = try {
        Crypt32Util.cryptProtectData(plain, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, DESCRIPTION, null)
    } catch (e: Win32Exception) {
        throw ProtectionException("Windows could not protect the data (code ${e.errorCode}).", e)
    }

    override fun unprotect(sealed: ByteArray): ByteArray = try {
        Crypt32Util.cryptUnprotectData(sealed, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null)
    } catch (e: Win32Exception) {
        throw ProtectionException("Windows could not unprotect the data (code ${e.errorCode}).", e)
    }

    companion object {
        private const val DESCRIPTION = "autopost"

        // Fixed extra entropy so other apps of the same user cannot unprotect our blobs by accident.
        private val ENTROPY = "autopost.dpapi.v1".toByteArray(Charsets.UTF_8)

        fun isSupported(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
    }
}
