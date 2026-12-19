package autopost.core.data

import autopost.core.domain.Outcome
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class EncryptedDatabaseTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    @Test
    fun `a new database gets the current schema`() {
        val f = files(dir)
        openOk(f, newKey(), clock).use { db ->
            assertNull(db.migration)
            assertEquals(EncryptedDatabase.schemaVersion, EncryptedDatabase.userVersion(db.driver))
            assertEquals(15L, EncryptedDatabase.schemaVersion)
            val tables = db.driver.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
            assertEquals(
                listOf(
                    "account", "account_health_event", "account_pause", "admin_request", "admin_request_draft", "app_lock",
                    "audit_log", "bot_pairing", "bot_preview", "campaign", "campaign_product", "channel_message", "community",
                    "community_language", "community_membership", "community_pause", "community_preset", "contact",
                    "decision_event", "destination_wait", "found_group", "glossary_term", "image", "inquiry", "inquiry_reply",
                    "join_stop", "join_try", "member_count", "permission", "permission_override", "permission_term", "post",
                    "post_metric", "post_text", "product", "product_history", "product_pause", "product_source", "ready_post",
                    "removed_account", "rule", "rule_preset", "schedule_event", "send_log", "sent_message", "settings",
                    "team_member", "telegram_wait", "template",
                ),
                tables,
            )
        }
    }

    @Test
    fun `the file is encrypted on disk`() {
        val f = files(dir)
        openOk(f, newKey(), clock).use { db ->
            AuditLog(db.database, clock).append("tester", "plain.marker.action", "very-recognisable-subject")
        }
        val bytes = f.database.readBytes()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(text.startsWith("SQLite format 3"), "plain SQLite header found")
        assertFalse(text.contains("very-recognisable-subject"))
        assertFalse(text.contains("CREATE TABLE"))
    }

    @Test
    fun `cannot be opened without the key`() {
        val f = files(dir)
        openOk(f, newKey(), clock).close()

        // The same driver with no key at all
        assertFailsWith<SQLException> {
            DriverManager.getConnection("jdbc:sqlite:${f.database.toAbsolutePath()}").use { c ->
                c.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_master").next() }
            }
        }
        // A different key
        val wrong = EncryptedDatabase.open(f, newKey(), clock)
        assertEquals(DatabaseError.WrongKeyOrNotADatabase, (wrong as Outcome.Err).error)
    }

    @Test
    fun `the right key opens it again with the data kept`() {
        val f = files(dir)
        val key = newKey()
        openOk(f, key, clock).use { AuditLog(it.database, clock).append("tester", "first", "app") }
        openOk(f, key, clock).use { db ->
            assertNull(db.migration)
            assertEquals(listOf("first"), AuditLog(db.database, clock).recent().map { it.action })
        }
    }

    @Test
    fun `a database from a newer build is refused untouched`() {
        val f = files(dir)
        val key = newKey()
        openOk(f, key, clock).use { it.driver.execute(null, "PRAGMA user_version = 99", 0) }
        val before = f.database.readBytes()
        val result = EncryptedDatabase.open(f, key, clock)
        assertEquals(DatabaseError.NewerThanApp(99, EncryptedDatabase.schemaVersion), (result as Outcome.Err).error)
        assert(before.contentEquals(f.database.readBytes()))
    }

    @Test
    fun `foreign keys are enforced`() {
        openOk(files(dir), newKey(), clock).use { db ->
            assertFailsWith<SQLException> {
                db.database.communityQueries.insert(42, -100123, "No such account", null, "supergroup", "Asia/Dhaka", 0, 0)
            }
        }
    }
}
