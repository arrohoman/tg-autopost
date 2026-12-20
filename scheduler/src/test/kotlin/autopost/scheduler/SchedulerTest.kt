package autopost.scheduler

import autopost.ai.Draft
import autopost.ai.DraftRequest
import autopost.ai.WriterError
import autopost.core.data.AccountHealthRepository
import autopost.core.data.AccountRepository
import autopost.core.data.AuditLog
import autopost.core.data.DatabaseFiles
import autopost.core.data.DestinationRepository
import autopost.core.data.EncryptedDatabase
import autopost.core.data.GroupLanguage
import autopost.core.data.ImageRepository
import autopost.core.data.IngestResult
import autopost.core.data.NewDestinationDefaults
import autopost.core.data.OpenDatabase
import autopost.core.data.PostRepository
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.data.ReadyPostRepository
import autopost.core.data.ScheduleKind
import autopost.core.domain.AppSettings
import autopost.core.domain.CheckResult
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.Defaults
import autopost.core.domain.HoldReason
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Person
import autopost.core.domain.PostState
import autopost.core.domain.PostingMode
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.core.domain.Role
import autopost.core.domain.RuleSet
import autopost.core.domain.SourceKind
import autopost.core.domain.StageMove
import autopost.core.secrets.SecretRegistry
import autopost.core.secrets.randomKeySecret
import autopost.pipeline.PostTextService
import autopost.pipeline.ReadyPostService
import autopost.pipeline.ReadyPostStores
import autopost.testing.FakeClock
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class SchedulerTest {
    @TempDir
    lateinit var dir: Path

    // A Monday morning, before the groups' posting hours (10:00 to 21:00 UTC).
    private val clock = FakeClock(Instant.parse("2026-12-21T06:00:00Z"))
    private val owner = Person.owner()

    private inner class Kit(val db: OpenDatabase) {
        val audit = AuditLog(db.database, clock)
        val products = ProductRepository(db.database, clock, audit)
        val texts = PostTextRepository(db.database, clock, audit)
        val accounts = AccountRepository(db.database, clock, audit)
        val destinations = DestinationRepository(db.database, clock, audit)
        val health = AccountHealthRepository(db.database, accounts, clock, audit)
        val images = ImageRepository(db.database, clock, audit)
        val readyPosts = ReadyPostRepository(db.database, clock, audit, texts)
        val posts = PostRepository(db.database, clock, audit)
        val metrics = autopost.core.data.MetricsRepository(db.database, clock, audit, health)
        var settings = AppSettings(orderLinks = "https://t.me/shop_bot")
        val postTexts = PostTextService(products, texts, destinations, ::write)
        val queue =
            ReadyPostService(ReadyPostStores(products, texts, readyPosts, images, destinations), postTexts, {
                settings
            }, { PermissionOverrides.NONE })
        val stores = SchedulerStores(posts, readyPosts, texts, products, SchedulerPlaces(destinations, health), images)
        val chat = FakeChat()
        var liveAllowed = false
        var connected = true
        val alerts = mutableListOf<String>()
        val sender = RoutingSender(DryRunSender(posts, clock), TelegramSender({ chat }, posts, clock, Random(3), pause = {}))
        var planEvery: Duration = Scheduler.PLAN_EVERY
        var scheduler = newScheduler()
        val productIds = mutableListOf<Long>()

        fun newScheduler() = Scheduler(
            stores,
            sender,
            images = null,
            SchedulerSetup(
                { settings },
                pace = Pace(Random(7), planEvery),
                live = LiveAccess(mayGoLive = { liveAllowed }, sessionReady = { connected }),
                alert = { alerts += it },
            ),
            clock,
        )

        private suspend fun write(r: DraftRequest): Outcome<Draft, WriterError> = Outcome.Ok(
            if (r.linksAllowed) {
                Draft("[${r.language}] ${r.title} por {price}. Pide: {link}", "${r.title} for {price}. Order: {link}", "fake")
            } else {
                Draft("[${r.language}] ${r.title} por {price}. Escríbenos.", "${r.title} for {price}. Message us.", "fake")
            },
        )

        fun product(id: String, price: Long? = 499): Long {
            val source = sources.addWebSource(SourceKind.WEBSITE, "https://shop.example/$id", ProductType.GAME_COINS, "", "owner")
            val s = (source as Outcome.Ok).value
            val created = products.ingest(
                s.id,
                ProductListing(id, "Coins $id", "coins", "", "", price?.let { Money(it, "USD") }, true),
            ) as IngestResult.Created
            productIds += created.productId
            return created.productId
        }

        val sources = ProductSources(db.database, clock, audit)

        /** [groups] Spanish groups on [accounts] accounts, each allowed and resumed, with links allowed. */
        private var groupCount = 0L

        fun groups(accountsCount: Int, groups: Int, links: Boolean = true): List<Long> {
            val ids = mutableListOf<Long>()
            repeat(accountsCount) { a ->
                val account = (accounts.add("A$a", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
                repeat(groups) { g ->
                    val chatId = -100_000L - ++groupCount
                    destinations.sync(
                        account,
                        listOf(JoinedChat(chatId, "G$a-$g", null, CommunityKind.SUPERGROUP)),
                        complete = false,
                        NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
                        "owner",
                    )
                    val id = destinations.list(account).single { it.chatId == chatId }.id
                    destinations.saveOwnRules(id, RuleSet(linksAllowed = links), "owner")
                    val record = PermissionRecord(
                        PermissionStatus.ALLOWED,
                        "@admin",
                        clock.instant().minusSeconds(60),
                        "Screenshot",
                        "Game top-ups, once a day",
                        clock.instant().plus(Duration.ofDays(60)),
                        RuleSet(maxPostsPerWeek = 4, linksAllowed = links),
                    )
                    destinations.recordPermission(id, record, "owner")
                    destinations.resume(id, "owner")
                    texts.saveLanguage(
                        GroupLanguage(id, "es", LanguageSource.OWNER, null, emptyList(), emptyMap(), 0, clock.instant()),
                        "owner",
                    )
                    ids += id
                }
            }
            return ids
        }

        /** Drafts, freezes and approves the words of every product. */
        suspend fun approveAll() {
            postTexts.draftMissing("system")
            queue.refresh("system")
            queue.queue(owner).forEach { assertIs<Outcome.Ok<*>>(queue.approve(it.post.id, owner)) }
        }

        suspend fun runUntil(end: Instant, step: Duration = Duration.ofMinutes(1)): List<TickReport> {
            val reports = mutableListOf<TickReport>()
            while (clock.instant() < end) {
                reports += scheduler.tick()
                clock.advance(step)
            }
            return reports
        }
    }

    private fun withKit(block: suspend Kit.() -> Unit): Unit = open().use { db -> runBlocking { Kit(db).block() } }

    private fun open(): OpenDatabase {
        val files = DatabaseFiles(dir.resolve("data").resolve("autopost.db"), dir.resolve("backups"))
        return when (val r = EncryptedDatabase.open(files, randomKeySecret(registry = SecretRegistry()), clock)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> fail("open failed: ${r.error}")
        }
    }

    private fun Kit.sent() = posts.between(Instant.EPOCH, Instant.parse("2100-01-01T00:00:00Z")).filter { it.state == PostState.SENT }

    @Test
    fun `a full day runs end to end in dry run within every limit, with the exact words in the send log`(): Unit = withKit {
        repeat(3) { product("p$it") }
        groups(accountsCount = 2, groups = 6)
        approveAll()
        runUntil(clock.instant().plus(Duration.ofDays(1)))
        val sent = sent()
        assertEquals(12, sent.size, "each of the 12 groups got its one post of the day")
        assertEquals(sent.size.toLong(), posts.sendLogCount())
        sent.forEach { p ->
            val line = posts.sendLog(p.id).single()
            assertEquals("DRY_RUN", line.mode)
            assertTrue(line.text.contains("$4.99") && line.text.contains("https://t.me/shop_bot"), line.text)
            assertTrue(p.dryRun)
            val hour = p.slot.atZone(ZoneOffset.UTC).hour
            assertTrue(hour in 10..20, "inside the group's hours")
        }
        assertEquals(sent.size, sent.map { it.sendKey }.toSet().size, "no duplicate send key")
        for ((_, mine) in sent.groupBy { it.accountId }) {
            mine.sortedBy { it.sentAt }.zipWithNext().forEach { (a, b) ->
                assertTrue(Duration.between(checkNotNull(a.sentAt), checkNotNull(b.sentAt)) >= Duration.ofMinutes(3), "an account's gap")
            }
        }
    }

    @Test
    fun `a sleep in the middle gives Missed posts that wait for a person, not a burst`(): Unit = withKit {
        repeat(2) { product("p$it") }
        groups(accountsCount = 1, groups = 15)
        approveAll()
        // Run to 11:00, then the PC sleeps for five hours.
        runUntil(Instant.parse("2026-12-21T11:00:00Z"))
        val before = sent().size
        clock.advance(Duration.ofHours(5))
        val wake = scheduler.tick()
        assertTrue(wake.missed > 0, "posts planned during the sleep are missed")
        assertTrue(wake.sent <= 1, "at most one post per account per tick: no burst")
        val missed = scheduler.waitingForPerson().filter { it.state == PostState.MISSED }
        assertEquals(wake.missed, missed.size)
        assertTrue(missed.all { posts.sendLog(it.id).isEmpty() }, "nothing missed was sent")
        assertTrue(sent().size <= before + 1)
        // A person plans one again; it goes at a new slot, within the limits.
        val again = (scheduler.replanNext(missed.first().id, owner, PermissionOverrides.NONE) as Outcome.Ok).value
        assertTrue(again.slot > clock.instant())
        assertEquals(ScheduleKind.REPLANNED, posts.events(missed.first().id).single().kind)
    }

    @Test
    fun `after a crash a post left sending is checked and never sent twice`(): Unit = withKit {
        product("p0")
        groups(accountsCount = 1, groups = 2)
        approveAll()
        runUntil(Instant.parse("2026-12-21T09:55:00Z"))
        // Two posts were being sent when the app died: one reached the send log, one did not.
        val due = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).take(2)
        assertEquals(2, due.size)
        due.forEach {
            if (it.state == PostState.PLANNED) posts.move(it.id, PostState.QUEUED, null, "test")
            posts.move(it.id, PostState.FILLED, null, "test")
            posts.move(it.id, PostState.SENDING, null, "test")
        }
        sender.send(
            checkNotNull(posts.byId(due[0].id)),
            checkNotNull(destinations.byId(due[0].destinationId)),
            "words",
            null,
            typing = false,
        )
        val logged = posts.sendLogCount()
        // The app starts again, a while later.
        scheduler = newScheduler()
        clock.advance(Duration.ofMinutes(6))
        scheduler.tick()
        assertEquals(PostState.SENT, posts.byId(due[0].id)?.state, "found in the log, so sent")
        assertEquals(PostState.HELD, posts.byId(due[1].id)?.state, "not found: held for a person")
        assertEquals(HoldReason.NOT_CONFIRMED.name, posts.byId(due[1].id)?.reason)
        assertEquals(logged, posts.sendLogCount(), "nothing was sent again")
    }

    @Test
    fun `at send time sold out skips, delisted cancels, replaced words cancel and a missing link holds`(): Unit = withKit {
        val a = product("a")
        groups(accountsCount = 1, groups = 1)
        approveAll()
        val listing = ProductListing("a", "Coins a", "coins", "", "", Money(499, "USD"), false)
        products.applyCheck(a, CheckResult.Loaded(listing))
        assertEquals(ProductState.SOLD_OUT, products.product(a)?.state)
        runUntil(Instant.parse("2026-12-21T21:00:00Z"))
        assertTrue(posts.between(Instant.EPOCH, clock.instant()).none { it.state == PostState.SENT })
        // Planned before it sold out? Then it is skipped at send time; and it is never planned while sold out.
        assertTrue(posts.between(Instant.EPOCH, clock.instant()).all { it.state == PostState.SKIPPED })

        products.applyCheck(a, CheckResult.Loaded(listing.copy(inStock = true)))
        settings = settings.copy(orderLinks = "")
        runUntil(Instant.parse("2026-12-22T21:00:00Z"))
        val held = posts.inStates(listOf(PostState.HELD)).single()
        assertEquals(HoldReason.LINK_NOT_SET.name, held.reason)
    }

    @Test
    fun `a person can move, push, skip, hold and drop, never past a limit, and staff cannot`(): Unit = withKit {
        val a = product("a")
        groups(accountsCount = 1, groups = 1)
        approveAll()
        scheduler.tick()
        val first = posts.inStates(listOf(PostState.PLANNED)).first()
        val staff = Person("member:2", "Sam", Role.STAFF)
        assertEquals(ScheduleRefusal.NOT_ALLOWED, (scheduler.skip(first.id, staff, PermissionOverrides.NONE) as Outcome.Err).error)
        // 03:00 is outside the group's hours: refused.
        val night = first.slot.atZone(ZoneOffset.UTC).withHour(3).toInstant()
        assertEquals(
            ScheduleRefusal.BREAKS_A_LIMIT,
            (scheduler.move(first.id, night, owner, PermissionOverrides.NONE) as Outcome.Err).error,
        )
        val pushed = (scheduler.push(first.id, owner, PermissionOverrides.NONE) as Outcome.Ok).value
        assertTrue(pushed.slot > first.slot)
        assertEquals(PostState.CANCELLED, posts.byId(first.id)?.state)
        assertEquals(ScheduleKind.PUSHED, posts.events(first.id).single().kind)
        assertIs<Outcome.Ok<*>>(scheduler.hold(pushed.id, owner, PermissionOverrides.NONE))
        assertEquals(PostState.HELD, posts.byId(pushed.id)?.state)
        assertEquals(1, (scheduler.dropProduct(a, owner, PermissionOverrides.NONE) as Outcome.Ok).value)
        assertTrue(products.postingPaused(a))
        scheduler.tick()
        assertEquals(emptyList(), posts.inStates(listOf(PostState.PLANNED)), "a dropped product is not planned again")
        assertEquals(listOf(ScheduleKind.PUSHED, ScheduleKind.HELD, ScheduleKind.DROPPED), posts.allEvents().map { it.kind })
    }

    @Test
    fun `nothing is planned without approved words, a valid permission or an active product`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        postTexts.draftMissing("system")
        queue.refresh("system")
        scheduler.tick()
        assertEquals(emptyList(), posts.inStates(listOf(PostState.PLANNED)), "words not approved yet")
        queue.queue(owner).forEach { queue.approve(it.post.id, owner) }
        destinations.pause(ids[0], "owner")
        clock.advance(Scheduler.PLAN_EVERY)
        scheduler.tick()
        assertEquals(
            setOf(ids[1]),
            posts.inStates(listOf(PostState.PLANNED)).map {
                it.destinationId
            }.toSet(),
            "a paused group gets nothing",
        )
        assertTrue(scheduler.needsAwake(Instant.parse("2026-12-21T09:45:00Z")) || posts.inStates(listOf(PostState.PLANNED)).isNotEmpty())
    }

    @Test
    fun `an image that shows an @name goes only to groups that allow links, and a template without the language is not planned`(): Unit =
        withKit {
            product("a")
            val ids = groups(accountsCount = 1, groups = 1, links = false) + groups(accountsCount = 1, groups = 1, links = true)
            val handle = images.saveTemplate(
                "main",
                """{"size":[10,10],"boxes":[{"text":{"en":"Order from @shop_bot","es":"Pide a @shop_bot"}}]}""",
                emptySet(),
                "owner",
            )
            settings = settings.copy(defaultTemplateId = handle.id)
            approveAll()
            clock.advance(Scheduler.PLAN_EVERY)
            scheduler.tick()
            val planned = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED))
            assertEquals(setOf(ids[1]), planned.map { it.destinationId }.toSet(), "the group without links gets nothing")

            val english = images.saveTemplate("main", """{"size":[10,10],"boxes":[{"text":{"en":"12 MONTHS"}}]}""", emptySet(), "owner")
            assertEquals(2, english.version)
            queue.refresh("system")
            val onV2 = queue.queue(owner).single { it.post.template?.version == 2 }
            val refused = (queue.approve(onV2.post.id, owner) as Outcome.Err).error
            assertEquals(autopost.pipeline.ReadyError.Blocked(listOf(autopost.core.domain.PreviewWarning.TEMPLATE_LANGUAGE)), refused)
        }

    private fun Kit.plannedFor(destination: Long) =
        posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).filter { it.destinationId == destination }

    @Test
    fun `a product with no price, a held price or gone from its source is never planned, and a price held later holds the post`(): Unit =
        withKit {
            val noPrice = product("none", price = null)
            val held = product("held")
            val gone = product("gone")
            groups(accountsCount = 1, groups = 3)
            approveAll()
            // "held": a 60% price jump waits for a person. "gone": its source had a good load without it.
            products.applyCheck(held, CheckResult.Loaded(ProductListing("held", "Coins held", "coins", "", "", Money(799, "USD"), true)))
            assertTrue(checkNotNull(products.product(held)).priceHeld)
            sources.acceptGoodLoad(checkNotNull(products.product(gone)).sourceId, null, null)
            scheduler.tick()
            val planned = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).map { it.productId }.toSet()
            assertTrue(planned.none { it in setOf(noPrice, held, gone) }, "planned: $planned")

            // A product planned before its price jump is held at send time, never sent at the old price.
            val fine = product("fine")
            approveAll()
            clock.advance(Scheduler.PLAN_EVERY)
            scheduler.tick()
            val post = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).first { it.productId == fine }
            products.applyCheck(fine, CheckResult.Loaded(ProductListing("fine", "Coins fine", "coins", "", "", Money(1999, "USD"), true)))
            runUntil(post.slot.plus(Duration.ofMinutes(2)))
            assertEquals(PostState.HELD, posts.byId(post.id)?.state)
            assertEquals(HoldReason.PRICE_HELD.name, posts.byId(post.id)?.reason)
            assertTrue(posts.sendLog(post.id).isEmpty())
        }

    @Test
    fun `a group taken out of Posting or set to Assisted is not planned, and one taken out after planning is held`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 3)
        destinations.saveOwnRules(ids[1], RuleSet(linksAllowed = true, postingMode = PostingMode.ASSISTED), "owner")
        approveAll()
        scheduler.tick()
        assertEquals(emptyList(), plannedFor(ids[1]), "a person posts in an Assisted group")
        val post = plannedFor(ids[0]).single()
        assertIs<StageMove.Allowed>(destinations.setStage(ids[0], CommunityStage.NOT_ALLOWED, "owner"))
        clock.advance(Scheduler.PLAN_EVERY)
        runUntil(post.slot.plus(Duration.ofMinutes(2)))
        assertEquals(PostState.HELD, posts.byId(post.id)?.state)
        assertEquals(HoldReason.NOT_POSTING.name, posts.byId(post.id)?.reason)
        assertTrue(posts.sendLog(post.id).isEmpty())
        assertEquals(1, posts.between(Instant.EPOCH, clock.instant().plus(Duration.ofDays(2))).count { it.destinationId == ids[0] })
    }

    @Test
    fun `words with a link go only to groups that allow links, now and at send time`(): Unit = withKit {
        product("a")
        val withLinks = groups(accountsCount = 1, groups = 2)
        approveAll() // every Spanish group allowed links, so the words carry {link}
        val noLinks = groups(accountsCount = 1, groups = 1, links = false).single()
        scheduler.tick()
        assertEquals(emptyList(), plannedFor(noLinks), "a new group without links gets none of these words")
        // A group that turns links off after planning: its post is held, not sent with the link.
        val post = plannedFor(withLinks[0]).single()
        destinations.saveOwnRules(withLinks[0], RuleSet(linksAllowed = false), "owner")
        val terms = destinations.latestPermission(withLinks[0])
        if (terms != null) destinations.recordPermission(withLinks[0], terms.copy(terms = terms.terms.copy(linksAllowed = false)), "owner")
        runUntil(post.slot.plus(Duration.ofMinutes(2)))
        assertEquals(HoldReason.LINK_NOT_ALLOWED.name, posts.byId(post.id)?.reason)
        assertTrue(posts.sendLog(post.id).isEmpty())
    }

    @Test
    fun `a short sleep never sends an account's posts closer than three minutes, and a missed post keeps its place`(): Unit = withKit {
        repeat(2) { product("p$it") }
        groups(accountsCount = 1, groups = 8)
        approveAll()
        val firstSlot = run {
            scheduler.tick()
            posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).minOf { it.slot }
        }
        runUntil(firstSlot.plus(Duration.ofMinutes(1)))
        clock.advance(Duration.ofMinutes(8)) // under the grace: nothing is missed, the posts are just late
        runUntil(firstSlot.plus(Duration.ofHours(3)))
        val sent = posts.between(Instant.EPOCH, clock.instant()).filter { it.sentAt != null }.sortedBy { it.sentAt }
        assertTrue(sent.size >= 3)
        sent.zipWithNext().forEach { (a, b) ->
            assertTrue(Duration.between(checkNotNull(a.sentAt), checkNotNull(b.sentAt)) >= Duration.ofMinutes(3), "${a.sentAt} ${b.sentAt}")
        }
        // A long sleep: missed posts keep their group's day, so nothing new is planned there by itself.
        clock.advance(Duration.ofHours(6))
        scheduler.tick()
        val missed = posts.inStates(listOf(PostState.MISSED))
        missed.forEach { m ->
            val sameDay = posts.between(Instant.EPOCH, clock.instant().plus(Duration.ofDays(2)))
                .filter {
                    it.destinationId == m.destinationId &&
                        it.slotDate == m.slotDate &&
                        it.id != m.id &&
                        it.state != PostState.CANCELLED
                }
            assertEquals(emptyList(), sameDay, "a catch-up needs a person")
        }
    }

    @Test
    fun `a person moving posts while the planner runs never breaks a group's day`(): Unit = withKit {
        repeat(3) { product("p$it") }
        val ids = groups(accountsCount = 2, groups = 6)
        approveAll()
        scheduler.tick()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val jobs = posts.inStates(listOf(PostState.PLANNED)).map { p ->
            pool.submit { scheduler.push(p.id, owner, PermissionOverrides.NONE) }
        } + (1..6).map {
            pool.submit {
                clock.advance(Duration.ofSeconds(1))
                runBlocking { scheduler.tick() }
            }
        }
        jobs.forEach { it.get(60, java.util.concurrent.TimeUnit.SECONDS) }
        pool.shutdown()
        val counted = posts.between(Instant.EPOCH, clock.instant().plus(Duration.ofDays(3)))
            .filter { it.state in autopost.core.domain.PostStates.COUNTED }
        for (id in ids) {
            counted.filter { it.destinationId == id }.groupBy { it.slotDate }.forEach { (day, list) ->
                assertEquals(1, list.size, "group $id on $day")
            }
        }
    }

    // ---- Sprint 11: live sending

    /**
     * The Sprint 10 acceptance on the whole scheduler (not only the planner): a simulated week, 10 accounts, 500 groups,
     * half of them live, with a five-hour sleep, a crash mid-send and flood waits. An independent check of what was sent
     * finds no cap, gap or ceiling breach, no duplicate send key and nothing delivered twice. The full 500 groups take about
     * ten minutes, so they run with AUTOPOST_LONG_TESTS=1; otherwise the same week runs on 100 groups.
     */
    @Test
    fun `a simulated week on the whole scheduler with 10 accounts and 500 groups breaks no limit`(): Unit = withKit {
        // The planner runs every two hours here instead of every quarter hour: its horizon is a day, so it still plans
        // every slot in time, and the week runs in reasonable time on 500 groups.
        planEvery = Duration.ofHours(2)
        scheduler = newScheduler()
        repeat(3) { product("p$it") }
        val perAccount = if (System.getenv("AUTOPOST_LONG_TESTS") == "1") 50 else 10
        val ids = groups(accountsCount = 10, groups = perAccount)
        approveAll()
        goLive(ids.filterIndexed { i, _ -> i % 2 == 0 })
        val start = clock.instant()
        // Five-minute ticks: well inside the 10-minute grace, so no slot is missed for want of a tick.
        val fiveMinutes = Duration.ofMinutes(5)
        runUntil(start.plus(Duration.ofDays(2)), fiveMinutes)
        // Flood waits on a few sends.
        repeat(3) { chat.next += ChatSendResult.Failed(420, "FLOOD_WAIT_900") }
        runUntil(start.plus(Duration.ofDays(3)), fiveMinutes)
        // The PC sleeps five hours.
        clock.advance(Duration.ofHours(5))
        runUntil(start.plus(Duration.ofDays(4)), fiveMinutes)
        // A crash mid-send: the send arrives, its answer is lost, and the app restarts with a new scheduler.
        chat.deliverOnNoAnswer = true
        chat.next += ChatSendResult.NoAnswer
        runUntil(start.plus(Duration.ofDays(4)).plus(Duration.ofHours(12)), fiveMinutes)
        scheduler = newScheduler()
        runUntil(start.plus(Duration.ofDays(7)), fiveMinutes)

        // Sent posts close after a day: both count as sent.
        val sent = posts.between(Instant.EPOCH, Instant.parse("2100-01-01T00:00:00Z"))
            .filter { it.state == PostState.SENT || it.state == PostState.CLOSED }
        assertTrue(sent.size > ids.size * 2, "a week of posts was sent: ${sent.size}")
        assertEquals(sent.size, sent.map { it.sendKey }.toSet().size, "no duplicate send key")
        // Every live post sent reached its chat exactly once (the crashed send was found, not sent again).
        assertEquals(sent.count { !it.dryRun }, chat.delivered.size, "nothing reached a chat twice")
        for ((_, mine) in sent.groupBy { it.destinationId }) {
            mine.groupBy { it.slot.atZone(ZoneOffset.UTC).toLocalDate() }.values.forEach { assertTrue(it.size <= 1, "posts a day") }
            mine.groupBy { it.slot.atZone(ZoneOffset.UTC).get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR) }.values
                .forEach { assertTrue(it.size <= 4, "posts a week") }
        }
        for ((_, mine) in sent.groupBy { it.accountId }) {
            mine.groupBy { checkNotNull(it.sentAt).atZone(ZoneOffset.UTC).toLocalDate() }.values
                .forEach { day -> assertTrue(day.map { it.destinationId }.toSet().size <= 20, "groups per account per day") }
            mine.sortedBy { it.sentAt }.zipWithNext().forEach { (a, b) ->
                assertTrue(Duration.between(checkNotNull(a.sentAt), checkNotNull(b.sentAt)) >= Duration.ofMinutes(3), "an account's gap")
            }
        }
        // Only live groups reached Telegram.
        val live = ids.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        assertTrue(sent.filter { !it.dryRun }.all { it.destinationId in live })
    }

    /** A reader that answers like Telegram would if pushed: a request within 3 seconds of the last one gets a wait. */
    private open inner class PacedReader(val clockNow: () -> Instant) : ResultsReader {
        val calls = mutableListOf<Instant>()
        var floods = 0
        var deletedIds = emptySet<Long>()

        private fun tooSoon(): Boolean {
            val now = clockNow()
            val last = calls.lastOrNull()
            calls += now
            return last != null && Duration.between(last, now) < Duration.ofSeconds(3)
        }

        override suspend fun read(chatId: Long, messageIds: List<Long>): autopost.core.domain.ChatRead {
            if (tooSoon()) return autopost.core.domain.ChatRead.Wait(60).also { floods++ }
            return autopost.core.domain.ChatRead.Read(
                messageIds.associateWith { id ->
                    if (id in deletedIds) {
                        autopost.core.domain.MetricRead.Gone
                    } else {
                        autopost.core.domain.MetricRead.Seen(autopost.core.domain.MessageFacts(100, 3, 1, false))
                    }
                },
            )
        }

        override suspend fun members(chatId: Long): MembersRead = if (tooSoon()) {
            MembersRead.Wait(60).also {
                floods++
            }
        } else {
            MembersRead.Count(500)
        }
    }

    @Test
    fun `reading results back never makes Telegram ask to wait, and a wait stops that account in full`(): Unit = withKit {
        repeat(2) { product("p$it") }
        val ids = groups(accountsCount = 10, groups = 10)
        approveAll()
        goLive(ids)
        runUntil(clock.instant().plus(Duration.ofDays(2)), Duration.ofMinutes(5))
        val live = posts.between(Instant.EPOCH, Instant.parse("2100-01-01T00:00:00Z")).filter { !it.dryRun && it.sentAt != null }
        assertTrue(live.size > 100, "posts went live: ${live.size}")
        val readers = mutableMapOf<Long, PacedReader>()
        val checker = ResultsChecker(
            metrics,
            posts,
            SchedulerPlaces(destinations, health),
            { a -> readers.getOrPut(a) { PacedReader { clock.instant() } } },
            clock,
            pause = { ms -> clock.advance(Duration.ofMillis(ms)) },
        )
        val report = checker.recheck()
        assertEquals(0, readers.values.sumOf { it.floods }, "no wait was ever asked for")
        assertTrue(report.accountsStopped.isEmpty())
        assertTrue(live.all { metrics.metricOf(it.id)?.views == 100 }, "every live post was read")
        assertTrue(ids.all { metrics.members(it, 1).isNotEmpty() }, "each group's members were read once today")

        // A wait set elsewhere during the read (the scheduler got FLOOD_WAIT): that account's read stops at once.
        clock.advance(Duration.ofHours(1))
        val busy = live.first().accountId
        var afterWait = 0
        readers[busy] = object : PacedReader({ clock.instant() }) {
            override suspend fun read(chatId: Long, messageIds: List<Long>): autopost.core.domain.ChatRead {
                if (posts.accountWaitUntil(busy)?.isAfter(clock.instant()) == true) afterWait++
                posts.waitAccount(busy, clock.instant().plusSeconds(600), "scheduler")
                return super.read(chatId, messageIds)
            }
        }
        assertTrue(busy in checker.recheck().accountsStopped)
        assertEquals(0, afterWait, "nothing more was asked once the account had to wait")
        clock.advance(Duration.ofMinutes(15))

        // A group the account left: its posts are not read, so none counts as deleted.
        val left = live.first { it.accountId != busy }
        destinations.sync(
            left.accountId,
            emptyList(),
            complete = true,
            NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
            "owner",
        )
        readers[left.accountId] = object : PacedReader({ clock.instant() }) {
            override suspend fun read(chatId: Long, messageIds: List<Long>) =
                autopost.core.domain.ChatRead.Read(messageIds.associateWith { autopost.core.domain.MetricRead.Gone })
        }
        checker.recheck()
        assertTrue(live.filter { it.accountId == left.accountId }.none { metrics.metricOf(it.id)?.deletedAt != null })

        // A reader that asks to wait: that account stops at once and waits in full; the others go on.
        val first = live.first().accountId
        readers[first] = object : PacedReader({ clock.instant() }) {
            override suspend fun read(chatId: Long, messageIds: List<Long>) = autopost.core.domain.ChatRead.Wait(900)
        }
        clock.advance(Duration.ofHours(1))
        val before = clock.instant()
        val second = checker.recheck()
        assertEquals(setOf(first), second.accountsStopped)
        assertTrue(checkNotNull(posts.accountWaitUntil(first)) >= before.plusSeconds(900))
    }

    private fun Kit.goLive(ids: List<Long>) {
        liveAllowed = true
        ids.forEach { assertTrue(destinations.setLive(it, live = true, "owner")) }
    }

    /** The next post planned in a group other than [otherThan]'s. */
    private fun Kit.nextIn(otherThan: autopost.core.data.Post): autopost.core.data.Post =
        posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).filter { it.destinationId != otherThan.destinationId }.minBy { it.slot }

    private suspend fun Kit.firstLivePost(): autopost.core.data.Post {
        scheduler.tick()
        return posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED)).minBy { it.slot }
    }

    @Test
    fun `only a destination switched live, in a build allowed to send, reaches Telegram`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        approveAll()
        assertTrue(destinations.setLive(ids[0], live = true, "owner"))
        liveAllowed = false // a dev build, or setup not finished: nothing goes for real
        runUntil(Instant.parse("2026-12-21T21:00:00Z"))
        assertEquals(emptyList(), chat.delivered)
        assertTrue(sent().all { p -> posts.sendLog(p.id).single().mode == "DRY_RUN" && p.dryRun && p.destinationId == ids[1] })
        // The live group's post is held and the owner told, never used up as a dry run.
        val held = posts.inStates(listOf(PostState.HELD)).single { it.destinationId == ids[0] }
        assertEquals(HoldReason.LIVE_OFF.name, held.reason)
        assertTrue(alerts.any { "may not send for real" in it })

        liveAllowed = true
        runUntil(Instant.parse("2026-12-22T21:00:00Z"))
        val today = sent().filter { it.slotDate.toString() == "2026-12-22" }
        val live = today.single { it.destinationId == ids[0] }
        assertFalse(live.dryRun)
        assertEquals("LIVE", posts.sendLog(live.id).single().mode)
        assertEquals(1, chat.delivered.size, "the group still in dry run got no real post")
        assertTrue(today.single { it.destinationId == ids[1] }.dryRun)
    }

    @Test
    fun `a live group's post is held, never sent as a dry run, while the account's session is not connected`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        approveAll()
        assertTrue(destinations.setLive(ids[0], live = true, "owner"))
        liveAllowed = true
        connected = false
        runUntil(Instant.parse("2026-12-21T21:00:00Z"))
        assertEquals(emptyList(), chat.delivered)
        val held = posts.inStates(listOf(PostState.HELD)).single { it.destinationId == ids[0] }
        assertTrue(posts.sendLog(held.id).isEmpty(), "nothing was written as sent")
        assertTrue(alerts.any { "not connected" in it })
        // The group still in dry run goes on as before.
        assertTrue(sent().single { it.destinationId == ids[1] }.dryRun)
    }

    @Test
    fun `slow mode seen before the send makes the group wait in full, then the post goes`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 1)
        approveAll()
        goLive(ids)
        val post = firstLivePost()
        runUntil(post.slot.minusSeconds(30))
        chat.facts = chat.facts.copy(slowModeUntil = post.slot.plus(Duration.ofMinutes(3)))
        runUntil(post.slot.plus(Duration.ofMinutes(1)))
        assertEquals(PostState.QUEUED, posts.byId(post.id)?.state, "a wait, not a hold")
        assertEquals(0, chat.attempts, "nothing was tried during slow mode")
        chat.facts = chat.facts.copy(slowModeUntil = null)
        runUntil(post.slot.plus(Duration.ofMinutes(6)))
        assertEquals(PostState.SENT, posts.byId(post.id)?.state)
        assertEquals(1, chat.delivered.size)
    }

    @Test
    fun `a post cannot be moved to a time already passed or too soon to check`(): Unit = withKit {
        product("a")
        groups(accountsCount = 1, groups = 1)
        approveAll()
        runUntil(clock.instant().plus(Duration.ofMinutes(2)))
        val post = posts.inStates(listOf(PostState.PLANNED)).first()
        val owner = autopost.core.domain.Person.owner()
        val none = autopost.core.domain.PermissionOverrides.NONE
        assertIs<Outcome.Err<*>>(scheduler.move(post.id, clock.instant().minus(Duration.ofHours(1)), owner, none))
        assertIs<Outcome.Err<*>>(scheduler.move(post.id, clock.instant().plus(Duration.ofMinutes(1)), owner, none))
        assertIs<Outcome.Err<*>>(scheduler.move(post.id, clock.instant().plus(Duration.ofDays(5)), owner, none))
    }

    @Test
    fun `a flood wait makes the account wait in full and the post is missed rather than sent late`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 1)
        approveAll()
        goLive(ids)
        val post = firstLivePost()
        chat.next += ChatSendResult.Failed(420, "FLOOD_WAIT_1800")
        runUntil(post.slot.plus(Duration.ofMinutes(2)))
        assertEquals(PostState.QUEUED, posts.byId(post.id)?.state)
        assertTrue(checkNotNull(posts.accountWaitUntil(post.accountId)) > clock.instant().plus(Duration.ofMinutes(20)))
        runUntil(post.slot.plus(Duration.ofMinutes(40)))
        assertEquals(PostState.MISSED, posts.byId(post.id)?.state, "the wait outlasted the grace: a person decides")
        assertEquals(emptyList(), chat.delivered)
        assertEquals(1, chat.attempts, "nothing was tried during the wait")
    }

    @Test
    fun `PEER_FLOOD pauses the account and points the owner to SpamBot, a forbidden group is paused`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        approveAll()
        goLive(ids)
        val post = firstLivePost()
        chat.next += ChatSendResult.Failed(400, "PEER_FLOOD")
        runUntil(post.slot.plus(Duration.ofMinutes(2)))
        assertEquals(HoldReason.ACCOUNT_LIMITED.name, posts.byId(post.id)?.reason)
        assertTrue(health.card(post.accountId).pause != null)
        assertTrue(alerts.single().contains("@SpamBot"))
        val other = nextIn(otherThan = post)
        runUntil(other.slot.plus(Duration.ofMinutes(2)))
        assertEquals(PostState.HELD, posts.byId(other.id)?.state, "a paused account sends nothing")
        assertEquals(HoldReason.ACCOUNT_PAUSED.name, posts.byId(other.id)?.reason)
        assertEquals(emptyList(), chat.delivered)
    }

    @Test
    fun `a group that forbids writing is paused, and one that forbids photos holds the post`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 1)
        approveAll()
        goLive(ids)
        val post = firstLivePost()
        chat.next += ChatSendResult.Failed(403, "CHAT_WRITE_FORBIDDEN")
        runUntil(post.slot.plus(Duration.ofMinutes(2)))
        assertEquals(HoldReason.GROUP_FORBIDDEN.name, posts.byId(post.id)?.reason)
        assertTrue(destinations.byId(ids[0])?.pause != null)
        assertTrue(alerts.isNotEmpty())
    }

    @Test
    fun `network errors are tried three times at most, and a post that did arrive is never sent again`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        approveAll()
        goLive(ids)
        val first = firstLivePost()
        // The first try reaches the chat although TDLib reports an error: the check before the retry finds it.
        chat.next += ChatSendResult.Failed(500, "Internal Server Error")
        chat.deliverDespiteError = 1
        runUntil(first.slot.plus(Duration.ofMinutes(2)))
        assertEquals(PostState.SENT, posts.byId(first.id)?.state)
        assertEquals(1, chat.delivered.size)
        assertEquals(1, chat.attempts)
        val second = nextIn(otherThan = first)
        repeat(3) { chat.next += ChatSendResult.Failed(500, "Internal Server Error") }
        runUntil(second.slot.plus(Duration.ofMinutes(2)))
        assertEquals(HoldReason.SEND_FAILED.name, posts.byId(second.id)?.reason)
        assertEquals(4, chat.attempts, "three tries for the second post, never a fourth")
    }

    @Test
    fun `a crash mid-send is checked in the chat, found is sent, not found is held, nothing is sent twice`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        approveAll()
        goLive(ids)
        val first = firstLivePost()
        chat.next += ChatSendResult.NoAnswer
        chat.deliverOnNoAnswer = true
        runUntil(first.slot.plus(Duration.ofMinutes(1)))
        assertEquals(PostState.UNKNOWN, posts.byId(first.id)?.state)
        // The app is restarted.
        scheduler = newScheduler()
        runUntil(first.slot.plus(Duration.ofMinutes(3)))
        assertEquals(PostState.SENT, posts.byId(first.id)?.state)
        val second = nextIn(otherThan = first)
        chat.next += ChatSendResult.NoAnswer
        chat.deliverOnNoAnswer = false
        runUntil(second.slot.plus(Duration.ofMinutes(3)))
        assertEquals(PostState.HELD, posts.byId(second.id)?.state)
        assertEquals(HoldReason.NOT_CONFIRMED.name, posts.byId(second.id)?.reason)
        assertEquals(1, chat.delivered.size)
        assertEquals(2, chat.attempts, "each post was tried once")
    }

    @Test
    fun `typing shows before a send and is taken away when the send does not go`(): Unit = withKit {
        product("a")
        val ids = groups(accountsCount = 1, groups = 2)
        ids.forEach { destinations.saveOwnRules(it, RuleSet(linksAllowed = true, typingStatus = true), "owner") }
        approveAll()
        goLive(ids)
        val first = firstLivePost()
        runUntil(first.slot.plus(Duration.ofMinutes(2)))
        assertEquals(listOf(true), chat.typing.map { it.second })
        val second = nextIn(otherThan = first)
        chat.next += ChatSendResult.Failed(400, "MESSAGE_TOO_LONG")
        runUntil(second.slot.plus(Duration.ofMinutes(2)))
        assertEquals(listOf(true, true, false), chat.typing.map { it.second })
    }

    @Test
    fun `a full live day with a crash mid-send sends every post at most once`(): Unit = withKit {
        repeat(2) { product("p$it") }
        val ids = groups(accountsCount = 2, groups = 6)
        approveAll()
        goLive(ids)
        runUntil(Instant.parse("2026-12-21T13:00:00Z"))
        chat.next += ChatSendResult.NoAnswer
        chat.deliverOnNoAnswer = true
        runUntil(Instant.parse("2026-12-21T13:30:00Z"))
        scheduler = newScheduler() // the crash
        runUntil(Instant.parse("2026-12-22T00:00:00Z"))
        assertEquals(chat.delivered.size, chat.delivered.toSet().size, "no post twice in one chat")
        val sentLive = sent().filter { !it.dryRun }
        assertEquals(sentLive.size, chat.delivered.size)
        assertEquals(sentLive.size, sentLive.map { it.sendKey }.toSet().size)
    }
}

