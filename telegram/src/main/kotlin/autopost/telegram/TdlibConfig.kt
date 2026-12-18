package autopost.telegram

import autopost.core.secrets.Secret
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat

/**
 * How the app introduces itself to Telegram. Honest by design (guardrail 9): the real OS, the app's
 * code name and version marked unofficial, and no imitation of an official client.
 */
data class DeviceInfo(val deviceModel: String, val systemVersion: String, val applicationVersion: String, val languageCode: String) {
    companion object {
        fun honest(
            appVersion: String,
            osName: String = System.getProperty("os.name"),
            osVersion: String = System.getProperty("os.version"),
        ) = DeviceInfo(
            deviceModel = "Desktop PC",
            systemVersion = "$osName $osVersion".trim(),
            applicationVersion = "autopost $appVersion (unofficial)",
            languageCode = "en",
        )
    }
}

/** One account's TDLib folders. Each account has its own; they are never shared. */
data class AccountFolder(val root: Path) {
    val database: Path get() = root.resolve("db")
    val files: Path get() = root.resolve("files")

    fun create(): AccountFolder = apply {
        Files.createDirectories(database)
        Files.createDirectories(files)
    }

    companion object {
        fun forAccount(telegramRoot: Path, accountId: Long): AccountFolder = AccountFolder(telegramRoot.resolve("account-$accountId"))
    }
}

/** Everything setTdlibParameters needs. The secrets stay wrapped until the one request that sends them. */
class TdlibConfig(
    val useTestDc: Boolean,
    val folder: AccountFolder,
    /** 32 random bytes as hex, from the DPAPI secret store (SecretName.tdlibDatabaseKey). */
    val databaseKey: Secret,
    val apiId: Int,
    val apiHash: Secret,
    val device: DeviceInfo,
) {
    /** TDLib takes bytes as base64. Registered as a secret too, so the encoded form is redacted as well. */
    internal fun databaseKeyBase64(): Secret = Secret.of(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(databaseKey.reveal())))

    override fun toString(): String = "TdlibConfig(testDc=$useTestDc, folder=${folder.root}, apiId=****, device=$device)"
}
