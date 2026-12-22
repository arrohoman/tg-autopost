package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.data.db.Community
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.CommunityStages
import autopost.core.domain.Defaults
import autopost.core.domain.DestinationPauseReason
import autopost.core.domain.DestinationPauses
import autopost.core.domain.DestinationResume
import autopost.core.domain.DestinationRules
import autopost.core.domain.DestinationSnapshot
import autopost.core.domain.EffectiveRules
import autopost.core.domain.JoinedChat
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionProblem
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionState
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Permissions
import autopost.core.domain.RuleCodec
import autopost.core.domain.RuleField
import autopost.core.domain.RuleSet
import autopost.core.domain.RulesEngine
import autopost.core.domain.RulesToSave
import autopost.core.domain.StageMove
import autopost.core.domain.getOrNull
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

data class DestinationPause(val reason: DestinationPauseReason, val since: Instant)

/** One destination as the Communities screen shows it. */
data class DestinationView(
    val id: Long,
    val accountId: Long,
    val chatId: Long,
    val title: String,
    val username: String?,
    val kind: CommunityKind,
    val stage: CommunityStage,
    val timeZone: ZoneId,
    val dryRun: Boolean,
    val pause: DestinationPause?,
    val isMember: Boolean,
    val permission: PermissionState,
    val presetName: String?,
)

/** Everything the Rules tab needs. */
data class DestinationRulesView(
    val own: RuleSet,
    val preset: RuleSet?,
    val adminTerms: RuleSet?,
    val locked: Set<RuleField>,
    val effective: EffectiveRules,
)

/** What a new destination starts with: its rules, copied in, and its time zone. */
data class NewDestinationDefaults(val rules: RuleSet, val zone: ZoneId)

data class SyncReport(
    val added: Int = 0,
    val updated: Int = 0,
    val moved: Int = 0,
    val notAMember: Int = 0,
    /** Chats already kept for another account. They stay with that account (guardrail 4). */
    val ownedByOtherAccount: Int = 0,
)

sealed interface PermissionSaveError {
    data class Invalid(val problems: Set<PermissionProblem>) : PermissionSaveError

    data object NotFound : PermissionSaveError
}

/**
 * Destinations, their permission records, stages, pauses and rules. Every change is written with its audit row in one
 * transaction (CLAUDE.md), and every call runs under [DbLock]. A new destination starts paused and in dry run, waiting
 * for a permission record (guardrails 1 and 12).
 */
