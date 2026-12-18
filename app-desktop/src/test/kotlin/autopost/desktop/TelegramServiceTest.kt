package autopost.desktop

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.BuildProfile
import autopost.core.domain.Outcome
import autopost.core.secrets.SecretName
import autopost.telegram.TdJsonEngine
import autopost.telegram.TdLoadError
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** td_json stand-in: a client with a saved session goes from parameters straight to ready. */
private class ScriptedEngine : TdJsonEngine {
    val requests = CopyOnWriteArrayList<Pair<Int, String>>()
    private val ids = AtomicInteger()
    private val started = mutableSetOf<Int>()
    private val out = LinkedBlockingQueue<String>()

    override fun createClientId() = ids.incrementAndGet()

    override fun send(clientId: Int, request: String) {
        requests += clientId to request
        val req = Json.parseToJsonElement(request).jsonObject
        val type = req["@type"]!!.jsonPrimitive.content
        val extra = req["@extra"]!!.jsonPrimitive.content
        when (type) {
            "getMe" -> out.put("""{"@type":"user","id":${9000 + clientId},"@extra":"$extra","@client_id":$clientId}""")
            else -> out.put("""{"@type":"ok","@extra":"$extra","@client_id":$clientId}""")
        }
        if (started.add(clientId)) auth(clientId, "authorizationStateWaitTdlibParameters")
        if (type == "setTdlibParameters") auth(clientId, "authorizationStateReady")
        if (type == "close") listOf("Closing", "Closed").forEach { auth(clientId, "authorizationState$it") }
    }

    fun auth(clientId: Int, state: String) =
        out.put("""{"@type":"updateAuthorizationState","authorization_state":{"@type":"$state"},"@client_id":$clientId}""")

    override fun receive(timeoutSeconds: Double): String? = out.poll((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    override fun execute(request: String): String? = """{"@type":"ok"}"""

    override fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit) = Unit
}

class TelegramServiceTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private lateinit var services: AppServices
    private val opened = mutableListOf<TelegramService>()

    private fun service(
        profile: BuildProfile = BuildProfile.DEV,
        load: () -> Outcome<TdJsonEngine, TdLoadError> = {
            Outcome.Ok(engine)
        },
    ): TelegramService {
        if (!::services.isInitialized) services = (startUp(AppPaths(dir), FakeClock(), TestProtector()) as StartupResult.Ready).services
        return TelegramService(profile, AppPaths(dir).telegram, services, "0.0.1", load).also { opened += it }
    }

    @AfterTest
    fun tearDown() {
        opened.forEach { it.close() }
        if (::services.isInitialized) services.close()
    }

    @Test
    fun `api keys are checked and kept in the secret store`() {
        val t = service()
        assertFalse(t.apiKeysSaved())
        assertEquals(ApiKeyProblem.BAD_API_ID, t.saveApiKeys("abc", "0123456789abcdef0123456789abcdef"))
        assertEquals(ApiKeyProblem.BAD_API_HASH, t.saveApiKeys("12345", "not-a-hash"))
        assertEquals(null, t.saveApiKeys(" 12345 ", "0123456789ABCDEF0123456789abcdef"))
        assertTrue(t.apiKeysSaved())
        assertEquals("0123456789abcdef0123456789abcdef", (services.secrets.get(SecretName.TELEGRAM_API_HASH) as Outcome.Ok).value?.reveal())
    }

    @Test
    fun `signing in needs api keys and TDLib`() {
        val missing = service(load = { Outcome.Err(TdLoadError("tdjson not found")) })
        val account = missing.addAccount()
        assertEquals(Outcome.Err(SignInStartProblem.NoApiKeys), missing.signIn(account.id))
        missing.saveApiKeys("12345", "0123456789abcdef0123456789abcdef")
        assertEquals(Outcome.Err(SignInStartProblem.TdlibMissing("tdjson not found")), missing.signIn(account.id))
    }

