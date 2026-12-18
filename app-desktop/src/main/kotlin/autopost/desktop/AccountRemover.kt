package autopost.desktop

import autopost.core.data.AccountRecord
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
import java.io.UncheckedIOException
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

    /** A removal of this account is already running. */
    ALREADY_REMOVING,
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

    /** Marks the account as being removed, so no sign-in can start for it. False when a removal is already running. */
    fun beginRemoval(accountId: Long): Boolean

    fun endRemoval(accountId: Long)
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
        // From here no sign-in can start for this account, and a second removal waits its turn at the caller.
        if (!sessions.beginRemoval(accountId)) return RemoveResult.Failed(RemoveProblem.ALREADY_REMOVING)
        try {
            return removeChecked(accountId, allowWithoutLogout)
        } finally {
            sessions.endRemoval(accountId)
        }
    }

    private suspend fun removeChecked(accountId: Long, allowWithoutLogout: Boolean): RemoveResult {
        val account = services.accounts.byId(accountId)?.takeIf { it.status != REMOVED }
            ?: return RemoveResult.Failed(RemoveProblem.NOT_FOUND)
        if (!isExpectedFolder(accountId, account.sessionFolder)) return RemoveResult.Failed(RemoveProblem.UNSAFE_FOLDER)

        val folder = AccountFolder.forAccount(telegramRoot, accountId).root.toAbsolutePath().normalize()
        val loggedOut = endSession(account)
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

    /**
     * True when the account's session is over on Telegram's side and its client is closed, or never existed.
     * The saved status is only trusted when it says the session is over (signed out, ended elsewhere, stopped before
     * signing in). Anything else, and any account with TDLib data on disk, is asked: the client is started and its own
     * state decides. A client that closes before it says it is signed in or not is "could not check", never "signed out".
     */
    private suspend fun endSession(account: AccountRecord): Boolean {
        val live = sessions.live(account.id)
        if (sessionKnownOver(account, live)) return live?.close(waitMs) ?: true
        val session = live ?: (sessions.open(account.id) as? Outcome.Ok)?.value ?: return false
        // A client that has just started cannot log out until TDLib has its parameters ("Initialization parameters are needed").
        val step = withTimeoutOrNull(waitMs) { session.view.first { it.state.step in SETTLED }.state.step } ?: return false
        return when (step) {
            SignInStep.READY -> logOutAndWait(session)
            // Closed on its own: only a logout that TDLib itself reported (one that was pending and has now finished) counts.
            SignInStep.CLOSED -> session.sawLoggingOut
            else -> session.close(waitMs)
        }
    }

    /**
     * A saved status that says the session is over is trusted only when nothing of TDLib is left on disk and no client
     * is running. With TDLib data on disk the status may be ahead of Telegram (a logout that was asked for and never
     * finished, for instance), so the client is started and its own state decides.
     */
    private fun sessionKnownOver(account: AccountRecord, live: TelegramSignIn?): Boolean {
        val saysOver = account.status in OVER_STATUSES || account.status == NEW
        return saysOver && live == null && !hasTdlibData(AccountFolder.forAccount(telegramRoot, account.id).root)
    }

    /**
     * Any real file under the folder: a database, a binlog, a download. Empty folders do not count. A folder that cannot
     * be read, or changes while it is read, counts as having data: the safe side is to ask TDLib.
     */
    private fun hasTdlibData(folder: Path): Boolean = try {
        Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) &&
            Files.walk(folder).use { tree -> tree.anyMatch { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } }
    } catch (_: IOException) {
        true
    } catch (_: UncheckedIOException) {
        true
    }

    /** Signed out only when TDLib itself reported the logout and then closed. A close we caused proves nothing. */
    private suspend fun logOutAndWait(session: TelegramSignIn): Boolean {
        if (session.logOut() != null) return false
        val closed = withTimeoutOrNull(waitMs) { session.view.first { it.state.step == SignInStep.CLOSED } } != null
        return closed && session.sawLoggingOut
    }

    /** Used when the person removes an account that could not be signed out: its client must still be closed first. */
    private suspend fun closeClient(accountId: Long): Boolean = sessions.live(accountId)?.close(waitMs) ?: true

    private companion object {
        const val LOCAL_USER = "local-user"
        const val REMOVED = "REMOVED"
        const val NEW = "NEW"
        val OVER_STATUSES = setOf(
            AccountAuthStatus.SIGNED_OUT.name,
            AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name,
            AccountAuthStatus.STOPPED.name,
        )

        /**
         * Where a started client settles: signed in, or sure not to be signed in (it waits for a phone number, a code,
         * a password, ...), or closed before it could say.
         */
        val SETTLED = setOf(
            SignInStep.READY,
            SignInStep.WAIT_PHONE_NUMBER,
            SignInStep.WAIT_CODE,
            SignInStep.WAIT_PASSWORD,
            SignInStep.WAIT_EMAIL_ADDRESS,
            SignInStep.WAIT_EMAIL_CODE,
            SignInStep.WAIT_OTHER_DEVICE,
            SignInStep.REGISTRATION_REQUIRED,
            SignInStep.PREMIUM_REQUIRED,
            SignInStep.CLOSED,
        )
    }
}

/**
 * Deletes [folder] and everything in it, never following links: a symbolic link or a junction inside it (or [folder]
 * itself) is removed itself and what it points to is left alone. Links are recognised by the attributes read without
 * following links (a Windows junction reports itself as a directory that is also "other"), so a link further up the
 * path to [folder] does not matter. True when the folder is gone afterwards; a folder that was never there
 * counts as gone. Stops at the first file it cannot delete.
 */
internal fun deleteFolder(folder: Path): Boolean {
    if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return true
    return try {
        Files.walkFileTree(
            folder,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink && !attrs.isOther) return FileVisitResult.CONTINUE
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

private fun deleteEntry(path: Path) {
    try {
        Files.delete(path)
    } catch (_: AccessDeniedException) {
        // A read-only file: allow writing and try once more.
        path.toFile().setWritable(true)
        Files.delete(path)
    }
}
