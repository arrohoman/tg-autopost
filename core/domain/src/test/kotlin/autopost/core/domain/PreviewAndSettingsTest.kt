package autopost.core.domain

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewAndSettingsTest {
    private val filled = mapOf("price" to "$1.50", "link" to "https://t.me/shop_bot", "support" to "https://t.me/help_bot")

    private fun input(text: String, hasImage: Boolean = true, linksAllowed: Boolean = true, limit: Int = 1024) = PreviewInput(
        text = text,
        language = "es",
        filled = filled,
        hasImage = hasImage,
        imageLanguage = "es",
        linksAllowed = linksAllowed,
        ruleProblems = emptyList(),
        checksFailing = false,
        captionLimit = limit,
    )

    @Test
    fun `a short post with a link and an image has no warnings`() {
        assertEquals(emptyList(), PreviewRules.warnings(input("**Monedas** por {price}\nPide: {link}")))
    }

    @Test
    fun `an over-long caption blocks approval, measured after filling and without bold marks`() {
        val text = "a".repeat(1000) + " {price} {link}"
        val warnings = PreviewRules.warnings(input(text))
        assertTrue(PreviewWarning.CAPTION_TOO_LONG in warnings)
        assertTrue(PreviewRules.blocksApproval(warnings))
        // The same words fit TDLib's larger limit, when TDLib reports one.
        assertFalse(PreviewWarning.CAPTION_TOO_LONG in PreviewRules.warnings(input(text, limit = 2048)))
        // Bold marks are not counted: 1024 letters with ** around them still fit.
        val bold = "**" + "b".repeat(1020) + "**{link}"
        assertFalse(PreviewWarning.CAPTION_TOO_LONG in PreviewRules.warnings(input(bold.replace("{link}", ""), linksAllowed = false)))
    }

    @Test
    fun `without an image the Telegram message limit applies and the missing image is shown`() {
        val warnings = PreviewRules.warnings(input("x".repeat(2000) + " {link}", hasImage = false))
        assertFalse(PreviewWarning.CAPTION_TOO_LONG in warnings)
        assertFalse(PreviewWarning.MESSAGE_TOO_LONG in warnings)
        assertTrue(PreviewWarning.NO_IMAGE in warnings)
        assertTrue(PreviewWarning.MESSAGE_TOO_LONG in PreviewRules.warnings(input("x".repeat(4100), hasImage = false)))
    }

    @Test
    fun `X counts each link as 23 and warns past 280, Facebook warns at See more`() {
        val fits = "y".repeat(250) + " {link}"
        assertFalse(PreviewWarning.TOO_LONG_FOR_X in PreviewRules.warnings(input(fits)))
        val x = PreviewRules.platforms(input(fits)).single { it.platform == Platform.X }
        assertEquals(251 + PreviewRules.X_LINK_LENGTH, x.length)
        assertTrue(PreviewWarning.TOO_LONG_FOR_X in PreviewRules.warnings(input("y".repeat(270) + " {link}")))
        assertTrue(PreviewWarning.FACEBOOK_SEE_MORE in PreviewRules.warnings(input("z".repeat(500) + " {link}")))
        assertTrue(PreviewWarning.FACEBOOK_SEE_MORE in PreviewRules.warnings(input("1\n2\n3\n4\n5\n6\n7 {link}")))
        assertFalse(PreviewRules.blocksApproval(listOf(PreviewWarning.TOO_LONG_FOR_X, PreviewWarning.FACEBOOK_SEE_MORE)))
    }

    @Test
    fun `missing link, unset link, rule problems, image language and failing checks are all shown`() {
        assertTrue(PreviewWarning.NO_LINK in PreviewRules.warnings(input("Solo {price}")))
        assertFalse(PreviewWarning.NO_LINK in PreviewRules.warnings(input("Solo {price}", linksAllowed = false)))
        val unset = input("Pide {link}").copy(filled = filled - "link")
        assertTrue(PreviewWarning.LINK_NOT_SET in PreviewRules.warnings(unset))
        assertTrue(PreviewRules.blocksApproval(PreviewRules.warnings(unset)))
        val broken = input("Hola {link}").copy(ruleProblems = listOf(DraftProblem.TypedPrice(listOf("$5"))))
        assertTrue(PreviewWarning.WORDS_BREAK_RULES in PreviewRules.warnings(broken))
        assertTrue(PreviewRules.blocksApproval(PreviewRules.warnings(broken)))
        assertTrue(PreviewWarning.IMAGE_LANGUAGE in PreviewRules.warnings(input("Hola {link}").copy(imageLanguage = "en")))
        assertTrue(PreviewWarning.CHECKS_FAILING in PreviewRules.warnings(input("Hola {link}").copy(checksFailing = true)))
        assertEquals(
            setOf(
                PreviewWarning.CAPTION_TOO_LONG,
                PreviewWarning.MESSAGE_TOO_LONG,
                PreviewWarning.WORDS_BREAK_RULES,
                PreviewWarning.LINK_NOT_SET,
                PreviewWarning.TEMPLATE_LANGUAGE,
            ),
            PreviewWarning.entries.filter { it.blocks }.toSet(),
        )
    }

    @Test
    fun `template words missing in the language block approval, and an image that shows a link is flagged`() {
        val missing = PreviewRules.warnings(input("Hola {link}").copy(templateHasLanguage = false))
        assertTrue(PreviewWarning.TEMPLATE_LANGUAGE in missing)
        assertTrue(PreviewRules.blocksApproval(missing))
        val link = PreviewRules.warnings(input("Hola {link}").copy(imageShowsLink = true))
        assertTrue(PreviewWarning.IMAGE_SHOWS_LINK in link)
        assertFalse(PreviewRules.blocksApproval(link), "it is approved; the planner keeps it out of groups without links")
        assertFalse(
            PreviewWarning.TEMPLATE_LANGUAGE in
                PreviewRules.warnings(input("Hola {link}", hasImage = false).copy(templateHasLanguage = false)),
        )
    }

    @Test
    fun `filling leaves an unknown or empty value visible and takes out bold marks`() {
        assertEquals("Coins $1.50 {stock}", PreviewRules.fill("**Coins** {price} {stock}", filled))
    }

    @Test
    fun `settings are clamped to the ceilings and auto-approve is never a default`() {
        val wanted = AppSettings(
            newDestinationRules = Defaults.NEW_DESTINATION_RULES.copy(maxPostsPerDay = 9, approvalMode = ApprovalMode.AUTO_FROM_TEMPLATES),
            priceJumpPercent = 80,
            joinsPerDay = 40,
            orderLinks = "https://t.me/shop_bot\nnot a link\n@help_bot",
        )
        val checked = AppSettingsRules.check(wanted)
        assertEquals(1, checked.settings.newDestinationRules.maxPostsPerDay)
        assertEquals(ApprovalMode.EVERY_POST, checked.settings.newDestinationRules.approvalMode)
        assertEquals(AppSettingsRules.MAX_PRICE_JUMP_PERCENT, checked.settings.priceJumpPercent)
        assertEquals(Defaults.JOINS_PER_DAY, checked.settings.joinsPerDay)
        assertEquals("https://t.me/shop_bot\n@help_bot", checked.settings.orderLinks)
        assertEquals(SettingProblem.AUTO_APPROVE_NOT_A_DEFAULT, checked.problems["defaults.rule.approval_mode"])
        assertEquals(SettingProblem.CLAMPED, checked.problems[AppSettingsRules.KEY_PRICE_JUMP])
        assertEquals(SettingProblem.CLAMPED, checked.problems[AppSettingsRules.KEY_JOINS])
        assertEquals(SettingProblem.NOT_A_LINK, checked.problems[AppSettingsRules.KEY_ORDER_LINKS])
        assertEquals(1, AppSettingsRules.check(wanted.copy(priceJumpPercent = -5)).settings.priceJumpPercent)
        val badModel = AppSettingsRules.check(AppSettings(ollamaModel = "qwen; rm -rf"))
        assertEquals("", badModel.settings.ollamaModel)
        assertEquals(SettingProblem.NOT_A_MODEL_NAME, badModel.problems[AppSettingsRules.KEY_OLLAMA_MODEL])
    }

    @Test
    fun `settings survive a round trip and a hand-edited value past a ceiling is clamped on reading`() {
        val s = AppSettings(
            newDestinationRules = Defaults.NEW_DESTINATION_RULES.copy(maxPostsPerWeek = 2, linksAllowed = true),
            priceJumpPercent = 20,
            joinsPerDay = 3,
            orderLinks = "https://t.me/a_bot",
            supportLink = "https://t.me/b_bot",
            samplePost = "Hola",
            defaultTemplateId = "main",
            noSelfApproval = true,
            ollamaModel = "qwen3:8b",
        )
        val stored = AppSettingsRules.encode(s)
        assertEquals(s, AppSettingsRules.decode(stored::get))
        val tampered = stored + (AppSettingsRules.KEY_JOINS to "50") + ("defaults.rule.max_posts_per_day" to "7")
        val read = AppSettingsRules.decode(tampered::get)
        assertEquals(Defaults.JOINS_PER_DAY, read.joinsPerDay)
        assertEquals(1, read.newDestinationRules.maxPostsPerDay)
        assertEquals(AppSettings(), AppSettingsRules.decode { null })
    }

    @Test
    fun `audit CSV quotes every cell and never lets a cell start a formula`() {
        val at = Instant.parse("2026-12-19T10:00:00Z")
        val csv = AuditCsv.write(
            listOf(
                AuditEntry(1, at, "owner", "settings.changed", "links.order", "from \"a\" to b"),
                AuditEntry(2, at, "member:2", "community.added", "=HYPERLINK(\"x\")", "+1"),
            ),
        )
        val lines = csv.split("\r\n")
        assertEquals("id,time_utc,actor,action,subject,detail", lines[0])
        assertEquals("\"1\",\"2026-12-19T10:00:00Z\",\"owner\",\"settings.changed\",\"links.order\",\"from \"\"a\"\" to b\"", lines[1])
        assertTrue(lines[2].contains("\"'=HYPERLINK(\"\"x\"\")\""))
        assertTrue(lines[2].endsWith("\"'+1\""))
        listOf("-2", "@x", "\tx", "\rx").forEach { assertTrue(AuditCsv.cell(it).startsWith("\"'"), it) }
    }
}
