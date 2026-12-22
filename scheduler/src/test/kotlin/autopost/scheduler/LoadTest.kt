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
import autopost.core.domain.AppSettings
import autopost.core.domain.CheckResult
import autopost.core.domain.CommunityKind
import autopost.core.domain.Defaults
import autopost.core.domain.JoinedChat
import autopost.core.domain.LanguageSource
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Person
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.RuleSet
import autopost.core.domain.SourceKind
import autopost.core.secrets.Secret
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
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Sprint 15 load test, in dry run: 10 accounts, 500 groups across the 11 launch languages, and 2,000 products whose
 * words are approved in every language (22,000 ready posts). It times what the targets name: a post preview (under 1
 * second), the app's own work at start (opening the database and its first reads, under 10 seconds), one 2-hourly check
 * of every product (inside the 2-hour window), and a planner run. The full size runs with AUTOPOST_LONG_TESTS=1 and prints
 * the timings; every build runs a tenth of it against the same targets.
 */
class LoadTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock(Instant.parse("2026-12-21T06:00:00Z"))
    private val owner = Person.owner()
    private val full = System.getenv("AUTOPOST_LONG_TESTS") == "1"
    private val groupsPerAccount = if (full) 50 else 5
    private val productCount = if (full) 2_000 else 200
    private val languages = LaunchLanguages.ALL.map { it.code }
    private val key: Secret = randomKeySecret(registry = SecretRegistry())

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
        val settings = AppSettings(orderLinks = "https://t.me/shop_bot")
        val postTexts = PostTextService(products, texts, destinations, ::write)
        val queue = ReadyPostService(ReadyPostStores(products, texts, readyPosts, images, destinations), postTexts, { settings }, {
            PermissionOverrides.NONE
        })
        val scheduler = Scheduler(
            SchedulerStores(posts, readyPosts, texts, products, SchedulerPlaces(destinations, health), images),
            RoutingSender(DryRunSender(posts, clock), TelegramSender({ null }, posts, clock, java.util.Random(3), pause = {})),
            images = null,
            SchedulerSetup({ settings }),
            clock,
        )

        private suspend fun write(r: DraftRequest): Outcome<Draft, WriterError> =
            Outcome.Ok(Draft("[${r.language}] ${r.title} por {price}. Escríbenos.", "${r.title} for {price}. Message us.", "fake"))
    }

    private fun open(): OpenDatabase {
        val files = DatabaseFiles(dir.resolve("data").resolve("autopost.db"), dir.resolve("backups"))
        return when (val r = EncryptedDatabase.open(files, key, clock)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> fail("open failed: ${r.error}")
        }
    }

    private fun seconds(nanos: Long) = nanos / 1e9

    private inline fun <T> timed(block: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val value = block()
        return value to (System.nanoTime() - start)
    }

    @Test
    fun `the targets hold at size, in dry run`(): Unit = runBlocking {
        val db = open()
        val productIds = mutableListOf<Long>()
        try {
            val k = Kit(db)
            k.seedGroups()
            productIds += k.seedProducts(db)
            val (_, drafting) = timed { runBlocking { k.postTexts.draftMissing("system") } }
            k.queue.refresh("system")
            val waiting = k.queue.queue(owner)
            assertTrue(waiting.size >= productCount * languages.size, "every product waits in every language: ${waiting.size}")

            // A post preview, as the approval page shows it.
            val previews = waiting.shuffled(java.util.Random(1)).take(PREVIEWS).map { item ->
                timed { k.queue.preview(item.post.id, owner) }.second
            }
            val worstPreview = seconds(previews.max())
            waiting.forEach { k.queue.approve(it.post.id, owner) }

            // One 2-hourly check of every product, as the app applies it (the network part is paced separately).
            val (_, check) = timed { productIds.forEach { id -> k.products.applyCheck(id, CheckResult.Loaded(listingFor(id, PRICE))) } }

            // A planner run over every group and every approved post.
            val (planned, plan) = timed { k.scheduler.planSlots() }

            report(seconds(drafting), worstPreview, seconds(check), seconds(plan), planned.size)
            assertTrue(worstPreview < PREVIEW_LIMIT_S, "a preview took ${"%.2f".format(worstPreview)} s")
            assertTrue(seconds(check) < CHECK_LIMIT_S, "a full product check took ${"%.1f".format(seconds(check))} s")
        } finally {
            db.close()
        }
        // The app's own work at start: open the database (no migration) and its first reads.
        val (_, start) = timed {
            open().use { again ->
                val k = Kit(again)
                k.queue.queue(owner).size
                k.destinations.list().size
                k.products.products().size
            }
        }
        println("LOAD start: %.2f s".format(seconds(start)))
        assertTrue(seconds(start) < START_LIMIT_S, "the start took ${"%.1f".format(seconds(start))} s")
    }

    private fun Kit.seedGroups() {
        repeat(ACCOUNTS) { a ->
            val account = (accounts.add("A$a", "owner") { "telegram/account-$it" } as Outcome.Ok).value.id
            val chats = (0 until groupsPerAccount).map { g ->
                JoinedChat(-100_000L - a * 1_000 - g, "G$a-$g", null, CommunityKind.SUPERGROUP)
            }
            destinations.sync(
                account,
                chats,
                complete = false,
                NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC")),
                "owner",
            )
            destinations.list(account).forEachIndexed { i, d ->
                val record = PermissionRecord(
                    PermissionStatus.ALLOWED,
                    "@admin",
                    clock.instant().minusSeconds(60),
                    "Screenshot",
                    "Game top-ups",
                    clock.instant().plus(Duration.ofDays(60)),
                    RuleSet(maxPostsPerWeek = 4),
                )
                destinations.recordPermission(d.id, record, "owner")
                destinations.resume(d.id, "owner")
                val language = languages[(a * groupsPerAccount + i) % languages.size]
                texts.saveLanguage(
                    GroupLanguage(d.id, language, LanguageSource.OWNER, null, emptyList(), emptyMap(), 0, clock.instant()),
                    "owner",
                )
            }
        }
    }

    private fun Kit.seedProducts(db: OpenDatabase): List<Long> {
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
        return (1..productCount).map { n -> (products.ingest(source.id, listingFor(n.toLong(), PRICE)) as IngestResult.Created).productId }
    }

    private fun listingFor(n: Long, cents: Long) = ProductListing("p$n", "Coins pack $n", "coins", "", "", Money(cents, "USD"), true)

    private fun report(drafting: Double, preview: Double, check: Double, plan: Double, planned: Int) {
        val size = "${ACCOUNTS * groupsPerAccount} groups, $productCount products x ${languages.size} languages"
        println(
            "LOAD ($size): drafting %.1f s, worst preview %.3f s, full check %.1f s, planner %.1f s for %d slots".format(
                drafting,
                preview,
                check,
                plan,
                planned,
            ),
        )
    }

    private companion object {
        const val ACCOUNTS = 10
        const val PREVIEWS = 20
        const val PRICE = 499L
        const val PREVIEW_LIMIT_S = 1.0
        const val START_LIMIT_S = 10.0

        /** The check must finish well inside its 2-hour window; the app's own part gets ten minutes of it. */
        const val CHECK_LIMIT_S = 600.0
    }
}