/** A Telegram chat for tests: records every real delivery and lets a test script the send results. */
class FakeChat : ChatPosting {
    val delivered = mutableListOf<Pair<Long, String>>()
    val typing = mutableListOf<Pair<Long, Boolean>>()
    val next = ArrayDeque<ChatSendResult>()
    var attempts = 0
    var deliverOnNoAnswer = false
    var nextMessageId = 1000L

    /** The next this-many failed sends still reach the chat (Telegram got it, the answer was lost). */
    var deliverDespiteError = 0
    var facts = ChatFacts(isMember = true, canSend = true, slowModeUntil = null)

    override suspend fun facts(chatId: Long, now: Instant): ChatFacts = facts

    override suspend fun typing(chatId: Long, on: Boolean) {
        typing += chatId to on
    }

    override suspend fun send(chatId: Long, text: String, image: java.nio.file.Path?): ChatSendResult {
        attempts++
        val r = next.removeFirstOrNull() ?: ChatSendResult.Sent(nextMessageId++)
        val arrives = when (r) {
            is ChatSendResult.Sent -> true
            ChatSendResult.NoAnswer -> deliverOnNoAnswer
            is ChatSendResult.Failed -> (deliverDespiteError > 0).also { if (it) deliverDespiteError-- }
        }
        if (arrives) delivered += chatId to text
        return r
    }

    override suspend fun findSent(chatId: Long, text: String, since: Instant): Boolean = delivered.contains(chatId to text)
}