@Suppress("TooManyFunctions") // One function per action on a destination.
class DestinationRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.destinationQueries

    /**
     * Brings an account's communities in line with the chats Telegram reports. New chats start joined, paused and in
     * dry run with the [defaults] rules copied as their own. A chat kept for another account stays with it. With [complete]
     * (the whole chat list was read) this account's chats that are missing are marked as left and paused.
     */
    fun sync(accountId: Long, chats: List<JoinedChat>, complete: Boolean, defaults: NewDestinationDefaults, actor: String): SyncReport =
        DbLock.run {
            db.transactionWithResult {
                var report = SyncReport()
                val now = now()
                val upgraded = chats.filter { it.upgradedToChatId != null }
                for (old in upgraded) report = report.copy(moved = report.moved + moveUpgraded(old, chats, actor))
                val seen = mutableSetOf<Long>()
                for (chat in chats.filter { it.upgradedToChatId == null }) {
                    seen += chat.chatId
                    val existing = db.communityQueries.selectByChatId(chat.chatId).executeAsOneOrNull()
                    report = when {
                        existing == null -> {
                            add(accountId, chat, defaults, actor)
                            report.copy(added = report.added + 1)
                        }
                        existing.account_id != accountId -> report.copy(ownedByOtherAccount = report.ownedByOtherAccount + 1)
                        else -> {
                            q.setMembership(existing.id, 1, now)
                            val changed =
                                existing.title != chat.title || existing.username != chat.username || existing.kind != chat.kind.name
                            if (changed) db.communityQueries.updateInfo(chat.title, chat.username, chat.kind.name, now, existing.id)
                            if (changed) report.copy(updated = report.updated + 1) else report
                        }
                    }
                }
                if (complete) {
                    val missing = db.communityQueries.selectByAccount(accountId).executeAsList().filter { it.chat_id !in seen }
                    missing.forEach { markLeft(it, actor) }
                    report = report.copy(notAMember = report.notAMember + missing.size)
                }
                audit.append(actor, "communities.synced", "account:$accountId", report.toString())
                report
            }
        }

    /**
     * Runs a group of short reads in one transaction, so one database connection serves them all (outside a transaction
     * each read opens its own). Use it for reads over every group; keep it short, since it holds the database meanwhile.
     */
    fun <T> batch(block: () -> T): T = DbLock.run { db.transactionWithResult { block() } }

    /** Every group, with its pause, membership and permission. Read in one transaction so one connection serves it all. */
    fun list(accountId: Long? = null): List<DestinationView> = DbLock.run {
        db.transactionWithResult {
            val rows =
                accountId?.let { db.communityQueries.selectByAccount(it).executeAsList() }
                    ?: db.communityQueries.selectAll().executeAsList()
            rows.map { view(it) }
        }
    }

    fun byId(id: Long): DestinationView? = DbLock.run { db.communityQueries.selectById(id).executeAsOneOrNull()?.let { view(it) } }

    fun latestPermission(id: Long): PermissionRecord? = DbLock.run { latestRecord(id) }

    /**
     * Saves a new version of the permission record, with the admin's word as its terms. A "yes" moves the destination to
     * posting (it stays paused until a person resumes it); a "no" moves it to not allowed and pauses it.
     */
    fun recordPermission(id: Long, record: PermissionRecord, actor: String): Outcome<Unit, PermissionSaveError> = DbLock.run {
        val problems = Permissions.problems(record, clock.instant())
        if (problems.isNotEmpty()) return@run Outcome.Err(PermissionSaveError.Invalid(problems))
        val row = db.communityQueries.selectById(id).executeAsOneOrNull() ?: return@run Outcome.Err(PermissionSaveError.NotFound)
        db.transaction {
            val version = (db.permissionQueries.latestForCommunity(id).executeAsOneOrNull()?.version ?: 0L) + 1
            db.permissionQueries.insert(
                id, version, record.status.name, record.grantedBy.trim(), record.grantedAt.toEpochMilli(), record.proof.trim(),
                frequencyText(record.terms), record.content.trim(), record.reviewAt.toEpochMilli(), now(),
            )
            val permissionId = db.permissionQueries.lastInsertedId().executeAsOne()
            RuleCodec.encode(record.terms).forEach { (key, value) -> q.addTerm(permissionId, key, value) }
            audit.append(actor, "permission.recorded", "community:$id", "version $version ${record.status}")
            val stage = CommunityStage.valueOf(row.stage)
            val target = if (record.status == PermissionStatus.ALLOWED) CommunityStage.POSTING else CommunityStage.NOT_ALLOWED
            if (stage != target && CommunityStages.move(stage, target, record.status == PermissionStatus.ALLOWED) == StageMove.Allowed) {
                setStageInside(id, stage, target, actor)
            }
            if (record.status == PermissionStatus.NOT_ALLOWED) pauseInside(id, DestinationPauseReason.NOT_ALLOWED, actor)
        }
        Outcome.Ok(Unit)
    }

    /** Moves a destination to another stage, only along the stage table, and to posting only with a valid record. */
    fun setStage(id: Long, to: CommunityStage, actor: String): StageMove = DbLock.run {
        val row = db.communityQueries.selectById(id).executeAsOneOrNull() ?: return@run StageMove.NotInTable
        val from = CommunityStage.valueOf(row.stage)
        if (from == to) return@run StageMove.Allowed
        val valid = Permissions.state(latestRecord(id), clock.instant()) is PermissionState.Valid
        val move = CommunityStages.move(from, to, valid)
        if (move == StageMove.Allowed) db.transaction { setStageInside(id, from, to, actor) }
        move
    }

    fun pause(id: Long, actor: String): Unit = DbLock.run { db.transaction { pauseInside(id, DestinationPauseReason.OWNER, actor) } }

    /** Only a person resumes, and only with a valid permission record, at the posting stage, while still a member. */
    fun resume(id: Long, actor: String): DestinationResume = DbLock.run {
        val view = db.communityQueries.selectById(id).executeAsOneOrNull()?.let { view(it) } ?: return@run DestinationResume.NotPaused
        val decision = DestinationRules.resume(view.pause != null, view.permission, view.stage, view.isMember)
        if (decision == DestinationResume.Allowed) {
            db.transaction {
                q.resume(id)
                audit.append(actor, "destination.resumed", "community:$id")
            }
        }
        decision
    }

    /** Pauses every destination whose permission is past its review date. Returns how many it paused. */
    fun pauseReviewsDue(actor: String): Int = DbLock.run {
        val now = clock.instant()
        db.transactionWithResult {
            db.communityQueries.selectAll().executeAsList()
                .filter { Permissions.state(latestRecord(it.id), now) is PermissionState.ReviewDue }
                .filter { pauseOf(it.id)?.reason != DestinationPauseReason.REVIEW_DUE }
                .onEach { pauseInside(it.id, DestinationPauseReason.REVIEW_DUE, actor) }
                .size
        }
    }

    fun rules(id: Long): DestinationRulesView? = DbLock.run {
        if (db.communityQueries.selectById(id).executeAsOneOrNull() == null) return@run null
        val own = decodeRows(db.ruleQueries.forCommunity(id).executeAsList().associate { it.rule_key to it.rule_value })
        val presetName = q.presetFor(id).executeAsOneOrNull()
        val preset = presetName?.let { presetRules(it) }
        val admin = latestRecord(id)?.takeIf { it.status == PermissionStatus.ALLOWED }?.terms
        DestinationRulesView(
            own = own,
            preset = preset,
            adminTerms = admin,
            locked = RulesEngine.lockedFields(admin),
            effective = RulesEngine.resolve(RulesEngine.chosen(Defaults.NEW_DESTINATION_RULES, preset, own), admin),
        )
    }

    /**
     * Saves the destination's own values. A value above a ceiling is saved as the ceiling, and a field the admin's word
     * decides is not saved; the result says which.
     */
    fun saveOwnRules(id: Long, own: RuleSet, actor: String): RulesToSave? = DbLock.run {
        if (db.communityQueries.selectById(id).executeAsOneOrNull() == null) return@run null
        val admin = latestRecord(id)?.takeIf { it.status == PermissionStatus.ALLOWED }?.terms
        val toSave = RulesEngine.toSave(own, admin)
        db.transaction {
            writeOwnRules(id, toSave.rules)
            audit.append(
                actor,
                "rules.saved",
                "community:$id",
                "fields ${toSave.rules.fields.map {
                    it.key
                }.sorted()}; changed ${toSave.changes}",
            )
        }
        toSave
    }

    /**
     * Switches a destination live or back to dry run (guardrail 12). Who may do it (the owner) and whether this build may
     * send for real are checked by the caller; here the change and its audit row are one transaction.
     */
    fun setLive(id: Long, live: Boolean, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            if (db.communityQueries.selectById(id).executeAsOneOrNull() == null) return@transactionWithResult false
            db.communityQueries.setDryRun(if (live) 0 else 1, now(), id)
            audit.append(actor, if (live) "destination.live" else "destination.dry_run", "community:$id")
            true
        }
    }

    fun setTimeZone(id: Long, zone: ZoneId, actor: String): Unit = DbLock.run {
        db.transaction {
            db.communityQueries.setTimeZone(zone.id, now(), id)
            audit.append(actor, "destination.time_zone", "community:$id", zone.id)
        }
    }

    fun presets(): Map<String, RuleSet> = DbLock.run { q.presets().executeAsList().associateWith { presetRules(it) } }

    /** Creates or replaces a preset. Values above a ceiling are saved as the ceiling, as for a destination. */
    fun savePreset(name: String, rules: RuleSet, actor: String): RulesToSave = DbLock.run {
        val toSave = RulesEngine.toSave(rules, adminTerms = null)
        db.transaction {
            q.addPreset(name.trim(), now())
            db.ruleQueries.deleteForPreset(name.trim())
            RuleCodec.encode(toSave.rules).forEach { (key, value) -> db.ruleQueries.insert(null, name.trim(), key, value, 0, now()) }
            audit.append(actor, "preset.saved", "preset:${name.trim()}", toSave.changes.toString())
        }
        toSave
    }

    /** Uses a preset for a destination (null: none). With [clearOwn] the destination's own values go, so the preset shows through. */
    fun usePreset(id: Long, name: String?, clearOwn: Boolean, actor: String): Unit = DbLock.run {
        db.transaction {
            if (name == null) q.clearPreset(id) else q.setPreset(id, name)
            if (clearOwn) db.ruleQueries.deleteForCommunity(id)
            audit.append(actor, "preset.used", "community:$id", "${name ?: "(none)"}; own values cleared: $clearOwn")
        }
    }

    /** What the planner's gate looks at (Sprint 10). The account's state comes from the caller. */
    fun snapshot(id: Long, accountSignedIn: Boolean, accountPaused: Boolean): DestinationSnapshot? = DbLock.run {
        val view = db.communityQueries.selectById(id).executeAsOneOrNull()?.let { view(it) } ?: return@run null
        DestinationSnapshot(
            stage = view.stage,
            paused = view.pause != null,
            permission = latestRecord(id),
            accountSignedIn = accountSignedIn,
            accountPaused = accountPaused,
            rules = checkNotNull(rules(id)).effective,
        )
    }

    /**
     * A group a person just joined from Find groups: it becomes the joining account's destination at the Joined stage,
     * paused until a permission record is on file (guardrail 1). A group another account already keeps never moves to
     * this one (guardrail 4): false.
     */
    fun addJoined(accountId: Long, chat: JoinedChat, defaults: NewDestinationDefaults, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            val existing = db.communityQueries.selectByChatId(chat.chatId).executeAsOneOrNull()
            when {
                existing == null -> add(accountId, chat, defaults, actor).let { true }
                existing.account_id != accountId -> false
                else -> q.setMembership(existing.id, 1, now()).let { true }
            }
        }
    }

    /** The account that keeps [chatId], if any account does. */
    fun ownerOf(chatId: Long): Long? = DbLock.run { db.communityQueries.selectByChatId(chatId).executeAsOneOrNull()?.account_id }

    private fun add(accountId: Long, chat: JoinedChat, defaults: NewDestinationDefaults, actor: String) {
        val now = now()
        db.communityQueries.insert(accountId, chat.chatId, chat.title, chat.username, chat.kind.name, defaults.zone.id, now, now)
        val id = db.communityQueries.lastInsertedId().executeAsOne()
        db.communityQueries.setStage(CommunityStage.JOINED.name, now, id)
        q.setMembership(id, 1, now)
        q.pause(id, DestinationPauseReason.AWAITING_PERMISSION.name, now)
        writeOwnRules(id, defaults.rules)
        audit.append(actor, "community.added", "community:$id", "account:$accountId ${chat.kind}")
    }

    /** A basic group upgraded to a supergroup: its record, permission and rules move to the new chat. */
    private fun moveUpgraded(old: JoinedChat, chats: List<JoinedChat>, actor: String): Int {
        val newChatId = old.upgradedToChatId ?: return 0
        val record = db.communityQueries.selectByChatId(old.chatId).executeAsOneOrNull() ?: return 0
        if (db.communityQueries.selectByChatId(newChatId).executeAsOneOrNull() != null) return 0
        val kind = chats.firstOrNull { it.chatId == newChatId }?.kind ?: CommunityKind.SUPERGROUP
        db.communityQueries.moveChat(newChatId, kind.name, now(), record.id)
        audit.append(actor, "community.upgraded", "community:${record.id}", "chat moved to the upgraded supergroup")
        return 1
    }

    private fun markLeft(row: Community, actor: String) {
        q.setMembership(row.id, 0, now())
        pauseInside(row.id, DestinationPauseReason.NOT_A_MEMBER, actor)
    }

    private fun setStageInside(id: Long, from: CommunityStage, to: CommunityStage, actor: String) {
        db.communityQueries.setStage(to.name, now(), id)
        audit.append(actor, "destination.stage", "community:$id", "from $from to $to")
    }

    /** A pause keeps its reason unless a more serious one arrives. */
    private fun pauseInside(id: Long, reason: DestinationPauseReason, actor: String) {
        val current = pauseOf(id)
        if (current != null && DestinationPauses.after(current.reason, reason) == current.reason) return
        q.pause(id, reason.name, now())
        audit.append(actor, "destination.paused", "community:$id", reason.name)
    }

    private fun pauseOf(id: Long): DestinationPause? = q.pauseFor(id).executeAsOneOrNull()?.let {
        DestinationPause(DestinationPauseReason.valueOf(it.reason), Instant.ofEpochMilli(it.paused_at_ms))
    }

    private fun writeOwnRules(id: Long, rules: RuleSet) {
        db.ruleQueries.deleteForCommunity(id)
        RuleCodec.encode(rules).forEach { (key, value) -> db.ruleQueries.insert(id, null, key, value, 0, now()) }
    }

    private fun presetRules(name: String): RuleSet =
        decodeRows(db.ruleQueries.forPreset(name).executeAsList().associate { it.rule_key to it.rule_value })

    // A value this build cannot read is left out, so the field falls back to the stricter default instead of failing.
    private fun decodeRows(rows: Map<String, String>): RuleSet =
        rows.entries.fold(RuleSet()) { acc, (k, v) -> acc.overlay(RuleCodec.decode(mapOf(k to v)).getOrNull() ?: RuleSet()) }

    private fun latestRecord(id: Long): PermissionRecord? = db.permissionQueries.latestForCommunity(id).executeAsOneOrNull()?.let { p ->
        PermissionRecord(
            status = PermissionStatus.valueOf(p.status),
            grantedBy = p.granted_by,
            grantedAt = Instant.ofEpochMilli(p.granted_at_ms),
            proof = p.proof,
            content = p.content,
            reviewAt = Instant.ofEpochMilli(p.review_at_ms),
            terms = decodeRows(q.termsFor(p.id).executeAsList().associate { it.rule_key to it.rule_value }),
        )
    }

    private fun view(row: Community): DestinationView = DestinationView(
        id = row.id,
        accountId = row.account_id,
        chatId = row.chat_id,
        title = row.title,
        username = row.username,
        kind = CommunityKind.valueOf(row.kind),
        stage = CommunityStage.valueOf(row.stage),
        timeZone = ZoneId.of(row.time_zone),
        dryRun = row.dry_run == 1L,
        pause = pauseOf(row.id),
        isMember = (q.membershipFor(row.id).executeAsOneOrNull() ?: 1L) == 1L,
        permission = Permissions.state(latestRecord(row.id), clock.instant()),
        presetName = q.presetFor(row.id).executeAsOneOrNull(),
    )

    private fun frequencyText(terms: RuleSet): String =
        listOfNotNull(terms.maxPostsPerDay?.let { "$it a day" }, terms.maxPostsPerWeek?.let { "$it a week" }).joinToString(", ")

    private fun now(): Long = clock.instant().toEpochMilli()
}
