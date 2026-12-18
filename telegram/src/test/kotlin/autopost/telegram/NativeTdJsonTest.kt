package autopost.telegram

import autopost.core.domain.Outcome
import autopost.core.domain.SignInStep
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.randomKeySecret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Runs only with a real tdjson.dll: -Pautopost.tdjson=path\to\tdjson.dll. Nothing here needs the network or an account. */
class NativeTdJsonTest {
    @TempDir
    lateinit var dir: Path

    private fun loadReal(): NativeTdJson {
        val dll = System.getProperty("autopost.tdjson")
        assumeTrue(!dll.isNullOrBlank(), "no tdjson.dll given")
        System.setProperty("jna.library.path", Path.of(dll).toAbsolutePath().parent.toString())
        return (NativeTdJson.load() as Outcome.Ok).value
    }

    @Test
    fun `the bundled tdjson is the pinned version`() {
        val engine = loadReal()
        engine.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":0}""")
        val reply = Json.parseToJsonElement(engine.execute("""{"@type":"getOption","name":"version"}""")!!).jsonObject
        assertEquals(TdlibPin.VERSION, reply["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun `real TDLib refuses a logout before it has its parameters`(): Unit = runBlocking {
        TdJsonRuntime(loadReal()).use { runtime ->
            val client = runtime.newClient()
            withTimeout(TIMEOUT_MS) {
                client.send(
                    buildJsonObject {
                        put("@type", "getOption")
                        put("name", "version")
                    },
                )
            }
            val reply = withTimeout(TIMEOUT_MS) { client.send(buildJsonObject { put("@type", "logOut") }) }
            assertIs<TdResponse.Error>(reply)
            assertTrue(reply.message.contains("parameters", ignoreCase = true), "TDLib said: ${reply.message}")
            client.close()
        }
    }

    @Test
    fun `a real client starts, waits for a phone number, closes when asked and frees its files`(): Unit = runBlocking {
        val logs = Logs(dir.resolve("logs"), Redactor(), Clock.systemUTC())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val folder = AccountFolder.forAccount(dir.resolve("telegram"), 1)
        TdJsonRuntime(loadReal()).use { runtime ->
            val config = TdlibConfig(
                useTestDc = true,
                folder = folder,
                databaseKey = randomKeySecret(),
                // Made-up values: TDLib accepts them until it talks to Telegram, which this test never does.
                apiId = 12345,
                apiHash = Secret.of("0123456789abcdef0123456789abcdef"),
                device = DeviceInfo.honest("native-test"),
            )
            val signIn = TelegramSignIn(runtime.newClient(), config, scope, logs.logger(LogChannel.TDLIB, "native"))
            signIn.start()
            withTimeout(TIMEOUT_MS) { signIn.view.first { it.state.step == SignInStep.WAIT_PHONE_NUMBER } }
            assertTrue(folder.database.exists(), "TDLib made its database folder")

            assertTrue(signIn.close(waitMs = TIMEOUT_MS), "TDLib confirmed it closed")
            assertFalse(signIn.sawLoggingOut, "a close is not a logout")
        }
        scope.cancel()
        // Closed for real: nothing holds the files, so the folder can be deleted completely.
        assertTrue(folder.root.toFile().deleteRecursively())
        assertFalse(folder.root.exists())
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
    }
}
