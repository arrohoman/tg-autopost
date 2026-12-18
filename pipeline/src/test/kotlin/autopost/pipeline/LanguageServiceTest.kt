package autopost.pipeline

import autopost.core.data.NewDestinationDefaults
import autopost.core.domain.ChannelReadError
import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.GroupSampler
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.RuleSet
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanguageServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val secretWords = "Mensagem privada do grupo número 42"

    private class FakeSampler(var texts: List<String>, var error: ChannelReadError? = null) : GroupSampler {
        var reads = 0

        override suspend fun recentTexts(chatId: Long, count: Int): Outcome<List<String>, ChannelReadError> {
            reads++
            return error?.let { Outcome.Err(it) } ?: Outcome.Ok(texts.take(count))
        }
    }

    private class Kit(val db: Db, val service: LanguageService, val sampler: FakeSampler, val helper: ScriptedHelper, val account: Long)

    private fun totals(vararg counts: Pair<String, Int>, unclear: Int = 0) = buildJsonObject {
        putJsonObject("totals") { counts.forEach { (k, v) -> put(k, v) } }
        put("undetermined", unclear)
    }

    private fun withKit(block: suspend Kit.() -> Unit): Unit = openDb(dir, clock).use { db ->
        val account = (db.accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val sampler = FakeSampler(List(200) { secretWords })
        val helper = ScriptedHelper { _, _ -> Outcome.Ok(totals("pt" to 150, "en" to 30, unclear = 20)) }
        val service = LanguageService(db.destinations, db.texts, helper, { if (it == account) sampler else null }, clock)
        runBlocking { Kit(db, service, sampler, helper, account).block() }
    }

    private fun Kit.group(chatId: Long = -1, adminLanguages: Set<String>? = null): Long {
        val defaults = NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC"))
        db.destinations.sync(account, listOf(JoinedChat(chatId, "G", null, CommunityKind.SUPERGROUP)), complete = false, defaults, "owner")
        val id = db.destinations.list(account).single { it.chatId == chatId }.id
        if (adminLanguages != null) {
            val record = PermissionRecord(
                PermissionStatus.ALLOWED,
                "@admin",
                clock.instant().minusSeconds(60),
                "Screenshot",
                "Top-ups",
                clock.instant().plus(Duration.ofDays(30)),
                RuleSet(maxPostsPerWeek = 2, languages = adminLanguages),
            )
            db.destinations.recordPermission(id, record, "owner")
        }
        return id
    }

    @Test
    fun `a clear majority decides the language and only totals are kept`(): Unit = withKit {
        val g = group()
        val saved = (service.check(g, "system") as Outcome.Ok).value
        assertEquals("pt" to LanguageSource.DETECTED, saved.language to saved.source)
        assertEquals(mapOf("pt" to 150, "en" to 30), db.texts.language(g)?.totals)
        assertEquals(200, helper.calls.single().second.getValue("texts").jsonArray.size)
    }

    @Test
    fun `no message words reach the database file, the audit log or the saved result`(): Unit = withKit {
        val g = group()
        service.check(g, "system")
        assertFalse(secretWords in db.texts.language(g).toString())
        assertTrue(db.audit.recent(100).none { secretWords in it.toString() })
        db.close()
        // The file is encrypted, so also look for the words as plain bytes in every file of the database folder.
        Files.walk(dir).filter(Files::isRegularFile).forEach { file ->
            assertFalse(String(Files.readAllBytes(file), Charsets.ISO_8859_1).contains("Mensagem"), file.toString())
        }
    }

    @Test
    fun `the admin's language wins without reading the group`(): Unit = withKit {
        val g = group(adminLanguages = setOf("ar"))
        val saved = (service.check(g, "system") as Outcome.Ok).value
        assertEquals("ar" to LanguageSource.ADMIN, saved.language to saved.source)
        assertEquals(0, sampler.reads)
        assertTrue(helper.calls.isEmpty())
    }

    @Test
    fun `an unclear group asks the owner, and the owner's answer stands`(): Unit = withKit {
        helper.answer = { _, _ -> Outcome.Ok(totals("pt" to 90, "es" to 80, unclear = 30)) }
        val g = group()
        val asked = (service.check(g, "system") as Outcome.Ok).value
        assertNull(asked.language)
        assertEquals("NO_MAJORITY" to listOf("pt", "es"), asked.askReason to asked.suggestions)
        service.setByOwner(g, "pt", "owner")
        clock.advance(Duration.ofDays(60))
        assertEquals("pt" to LanguageSource.OWNER, (service.check(g, "system") as Outcome.Ok).value.let { it.language to it.source })
        assertEquals(1, sampler.reads)
        assertTrue(service.setByOwner(g, "de", "owner") is Outcome.Err)
    }

    @Test
    fun `a forced recheck keeps the owner's answer and refreshes only the totals`(): Unit = withKit {
        val g = group()
        service.setByOwner(g, "es", "owner")
        helper.answer = { _, _ -> Outcome.Ok(totals("pt" to 90, "es" to 80, unclear = 30)) }
        val after = (service.check(g, "system", force = true) as Outcome.Ok).value
        assertEquals("es" to LanguageSource.OWNER, after.language to after.source)
        assertEquals(mapOf("pt" to 90, "es" to 80), after.totals)
    }

    @Test
    fun `an admin language the admin no longer names is read again`(): Unit = withKit {
        val g = group(adminLanguages = setOf("ar"))
        service.check(g, "system")
        assertEquals(emptyList(), service.due())
        val record = PermissionRecord(
            PermissionStatus.ALLOWED,
            "@admin",
            clock.instant().minusSeconds(30),
            "New screenshot",
            "Top-ups",
            clock.instant().plus(Duration.ofDays(30)),
            RuleSet(maxPostsPerWeek = 2),
        )
        db.destinations.recordPermission(g, record, "owner")
        assertEquals(listOf(g), service.due())
        val read = (service.check(g, "system") as Outcome.Ok).value
        assertEquals("pt" to LanguageSource.DETECTED, read.language to read.source)
        assertEquals(1, sampler.reads)
    }

    @Test
    fun `a detected language is checked again after a month, not before`(): Unit = withKit {
        val g = group()
        service.check(g, "system")
        clock.advance(Duration.ofDays(29))
        service.check(g, "system")
        assertEquals(1, sampler.reads)
        assertEquals(emptyList(), service.due())
        clock.advance(Duration.ofDays(1))
        assertEquals(listOf(g), service.due())
        service.check(g, "system")
        assertEquals(2, sampler.reads)
    }

    @Test
    fun `a flood wait stops the check and nothing is saved`(): Unit = withKit {
        val g = group()
        sampler.error = ChannelReadError.FloodWait(120)
        assertEquals(Outcome.Err(LanguageCheckError.Wait(120)), service.check(g, "system"))
        assertNull(db.texts.language(g))
        assertTrue(helper.calls.isEmpty())
    }
}
