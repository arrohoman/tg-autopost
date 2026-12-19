package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupSearchTest {
    private val noon = Instant.parse("2026-12-21T12:00:00Z")

    // --- Join limits (guardrail 5) ---

    @Test
    fun `the first join of the day is allowed`() {
        assertEquals(JoinGate.Allowed, JoinLimits.check(emptyList(), null, 5, noon))
    }

    @Test
    fun `joins are at least 10 minutes apart`() {
        val gate = JoinLimits.check(listOf(noon.minusSeconds(9 * 60)), null, 5, noon)
        assertEquals(JoinGate.TooSoon(noon.plusSeconds(60)), gate)
        assertEquals(JoinGate.Allowed, JoinLimits.check(listOf(noon.minusSeconds(10 * 60)), null, 5, noon))
    }

    @Test
    fun `at most 5 tries a UTC day, failures included, and the next day starts fresh`() {
        val tries = (1..5).map { noon.minus(Duration.ofMinutes(15L * it)) }
        assertEquals(JoinGate.DailyLimit(Instant.parse("2026-12-22T00:00:00Z")), JoinLimits.check(tries, null, 5, noon))
        assertEquals(JoinGate.Allowed, JoinLimits.check(tries, null, 5, Instant.parse("2026-12-22T00:00:01Z")))
    }

    @Test
    fun `settings can only lower the daily joins, never raise them past 5`() {
        val tries = (1..5).map { noon.minus(Duration.ofMinutes(15L * it)) }
        assertIs<JoinGate.DailyLimit>(JoinLimits.check(tries, null, 50, noon))
        assertIs<JoinGate.DailyLimit>(JoinLimits.check(tries.take(2), null, 2, noon))
        assertIs<JoinGate.DailyLimit>(JoinLimits.check(emptyList(), null, 0, noon))
        assertIs<JoinGate.DailyLimit>(JoinLimits.check(emptyList(), null, -3, noon))
    }

    @Test
    fun `a flood wait stops joining for the wait plus a day`() {
        val until = JoinLimits.stopAfterFlood(3600, noon)
        assertEquals(noon.plusSeconds(3600).plus(Duration.ofDays(1)), until)
        assertEquals(JoinGate.Stopped(until), JoinLimits.check(emptyList(), until, 5, noon.plusSeconds(3600 * 20)))
        assertEquals(JoinGate.Allowed, JoinLimits.check(emptyList(), until, 5, until))
        // A wait of zero is never read as "go now".
        assertTrue(JoinLimits.stopAfterFlood(0, noon).isAfter(noon.plus(Duration.ofDays(1))))
    }

    @Test
    fun `join errors map to their outcome`() {
        assertEquals(JoinOutcome.REQUESTED, JoinLimits.outcomeOf("INVITE_REQUEST_SENT"))
        assertEquals(JoinOutcome.TOO_MANY_CHANNELS, JoinLimits.outcomeOf("CHANNELS_TOO_MUCH"))
        assertEquals(JoinOutcome.FLOOD_WAIT, JoinLimits.outcomeOf("FLOOD_WAIT_420"))
        assertEquals(JoinOutcome.FLOOD_WAIT, JoinLimits.outcomeOf("Too Many Requests: retry after 30"))
        assertEquals(420L, JoinLimits.floodSeconds("FLOOD_WAIT_420"))
        assertEquals(JoinOutcome.FAILED, JoinLimits.outcomeOf("CHANNEL_PRIVATE"))
    }

    @Test
    fun `the join ceilings are never loosened`() {
        assertEquals(5, JoinLimits.MAX_PER_DAY)
        assertEquals(Duration.ofMinutes(10), JoinLimits.GAP)
        assertEquals(Duration.ofDays(1), JoinLimits.AFTER_FLOOD)
        assertEquals(5, AdminRequests.MAX_PER_DAY)
        assertEquals(Duration.ofDays(7), AdminRequests.FOLLOW_UP_AFTER)
    }

    // --- Admin requests (guardrail 5) ---

    @Test
    fun `a first request goes from joined or a no-ads rule, never after a no`() {
        val first = AdminRequestGate.Allowed(AdminRequestKind.FIRST)
        assertEquals(first, AdminRequests.check(CommunityStage.JOINED, emptyMap(), emptyList(), false, noon))
        assertEquals(first, AdminRequests.check(CommunityStage.RULES_BAN_ADS, emptyMap(), emptyList(), false, noon))
        for (stage in listOf(CommunityStage.FOUND, CommunityStage.NOT_ALLOWED, CommunityStage.POSTING)) {
            assertEquals(AdminRequestGate.NotAtThisStage, AdminRequests.check(stage, emptyMap(), emptyList(), false, noon))
        }
    }

    @Test
    fun `one follow-up after 7 days, then never again`() {
        val sent = mapOf(AdminRequestKind.FIRST to noon)
        val early = noon.plus(Duration.ofDays(6))
        assertEquals(
            AdminRequestGate.FollowUpAt(noon.plus(Duration.ofDays(7))),
            AdminRequests.check(CommunityStage.NO_REPLY, sent, emptyList(), false, early),
        )
        val later = noon.plus(Duration.ofDays(7))
        assertEquals(
            AdminRequestGate.Allowed(AdminRequestKind.FOLLOW_UP),
            AdminRequests.check(CommunityStage.NO_REPLY, sent, emptyList(), false, later),
        )
        val both = sent + (AdminRequestKind.FOLLOW_UP to later)
        assertEquals(
            AdminRequestGate.AlreadyAsked,
            AdminRequests.check(CommunityStage.NO_REPLY, both, emptyList(), false, later.plusSeconds(60)),
        )
        assertEquals(AdminRequestGate.NotAtThisStage, AdminRequests.check(CommunityStage.NOT_ALLOWED, sent, emptyList(), false, later))
    }

    @Test
    fun `at most 5 requests a day per account, and PEER_FLOOD stops them`() {
        val today = (1..5).map { noon.minusSeconds(60L * it) }
        assertIs<AdminRequestGate.DailyLimit>(AdminRequests.check(CommunityStage.JOINED, emptyMap(), today, false, noon))
        assertEquals(AdminRequestGate.StoppedByPeerFlood, AdminRequests.check(CommunityStage.JOINED, emptyMap(), emptyList(), true, noon))
    }

    @Test
    fun `sending moves the group to asked, and every such move is in the stage table`() {
        for (stage in listOf(CommunityStage.JOINED, CommunityStage.RULES_BAN_ADS, CommunityStage.NO_REPLY)) {
            val to = AdminRequests.stageAfterSend(stage)
            assertEquals(CommunityStage.PERMISSION_ASKED, to)
            assertEquals(StageMove.Allowed, CommunityStages.move(stage, CommunityStage.PERMISSION_ASKED, hasValidPermission = false))
        }
        assertNull(AdminRequests.stageAfterSend(CommunityStage.PERMISSION_ASKED))
    }

    // --- Search bot replies ---

    @Test
    fun `a bot reply keeps only usernames and t_me links, and drops ads and bots`() {
        val reply = """
            🔎 Results for "game coins"
            1. Game Coins Market — @gamecoins_market (12k)
            2. https://t.me/giftcards_hub
            3. t.me/s/channel_news
            #ad Buy followers now @cheap_followers
            Sponsored: t.me/sponsor_group
            Next page: @SemagramBot
            Invite: t.me/joinchat/AAAAAEx
            email me: someone@example.com
        """.trimIndent()
        assertEquals(listOf("gamecoins_market", "giftcards_hub", "channel_news"), SearchBotReplies.usernames(reply))
    }

    @Test
    fun `links behind buttons and text links are read too`() {
        assertEquals(listOf("hidden_group"), SearchBotReplies.usernames("Open", listOf("https://t.me/hidden_group")))
    }

    @Test
    fun `a typed name or link becomes a username`() {
        assertEquals("some_group", SearchBotReplies.usernameOf("@Some_Group"))
        assertEquals("some_group", SearchBotReplies.usernameOf("https://t.me/some_group"))
        assertEquals("some_group", SearchBotReplies.usernameOf("some_group"))
        assertNull(SearchBotReplies.usernameOf("two words"))
        assertNull(SearchBotReplies.usernameOf("@ab"))
    }

    // --- Filters and cache ---

    private fun group(
        members: Int? = 1000,
        kind: CommunityKind = CommunityKind.SUPERGROUP,
        title: String = "Gift cards",
        about: String = "",
    ) = FoundGroup(1, title, "g", kind, members, about, false, setOf(SearchSource.TELEGRAM), noon)

    @Test
    fun `filters on kind, members and the script of the language`() {
        assertTrue(SearchFilter().matches(group()))
        assertFalse(SearchFilter(kinds = setOf(CommunityKind.CHANNEL)).matches(group()))
        assertFalse(SearchFilter(minMembers = 5000).matches(group()))
        assertFalse(SearchFilter(maxMembers = 500).matches(group()))
        assertFalse(SearchFilter(minMembers = 1).matches(group(members = null)))
        assertTrue(SearchFilter(languages = setOf("ru")).matches(group(title = "Подарочные карты")))
        assertFalse(SearchFilter(languages = setOf("ar")).matches(group(title = "Подарочные карты")))
        // Latin letters say nothing about the language: never ruled out.
        assertTrue(SearchFilter(languages = setOf("ru")).matches(group(title = "Tarjetas de regalo")))
    }

    @Test
    fun `found groups are kept 7 days and merge their sources`() {
        val g = group()
        assertTrue(FoundGroups.isFresh(g, noon.plus(Duration.ofDays(6))))
        assertFalse(FoundGroups.isFresh(g, noon.plus(Duration.ofDays(7))))
        val fromBot = g.copy(sources = setOf(SearchSource.SEMAGRAM), members = 2000)
        val merged = FoundGroups.merge(g, fromBot)
        assertEquals(setOf(SearchSource.TELEGRAM, SearchSource.SEMAGRAM), merged.sources)
        assertEquals(2000, merged.members)
    }
}
