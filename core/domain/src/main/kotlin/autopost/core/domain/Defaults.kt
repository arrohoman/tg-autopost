package autopost.core.domain

import java.time.DayOfWeek
import java.time.LocalTime

/**
 * First-run values confirmed by the owner (PLAN.md "Starting values", 2026-12-18). Each is editable by the owner in
 * Settings (Sprint 8) and a change applies to new destinations and new posts from then on, always within the ceilings.
 */
object Defaults {
    /**
     * New destination: 1 post a day, 4 a week, a 24-hour gap, 10:00 to 21:00 in the destination's own time zone, every
     * day, both post types, links off, every post approved by a person, sent by the app, no typing status. Copied into
     * a destination when it is created, so changing the defaults later does not change existing destinations.
     */
    val NEW_DESTINATION_RULES: RuleSet = RuleSet(
        maxPostsPerDay = 1,
        maxPostsPerWeek = 4,
        minGapHours = 24,
        postTypes = PostType.entries.toSet(),
        hours = DailyHours.between(LocalTime.of(10, 0), LocalTime.of(21, 0)),
        days = DayOfWeek.entries.toSet(),
        languages = null,
        productTypes = ProductType.entries.toSet(),
        linksAllowed = false,
        approvalMode = ApprovalMode.EVERY_POST,
        postingMode = PostingMode.AUTOMATIC,
        typingStatus = false,
    )

    /** A price change of this much or more, either way, holds the product until a person confirms it (Sprint 5). */
    const val PRICE_JUMP_PERCENT: Int = 30

    /** Joins per account per day (Sprint 12, CLAUDE.md guardrail 5). */
    const val JOINS_PER_DAY: Int = 5

    /** A permission record is due for review this many days after it was given, unless the owner picks a date. */
    const val PERMISSION_REVIEW_DAYS: Long = 90
}
