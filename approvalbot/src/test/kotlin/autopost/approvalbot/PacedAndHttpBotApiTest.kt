package autopost.approvalbot

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.testing.FakeBotApi
import autopost.testing.FakeClock
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PacedAndHttpBotApiTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private var server: HttpServer? = null

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `after Telegram asks for a wait no call reaches it until the wait is over`(): Unit = runBlocking {
        val fake = FakeBotApi()
        val paced = PacedBotApi(fake, clock)
        fake.failWith = BotError.TooFast(60)
        assertEquals(Outcome.Err(BotError.TooFast(60)), paced.sendText(1, "a"))
        fake.failWith = null
        assertIs<Outcome.Err<BotError.TooFast>>(paced.sendText(1, "b"))
        assertIs<Outcome.Err<BotError.TooFast>>(paced.answer("p"))
        assertIs<Outcome.Err<BotError.TooFast>>(paced.updates(0, 0))
        assertEquals(emptyList(), fake.sent, "nothing was sent during the wait")
        clock.advance(Duration.ofSeconds(61))
        assertIs<Outcome.Ok<Long>>(paced.sendText(1, "c"))
        assertEquals(listOf("c"), fake.sent.map { it.text })
    }

    /** A local stand-in for Telegram that records the paths it was called on. */
    private fun fakeTelegram(body: String = """{"ok":true,"result":{"username":"test_bot"}}"""): Pair<String, MutableList<String>> {
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            paths += ex.requestURI.path
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}" to paths
    }

    private val token = Secret.of("123456789:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", SecretRegistry())

    @Test
    fun `dev builds call Telegram's test environment`(): Unit = runBlocking {
        val (base, paths) = fakeTelegram()
        val api = HttpBotApi({ token }, Dispatchers.IO, base, testEnvironment = true)
        assertEquals(Outcome.Ok("test_bot"), api.me())
        assertTrue(paths.single().endsWith("/test/getMe"))
        val release = HttpBotApi({ token }, Dispatchers.IO, base, testEnvironment = false)
        release.me()
        assertTrue(paths.last().endsWith("/getMe") && !paths.last().contains("/test/"))
    }

    @Test
    fun `a token that cannot be an address, a missing photo and no token are typed errors that never show the token`(): Unit = runBlocking {
        val (base, paths) = fakeTelegram()
        val bad = Secret.of("123456789:AAAA AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", SecretRegistry())
        val result = HttpBotApi({ bad }, Dispatchers.IO, base).me()
        assertEquals(Outcome.Err(BotError.Unauthorized), result)
        assertFalse(result.toString().contains("AAAA"))
        val missing = HttpBotApi({ token }, Dispatchers.IO, base).sendPhoto(1, dir.resolve("none.png"), "x")
        assertIs<Outcome.Err<BotError.Network>>(missing)
        assertFalse(missing.toString().contains(token.reveal()))
        assertEquals(Outcome.Err(BotError.NoToken), HttpBotApi({ null }, Dispatchers.IO, base).me())
        assertEquals(emptyList(), paths, "none of these reached the network")
    }
}
