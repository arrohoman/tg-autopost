package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.Action
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.Person
import autopost.core.domain.PinProblem
import autopost.core.domain.PinRules
import autopost.core.domain.ProductType
import autopost.core.domain.Role
import autopost.core.domain.WorkScope
import autopost.core.secrets.PinHash
import autopost.core.secrets.PinHasher
import java.time.Clock
import java.time.Instant
import autopost.core.data.db.Team_member as MemberRow

/** One person on the team, as the Settings screen shows them. Never their PIN. */
data class TeamMember(
    val id: Long,
    val name: String,
    val role: Role,
    val active: Boolean,
    val hasPin: Boolean,
    val scope: WorkScope,
    val createdAt: Instant,
) {
    fun asPerson(): Person = Person(Person.memberId(id), name, role, scope)
}

sealed interface TeamChange {
    data class Done(val member: TeamMember) : TeamChange

    data object NotFound : TeamChange

    /** There is one owner, the app PIN holder: nobody is added or moved to that role. */
    data object OneOwnerOnly : TeamChange

    /** Team members can be added only once the owner's own PIN is set, or anyone at the PC could open the app as the owner. */
    data object OwnerPinFirst : TeamChange

    data object NameNeeded : TeamChange

    data class BadPin(val problem: PinProblem) : TeamChange
}

/**
 * The owner's team (PLAN.md Sprint 8): each person has their own PIN on this PC, so the app opens as that person, shows
 * only what their role allows and logs every action under their name. Wrong PIN tries are counted per person.
 */
