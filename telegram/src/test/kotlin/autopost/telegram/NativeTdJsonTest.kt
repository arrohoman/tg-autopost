package autopost.telegram

import autopost.core.domain.Outcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** Runs only with a real tdjson.dll: -Pautopost.tdjson=path\to\tdjson.dll */
class NativeTdJsonTest {
    @Test
    fun `the bundled tdjson is the pinned version`() {
        val dll = System.getProperty("autopost.tdjson")
        assumeTrue(!dll.isNullOrBlank(), "no tdjson.dll given")
        System.setProperty("jna.library.path", Path.of(dll).toAbsolutePath().parent.toString())
        val engine = (NativeTdJson.load() as Outcome.Ok).value
        engine.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":0}""")
        val reply = Json.parseToJsonElement(engine.execute("""{"@type":"getOption","name":"version"}""")!!).jsonObject
        assertEquals(TdlibPin.VERSION, reply["value"]!!.jsonPrimitive.content)
    }
}
