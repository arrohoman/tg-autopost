package autopost.telegram

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TdOptionsTest {
    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun option(name: String, value: String) = parse("""{"@type":"updateOption","name":"$name","value":$value}""")

    private val caption = TdOptions.CAPTION_LENGTH_MAX

    @Test
    fun `the caption limit is read from its updateOption`() {
        assertEquals(2048, TdOptions.captionLimit(option(caption, """{"@type":"optionValueInteger","value":"2048"}""")))
    }

    @Test
    fun `other options, other updates and odd values are ignored`() {
        assertNull(TdOptions.captionLimit(option("version", """{"@type":"optionValueString","value":"1.8"}""")))
        assertNull(TdOptions.captionLimit(parse("""{"@type":"updateAuthorizationState"}""")))
        assertNull(TdOptions.captionLimit(option(caption, """{"@type":"optionValueEmpty"}""")))
        assertNull(TdOptions.captionLimit(option(caption, """{"@type":"optionValueInteger","value":"0"}""")))
        assertNull(TdOptions.captionLimit(option(caption, "\"x\"")))
    }
}
