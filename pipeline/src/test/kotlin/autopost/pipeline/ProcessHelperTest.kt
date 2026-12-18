package autopost.pipeline

import autopost.core.domain.Outcome
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProcessHelperTest {
    private val java = ProcessHandle.current().info().command().orElse("java")
    private val command = listOf(java, "-cp", System.getProperty("java.class.path"), "autopost.pipeline.FakeHelperMainKt")
    private val helpers = mutableListOf<ProcessHelper>()

    @AfterTest
    fun stop() = helpers.forEach { it.close() }

    private fun helper(parentEnvironment: Map<String, String> = System.getenv()) =
        ProcessHelper(command, parentEnvironment = parentEnvironment).also { helpers += it }

    private val none = JsonObject(emptyMap())
    private val fiveSeconds = Duration.ofSeconds(20)

    private suspend fun ProcessHelper.job(name: String, args: JsonObject = none, limit: Duration = fiveSeconds) = call(name, args, limit)

    @Test
    fun `a job gets its answer`(): Unit = runBlocking {
        val h = helper()
        val r = h.job("echo", buildJsonObject { put("x", 1) })
        assertEquals("1", ((r as Outcome.Ok).value["x"] as JsonPrimitive).content)
    }

    @Test
    fun `an error from the helper is a typed Failed, and the helper keeps working`(): Unit = runBlocking {
        val h = helper()
        assertEquals(HelperError.Failed("load_failed", "HTTP 503"), (h.job("fail") as Outcome.Err).error)
        assertIs<Outcome.Ok<*>>(h.job("echo"))
        assertEquals(1, h.startCount)
    }

    @Test
    fun `jobs overlap and each gets its own answer`(): Unit = runBlocking {
        val h = helper()
        val slow = async { h.job("slow", buildJsonObject { put("ms", 400) }) }
        val quick = async { h.job("echo", buildJsonObject { put("n", 2) }) }
        val (a, b) = listOf(slow, quick).awaitAll()
        assertTrue((a as Outcome.Ok).value.containsKey("slept"))
        assertEquals("2", ((b as Outcome.Ok).value["n"] as JsonPrimitive).content)
    }

    @Test
    fun `a job over its time limit gives Timeout, and the next call starts a fresh helper`(): Unit = runBlocking {
        val h = helper()
        assertEquals(HelperError.Timeout, (h.job("hang", limit = Duration.ofMillis(700)) as Outcome.Err).error)
        assertIs<Outcome.Ok<*>>(h.job("echo"))
        assertEquals(2, h.startCount)
    }

    @Test
    fun `a helper that dies fails the job with Crashed and is started again`(): Unit = runBlocking {
        val h = helper()
        assertIs<HelperError.Crashed>((h.job("exit") as Outcome.Err).error)
        assertIs<Outcome.Ok<*>>(h.job("echo"))
        assertEquals(2, h.startCount)
    }

    @Test
    fun `a timeout takes the other waiting jobs with it as Crashed, never as a false answer`(): Unit = runBlocking {
        val h = helper()
        val long = async { h.job("hang", limit = Duration.ofSeconds(30)) }
        val short = async { h.job("hang", limit = Duration.ofMillis(500)) }
        assertEquals(HelperError.Timeout, (short.await() as Outcome.Err).error)
        assertIs<HelperError.Crashed>((long.await() as Outcome.Err).error)
    }

    @Test
    fun `a helper that cannot start is StartFailed, not an exception`(): Unit = runBlocking {
        val h = ProcessHelper(listOf("this-program-does-not-exist-autopost")).also { helpers += it }
        assertIs<HelperError.StartFailed>((h.job("echo") as Outcome.Err).error)
    }

    @Test
    fun `after close nothing starts`(): Unit = runBlocking {
        val h = helper()
        h.job("echo")
        h.close()
        assertEquals(HelperError.Closed, (h.job("echo") as Outcome.Err).error)
    }

    @Test
    fun `the helper never sees secrets or proxy settings`(): Unit = runBlocking {
        val parent = System.getenv() + mapOf(
            "TG_API_HASH" to "secret-hash",
            "TG_TEST_PHONE" to "000",
            "HTTPS_PROXY" to "http://proxy.invalid:1",
            "ANTHROPIC_API_KEY" to "k",
            "AUTOPOST_BOT_TOKEN" to "t",
        )
        val keys = ((helper(parent).job("env") as Outcome.Ok).value["keys"] as JsonArray).map { it.jsonPrimitive.content }.toSet()
        listOf("TG_API_HASH", "TG_TEST_PHONE", "HTTPS_PROXY", "ANTHROPIC_API_KEY", "AUTOPOST_BOT_TOKEN").forEach {
            assertFalse(it in keys, it)
        }
        assertTrue("PYTHONUTF8" in keys)
    }

    @Test
    fun `helperEnvironment passes only what Python needs`() {
        val env = helperEnvironment(
            mapOf("SystemRoot" to "C:\\Windows", "PATH" to "x", "TEMP" to "t", "HTTP_PROXY" to "p", "USERPROFILE" to "u"),
            mapOf("PYTHONPATH" to "helper"),
        )
        assertEquals(setOf("SystemRoot", "TEMP", "PYTHONPATH", "PYTHONUTF8", "PYTHONIOENCODING"), env.keys)
    }
}
