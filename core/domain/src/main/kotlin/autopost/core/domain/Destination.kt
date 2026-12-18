package autopost.core.domain

import autopost.core.domain.kit.Ceiling
import autopost.core.domain.kit.StateMachine
import autopost.core.domain.kit.Strictness
import java.time.Duration
import java.time.Instant

/** Where a community stands with us (PLAN.md Sprint 4). */
enum class CommunityStage {
    FOUND,
    JOINED,
    PERMISSION_ASKED,
    POSTING,
    RULES_BAN_ADS,
    NOT_ALLOWED,
    NO_REPLY,
}

sealed interface StageMove {
    data object Allowed : StageMove

    data object NotInTable : StageMove

    /** Posting needs a valid permission record (CLAUDE.md guardrail 1). */
    data object NeedsPermission : StageMove
}

/**
 * The community stage machine. A community reaches POSTING only with a valid permission record, joining never makes
 * a group a target, and after a "no" the app never asks again (only the admin can change it, by a new record).
 */
object CommunityStages {
    val machine: StateMachine<CommunityStage> = StateMachine.table(CommunityStage.entries) {
        allow(CommunityStage.FOUND, CommunityStage.JOINED, because = "a person joined it, one press (guardrail 5)")
        allow(CommunityStage.FOUND, CommunityStage.RULES_BAN_ADS, CommunityStage.NOT_ALLOWED, because = "its rules or admin say no ads")
        allow(CommunityStage.JOINED, CommunityStage.PERMISSION_ASKED, because = "a person asked the admin")
        allow(CommunityStage.JOINED, CommunityStage.POSTING, because = "a valid permission record is on file (guardrail 1)")
        allow(CommunityStage.JOINED, CommunityStage.RULES_BAN_ADS, CommunityStage.NOT_ALLOWED, because = "its rules or admin say no ads")
        allow(CommunityStage.PERMISSION_ASKED, CommunityStage.POSTING, because = "the admin agreed and the record is on file (guardrail 1)")
        allow(CommunityStage.PERMISSION_ASKED, CommunityStage.NO_REPLY, because = "no answer to the request")
        allow(CommunityStage.PERMISSION_ASKED, CommunityStage.NOT_ALLOWED, CommunityStage.RULES_BAN_ADS, because = "the admin said no")
        // The one follow-up (guardrail 5) goes back to "asked".
        allow(CommunityStage.NO_REPLY, CommunityStage.PERMISSION_ASKED, because = "the one follow-up after 7 days (guardrail 5)")
        allow(CommunityStage.NO_REPLY, CommunityStage.POSTING, because = "the admin agreed late and the record is on file")
        allow(CommunityStage.NO_REPLY, CommunityStage.NOT_ALLOWED, because = "the admin said no")
        allow(CommunityStage.POSTING, CommunityStage.PERMISSION_ASKED, because = "the permission is being renewed")
        allow(CommunityStage.POSTING, CommunityStage.RULES_BAN_ADS, CommunityStage.NOT_ALLOWED, because = "the admin withdrew permission")
        // The admin may grant an exception to "no ads", in writing.
        allow(CommunityStage.RULES_BAN_ADS, CommunityStage.PERMISSION_ASKED, because = "a person asks for an exception")
        allow(CommunityStage.RULES_BAN_ADS, CommunityStage.POSTING, because = "the admin granted an exception in writing")
        allow(CommunityStage.RULES_BAN_ADS, CommunityStage.NOT_ALLOWED, because = "the admin said no")
        // Never asked again; only a new record from the admin moves it.
        allow(CommunityStage.NOT_ALLOWED, CommunityStage.POSTING, because = "the admin changed their mind, by a new record")
    }

    val allowed: Map<CommunityStage, Set<CommunityStage>> = machine.allowed

    fun move(from: CommunityStage, to: CommunityStage, hasValidPermission: Boolean): StageMove = when {
        !machine.canMove(from, to) -> StageMove.NotInTable
        to == CommunityStage.POSTING && !hasValidPermission -> StageMove.NeedsPermission
        else -> StageMove.Allowed
    }
}

