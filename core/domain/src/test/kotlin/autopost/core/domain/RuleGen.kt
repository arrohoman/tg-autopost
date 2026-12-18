package autopost.core.domain

import java.time.DayOfWeek
import kotlin.random.Random

/** Random rule sets for the property tests. Every field may be missing. */
internal class RuleGen(seed: Int) {
    val random = Random(seed)

    private fun <T> maybe(make: () -> T): T? = if (random.nextInt(3) == 0) null else make()

    private fun <T> subset(all: List<T>): Set<T> = all.filter { random.nextBoolean() }.toSet()

    fun hours(): DailyHours {
        val parts = List(random.nextInt(1, 3)) {
            val start = random.nextInt(0, DailyHours.MINUTES_PER_DAY)
            DailyHours.fromMinutes(start, random.nextInt(start, DailyHours.MINUTES_PER_DAY + 1))
        }
        return DailyHours.union(*parts.toTypedArray())
    }

    fun ruleSet(): RuleSet = RuleSet(
        maxPostsPerDay = maybe { random.nextInt(0, 6) },
        maxPostsPerWeek = maybe { random.nextInt(0, 30) },
        minGapHours = maybe { random.nextInt(0, 72) },
        postTypes = maybe { subset(PostType.entries) },
        hours = maybe { hours() },
        days = maybe { subset(DayOfWeek.entries) },
        languages = maybe { subset(listOf("en", "bn", "hi", "ur", "ar", "es")) },
        productTypes = maybe { subset(ProductType.entries) },
        linksAllowed = maybe { random.nextBoolean() },
        approvalMode = maybe { ApprovalMode.entries.random(random) },
        postingMode = maybe { PostingMode.entries.random(random) },
        typingStatus = maybe { random.nextBoolean() },
    )
}
