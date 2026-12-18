package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PermissionsTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")

    /** A complete, valid "yes"; tests change one thing at a time with copy(). */
    private val valid = PermissionRecord(
        PermissionStatus.ALLOWED,
        "@group_admin",
        now.minus(Duration.ofDays(1)),
        "Screenshot of the admin's message",
        "Gift cards, no links",
        now.plus(Duration.ofDays(30)),
        RuleSet(maxPostsPerWeek = 2),
    )

    private fun record() = valid

    @Test
    fun `states`() {
        assertEquals(PermissionState.None, Permissions.state(null, now))
        assertIs<PermissionState.Valid>(Permissions.state(record(), now))
        assertIs<PermissionState.NotAllowed>(Permissions.state(valid.copy(status = PermissionStatus.NOT_ALLOWED), now))
        assertIs<PermissionState.ReviewDue>(Permissions.state(valid.copy(reviewAt = now), now), "due on the review instant itself")
        assertIs<PermissionState.ReviewDue>(Permissions.state(valid.copy(reviewAt = now.minusSeconds(1)), now))
    }

    @Test
    fun `a yes needs who, proof, what content, how often and a review date within a year`() {
        assertTrue(Permissions.problems(record(), now).isEmpty())
        val bad = valid.copy(grantedBy = " ", proof = "", content = "", terms = RuleSet(), reviewAt = now.plus(Duration.ofDays(400)))
        assertEquals(
            setOf(
                PermissionProblem.MISSING_WHO,
                PermissionProblem.MISSING_PROOF,
                PermissionProblem.MISSING_CONTENT,
                PermissionProblem.MISSING_FREQUENCY,
                PermissionProblem.REVIEW_TOO_FAR,
            ),
            Permissions.problems(bad, now),
        )
        assertEquals(setOf(PermissionProblem.GIVEN_IN_FUTURE), Permissions.problems(valid.copy(grantedAt = now.plusSeconds(60)), now))
        assertTrue(PermissionProblem.REVIEW_ALREADY_DUE in Permissions.problems(valid.copy(reviewAt = now.minusSeconds(1)), now))
        assertTrue(
            PermissionProblem.REVIEW_NOT_AFTER_GIVEN in Permissions.problems(valid.copy(reviewAt = now.minus(Duration.ofDays(2))), now),
        )
    }

    @Test
    fun `a no needs who and proof but no frequency or content`() {
        val no = valid.copy(status = PermissionStatus.NOT_ALLOWED, content = "", terms = RuleSet())
        assertTrue(Permissions.problems(no, now).isEmpty())
    }

    @Test
    fun `resume needs a valid record, the posting stage and membership`() {
        val valid = PermissionState.Valid(record())
        assertEquals(DestinationResume.NotPaused, DestinationRules.resume(false, valid, CommunityStage.POSTING, true))
        assertEquals(DestinationResume.Allowed, DestinationRules.resume(true, valid, CommunityStage.POSTING, true))
        assertEquals(
            DestinationResume.NeedsValidPermission,
            DestinationRules.resume(true, PermissionState.None, CommunityStage.POSTING, true),
        )
        assertEquals(
            DestinationResume.NeedsValidPermission,
            DestinationRules.resume(true, PermissionState.ReviewDue(record()), CommunityStage.POSTING, true),
        )
        assertEquals(DestinationResume.NeedsPostingStage, DestinationRules.resume(true, valid, CommunityStage.JOINED, true))
        assertEquals(DestinationResume.NotAMember, DestinationRules.resume(true, valid, CommunityStage.POSTING, false))
    }
}
