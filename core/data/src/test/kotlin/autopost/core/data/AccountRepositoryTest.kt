package autopost.core.data

import autopost.core.domain.Outcome
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AccountRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    @Test
    fun `accounts start in dry run with their own folder, and status changes are audited`() {
        openOk(files(dir), newKey(), clock).use { db ->
            val audit = AuditLog(db.database, clock)
            val repo = AccountRepository(db.database, clock, audit)
            val a = (repo.add("Account 1", "owner") { "telegram/account-$it" } as Outcome.Ok).value
            val b = (repo.add("Account 2", "owner") { "telegram/account-$it" } as Outcome.Ok).value
            assertEquals("telegram/account-${a.id}", a.sessionFolder)
            assertTrue(a.dryRun && b.dryRun)
            assertEquals("NEW", a.status)

            repo.setStatus(a.id, "READY", "telegram")
            repo.setStatus(a.id, "READY", "telegram") // no change, no second row
            repo.setTelegramUserId(a.id, 777)
            assertEquals("READY", repo.byId(a.id)?.status)
            assertEquals(777L, repo.byId(a.id)?.telegramUserId)
            assertEquals(listOf("account.status", "account.added", "account.added"), audit.recent().map { it.action })
        }
    }
}
