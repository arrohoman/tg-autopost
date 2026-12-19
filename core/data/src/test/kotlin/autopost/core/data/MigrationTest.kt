package autopost.core.data

import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    /** Makes a database exactly as a v1 build left it, with some rows in it. */
    private fun makeOld(f: DatabaseFiles, key: autopost.core.secrets.Secret, version: Int = 1) {
        java.nio.file.Files.createDirectories(f.database.parent)
        val driver = EncryptedDatabase.connect(f.database, key)
        try {
            driver.runScript(resource("schema-v$version.sql"))
            driver.execute(null, "PRAGMA user_version = $version", 0)
            driver.execute(
                null,
                "INSERT INTO audit_log (at_ms, actor, action, subject, detail) VALUES (1, 'owner', 'v1.row', 'app', '')",
                0,
            )
            driver.execute(null, "INSERT INTO settings (setting_key, setting_value, updated_at_ms) VALUES ('join.daily_limit', '5', 1)", 0)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `v1 runs through every migration up to the current version, keeps the data and leaves an encrypted backup`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key)

        val db = openOk(f, key, clock)
        db.use {
            val report = checkNotNull(it.migration)
            assertEquals(1L, report.from)
            assertEquals(15L, report.to)
            assertEquals(15L, EncryptedDatabase.userVersion(it.driver))
            assertEquals(listOf("v1.row"), AuditLog(it.database, clock).recent().map { e -> e.action })
            assertEquals("5", it.database.settingsQueries.get("join.daily_limit").executeAsOne())
            assertFalse(PinLock(it.database, clock, AuditLog(it.database, clock), iterations = 1_000).isPinSet())

            // The backup is the v1 file, still encrypted, named with the UTC time.
            assertTrue(report.backup.exists())
            assertEquals("autopost-v1-20261218T100000Z.db", report.backup.fileName.toString())
            assertFalse(String(report.backup.readBytes(), Charsets.ISO_8859_1).startsWith("SQLite format 3"))
            val backupDriver = EncryptedDatabase.connect(report.backup, key)
            try {
                assertEquals(1L, EncryptedDatabase.userVersion(backupDriver))
                assertFalse("app_lock" in backupDriver.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table'"))
            } finally {
                backupDriver.close()
            }
        }
        // Opening again does not migrate or back up again.
        openOk(f, key, clock).use { assertEquals(null, it.migration) }
        assertEquals(1, f.backupDir.listDirectoryEntries().size)
    }

    @Test
    fun `v2 to v3 adds health tables, keeps accounts and leaves a v2 backup`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 2)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(
                null,
                "INSERT INTO account (label, session_folder, created_at_ms, updated_at_ms) " +
                    "VALUES ('Old account', 'telegram/account-1', 1, 1)",
                0,
            )
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val report = checkNotNull(db.migration)
            assertEquals(2L, report.from)
            assertEquals(15L, report.to)
            assertEquals("autopost-v2-20261218T100000Z.db", report.backup.fileName.toString())
            assertEquals(listOf("Old account"), db.database.accountQueries.selectActive().executeAsList().map { it.label })
            assertEquals(
                100,
                AccountHealthRepository(
                    db.database,
                    AccountRepository(db.database, clock, AuditLog(db.database, clock)),
                    clock,
                    AuditLog(db.database, clock),
                ).score(1),
            )
        }
    }

    @Test
    fun `v4 to v5 adds the product tables, keeps accounts and communities and leaves a v4 backup`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 4)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(
                null,
                "INSERT INTO account (label, session_folder, created_at_ms, updated_at_ms) " +
                    "VALUES ('Old account', 'telegram/account-1', 1, 1)",
                0,
            )
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val report = checkNotNull(db.migration)
            assertEquals(4L, report.from)
            assertEquals(15L, report.to)
            assertEquals("autopost-v4-20261218T100000Z.db", report.backup.fileName.toString())
            assertEquals(listOf("Old account"), db.database.accountQueries.selectActive().executeAsList().map { it.label })
            assertEquals(emptyList(), db.database.productQueries.allSources().executeAsList())
            assertEquals(emptyList(), db.database.productQueries.allProducts().executeAsList())
        }
    }

    @Test
    fun `v5 to v6 adds templates and images, keeps products and leaves a v5 backup`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 5)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(
                null,
                "INSERT INTO product_source (kind, location, host, product_type, created_at_ms) " +
                    "VALUES ('WEBSITE', 'https://shop.example/', 'shop.example', 'GAME_COINS', 1)",
                0,
            )
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val report = checkNotNull(db.migration)
            assertEquals(5L, report.from)
            assertEquals(15L, report.to)
            assertEquals("autopost-v5-20261218T100000Z.db", report.backup.fileName.toString())
            assertEquals(1, db.database.productQueries.allSources().executeAsList().size)
            assertEquals(null, db.database.imageQueries.latestTemplate("any").executeAsOneOrNull())
        }
    }

    @Test
    fun `v7 to v8 keeps team members and post texts, adds PIN columns, ready posts and decision events`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 7)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(null, "INSERT INTO team_member (display_name, role, created_at_ms) VALUES ('Rina', 'STAFF', 1)", 0)
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val report = checkNotNull(db.migration)
            assertEquals(7L, report.from)
            assertEquals(15L, report.to)
            val member = db.database.teamMemberQueries.all().executeAsList().single()
            assertEquals("Rina", member.display_name)
            assertEquals(null, member.pin_hash, "nobody gets a PIN they did not type")
            assertEquals(0L, member.failed_attempts)
            assertEquals(0L, db.database.readyPostQueries.eventCount().executeAsOne())
        }
    }

    @Test
    fun `v8 to v9 adds bot pairings, previews and product pauses and keeps team members`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 8)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(null, "INSERT INTO team_member (display_name, role, created_at_ms) VALUES ('Rina', 'STAFF', 1)", 0)
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val report = checkNotNull(db.migration)
            assertEquals(8L, report.from)
            assertEquals(15L, report.to)
            assertEquals("Rina", db.database.teamMemberQueries.all().executeAsList().single().display_name)
            assertEquals(emptyList(), db.database.botQueries.allPairings().executeAsList())
        }
    }

    @Test
    fun `an upgraded database saves, lists and deletes contacts on request (the new column is read in its place)`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 12)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(
                null,
                "INSERT INTO contact (name, telegram_username, notes, created_at_ms, updated_at_ms) VALUES ('Old', NULL, 'n', 1, 1)",
                0,
            )
            it.close()
        }
        openOk(f, key, clock).use { db ->
            val audit = AuditLog(db.database, clock)
            val inbox = InboxRepository(db.database, clock, audit)
            assertEquals(listOf("Old"), inbox.contacts().map { it.name })
            assertEquals("n", inbox.contacts().single().notes)
            val account = (
                AccountRepository(db.database, clock, audit).add("A", "owner") {
                    "telegram/account-$it"
                } as autopost.core.domain.Outcome.Ok
                ).value.id
            inbox.add(
                NewInquiry(account, 55, 7, 55, "Rafa", "rafa", autopost.core.domain.InquiryKind.DIRECT, null, "How much?", clock.instant()),
            )
            val saved = inbox.saveContact(inbox.list(null).single(), "owner")
            assertEquals(55L, saved.telegramUserId)
            assertEquals("", saved.notes)
            inbox.deleteContact(saved.id, "owner")
            assertTrue(inbox.list(null).isEmpty(), "everything they sent is gone")
            assertEquals(listOf("Old"), inbox.contacts().map { it.name })
        }
    }

    @Test
    fun `v9 to v10 keeps ready posts, their decisions and bot previews, and lets stale content be frozen again`() {
        val f = files(dir)
        val key = newKey()
        makeOld(f, key, version = 9)
        EncryptedDatabase.connect(f.database, key).also {
            it.execute(
                null,
                "INSERT INTO product_source (kind, location, host, product_type, created_at_ms) " +
                    "VALUES ('WEBSITE', 'https://shop.example/', 'shop.example', 'GAME_COINS', 1)",
                0,
            )
            it.execute(
                null,
                "INSERT INTO product (source_id, external_id, title, description, image_url, link, product_type, state, in_stock, " +
                    "content_hash, offer_hash, created_at_ms, updated_at_ms) " +
                    "VALUES (1, 'a', 'Coins', '', '', '', 'GAME_COINS', 'ACTIVE', 1, 'p', 'o', 1, 1)",
                0,
            )
            it.execute(
                null,
                "INSERT INTO post_text (product_id, language, version, text, back_translation, content_hash, state, writer, " +
                    "created_at_ms) " +
                    "VALUES (1, 'es', 1, 'Hola {price}', 'Hi {price}', 'p', 'APPROVED', 'fake', 1)",
                0,
            )
            it.execute(
                null,
                "INSERT INTO ready_post (product_id, language, post_text_id, content_hash, state, created_at_ms, decided_by, " +
                    "decided_at_ms) " +
                    "VALUES (1, 'es', 1, 'h1', 'STALE', 1, 'owner', 2)",
                0,
            )
            it.execute(
                null,
                "INSERT INTO decision_event (at_ms, actor, kind, ready_post_id, post_text_id, product_id, language) " +
                    "VALUES (2, 'owner', 'APPROVED', 1, 1, 1, 'es')",
                0,
            )
            it.close()
        }
        openOk(f, key, clock).use { db ->
            assertEquals(9L, checkNotNull(db.migration).from)
            val q = db.database.readyPostQueries
            assertEquals("owner", q.byId(1).executeAsOne().decided_by)
            assertEquals(1, q.eventsFor(1).executeAsList().size)
            // The same content again, now that the old post is stale: allowed.
            q.insertPost(1, "es", 1, null, null, null, "h1", 3)
            assertEquals(2, q.forProduct(1).executeAsList().size)
            // Not twice while live.
            assertFailsWith<java.sql.SQLException> { q.insertPost(1, "es", 1, null, null, null, "h1", 4) }
            // Who decided and when is locked once decided.
            assertFailsWith<java.sql.SQLException> { db.driver.execute(null, "UPDATE ready_post SET decided_by = 'x' WHERE id = 1", 0) }
        }
    }

    @Test
    fun `a migrated database has exactly the schema of a new one`() {
        val key = newKey()
        val migrated = files(dir.resolve("m"))
        makeOld(migrated, key)
        val migratedFromV2 = files(dir.resolve("m2"))
        makeOld(migratedFromV2, key, version = 2)
        val migratedFromV3 = files(dir.resolve("m3"))
        makeOld(migratedFromV3, key, version = 3)
        val migratedFromV4 = files(dir.resolve("m4"))
        makeOld(migratedFromV4, key, version = 4)
        val migratedFromV5 = files(dir.resolve("m5"))
        makeOld(migratedFromV5, key, version = 5)
        val migratedFromV6 = files(dir.resolve("m6"))
        makeOld(migratedFromV6, key, version = 6)
        val migratedFromV7 = files(dir.resolve("m7"))
        makeOld(migratedFromV7, key, version = 7)
        val migratedFromV8 = files(dir.resolve("m8"))
        makeOld(migratedFromV8, key, version = 8)
        val migratedFromV9 = files(dir.resolve("m9"))
        makeOld(migratedFromV9, key, version = 9)
        val migratedFromV10 = files(dir.resolve("m10"))
        makeOld(migratedFromV10, key, version = 10)
        val migratedFromV11 = files(dir.resolve("m11"))
        makeOld(migratedFromV11, key, version = 11)
        val migratedFromV12 = files(dir.resolve("m12"))
        makeOld(migratedFromV12, key, version = 12)
        val fresh = files(dir.resolve("f"))

        fun schemaOf(f: DatabaseFiles): List<String> = openOk(f, key, clock).use { db ->
            db.driver.queryStrings("SELECT type || ' ' || name || ' ' || sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY type, name")
                // Comments are not schema: a fresh database keeps the ones inside a CREATE TABLE, a migrated one may not.
                .map {
                    it.replace(Regex("--[^\\n]*"), " ").replace(Regex("\\s+"), " ")
                        // ALTER TABLE ADD COLUMN writes "x , y)" where a new table has "x, y )": the same schema.
                        .replace(Regex(" ?([,()]) ?"), "$1")
                        // A renamed table (the v10 rebuild) is written with its name in quotes: the same schema.
                        .replace("\"", "").trim()
                }
        }
        val expected = schemaOf(fresh)
        assertEquals(expected, schemaOf(migrated))
        assertEquals(expected, schemaOf(migratedFromV2))
        assertEquals(expected, schemaOf(migratedFromV3))
        assertEquals(expected, schemaOf(migratedFromV4))
        assertEquals(expected, schemaOf(migratedFromV5))
        assertEquals(expected, schemaOf(migratedFromV6))
        assertEquals(expected, schemaOf(migratedFromV7))
        assertEquals(expected, schemaOf(migratedFromV8))
        assertEquals(expected, schemaOf(migratedFromV9))
        assertEquals(expected, schemaOf(migratedFromV10))
        assertEquals(expected, schemaOf(migratedFromV11))
        assertEquals(expected, schemaOf(migratedFromV12))
    }
}