class TeamRepository(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    private val ownerPinSet: () -> Boolean,
    private val iterations: Int = PinHasher.ITERATIONS,
) {
    private val q get() = db.teamMemberQueries

    fun members(): List<TeamMember> = DbLock.run { q.all().executeAsList().map(::member) }

    fun member(id: Long): TeamMember? = DbLock.run { q.byId(id).executeAsOneOrNull()?.let(::member) }

    /** Active members who can unlock the app with their own PIN. */
    fun canUnlock(): List<TeamMember> = members().filter { it.active && it.hasPin }

    /** Adds a person with their own first PIN, typed by them into the dialog. Only the owner calls this. */
    fun add(name: String, role: Role, pin: CharArray, actor: String): TeamChange = DbLock.run {
        val clean = name.trim()
        when {
            role == Role.OWNER -> return TeamChange.OneOwnerOnly
            !ownerPinSet() -> return TeamChange.OwnerPinFirst
            clean.isEmpty() -> return TeamChange.NameNeeded
        }
        PinRules.validate(String(pin))?.let { return TeamChange.BadPin(it) }
        val hash = PinHasher.hash(pin, iterations)
        db.transactionWithResult {
            q.insert(clean.take(MAX_NAME), role.name, null, clock.millis())
            val id = q.lastInsertedId().executeAsOne()
            q.setPin(hash.hash, hash.salt, hash.iterations.toLong(), id)
            audit.append(actor, "team.added", Person.memberId(id), "${role.name} $clean")
            TeamChange.Done(member(q.byId(id).executeAsOne()))
        }
    }

    fun setRole(id: Long, role: Role, actor: String): TeamChange = change(id) { row ->
        if (role == Role.OWNER) return@change TeamChange.OneOwnerOnly
        q.setRole(role.name, id)
        audit.append(actor, "team.role", Person.memberId(id), "${row.role} to ${role.name}")
        null
    }

    fun setActive(id: Long, active: Boolean, actor: String): TeamChange = change(id) {
        q.setActive(if (active) 1 else 0, id)
        audit.append(actor, if (active) "team.activated" else "team.deactivated", Person.memberId(id))
        null
    }

    fun setScope(id: Long, scope: WorkScope, actor: String): TeamChange = change(id) {
        q.setScope(scope.languages?.sorted()?.joinToString(","), scope.productTypes?.map { it.name }?.sorted()?.joinToString(","), id)
        audit.append(
            actor,
            "team.scope",
            Person.memberId(id),
            "languages ${scope.languages ?: "all"}; types ${scope.productTypes ?: "all"}",
        )
        null
    }

    /** A new PIN for a member, typed by that person. The owner resets it when a member forgets theirs. */
    fun setPin(id: Long, pin: CharArray, actor: String): TeamChange {
        PinRules.validate(String(pin))?.let { return TeamChange.BadPin(it) }
        val hash = PinHasher.hash(pin, iterations)
        return change(id) {
            q.setPin(hash.hash, hash.salt, hash.iterations.toLong(), id)
            audit.append(actor, "team.pin_set", Person.memberId(id))
            null
        }
    }

    /** Opens the app as this member. A deactivated member, or one with no PIN, cannot unlock. */
    fun unlock(id: Long, pin: CharArray): UnlockResult = DbLock.run {
        val row = q.byId(id).executeAsOneOrNull()?.takeIf { it.active == 1L } ?: return UnlockResult.NoPinSet
        val stored = pinOf(row) ?: return UnlockResult.NoPinSet
        val now = clock.instant()
        val waitUntil = row.last_failure_at_ms?.let { PinRules.lockedUntil(row.failed_attempts.toInt(), Instant.ofEpochMilli(it)) }
        if (waitUntil != null && now < waitUntil) return UnlockResult.MustWait(waitUntil)
        val who = Person.memberId(id)
        return if (PinHasher.verify(pin, stored)) {
            db.transaction {
                q.resetFailures(id)
                audit.append(who, "app.unlocked", "app")
            }
            UnlockResult.Unlocked
        } else {
            val failures = row.failed_attempts.toInt() + 1
            db.transaction {
                q.recordFailure(now.toEpochMilli(), id)
                audit.append(who, "app.unlock_failed", "app", "wrong PIN, try $failures")
            }
            PinRules.lockedUntil(failures, now)?.let { UnlockResult.MustWait(it) }
                ?: UnlockResult.WrongPin(PinRules.FREE_ATTEMPTS - failures)
        }
    }

    // ---- the permission table's overrides

    fun overrides(): PermissionOverrides = DbLock.run {
        val rows = q.overrides().executeAsList().mapNotNull { r ->
            val action = Action.entries.firstOrNull { it.name == r.action }?.takeUnless { it.ownerOnly } ?: return@mapNotNull null
            Triple(r.subject, action, r.allowed == 1L)
        }
        val byRole = rows.filter { it.first.startsWith("role:") }.mapNotNull { (subject, action, allowed) ->
            Role.entries.firstOrNull { "role:${it.name}" == subject }?.takeUnless { it == Role.OWNER }?.let { Triple(it, action, allowed) }
        }.groupBy({ it.first }, { it.second to it.third }).mapValues { it.value.toMap() }
        val byPerson = rows.filter { it.first.startsWith("member:") }
            .groupBy({ it.first }, { it.second to it.third }).mapValues { it.value.toMap() }
        PermissionOverrides(byRole, byPerson)
    }

    /**
     * Sets or clears ([allowed] null) one cell of the table for a role ("role:STAFF") or a person ("member:3"). Owner-only
     * actions and the owner's own row cannot be changed; the result is false then.
     */
    fun setOverride(subject: String, action: Action, allowed: Boolean?, actor: String): Boolean = DbLock.run {
        val validSubject = subject in Role.entries.filter { it != Role.OWNER }.map { PermissionOverrides.roleSubject(it) } ||
            MEMBER_SUBJECT.matches(subject)
        if (action.ownerOnly || !validSubject) return false
        db.transaction {
            if (allowed == null) q.clearOverride(subject, action.name) else q.setOverride(subject, action.name, if (allowed) 1 else 0)
            audit.append(
                actor,
                "permissions.changed",
                subject,
                "${action.name}: ${allowed?.let {
                    if (it) "allowed" else "not allowed"
                } ?: "default"}",
            )
        }
        true
    }

    private fun change(id: Long, body: (MemberRow) -> TeamChange?): TeamChange = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(id).executeAsOneOrNull() ?: return@transactionWithResult TeamChange.NotFound
            body(row) ?: TeamChange.Done(member(q.byId(id).executeAsOne()))
        }
    }

    private fun pinOf(r: MemberRow): PinHash? {
        val salt = r.pin_salt ?: return null
        val hash = r.pin_hash ?: return null
        val rounds = r.pin_iterations ?: return null
        return PinHash(salt, hash, rounds.toInt())
    }

    private fun member(r: MemberRow) = TeamMember(
        id = r.id,
        name = r.display_name,
        role = Role.valueOf(r.role),
        active = r.active == 1L,
        hasPin = r.pin_hash != null,
        scope = WorkScope(
            languages = r.scope_languages?.split(",")?.filter { it.isNotBlank() }?.toSet(),
            productTypes = r.scope_product_types?.split(",")?.mapNotNull { n -> ProductType.entries.firstOrNull { it.name == n } }?.toSet(),
        ),
        createdAt = Instant.ofEpochMilli(r.created_at_ms),
    )

    private companion object {
        const val MAX_NAME = 60
        val MEMBER_SUBJECT = Regex("member:[0-9]+")
    }
}
