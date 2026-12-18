package autopost.core.data

import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuditLogTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    @Test
    fun `appends with UTC times, newest first`() {
        openOk(files(dir), newKey(), clock).use { db ->
            val audit = AuditLog(db.database, clock)
            audit.append("owner", "a", "x")
            clock.advance(Duration.ofMinutes(5))
            audit.append("owner", "b", "y", "detail")
            val entries = audit.recent()
            assertEquals(listOf("b", "a"), entries.map { it.action })
            assertEquals(Instant.parse("2026-12-18T10:05:00Z"), entries.first().at)
        }
    }

    @Test
    fun `update and delete are refused by the database`() {
        openOk(files(dir), newKey(), clock).use { db ->
            AuditLog(db.database, clock).append("owner", "settings.changed", "join.daily_limit")
            val update = assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE audit_log SET actor = 'someone else'", 0) }
            assertTrue(update.message.orEmpty().contains("append-only"))
            val delete = assertFailsWith<SQLException> { db.driver.execute(null, "DELETE FROM audit_log", 0) }
            assertTrue(delete.message.orEmpty().contains("append-only"))
            assertEquals(1L, AuditLog(db.database, clock).count())
            assertEquals("owner", AuditLog(db.database, clock).recent().single().actor)
        }
    }

    @Test
    fun `permission records cannot be edited in place`() {
        openOk(files(dir), newKey(), clock).use { db ->
            val q = db.database
            q.accountQueries.insert("Test account", "accounts/1", 0, 0)
            q.communityQueries.insert(1, -1001, "Group", null, "supergroup", "Asia/Dhaka", 0, 0)
            q.permissionQueries.insert(1, 1, "ALLOWED", "admin", 0, "screenshot", "1/day", "products", 0, 0)
            assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE permission SET status = 'ALLOWED', frequency = '10/day'", 0) }
            q.permissionQueries.insert(1, 2, "NOT_ALLOWED", "admin", 1, "message", "none", "none", 0, 1)
            assertEquals("NOT_ALLOWED", q.permissionQueries.latestForCommunity(1).executeAsOne().status)
        }
    }

    @Test
    fun `a settings change and its audit row are written together`() {
        openOk(files(dir), newKey(), clock).use { db ->
            val audit = AuditLog(db.database, clock)
            val settings = SettingsRepository(db.database, clock, audit)
            settings.set("price.jump_threshold_percent", "30", actor = "owner")
            settings.set("price.jump_threshold_percent", "25", actor = "owner")
            assertEquals("25", settings.get("price.jump_threshold_percent"))
            assertEquals(listOf("from 30 to 25", "from (unset) to 30"), audit.recent().map { it.detail })
        }
    }
}