enum class PermissionStatus { ALLOWED, NOT_ALLOWED }

/**
 * Who agreed, when, the proof, how often and what content (in [terms] and [content]), and when to check again
 * (guardrail 1). [terms] is the admin's word: its fields lock the matching Rules tab fields.
 */
data class PermissionRecord(
    val status: PermissionStatus,
    val grantedBy: String,
    val grantedAt: Instant,
    val proof: String,
    val content: String,
    val reviewAt: Instant,
    val terms: RuleSet,
)

sealed interface PermissionState {
    data object None : PermissionState

    data class Valid(val record: PermissionRecord) : PermissionState

    /** The review date has passed: the destination is paused until a new record is saved. */
    data class ReviewDue(val record: PermissionRecord) : PermissionState

    data class NotAllowed(val record: PermissionRecord) : PermissionState
}

enum class PermissionProblem {
    MISSING_WHO,
    MISSING_PROOF,
    MISSING_CONTENT,
    MISSING_FREQUENCY,
    GIVEN_IN_FUTURE,
    REVIEW_NOT_AFTER_GIVEN,
    REVIEW_ALREADY_DUE,
    REVIEW_TOO_FAR,
}

object Permissions {
    /** A "yes" is checked again at least once a year. */
    val MAX_REVIEW: Duration = Duration.ofDays(366)

    fun state(record: PermissionRecord?, now: Instant): PermissionState = when {
        record == null -> PermissionState.None
        record.status == PermissionStatus.NOT_ALLOWED -> PermissionState.NotAllowed(record)
        !record.reviewAt.isAfter(now) -> PermissionState.ReviewDue(record)
        else -> PermissionState.Valid(record)
    }

    /** What is missing or wrong in a new record. Empty means it can be saved. */
    fun problems(record: PermissionRecord, now: Instant): Set<PermissionProblem> = buildSet {
        if (record.grantedBy.isBlank()) add(PermissionProblem.MISSING_WHO)
        if (record.proof.isBlank()) add(PermissionProblem.MISSING_PROOF)
        if (record.grantedAt.isAfter(now)) add(PermissionProblem.GIVEN_IN_FUTURE)
        if (!record.reviewAt.isAfter(record.grantedAt)) add(PermissionProblem.REVIEW_NOT_AFTER_GIVEN)
        if (record.status == PermissionStatus.ALLOWED) {
            if (record.content.isBlank()) add(PermissionProblem.MISSING_CONTENT)
            if (record.terms.maxPostsPerDay == null && record.terms.maxPostsPerWeek == null) add(PermissionProblem.MISSING_FREQUENCY)
            if (!record.reviewAt.isAfter(now)) add(PermissionProblem.REVIEW_ALREADY_DUE)
            if (Duration.between(record.grantedAt, record.reviewAt) > MAX_REVIEW) add(PermissionProblem.REVIEW_TOO_FAR)
        }
    }
}

/** Why a destination is paused. A new destination starts paused, waiting for a permission record. */
enum class DestinationPauseReason {
    AWAITING_PERMISSION,
    OWNER,
    REVIEW_DUE,
    NOT_ALLOWED,
    NOT_A_MEMBER,
}

/**
 * How a destination's pause reason changes when another pause arrives, on the kit's strictest-wins ranking: a more
 * serious reason replaces a weaker one, never the other way, and on equal strength the reason in place stays.
 * Strongest first: not allowed, not a member, review due, paused by the owner, waiting for permission.
 */
object DestinationPauses {
    private val ranking = Strictness.rankedAll(
        DestinationPauseReason.entries,
        listOf(
            setOf(DestinationPauseReason.NOT_ALLOWED),
            setOf(DestinationPauseReason.NOT_A_MEMBER),
            setOf(DestinationPauseReason.REVIEW_DUE),
            setOf(DestinationPauseReason.OWNER),
            setOf(DestinationPauseReason.AWAITING_PERMISSION),
        ),
    )

