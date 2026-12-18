package autopost.pipeline

import autopost.core.data.DestinationRepository
import autopost.core.data.GroupLanguage
import autopost.core.data.PostTextRepository
import autopost.core.domain.ChannelReadError
import autopost.core.domain.GroupSampler
import autopost.core.domain.LanguageDecision
import autopost.core.domain.LanguageRules
import autopost.core.domain.LanguageSource
import autopost.core.domain.LanguageTotals
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Duration
import java.time.Instant

sealed interface LanguageCheckError {
    data object NoSuchGroup : LanguageCheckError

    /** Only a group the account is in can be read. */
    data object NotAMember : LanguageCheckError

    /** The account that owns the group is not signed in on this PC right now. */
    data object AccountOffline : LanguageCheckError

    /** Telegram said wait: nothing more is read for now (guardrail 3). */
    data class Wait(val seconds: Long) : LanguageCheckError

    data class ReadFailed(val reason: String) : LanguageCheckError

    data class DetectFailed(val error: HelperError) : LanguageCheckError

    data class NotALaunchLanguage(val language: String) : LanguageCheckError
}

/**
 * Decides each group's language (PLAN.md Sprint 7). The admin's word wins and needs no reading. Otherwise the last 200
 * messages are read through the account that is a member, detected on this PC, and only the totals are kept; the words
 * themselves are dropped as soon as the helper answers (CLAUDE.md guardrail 10). An unclear result asks the owner. A
 * detected language is checked again each month; the owner's or the admin's choice stands until they change it.
 */
