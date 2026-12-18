package autopost.pipeline

import autopost.core.domain.Outcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Runs against the real Python helper when Python and its libraries are installed (CI installs them). */
class RealHelperTest {
    private val helperDir = File("../helper-python").absoluteFile

    private fun python(): String? = listOf("python3", "python", "py").firstOrNull { name ->
        runCatching {
            val p = ProcessBuilder(name, "-c", "import requests, bs4, lxml, feedparser").redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun withRealHelper(block: suspend (ProcessHelper) -> Unit) {
        val exe = python()
        assumeTrue(exe != null && helperDir.isDirectory, "Python with the helper's libraries is not installed here")
        ProcessHelper(listOf(exe!!, "-m", "autopost_helper"), helperDir, extraEnvironment = mapOf("PYTHONPATH" to helperDir.path)).use {
            runBlocking { block(it) }
        }
    }

    private val none = JsonObject(emptyMap())

    @Test
    fun `the real helper answers ping`(): Unit = withRealHelper { helper ->
        val r = helper.call("ping", none, Duration.ofSeconds(30))
        assertEquals("0.1.0", (r as Outcome.Ok).value["version"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the real helper refuses an address that is not the listed host`(): Unit = withRealHelper { helper ->
        val args = buildJsonObject {
            put("url", "https://unlisted.example/x")
            put("kind", "html")
            put("allowed_hosts", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("shop.example"))))
        }
        assertEquals(
            HelperError.Failed("not_listed", "unlisted.example is not a listed source"),
            (helper.call("check_source", args, Duration.ofSeconds(30)) as Outcome.Err).error,
        )
    }

    @Test
    fun `an unreachable listed site is a failed load, never gone`(): Unit = withRealHelper { helper ->
        val source =
            listedSource("http://unreachable.invalid/list", "unreachable.invalid")
        val load = SourceLoader(helper, Duration.ofSeconds(5)).load(source)
        assertIs<SourceLoad.Failed>(load)
    }
}
