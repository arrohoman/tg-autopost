package autopost.core.data

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One thread at a time uses the database.
 *
 * SQLDelight gives each thread its own connection, and SQLite cannot wait out a lock when a transaction reads
 * first and then writes. With ten accounts signing in at once that failed with SQLITE_BUSY and killed the status
 * updates. Every repository operation runs under this lock instead. It is re-entrant, so repositories can call each
 * other. The database is small and every operation is short.
 */
internal object DbLock {
    @PublishedApi internal val lock = ReentrantLock()

    inline fun <T> run(block: () -> T): T = lock.withLock(block)
}