class LanguageService(
    private val destinations: DestinationRepository,
    private val texts: PostTextRepository,
    private val helper: Helper,
    private val samplerFor: (accountId: Long) -> GroupSampler?,
    private val clock: Clock,
) {
    suspend fun check(communityId: Long, actor: String, force: Boolean = false): Outcome<GroupLanguage, LanguageCheckError> {
        val group = destinations.byId(communityId) ?: return Outcome.Err(LanguageCheckError.NoSuchGroup)
        val now = clock.instant()
        val saved = texts.language(communityId)
        val admin = adminLanguage(group.permission)
        return when {
            admin != null && saved?.source == LanguageSource.ADMIN && saved.language == admin -> Outcome.Ok(saved)
            admin != null -> Outcome.Ok(
                save(GroupLanguage(communityId, admin, LanguageSource.ADMIN, null, emptyList(), emptyMap(), 0, now), actor),
            )
            // The admin no longer names one language: the old admin language is read again.
            saved != null && !force && !needsReading(saved, now, adminGone = saved.source == LanguageSource.ADMIN) -> Outcome.Ok(saved)
            !group.isMember -> Outcome.Err(LanguageCheckError.NotAMember)
            else -> {
                val sampler = samplerFor(group.accountId) ?: return Outcome.Err(LanguageCheckError.AccountOffline)
                when (val t = sampleTotals(sampler, group.chatId)) {
                    is Outcome.Err -> t
                    is Outcome.Ok -> Outcome.Ok(save(afterReading(saved, decided(communityId, t.value, now)), actor))
                }
            }
        }
    }

    private fun needsReading(saved: GroupLanguage, now: Instant, adminGone: Boolean): Boolean = when (saved.source) {
        LanguageSource.OWNER -> false
        LanguageSource.ADMIN -> adminGone
        else -> LanguageRules.recheckDue(saved.checkedAt, now)
    }

    /** The owner's answer stands: a new reading only refreshes the totals behind it. */
    private fun afterReading(saved: GroupLanguage?, fresh: GroupLanguage): GroupLanguage = if (saved?.source == LanguageSource.OWNER) {
        saved.copy(totals = fresh.totals, undetermined = fresh.undetermined, checkedAt = fresh.checkedAt)
    } else {
        fresh
    }

    private fun decided(communityId: Long, totals: LanguageTotals, now: Instant): GroupLanguage =
        when (val d = LanguageRules.decide(totals, adminLanguage = null)) {
            is LanguageDecision.Decided -> GroupLanguage(
                communityId,
                d.language,
                d.source,
                null,
                emptyList(),
                totals.totals,
                totals.undetermined,
                now,
            )
            is LanguageDecision.AskOwner -> GroupLanguage(
                communityId,
                null,
                null,
                d.reason.name,
                d.suggestions,
                totals.totals,
                totals.undetermined,
                now,
            )
        }

    /** The owner's answer. It stands until the owner changes it; the admin's word still wins over it. */
    fun setByOwner(communityId: Long, language: String, actor: String): Outcome<GroupLanguage, LanguageCheckError> {
        if (LaunchLanguages.byCode(language) == null) return Outcome.Err(LanguageCheckError.NotALaunchLanguage(language))
        destinations.byId(communityId) ?: return Outcome.Err(LanguageCheckError.NoSuchGroup)
        val saved = texts.language(communityId)
        val value = GroupLanguage(
            communityId,
            language,
            LanguageSource.OWNER,
            null,
            emptyList(),
            saved?.totals.orEmpty(),
            saved?.undetermined ?: 0,
            clock.instant(),
        )
        return Outcome.Ok(save(value, actor))
    }

    /** Groups to check now: allowed groups with no language yet, or a detected one a month old. One read per group. */
    fun due(): List<Long> {
        val now = clock.instant()
        return destinations.list().filter { it.isMember && it.permission !is PermissionState.NotAllowed }.filter { d ->
            val saved = texts.language(d.id)
            saved == null ||
                needsReading(saved, now, adminGone = saved.source == LanguageSource.ADMIN && adminLanguage(d.permission) == null)
        }.map { it.id }
    }

    private suspend fun sampleTotals(sampler: GroupSampler, chatId: Long): Outcome<LanguageTotals, LanguageCheckError> {
        // The words live only inside this function: read, handed to the helper, and dropped.
        val words = when (val r = sampler.recentTexts(chatId, SAMPLE)) {
            is Outcome.Err -> return Outcome.Err(
                when (val e = r.error) {
                    is ChannelReadError.FloodWait -> LanguageCheckError.Wait(e.seconds)
                    is ChannelReadError.Failed -> LanguageCheckError.ReadFailed(e.reason)
                },
            )
            is Outcome.Ok -> r.value
        }
        val args = buildJsonObject { put("texts", JsonArray(words.map(::JsonPrimitive))) }
        return when (val answer = helper.call("detect_languages", args, TIMEOUT)) {
            is Outcome.Err -> Outcome.Err(LanguageCheckError.DetectFailed(answer.error))
            is Outcome.Ok -> totalsOf(answer.value)?.let { Outcome.Ok(it) }
                ?: Outcome.Err(LanguageCheckError.DetectFailed(HelperError.Failed("bad_reply", "detect_languages sent no totals")))
        }
    }

    private fun totalsOf(reply: JsonObject): LanguageTotals? = runCatching {
        val totals = reply.getValue("totals").jsonObject.mapValues { it.value.jsonPrimitive.int }
        LanguageTotals(totals, reply.getValue("undetermined").jsonPrimitive.int)
    }.getOrNull()

    private fun save(value: GroupLanguage, actor: String): GroupLanguage {
        texts.saveLanguage(value, actor)
        return value
    }

    /** The admin named exactly one language in the permission record: that is the group's language. */
    private fun adminLanguage(permission: PermissionState): String? = when (permission) {
        is PermissionState.Valid -> permission.record.terms.languages?.singleOrNull()
        is PermissionState.ReviewDue -> permission.record.terms.languages?.singleOrNull()
        else -> null
    }?.takeIf { LaunchLanguages.byCode(it) != null }

    private companion object {
        const val SAMPLE = 200
        val TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}
