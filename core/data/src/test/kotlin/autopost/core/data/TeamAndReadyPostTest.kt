package autopost.core.data

import autopost.core.domain.Action
import autopost.core.domain.AppSettings
import autopost.core.domain.DecisionKind
import autopost.core.domain.Defaults
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PostTextState
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.ReadyPostState
import autopost.core.domain.ReadyPostStates
import autopost.core.domain.RejectReason
import autopost.core.domain.Role
import autopost.core.domain.SourceKind
import autopost.core.domain.TemplateRef
import autopost.core.domain.WorkScope
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TeamAndReadyPostTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(
        val db: OpenDatabase,
        val audit: AuditLog,
        val texts: PostTextRepository,
        val posts: ReadyPostRepository,
        val products: ProductRepository,
        val productId: Long,
    ) {
        var ownerPin: Boolean = true
        lateinit var team: TeamRepository
    }

    private fun withKit(block: Kit.() -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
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
        val id = (products.ingest(source.id, ProductListing("a", "Coins", "", "", "", null, true)) as IngestResult.Created).productId
        val texts = PostTextRepository(db.database, clock, audit)
        val kit = Kit(db, audit, texts, ReadyPostRepository(db.database, clock, audit, texts), products, id)
        kit.team = TeamRepository(db.database, clock, audit, ownerPinSet = { kit.ownerPin }, iterations = 1_000)
        kit.block()
    }

    private fun Kit.draft(text: String = "Coins {price}", writer: String = "fake"): PostText {
        val hash = checkNotNull(products.product(productId)).contentHash
        return texts.saveDraft(NewPostText(productId, "es", text, "Coins {price}", hash, writer), "system")
    }

    private fun Kit.freeze(text: PostText, template: TemplateRef? = TemplateRef("main", 1, "L")): ReadyPost {
        val hash = ReadyPostStates.contentHash(text.id, text.text, "es", template, checkNotNull(products.product(productId)).contentHash)
        return posts.freeze(NewReadyPost(productId, "es", text.id, template, hash), "system")
    }

    // ---- team

    @Test
    fun `members are added with their own PIN only after the owner's PIN, and never as owner`(): Unit = withKit {
        ownerPin = false
        assertEquals(TeamChange.OwnerPinFirst, team.add("Rina", Role.STAFF, "482915".toCharArray(), "owner"))
        ownerPin = true
        assertEquals(TeamChange.OneOwnerOnly, team.add("Rina", Role.OWNER, "482915".toCharArray(), "owner"))
        assertEquals(TeamChange.NameNeeded, team.add("  ", Role.STAFF, "482915".toCharArray(), "owner"))
        assertIs<TeamChange.BadPin>(team.add("Rina", Role.STAFF, "123456".toCharArray(), "owner"))
        val rina = (team.add("Rina", Role.STAFF, "482915".toCharArray(), "owner") as TeamChange.Done).member
        assertTrue(rina.hasPin)
        assertEquals(Role.STAFF, rina.role)
        assertEquals(TeamChange.OneOwnerOnly, team.setRole(rina.id, Role.OWNER, "owner"))
        assertIs<TeamChange.Done>(team.setRole(rina.id, Role.MODERATOR, "owner"))
        assertEquals(Role.MODERATOR, team.member(rina.id)?.role)
        assertTrue(audit.recent(10).any { it.action == "team.added" && it.actor == "owner" && it.subject == "member:${rina.id}" })
        assertTrue(audit.recent(10).none { it.detail.contains("482915") }, "a PIN is never logged")
    }

    @Test
    fun `each member unlocks with their own PIN, wrong tries are counted per person and logged under them`(): Unit = withKit {
        val a = (team.add("Ana", Role.MODERATOR, "482915".toCharArray(), "owner") as TeamChange.Done).member
        val b = (team.add("Ben", Role.STAFF, "739164".toCharArray(), "owner") as TeamChange.Done).member
        assertEquals(UnlockResult.Unlocked, team.unlock(a.id, "482915".toCharArray()))
        assertIs<UnlockResult.WrongPin>(team.unlock(a.id, "739164".toCharArray()), "Ben's PIN does not open Ana")
        repeat(PinRulesHelper.FREE) { team.unlock(b.id, "000111".toCharArray()) }
        assertIs<UnlockResult.MustWait>(team.unlock(b.id, "739164".toCharArray()), "Ben waits")
        assertEquals(UnlockResult.Unlocked, team.unlock(a.id, "482915".toCharArray()), "Ana does not wait for Ben's tries")
        assertTrue(audit.recent(20).any { it.actor == "member:${b.id}" && it.action == "app.unlock_failed" })
        assertTrue(audit.recent(20).any { it.actor == "member:${a.id}" && it.action == "app.unlocked" })
        team.setActive(a.id, false, "owner")
        assertEquals(UnlockResult.NoPinSet, team.unlock(a.id, "482915".toCharArray()), "a deactivated member cannot open the app")
        assertEquals(listOf(b.id), team.canUnlock().map { it.id })
    }

    @Test
    fun `scope is saved per person`(): Unit = withKit {
        val a = (team.add("Ana", Role.MODERATOR, "482915".toCharArray(), "owner") as TeamChange.Done).member
        assertEquals(WorkScope.ALL, a.scope)
        team.setScope(a.id, WorkScope(setOf("es", "pt"), setOf(ProductType.GIFT_CARDS)), "owner")
        assertEquals(WorkScope(setOf("es", "pt"), setOf(ProductType.GIFT_CARDS)), team.member(a.id)?.scope)
        assertEquals(WorkScope(setOf("es", "pt"), setOf(ProductType.GIFT_CARDS)), team.member(a.id)?.asPerson()?.scope)
    }

    @Test
    fun `permission overrides are saved, cleared and audited, and owner-only actions are refused`(): Unit = withKit {
        assertEquals(PermissionOverrides.NONE, team.overrides())
        assertTrue(team.setOverride("role:STAFF", Action.APPROVE, true, "owner"))
        assertTrue(team.setOverride("member:4", Action.EDIT, false, "owner"))
        assertEquals(mapOf(Role.STAFF to mapOf(Action.APPROVE to true)), team.overrides().byRole)
        assertEquals(mapOf("member:4" to mapOf(Action.EDIT to false)), team.overrides().byPerson)
        assertFalse(team.setOverride("role:STAFF", Action.SWITCH_LIVE, true, "owner"))
        assertFalse(team.setOverride("role:OWNER", Action.APPROVE, false, "owner"))
        assertFalse(team.setOverride("anyone", Action.APPROVE, true, "owner"))
        // Even a row written past the store is ignored for an owner-only action.
        db.database.teamMemberQueries.setOverride("role:STAFF", Action.AUTO_APPROVE.name, 1)
        assertNull(team.overrides().byRole[Role.STAFF]?.get(Action.AUTO_APPROVE))
        assertTrue(team.setOverride("role:STAFF", Action.APPROVE, null, "owner"))
        assertEquals(null, team.overrides().byRole[Role.STAFF]?.get(Action.APPROVE))
        assertEquals(3, audit.recent(20).count { it.action == "permissions.changed" })
    }

    // ---- ready posts

    @Test
    fun `an approval records who, when and the content hash, approves the words and writes its event`(): Unit = withKit {
        val text = draft()
        val post = freeze(text)
        assertEquals(ReadyPostState.WAITING, post.state)
        clock.advance(Duration.ofMinutes(5))
        val done = assertIs<ReadyDecision.Done>(posts.approve(post.id, post.contentHash, "member:3")).post
        assertEquals(ReadyPostState.APPROVED, done.state)
        assertEquals("member:3", done.decidedBy)
        assertEquals(clock.instant(), done.decidedAt)
        assertEquals(PostTextState.APPROVED, texts.byId(text.id)?.state)
        val event = posts.events(post.id).single()
        assertEquals(DecisionKind.APPROVED, event.kind)
        assertEquals("member:3", event.actor)
        assertTrue(audit.recent(10).any { it.action == "ready_post.approved" && it.detail.contains(post.contentHash) })
    }

    @Test
    fun `an approval after a rejection is refused, and the database refuses it too`(): Unit = withKit {
        val post = freeze(draft())
        val rejected = posts.reject(post.id, RejectNote(RejectReason.WRONG_TONE, "too pushy"), "member:1")
        assertIs<ReadyDecision.Done>(rejected)
        assertEquals(ReadyDecision.AlreadyDecided(ReadyPostState.REJECTED), posts.approve(post.id, post.contentHash, "owner"))
        assertEquals(PostTextState.REJECTED, texts.byId(post.postTextId)?.state, "words were blamed, so they are rejected")
        val event = posts.events(post.id).single()
        assertEquals(RejectReason.WRONG_TONE, event.reason)
        assertEquals("too pushy", event.note)
        assertFailsWith<SQLException> { db.database.readyPostQueries.setDecision("APPROVED", "x", 1, post.id) }
        db.database.readyPostQueries.markStale(post.id)
        assertFailsWith<SQLException> { db.database.readyPostQueries.setDecision("WAITING", "x", 1, post.id) }
    }

    @Test
    fun `a bad image leaves the words alone`(): Unit = withKit {
        val post = freeze(draft())
        posts.reject(post.id, RejectNote(RejectReason.BAD_IMAGE), "owner")
        assertEquals(PostTextState.DRAFT, texts.byId(post.postTextId)?.state)
    }

    @Test
    fun `a post whose words changed goes stale instead of being approved`(): Unit = withKit {
        val first = draft("Coins {price}")
        val post = freeze(first)
        assertEquals(ReadyDecision.OutOfDate, posts.approve(post.id, "something else", "owner"))
        assertEquals(ReadyPostState.STALE, posts.byId(post.id)?.state)
        assertEquals(PostTextState.DRAFT, texts.byId(first.id)?.state, "nothing was approved")
    }

    @Test
    fun `freezing is frozen, keeps one live post per language and never offers rejected content again`(): Unit = withKit {
        val text = draft()
        val a = freeze(text)
        assertEquals(a.id, freeze(text).id, "the same content is the same post")
        val b = freeze(text, TemplateRef("main", 2, "L2"))
        assertEquals(ReadyPostState.STALE, posts.byId(a.id)?.state)
        assertEquals(listOf(b.id), posts.waiting().map { it.id })
        posts.reject(b.id, RejectNote(RejectReason.BAD_IMAGE), "owner")
        assertEquals(ReadyPostState.REJECTED, freeze(text, TemplateRef("main", 2, "L2")).state)
        assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE ready_post SET post_text_id = 99 WHERE id = ${a.id}", 0) }
        assertFailsWith<SQLException> { db.driver.execute(null, "DELETE FROM ready_post WHERE id = ${a.id}", 0) }
        assertEquals(1, posts.events(b.id).size)
        assertFailsWith<SQLException> { db.driver.execute(null, "DELETE FROM decision_event", 0) }
        assertFailsWith<SQLException> { db.driver.execute(null, "UPDATE decision_event SET actor = 'x'", 0) }
    }

    @Test
    fun `an edit keeps the AI text and the new text side by side and the old post goes stale`(): Unit = withKit {
        val text = draft("IA {price}")
        val post = freeze(text)
        assertTrue(posts.recordEdit(post.id, aiText = text.text, finalText = "Persona {price}", actor = "member:2"))
        assertEquals(ReadyPostState.STALE, posts.byId(post.id)?.state)
        val event = posts.events(post.id).single()
        assertEquals(DecisionKind.EDITED, event.kind)
        assertEquals("IA {price}", event.aiText)
        assertEquals("Persona {price}", event.finalText)
    }

    @Test
    fun `a redraft request is recorded on a waiting post only`(): Unit = withKit {
        val post = freeze(draft())
        assertTrue(posts.requestRedraft(post.id, RejectNote(RejectReason.WRONG_LANGUAGE), "member:5"))
        assertEquals(ReadyPostState.WAITING, posts.byId(post.id)?.state, "a request decides nothing")
        posts.approve(post.id, post.contentHash, "owner")
        assertFalse(posts.requestRedraft(post.id, RejectNote(RejectReason.WRONG_LANGUAGE), "member:5"))
        assertEquals(listOf(DecisionKind.REDRAFT_REQUESTED, DecisionKind.APPROVED), posts.events(post.id).map { it.kind })
    }

    @Test
    fun `when two people press at once the first decision wins and only one event is written`(): Unit = withKit {
        repeat(ROUNDS) { round ->
            val post = freeze(draft("Coins $round {price}"))
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val approve = pool.submit<ReadyDecision> {
                start.await()
                posts.approve(post.id, post.contentHash, "member:1")
            }
            val reject = pool.submit<ReadyDecision> {
                start.await()
                posts.reject(post.id, RejectNote(RejectReason.OTHER), "member:2")
            }
            start.countDown()
            val results = listOf(approve.get(10, TimeUnit.SECONDS), reject.get(10, TimeUnit.SECONDS))
            pool.shutdown()
            assertEquals(1, results.count { it is ReadyDecision.Done }, "round $round: $results")
            assertEquals(1, results.count { it is ReadyDecision.AlreadyDecided }, "round $round: $results")
            val state = checkNotNull(posts.byId(post.id)).state
            assertTrue(state == ReadyPostState.APPROVED || state == ReadyPostState.REJECTED)
            assertEquals(1, posts.events(post.id).size)
            val textState = checkNotNull(texts.byId(post.postTextId)).state
            assertEquals(if (state == ReadyPostState.APPROVED) PostTextState.APPROVED else PostTextState.REJECTED, textState)
        }
    }

    // ---- settings

    @Test
    fun `a settings save writes only what changed, each with its own audit row, and reads back clamped`(): Unit = withKit {
        val settings = SettingsRepository(db.database, clock, audit)
        val store = AppSettingsStore(db.database, settings)
        assertEquals(AppSettings(), store.read())
        val before = audit.count()
        val saved = store.save(AppSettings(joinsPerDay = 9, orderLinks = "https://t.me/shop_bot"), "owner")
        assertEquals(Defaults.JOINS_PER_DAY, saved.settings.joinsPerDay)
        assertEquals(1, audit.count() - before, "joins stayed at its default after clamping; only the links changed")
        assertEquals("https://t.me/shop_bot", store.read().orderLinks)
        store.save(store.read().copy(newDestinationRules = Defaults.NEW_DESTINATION_RULES.copy(maxPostsPerWeek = 3)), "owner")
        assertEquals(3, store.read().newDestinationRules.maxPostsPerWeek)
        assertTrue(
            audit.recent(5).any {
                it.action == "settings.changed" &&
                    it.subject == "defaults.rule.max_posts_per_week" &&
                    it.actor == "owner"
            },
        )
    }

    private object PinRulesHelper {
        const val FREE = autopost.core.domain.PinRules.FREE_ATTEMPTS + 1
    }

    private companion object {
        const val ROUNDS = 20
    }
}
