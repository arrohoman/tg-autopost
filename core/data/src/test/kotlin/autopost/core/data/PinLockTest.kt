package autopost.core.data

import autopost.core.domain.PinProblem
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PinLockTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private fun withLock(block: (PinLock, OpenDatabase) -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        block(PinLock(db.database, clock, AuditLog(db.database, clock), iterations = 1_000), db)
    }

    @Test
    fun `no pin set means nothing to unlock`(): Unit = withLock { lock, _ ->
        assertFalse(lock.isPinSet())
        assertEquals(UnlockResult.NoPinSet, lock.unlock("482913".toCharArray()))
    }

    @Test
    fun `set and unlock`(): Unit = withLock { lock, _ ->
        assertEquals(SetPinResult.Refused(PinProblem.TOO_SIMPLE), lock.setPin("123456".toCharArray(), null))
        assertEquals(SetPinResult.Done, lock.setPin("482913".toCharArray(), null))
        assertTrue(lock.isPinSet())
        assertEquals(UnlockResult.Unlocked, lock.unlock("482913".toCharArray()))
        assertEquals(UnlockResult.WrongPin(3), lock.unlock("000001".toCharArray()))
    }

    @Test
    fun `the pin itself is never stored`(): Unit = withLock { lock, db ->
        lock.setPin("482913".toCharArray(), null)
        val row = db.database.appLockQueries.get().executeAsOne()
        assertFalse(String(row.pin_hash, Charsets.ISO_8859_1).contains("482913"))
        assertEquals(1_000L, row.pin_iterations)
    }

    @Test
    fun `wrong tries make the person wait, and the wait survives a restart`() {
        val key = newKey()
        val f = files(dir)
        openOk(f, key, clock).use { db ->
            val lock = PinLock(db.database, clock, AuditLog(db.database, clock), iterations = 1_000)
            lock.setPin("482913".toCharArray(), null)
            repeat(4) { assertIs<UnlockResult.WrongPin>(lock.unlock("111112".toCharArray())) }
            assertEquals(UnlockResult.MustWait(clock.instant().plusSeconds(30)), lock.unlock("111112".toCharArray()))
        }
        openOk(f, key, clock).use { db ->
            val lock = PinLock(db.database, clock, AuditLog(db.database, clock), iterations = 1_000)
            // Even the right PIN waits.
            assertIs<UnlockResult.MustWait>(lock.unlock("482913".toCharArray()))
            clock.advance(Duration.ofSeconds(31))
            assertEquals(UnlockResult.Unlocked, lock.unlock("482913".toCharArray()))
            assertEquals(UnlockResult.WrongPin(3), lock.unlock("111112".toCharArray()))
        }
    }

    @Test
    fun `changing the pin needs the current one`(): Unit = withLock { lock, _ ->
        lock.setPin("482913".toCharArray(), null)
        assertIs<SetPinResult.CurrentPinWrong>(lock.setPin("593024".toCharArray(), null))
        assertIs<SetPinResult.CurrentPinWrong>(lock.setPin("593024".toCharArray(), "000001".toCharArray()))
        assertEquals(SetPinResult.Done, lock.setPin("593024".toCharArray(), "482913".toCharArray()))
        assertEquals(UnlockResult.Unlocked, lock.unlock("593024".toCharArray()))
    }

    @Test
    fun `unlock attempts are audited without the pin`(): Unit = withLock { lock, db ->
        lock.setPin("482913".toCharArray(), null)
        lock.unlock("111112".toCharArray())
        lock.unlock("482913".toCharArray())
        val audit = AuditLog(db.database, clock).recent()
        assertEquals(listOf("app.unlocked", "app.unlock_failed", "app.pin_set"), audit.map { it.action })
        assertFalse(audit.any { "482913" in it.detail || "111112" in it.detail })
    }
}
