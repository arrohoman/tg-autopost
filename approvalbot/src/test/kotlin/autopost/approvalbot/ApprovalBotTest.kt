package autopost.approvalbot

import autopost.ai.Draft
import autopost.core.data.AccountHealthRepository
import autopost.core.data.AccountRepository
import autopost.core.data.AuditLog
import autopost.core.data.BotRepository
import autopost.core.data.DatabaseFiles
import autopost.core.data.DestinationRepository
import autopost.core.data.EncryptedDatabase
import autopost.core.data.GroupLanguage
import autopost.core.data.ImageRepository
import autopost.core.data.IngestResult
import autopost.core.data.NewDestinationDefaults
import autopost.core.data.OpenDatabase
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.data.ReadyPostRepository
import autopost.core.data.SettingsRepository
import autopost.core.data.TeamChange
import autopost.core.data.TeamRepository
import autopost.core.domain.AppSettings
import autopost.core.domain.BotButton
import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Outcome
import autopost.core.domain.PairingCodes
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Person
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.ReadyPostState
import autopost.core.domain.RejectReason
import autopost.core.domain.Role
import autopost.core.domain.RuleSet
import autopost.core.domain.SourceKind
import autopost.core.domain.WorkScope
import autopost.core.secrets.SecretRegistry
import autopost.core.secrets.randomKeySecret
import autopost.pipeline.PostTextService
import autopost.pipeline.ReadyPostService
import autopost.pipeline.ReadyPostStores
import autopost.testing.FakeBotApi
import autopost.testing.FakeClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ApprovalBotTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(
        val db: OpenDatabase,
        val stores: BotStores,
        val queue: ReadyPostService,
        val texts: PostTextService,
        val productId: Long,
    ) {
        val api = FakeBotApi()
        val codes = PairingCodes(Random(7))
        lateinit var bot: ApprovalBot
    }

    private fun withKit(block: suspend Kit.() -> Unit): Unit = open().use { db ->
        val audit = AuditLog(db.database, clock)
        val sources = ProductSources(db.database, clock, audit)
        val source = (
            sources.addWebSource(
                SourceKind.WEBSITE,
                "https://shop.example/",
                ProductType.GAME_COINS,
                "",
                "owner",
            ) as Outcome.Ok
            ).value
        val products = ProductRepository(db.database, clock, audit)
        val productId = (
            products.ingest(source.id, ProductListing("a", "Coins 500", "500 coins", "", "", null, true)) as IngestResult.Created
            ).productId
        val texts = PostTextRepository(db.database, clock, audit)
        val accounts = AccountRepository(db.database, clock, audit)
        val destinations = DestinationRepository(db.database, clock, audit)
        val pins = autopost.core.data.PinLock(db.database, clock, audit, iterations = 1_000)
        pins.setPin("482915".toCharArray(), null)
        val team = TeamRepository(db.database, clock, audit, ownerPinSet = { pins.isPinSet() }, iterations = 1_000)
        val posts = ReadyPostRepository(db.database, clock, audit, texts)
        val images = ImageRepository(db.database, clock, audit)
        val write: suspend (autopost.ai.DraftRequest) -> Outcome<Draft, autopost.ai.WriterError> = { r ->
            Outcome.Ok(Draft("[${r.language}] ${r.title} por {price}. Escríbenos.", "${r.title} for {price}. Message us.", "fake"))
        }
        val postTexts = PostTextService(products, texts, destinations, write)
        val queue = ReadyPostService(
            ReadyPostStores(products, texts, posts, images, destinations),
            postTexts,
            settings = { AppSettings() },
            overrides = { team.overrides() },
        )
        val stores = BotStores(
            BotRepository(db.database, clock, audit),
            team,
            posts,
            BotPlaces(destinations, accounts, AccountHealthRepository(db.database, accounts, clock, audit), products),
            SettingsRepository(db.database, clock, audit),
            audit,
        )
        val kit = Kit(db, stores, queue, postTexts, productId)
        kit.bot = ApprovalBot(kit.api, stores, queue, kit.codes, clock)
        runBlocking { kit.block() }
    }

    private fun open(): OpenDatabase {
        val files = DatabaseFiles(dir.resolve("data").resolve("autopost.db"), dir.resolve("backups"))
        return when (val r = EncryptedDatabase.open(files, randomKeySecret(registry = SecretRegistry()), clock)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> fail("open failed: ${r.error}")
        }
    }

    /** An active Spanish group, one drafted text and one waiting post. */
    private suspend fun Kit.waitingPost(language: String = "es"): Long {
        val account = stores.accounts.all().firstOrNull()?.id
            ?: (stores.accounts.add("A", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
        val chatId = -1000L - stores.destinations.list().size
        stores.destinations.sync(
            account,
            listOf(JoinedChat(chatId, "G$chatId", null, CommunityKind.SUPERGROUP)),
            complete = false,
            NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
            "owner",
        )
        val id = stores.destinations.list(account).single { it.chatId == chatId }.id
        val record = PermissionRecord(
            PermissionStatus.ALLOWED,
            "@admin",
            clock.instant().minusSeconds(60),
            "Screenshot",
            "Game top-ups, once a day",
            clock.instant().plus(Duration.ofDays(30)),
            RuleSet(maxPostsPerWeek = 2),
        )
        stores.destinations.recordPermission(id, record, "owner")
        stores.destinations.resume(id, "owner")
        textsRepo().saveLanguage(
            GroupLanguage(id, language, LanguageSource.OWNER, null, emptyList(), emptyMap(), 0, clock.instant()),
            "owner",
        )
        assertTrue(texts.draft(productId, language, "system") is Outcome.Ok)
        queue.refresh("system")
        return stores.posts.waiting().single { it.language == language }.id
    }

    private fun Kit.textsRepo() = PostTextRepository(db.database, clock, AuditLog(db.database, clock))

    private fun Kit.member(name: String, role: Role, scope: WorkScope = WorkScope.ALL): Person {
        val m = (stores.team.add(name, role, "739164".toCharArray(), "owner") as TeamChange.Done).member
        if (scope != WorkScope.ALL) stores.team.setScope(m.id, scope, "owner")
        return checkNotNull(stores.team.member(m.id)).asPerson()
    }

    private var nextUpdate = 1L

    private suspend fun Kit.say(userId: Long, text: String, private: Boolean = true) {
        bot.handle(BotUpdate(nextUpdate++, message = BotMessage(1, userId, private, BotUser(userId, false), text)))
    }

    private suspend fun Kit.press(userId: Long, data: String, messageId: Long = 1) {
        bot.handle(BotUpdate(nextUpdate++, press = BotPress("p$nextUpdate", BotUser(userId, false), userId, messageId, data)))
    }

    private suspend fun Kit.pair(personId: String, userId: Long) {
        say(userId, bot.pairingCode(personId))
        assertNotNull(stores.bot.byUser(userId), "$personId paired")
    }

    private fun approveData(kit: Kit, postId: Long): String =
        BotButton.encode(BotButton.Approve(postId, BotButton.hashOf(checkNotNull(kit.stores.posts.byId(postId)).contentHash)))

    @Test
    fun `an unpaired user gets no response to anything, and a wrong code is never answered`(): Unit = withKit {
        val post = waitingPost()
        val code = bot.pairingCode(Person.OWNER_ID)
        say(STRANGER, "/start")
        say(STRANGER, "hello")
        say(STRANGER, "/queue")
        say(STRANGER, "000000".takeIf { it != code } ?: "111111")
        press(STRANGER, approveData(this, post))
        assertEquals(emptyList(), api.sent)
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)
    }

    @Test
    fun `a pairing code works once, only in a private chat, and a stranger's wrong tries do not end it`(): Unit = withKit {
        val code = bot.pairingCode(Person.OWNER_ID)
        say(OWNER, code, private = false)
        assertEquals(null, stores.bot.byUser(OWNER), "a group chat is ignored")
        say(OWNER, "/pair $code")
        assertEquals(Person.OWNER_ID, stores.bot.byUser(OWNER)?.personId)
        assertTrue(api.to(OWNER).single().text.startsWith("Paired"))
        say(STRANGER, code)
        assertEquals(null, stores.bot.byUser(STRANGER), "a used code does not work again")

        val m = member("Ana", Role.MODERATOR)
        val second = bot.pairingCode(m.id)
        repeat(PairingCodes.MAX_WRONG_PER_USER + 3) { say(STRANGER, "%06d".format(it)) }
        say(STRANGER, second)
        assertEquals(null, stores.bot.byUser(STRANGER), "after five wrong tries a user's tries are ignored, even a right code")
        say(ANA, second)
        assertEquals(m.id, stores.bot.byUser(ANA)?.personId, "one stranger cannot end Ana's code")

        val third = bot.pairingCode(Person.OWNER_ID)
        (1..PairingCodes.MAX_WRONG_TOTAL).forEach { say(7000L + it, "%06d".format(it)) }
        say(OWNER, third)
        assertEquals(Person.OWNER_ID, stores.bot.byUser(OWNER)?.personId, "still the first pairing")
        assertTrue(api.to(OWNER).count { it.text.startsWith("Paired") } == 1, "many wrong tries together end every open code")
    }

    @Test
    fun `a paired owner gets the preview with buttons, approves from the phone and old buttons then do nothing`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        api.sent.clear()
        bot.round()
        val details = api.to(OWNER).single { it.keys.isNotEmpty() }
        assertEquals(listOf("Approve", "Reject", "Edit"), details.keys.single().map { it.text })
        assertTrue(details.text.startsWith("[es] Coins 500 por"), "the post as it would go out, with the buttons")
        assertTrue(api.to(OWNER).any { it.text.contains("In English:") }, "then the details")
        press(OWNER, details.keys.single().first().data, details.messageId)
        assertEquals(ReadyPostState.APPROVED, stores.posts.byId(post)?.state)
        assertEquals("owner", stores.posts.byId(post)?.decidedBy)
        assertTrue(api.sent.any { it.kind == "keys" && it.messageId == details.messageId && it.keys.isEmpty() }, "buttons taken away")
        // The same old button pressed again, and a reject from it, decide nothing.
        press(OWNER, details.keys.single().first().data, details.messageId)
        press(
            OWNER,
            BotButton.encode(
                BotButton.RejectBecause(post, BotButton.hashOf(checkNotNull(stores.posts.byId(post)).contentHash), RejectReason.OTHER),
            ),
        )
        assertEquals(ReadyPostState.APPROVED, stores.posts.byId(post)?.state)
        assertEquals(2, api.answers().count { it.startsWith("This post was already decided") })
    }

    @Test
    fun `staff get the preview without Approve or Edit, and a made-up approve press is refused`(): Unit = withKit {
        val post = waitingPost()
        val sam = member("Sam", Role.STAFF)
        pair(sam.id, SAM)
        bot.round()
        assertTrue(api.to(SAM).any { it.text.contains("In English:") }, "staff get the preview")
        assertTrue(api.to(SAM).all { it.keys.isEmpty() }, "staff may not approve, reject or edit by default")
        press(SAM, approveData(this, post))
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)
        assertEquals("Your role does not allow this.", api.answers().last())
    }

    @Test
    fun `switching a member off or unpairing them stops their buttons at once`(): Unit = withKit {
        val post = waitingPost()
        val ana = member("Ana", Role.MODERATOR)
        pair(ana.id, ANA)
        bot.round()
        val approve = api.to(ANA).last { it.keys.isNotEmpty() }.keys.single().first().data
        stores.team.setActive(ana.id.removePrefix("member:").toLong(), false, "owner")
        api.sent.clear()
        press(ANA, approve)
        say(ANA, "/queue")
        assertEquals(emptyList(), api.sent, "a switched-off member gets no answer at all")
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)

        stores.team.setActive(ana.id.removePrefix("member:").toLong(), true, "owner")
        stores.bot.unpair(ana.id, "owner")
        press(ANA, approve)
        assertEquals(emptyList(), api.sent, "an unpaired user gets no answer")
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)
    }

    @Test
    fun `scope keeps other languages away from a member and refuses their presses`(): Unit = withKit {
        val post = waitingPost("es")
        val pt = member("Pia", Role.MODERATOR, WorkScope(languages = setOf("pt")))
        pair(pt.id, PIA)
        api.sent.clear()
        bot.round()
        assertTrue(api.to(PIA).none { it.text.contains("In English:") }, "no preview outside the scope")
        press(PIA, approveData(this, post))
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)
        assertEquals("This post's language or product type is outside your scope.", api.answers().last())
    }

    @Test
    fun `a button from before the post changed decides nothing`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        val old = approveData(this, post)
        // Someone edits the words in the app: a new post waits and the old one is stale.
        assertTrue(queue.edit(post, Person.owner(), "Monedas Coins 500 por {price}. Escríbenos.", "Coins 500 for {price}.") is Outcome.Ok)
        press(OWNER, old)
        assertEquals(ReadyPostState.STALE, stores.posts.byId(post)?.state)
        assertEquals(ReadyPostState.WAITING, stores.posts.waiting().single().state)
        assertTrue(api.answers().last().startsWith("This post was already decided"))
        // A button whose hash does not match the post's is refused too, even if the post waits.
        val waiting = stores.posts.waiting().single().id
        press(OWNER, BotButton.encode(BotButton.Approve(waiting, "0123456789abcdef")))
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(waiting)?.state)
    }

    @Test
    fun `when two people press at once the first decision wins`(): Unit = withKit {
        val post = waitingPost()
        val ana = member("Ana", Role.MODERATOR)
        val mo = member("Mo", Role.MODERATOR)
        pair(ana.id, ANA)
        pair(mo.id, MO)
        val hash = BotButton.hashOf(checkNotNull(stores.posts.byId(post)).contentHash)
        withContext(Dispatchers.Default) {
            listOf(
                async { press(ANA, BotButton.encode(BotButton.Approve(post, hash))) },
                async { press(MO, BotButton.encode(BotButton.RejectBecause(post, hash, RejectReason.WRONG_TONE))) },
            ).awaitAll()
        }
        val state = checkNotNull(stores.posts.byId(post)).state
        assertTrue(state == ReadyPostState.APPROVED || state == ReadyPostState.REJECTED)
        assertEquals(1, stores.posts.events(post).size, "one decision")
    }

    @Test
    fun `a new token keeps the pairings`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        val other = FakeBotApi("renamed_bot")
        val again = ApprovalBot(other, stores, queue, PairingCodes(), clock)
        again.handle(BotUpdate(99, press = BotPress("x", BotUser(OWNER, false), OWNER, 1, approveData(this, post))))
        assertEquals(ReadyPostState.APPROVED, stores.posts.byId(post)?.state)
    }

    @Test
    fun `an edit from the phone asks for the words, then English, and makes a new waiting post`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        val hash = BotButton.hashOf(checkNotNull(stores.posts.byId(post)).contentHash)
        press(OWNER, BotButton.encode(BotButton.Edit(post, hash)))
        say(OWNER, "Monedas Coins 500 por {price}. Escríbenos ya.")
        say(OWNER, "Coins 500 for {price}. Message us now.")
        assertEquals(ReadyPostState.STALE, stores.posts.byId(post)?.state)
        val fresh = stores.posts.waiting().single()
        assertEquals("person:owner", textsRepo().byId(fresh.postTextId)?.writer)
        assertEquals("Done.", api.to(OWNER).last().text)
    }

    @Test
    fun `pause all pauses every group and account, for those allowed`(): Unit = withKit {
        waitingPost()
        val sam = member("Sam", Role.STAFF)
        pair(sam.id, SAM)
        say(SAM, "/pauseall")
        assertTrue(stores.destinations.list().all { it.pause == null }, "staff may not pause")
        pair(Person.OWNER_ID, OWNER)
        say(OWNER, "/pauseall")
        assertTrue(stores.destinations.list().all { it.pause != null })
        assertTrue(stores.health.cards().all { it.pause != null })
        assertTrue(api.to(OWNER).last().text.startsWith("Paused 1 groups and 1 accounts"))
    }

    @Test
    fun `the failed-check alert goes out once a day with Keep posting, Pause and Archive`(): Unit = withKit {
        waitingPost()
        pair(Person.OWNER_ID, OWNER)
        clock.advance(Duration.ofHours(25))
        api.sent.clear()
        bot.sendFailedCheckAlerts()
        val alert = api.to(OWNER).single { it.text.startsWith("Checks for") }
        assertEquals(listOf("Keep posting", "Pause", "Archive"), alert.keys.single().map { it.text })
        bot.sendFailedCheckAlerts()
        assertEquals(1, api.to(OWNER).count { it.text.startsWith("Checks for") }, "once a day")
        press(OWNER, alert.keys.single()[1].data, alert.messageId)
        assertTrue(stores.products.postingPaused(productId))
        assertEquals(emptyList(), stores.posts.waiting(), "a paused product's posts leave the queue at once, with no refresh")
    }

    @Test
    fun `the owner's daily summary goes out once a day after nine`(): Unit = withKit {
        pair(Person.OWNER_ID, OWNER)
        stores.settings.set(ApprovalBot.ZONE_SETTING, "UTC", "owner")
        clock.set(java.time.Instant.parse("2026-12-20T08:00:00Z"))
        bot.sendDailySummaryIfDue()
        assertTrue(api.to(OWNER).none { it.text.startsWith("Daily summary") })
        clock.set(java.time.Instant.parse("2026-12-20T09:05:00Z"))
        bot.sendDailySummaryIfDue()
        bot.sendDailySummaryIfDue()
        assertEquals(1, api.to(OWNER).count { it.text.startsWith("Daily summary") })
    }

    @Test
    fun `unpair from the phone stops the chat`(): Unit = withKit {
        pair(Person.OWNER_ID, OWNER)
        say(OWNER, "/unpair")
        assertEquals(null, stores.bot.byUser(OWNER))
        api.sent.clear()
        say(OWNER, "/queue")
        assertEquals(emptyList(), api.sent)
    }

    @Test
    fun `an old failed-check alert and one outside a member's product types do nothing`(): Unit = withKit {
        waitingPost()
        val cards = member("Gil", Role.MODERATOR, WorkScope(productTypes = setOf(ProductType.GIFT_CARDS)))
        pair(cards.id, ANA)
        pair(Person.OWNER_ID, OWNER)
        clock.advance(Duration.ofHours(25))
        bot.sendFailedCheckAlerts()
        assertTrue(api.to(ANA).none { it.text.startsWith("Checks for") }, "not their product type")
        val day = clock.instant().atZone(java.time.ZoneOffset.UTC).toLocalDate().toEpochDay()
        press(ANA, BotButton.encode(BotButton.PauseProduct(productId, day)))
        assertEquals("This post's language or product type is outside your scope.", api.answers().last())
        assertTrue(!stores.products.postingPaused(productId))
        press(OWNER, BotButton.encode(BotButton.PauseProduct(productId, day - 3)))
        assertTrue(api.answers().last().startsWith("This post was already decided"), "an alert from days ago")
        assertTrue(!stores.products.postingPaused(productId))
    }

    @Test
    fun `a failed-check alert nobody received is sent again later`(): Unit = withKit {
        waitingPost()
        pair(Person.OWNER_ID, OWNER)
        clock.advance(Duration.ofHours(25))
        api.failWith = BotError.Network("down")
        bot.sendFailedCheckAlerts()
        api.failWith = null
        bot.sendFailedCheckAlerts()
        assertEquals(1, api.to(OWNER).count { it.text.startsWith("Checks for") })
    }

    @Test
    fun `presses from a group chat or from another bot do nothing`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        api.sent.clear()
        bot.handle(BotUpdate(500, press = BotPress("g", BotUser(OWNER, false), -100123, 1, approveData(this, post))))
        bot.handle(BotUpdate(501, press = BotPress("b", BotUser(OWNER, true), OWNER, 1, approveData(this, post))))
        assertEquals(emptyList(), api.sent)
        assertEquals(ReadyPostState.WAITING, stores.posts.byId(post)?.state)
    }

    @Test
    fun `queue says nothing waits only when nothing does`(): Unit = withKit {
        waitingPost()
        pair(Person.OWNER_ID, OWNER)
        bot.round()
        api.sent.clear()
        say(OWNER, "/queue")
        assertTrue(api.to(OWNER).none { it.text == "Nothing waits for a decision." }, "the preview was sent before")
    }

    @Test
    fun `while Telegram asks for a wait nothing is sent, and old buttons are kept on record until they are really gone`(): Unit = withKit {
        val post = waitingPost()
        pair(Person.OWNER_ID, OWNER)
        bot.round()
        assertTrue(queue.approve(post, Person.owner()) is Outcome.Ok)
        api.failWith = BotError.TooFast(120)
        bot.clearDecided()
        api.failWith = null
        assertEquals(1, stores.bot.previews().size, "the buttons are still there, so the record stays")
        api.sent.clear()
        bot.clearDecided()
        assertEquals(emptyList(), api.sent, "nothing reaches Telegram during the wait")
        clock.advance(Duration.ofSeconds(121))
        bot.clearDecided()
        assertEquals(0, stores.bot.previews().size)
        assertTrue(api.sent.any { it.kind == "keys" && it.keys.isEmpty() })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `the poll loop moves the offset, survives a failure below it and skips messages from before it started`(): Unit = withKit {
        pair(Person.OWNER_ID, OWNER)
        api.sent.clear()
        // Waiting before the start: a code from a stranger (skipped) and a /queue from the owner (skipped too: a message).
        api.queue(BotUpdate(10, message = BotMessage(1, STRANGER, true, BotUser(STRANGER, false), "123456")))
        api.throwOnUpdates = 0
        kotlinx.coroutines.test.runTest {
            val loop = launch { bot.run() }
            advanceTimeBy(1_000)
            assertEquals(0L to 0, api.polls.first(), "the first poll reads what waited, without waiting")
            assertEquals(11L, api.polls[1].first, "the offset moved past it")
            api.throwOnUpdates = 1
            advanceTimeBy(30_000)
            api.queue(BotUpdate(11, message = BotMessage(2, OWNER, true, BotUser(OWNER, false), "/help")))
            advanceTimeBy(60_000)
            assertTrue(api.to(OWNER).any { it.text.startsWith("Commands:") }, "the loop survived and answered")
            loop.cancel()
        }
        assertEquals(null, stores.bot.byUser(STRANGER))
    }

    private companion object {
        const val OWNER = 5001L
        const val ANA = 5002L
        const val SAM = 5003L
        const val PIA = 5004L
        const val MO = 5005L
        const val STRANGER = 6666L
    }
}
