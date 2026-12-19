package autopost.core.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendingTest {
    @Test
    fun `every error code maps to its action`() {
        assertEquals(SendAction.WaitAccount(420), SendErrors.map(420, "FLOOD_WAIT_420"))
        assertEquals(SendAction.WaitAccount(30), SendErrors.map(429, "Too Many Requests: retry after 30"))
        assertEquals(SendAction.WaitAccount(60), SendErrors.map(429, "Too Many Requests"), "no number: a minute, never zero")
        assertEquals(SendAction.WaitAccount(1), SendErrors.map(420, "FLOOD_WAIT_0"), "a wait of zero is still a wait")
        assertEquals(SendAction.WaitPost(55), SendErrors.map(400, "SLOWMODE_WAIT_55"))
        assertEquals(SendAction.PauseAccount, SendErrors.map(400, "PEER_FLOOD"))
        assertEquals(SendAction.PauseAccount, SendErrors.map(400, "USER_RESTRICTED"))
        for (m in listOf(
            "CHAT_WRITE_FORBIDDEN",
            "Have no write access to the chat",
            "USER_BANNED_IN_CHANNEL",
            "CHANNEL_PRIVATE",
            "Chat not found",
        )) {
            assertEquals(SendAction.PauseDestination, SendErrors.map(403, m), m)
        }
        assertEquals(SendAction.HoldMediaForbidden, SendErrors.map(400, "CHAT_SEND_PHOTOS_FORBIDDEN"))
        assertEquals(SendAction.HoldMediaForbidden, SendErrors.map(403, "Not enough rights to send photos to the chat"))
        assertEquals(SendAction.RetryNetwork, SendErrors.map(500, "Internal Server Error"))
        assertEquals(SendAction.RetryNetwork, SendErrors.map(400, "Request aborted"))
        assertEquals(SendAction.HoldAndAlert, SendErrors.map(400, "MESSAGE_TOO_LONG"))
        assertEquals(SendAction.HoldAndAlert, SendErrors.map(0, ""))
        // A wait always wins over anything else in the same message.
        assertEquals(SendAction.WaitAccount(10), SendErrors.map(400, "PEER_FLOOD FLOOD_WAIT_10"))
    }

    @Test
    fun `dev builds refuse live mode outside the test DC, and AUTOPOST_DRY_RUN keeps any build in dry run`() {
        val none = emptyMap<String, String>()
        val forced = mapOf(DryRunPolicy.ENV_VAR to "1")
        // Only a release build goes live (owner, 2026-12-20): a dev build never does, not even on the test environment.
        assertFalse(LivePolicy.mayGoLive(BuildProfile.DEV, none), "dev never goes live")
        assertFalse(LivePolicy.mayGoLive(BuildProfile.DEV, forced))
        assertFalse(LivePolicy.mayGoLive(BuildProfile.DEV, mapOf("AUTOPOST_DRY_RUN" to "0")), "no setting turns a dev build live")
        assertTrue(LivePolicy.mayGoLive(BuildProfile.RELEASE, none))
        assertFalse(LivePolicy.mayGoLive(BuildProfile.RELEASE, forced))
    }

    /** Guardrail tests: each fails if a limit in CLAUDE.md is loosened. Changing them needs the owner (guardrail 2). */
    @Test
    fun `the ceilings are exactly CLAUDE md's and the rules engine never goes past them`() {
        assertEquals(3, Ceilings.ACCOUNT_GAP_MIN_MINUTES)
        assertEquals(10, Ceilings.ACCOUNT_GAP_MAX_MINUTES)
        assertEquals(1, Ceilings.POSTS_PER_GROUP_PER_DAY)
        assertEquals(20, Ceilings.GROUPS_PER_ACCOUNT_PER_DAY)
        assertEquals(5, Ceilings.SAME_TEXT_WARNING_GROUPS)
        assertEquals(5, Defaults.JOINS_PER_DAY)
        assertEquals(3, SendErrors.NETWORK_TRIES)
        // A destination asking for 9 a day without the admin's word gets 1.
        assertEquals(1, RulesEngine.resolve(RuleSet(maxPostsPerDay = 9), adminTerms = null).maxPostsPerDay)
        // Settings can never raise the joins or the defaults past a ceiling.
        assertEquals(5, AppSettingsRules.check(AppSettings(joinsPerDay = 99)).settings.joinsPerDay)
        assertEquals(
            1,
            AppSettingsRules.check(
                AppSettings(newDestinationRules = Defaults.NEW_DESTINATION_RULES.copy(maxPostsPerDay = 9)),
            ).settings.newDestinationRules.maxPostsPerDay,
        )
    }

    @Test
    fun `the planner never puts an account's posts closer than three minutes, whatever the randomness`() {
        val rules = RulesEngine.resolve(RuleSet(hours = DailyHours.between(LocalTime.of(0, 0), LocalTime.MIDNIGHT)), null)
        val start = Instant.parse("2026-12-21T00:00:00Z")
        val destinations = (1L..20L).map { PlanDestination(it, 1, ZoneOffset.UTC, rules, "es") }
        val post = PlanPost(1, 1, "es", ProductType.GAME_COINS, PostType.TEXT, false, "t")
        repeat(10) { seed ->
            val slots = Planner.plan(
                Planner.Request(start, start.plus(Duration.ofDays(1)), destinations, listOf(post), emptyList()),
                Random(seed.toLong()),
            )
            slots.sortedBy { it.slot }.zipWithNext().forEach { (a, b) ->
                assertTrue(
                    Duration.between(a.slot, b.slot) >= Duration.ofMinutes(3),
                )
            }
            assertTrue(slots.map { it.destinationId }.toSet().size <= Ceilings.GROUPS_PER_ACCOUNT_PER_DAY)
        }
    }

    @Test
    fun `a refused send that waits goes back to the queue, and nothing else does`() {
        assertTrue(PostStates.machine.canMove(PostState.SENDING, PostState.QUEUED))
        assertTrue(PostStates.machine.canMove(PostState.FILLED, PostState.QUEUED), "slow mode seen before the send: a wait")
        assertFalse(PostStates.machine.canMove(PostState.SENT, PostState.QUEUED))
        assertFalse(PostStates.machine.canMove(PostState.UNKNOWN, PostState.QUEUED), "an unknown send is checked, never queued again")
    }
}