    @Test
    fun `each account gets its own folder and key, on the test DC in dev builds`() = runBlocking {
        val t = service()
        t.saveApiKeys("12345", "0123456789abcdef0123456789abcdef")
        val a = t.addAccount()
        val b = t.addAccount()
        assertTrue(a.dryRun && b.dryRun, "new accounts start in dry run")
        assertNotEquals(a.sessionFolder, b.sessionFolder)
        val sa = (t.signIn(a.id) as Outcome.Ok).value
        val sb = (t.signIn(b.id) as Outcome.Ok).value
        withTimeout(10_000) {
            sa.view.first { it.status == AccountAuthStatus.READY }
            sb.view.first { it.status == AccountAuthStatus.READY }
        }
        val params = engine.requests.map { Json.parseToJsonElement(it.second).jsonObject }.filter {
            it["@type"]!!.jsonPrimitive.content ==
                "setTdlibParameters"
        }
        assertEquals(2, params.size)
        assertTrue(params.all { it["use_test_dc"]!!.jsonPrimitive.boolean })
        assertEquals(2, params.map { it["database_directory"]!!.jsonPrimitive.content }.toSet().size)
        assertEquals(2, params.map { it["database_encryption_key"]!!.jsonPrimitive.content }.toSet().size)
        assertTrue(Path.of(a.sessionFolder).resolve("db").exists())
        val k1 = (services.secrets.get(SecretName.tdlibDatabaseKey(a.id)) as Outcome.Ok).value
        val k2 = (services.secrets.get(SecretName.tdlibDatabaseKey(b.id)) as Outcome.Ok).value
        assertFalse(k1!!.sameValueAs(k2!!))
        val ids = withTimeout(10_000) { t.accountList.first { list -> list.all { it.telegramUserId != null } } }
        assertEquals(setOf(9001L, 9002L), ids.mapNotNull { it.telegramUserId }.toSet())
        assertTrue(ids.all { it.status == AccountAuthStatus.READY.name })
    }

    @Test
    fun `a session ended elsewhere pauses the account and the next sign-in starts a new client`() = runBlocking {
        val t = service()
        t.saveApiKeys("12345", "0123456789abcdef0123456789abcdef")
        val account = t.addAccount()
        val first = (t.signIn(account.id) as Outcome.Ok).value
        withTimeout(10_000) { first.view.first { it.status == AccountAuthStatus.READY } }

        listOf("LoggingOut", "Closing", "Closed").forEach { engine.auth(1, "authorizationState$it") }
        withTimeout(10_000) { t.accountList.first { it.single().status == AccountAuthStatus.SIGNED_OUT_ELSEWHERE.name } }
        assertTrue(
            services.audit.recent().any {
                it.action == "account.status" &&
                    it.actor == "telegram" &&
                    it.detail.endsWith("SIGNED_OUT_ELSEWHERE")
            },
        )

        // Sign in again: a new client (id 2), never the closed one.
        val second = withTimeout(10_000) {
            var s = t.signIn(account.id)
            while ((s as Outcome.Ok).value === first) {
                kotlinx.coroutines.delay(20)
                s = t.signIn(account.id)
            }
            s.value
        }
        withTimeout(10_000) { second.view.first { it.status == AccountAuthStatus.READY } }
        assertTrue(engine.requests.any { it.first == 2 })
    }

    @Test
    fun `release builds use the real network unless asked otherwise`() {
        assertFalse(service(BuildProfile.RELEASE).usesTestDc)
        assertTrue(service(BuildProfile.DEV).usesTestDc)
        assertIs<TelegramService>(opened.first())
    }

    @Test
    fun `accounts that were signed in are resumed at start`() = runBlocking {
        val t = service()
        t.saveApiKeys("12345", "0123456789abcdef0123456789abcdef")
        val account = t.addAccount()
        services.accounts.setStatus(account.id, AccountAuthStatus.READY.name, "test")
        val fresh = service()
        fresh.resumeSignedInAccounts()
        withTimeout(10_000) { while (engine.requests.none { it.second.contains("setTdlibParameters") }) kotlinx.coroutines.delay(20) }
    }
}
