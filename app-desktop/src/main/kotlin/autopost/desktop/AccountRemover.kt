package autopost.desktop

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.Outcome
import autopost.core.domain.SignInStep
import autopost.core.logging.Logger
import autopost.core.secrets.SecretName
import autopost.telegram.AccountFolder
import autopost.telegram.TelegramSignIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

enum class RemoveProblem {
    /** The account could not be signed out on Telegram. Nothing was deleted. */
    LOGOUT_FAILED,

    /** The account's folder is not exactly where this account's folder must be, so nothing is touched. */
    UNSAFE_FOLDER,

    /** Files are still in use. The account stays; try again. */
    FOLDER_NOT_DELETED,

    /** The session folder is gone but the database key file could not be deleted. The account stays; try again. */
    KEY_NOT_DELETED,
    NOT_FOUND,
}

sealed interface RemoveResult {
    /** [loggedOut] is false when the person chose to remove the account without signing it out on Telegram. */
    data class Removed(val loggedOut: Boolean) : RemoveResult

    data class Failed(val reason: RemoveProblem) : RemoveResult
}

/** How the remover reaches the live TDLib sessions that [TelegramService] owns. */
internal interface SessionAccess {
    fun live(accountId: Long): TelegramSignIn?

    fun open(accountId: Long): Outcome<TelegramSignIn, SignInStartProblem>
}

/**
 * Removes an account: signs it out on Telegram, closes its client, deletes its session folder and its database key,
 * then marks it removed. Order matters, so a crash or a failure in the middle can be fixed by trying again: files
 * first, the key next, the row last. Nothing is deleted while TDLib still has the files open.
 */
internal class AccountRemover(
    private val services: AppServices,
    private val telegramRoot: Path,
    private val sessions: SessionAccess,
    private val waitMs: Long,
    private val onChanged: () -> Unit,
) {
    private val log: Logger = services.logs.logger(autopost.core.logging.LogChannel.TDLIB, "remove")

    /**
     * If the account cannot be signed out, nothing is deleted unless [allowWithoutLogout] says the person accepts that
     * the session then stays active on Telegram until they end it in an official app (Settings, Devices).
     */
    suspend fun remove(accountId: Long, allowWithoutLogout: Boolean): RemoveResult =
        withContext(services.io) { removeNow(accountId, allowWithoutLogout) }

    suspend fun removeAll(allowWithoutLogout: Boolean): Map<Long, RemoveResult> =
        services.accounts.all().associate { it.id to remove(it.id, allowWithoutLogout) }

    private suspend fun removeNow(accountId: Long, allowWithoutLogout: Boolean): RemoveResult {
        val account = services.accounts.byId(accountId)?.takeIf { it.status != REMOVED }
            ?: return RemoveResult.Failed(RemoveProblem.NOT_FOUND)
        if (!isExpectedFolder(accountId, account.sessionFolder)) return RemoveResult.Failed(RemoveProblem.UNSAFE_FOLDER)

        val folder = AccountFolder.forAccount(telegramRoot, accountId).root.toAbsolutePath().normalize()
        val loggedOut = endSession(account.id, account.status)
        val problem = when {
            !loggedOut && !allowWithoutLogout -> RemoveProblem.LOGOUT_FAILED
            !loggedOut && !closeClient(accountId) -> RemoveProblem.FOLDER_NOT_DELETED
            !deleteFolder(folder) -> RemoveProblem.FOLDER_NOT_DELETED
            services.secrets.delete(SecretName.tdlibDatabaseKey(accountId)) is Outcome.Err -> RemoveProblem.KEY_NOT_DELETED
            else -> null
        }
        if (problem != null) return RemoveResult.Failed(problem)

        services.accounts.markRemoved(accountId, LOCAL_USER)
        log.info("Account $accountId removed (signed out on Telegram: $loggedOut)")
        onChanged()
        return RemoveResult.Removed(loggedOut)
    }

    /** The account's folder must be exactly `<telegram root>/account-<id>`, never anything else under the root. */
    private fun isExpectedFolder(accountId: Long, stored: String): Boolean {
        val expected = AccountFolder.forAccount(telegramRoot, accountId).root.toAbsolutePath().normalize()
        return Path.of(stored).toAbsolutePath().normalize() == expected
    }

    /** True when the account's session is over on Telegram's side and its client is closed, or never existed. */
    private suspend fun endSession(accountId: Long, status: String): Boolean {
        val live = sessions.live(accountId)
        if (status != AccountAuthStatus.READY.name) return live?.close() ?: true
        val session = live ?: (sessions.open(accountId) as? Outcome.Ok)?.value ?: return false
        // A client that has just started cannot log out until TDLib has its parameters ("Initialization parameters are needed").
        val step = withTimeoutOrNull(waitMs) { session.view.first { it.state.step in SETTLED }.state.step } ?: return false
        return if (step == SignInStep.READY) logOutAndWait(session) else session.close()
    }

    private suspend fun logOutAndWait(session: TelegramSignIn): Boolean {
        if (session.logOut() != null) return false
        return withTimeoutOrNull(waitMs) { session.view.first { it.state.step == SignInStep.CLOSED } } != null
    }

    /** Used when the person removes an account that could not be signed out: its client must still be closed first. */
    private suspend fun closeClient(accountId: Long): Boolean = sessions.live(accountId)?.close() ?: true

    private companion object {
        const val LOCAL_USER = "local-user"
        const val REMOVED = "REMOVED"
        val SETTLED = setOf(SignInStep.READY, SignInStep.WAIT_PHONE_NUMBER, SignInStep.CLOSED)
    }
}

/**
 * Deletes [folder] and everything in it, never following links: a symbolic link or a junction inside it is removed
 * itself and what it points to is left alone. True when the folder is gone afterwards; a folder that was never there
 * counts as gone. Stops at the first file it cannot delete.
 */
internal fun deleteFolder(folder: Path): Boolean {
    if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return true
    return try {
        Files.walkFileTree(
            folder,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!isLink(dir)) return FileVisitResult.CONTINUE
                    // A link or junction: remove the link itself and never look inside it.
                    Files.delete(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    deleteEntry(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        !Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        false
    }
}

/**
 * True for a symbolic link or a Windows junction. Java reports a junction as an ordinary directory, so the check
 * compares where the path really leads with and without following links: they differ for any link.
 */
private fun isLink(dir: Path): Boolean = Files.isSymbolicLink(dir) || dir.toRealPath(LinkOption.NOFOLLOW_LINKS) != dir.toRealPath()

private fun deleteEntry(path: Path) {
    try {
        Files.delete(path)
    } catch (_: AccessDeniedException) {
        // A read-only file: allow writing and try once more.
        path.toFile().setWritable(true)
        Files.delete(path)
    }
}