    /** The reason a destination is paused for after [requested] arrives (null [current] = running). */
    fun after(current: DestinationPauseReason?, requested: DestinationPauseReason): DestinationPauseReason =
        checkNotNull(Ceiling.merge(current, requested, ranking))
}

sealed interface DestinationResume {
    data object Allowed : DestinationResume

    data object NotPaused : DestinationResume

    /** No record, a "no", or a record past its review date. */
    data object NeedsValidPermission : DestinationResume

    data object NeedsPostingStage : DestinationResume

    data object NotAMember : DestinationResume
}

object DestinationRules {
    /** Only a person resumes a destination, and only with a valid permission record (guardrail 1). */
    fun resume(paused: Boolean, permission: PermissionState, stage: CommunityStage, isMember: Boolean): DestinationResume = when {
        !paused -> DestinationResume.NotPaused
        permission !is PermissionState.Valid -> DestinationResume.NeedsValidPermission
        stage != CommunityStage.POSTING -> DestinationResume.NeedsPostingStage
        !isMember -> DestinationResume.NotAMember
        else -> DestinationResume.Allowed
    }
}

/** Why the planner must not plan a post for a destination. */
enum class BlockReason {
    NO_PERMISSION_RECORD,
    PERMISSION_NOT_ALLOWED,
    PERMISSION_REVIEW_DUE,
    DESTINATION_PAUSED,
    STAGE_NOT_POSTING,
    ACCOUNT_NOT_SIGNED_IN,
    ACCOUNT_PAUSED,
    RULES_ALLOW_NOTHING,
}

/** Everything the gate looks at for one destination. */
data class DestinationSnapshot(
    val stage: CommunityStage,
    val paused: Boolean,
    val permission: PermissionRecord?,
    val accountSignedIn: Boolean,
    val accountPaused: Boolean,
    val rules: EffectiveRules,
)

sealed interface PlanningDecision {
    data object Eligible : PlanningDecision

    data class Blocked(val reasons: Set<BlockReason>) : PlanningDecision
}

/** The planner (Sprint 10) plans a destination only when this says so. No permission record, no posting (guardrail 1). */
object PlanningGate {
    fun check(destination: DestinationSnapshot, now: Instant): PlanningDecision {
        val reasons = buildSet {
            when (Permissions.state(destination.permission, now)) {
                PermissionState.None -> add(BlockReason.NO_PERMISSION_RECORD)
                is PermissionState.NotAllowed -> add(BlockReason.PERMISSION_NOT_ALLOWED)
                is PermissionState.ReviewDue -> add(BlockReason.PERMISSION_REVIEW_DUE)
                is PermissionState.Valid -> Unit
            }
            if (destination.paused) add(BlockReason.DESTINATION_PAUSED)
            if (destination.stage != CommunityStage.POSTING) add(BlockReason.STAGE_NOT_POSTING)
            if (!destination.accountSignedIn) add(BlockReason.ACCOUNT_NOT_SIGNED_IN)
            if (destination.accountPaused) add(BlockReason.ACCOUNT_PAUSED)
            if (destination.rules.allowsNothing()) add(BlockReason.RULES_ALLOW_NOTHING)
        }
        return if (reasons.isEmpty()) PlanningDecision.Eligible else PlanningDecision.Blocked(reasons)
    }
}

/** Kinds of Telegram community the app keeps. */
enum class CommunityKind { BASIC_GROUP, SUPERGROUP, CHANNEL }

/**
 * A group or channel an account is a member of, as Telegram reports it. [upgradedToChatId] is set for a basic group
 * that was upgraded to a supergroup: its record moves to the new chat (PLAN.md Sprint 4).
 */
data class JoinedChat(
    val chatId: Long,
    val title: String,
    val username: String?,
    val kind: CommunityKind,
    val upgradedToChatId: Long? = null,
)
