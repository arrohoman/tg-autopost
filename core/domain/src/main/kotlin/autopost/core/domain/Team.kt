package autopost.core.domain

/** A person's role on the owner's team (PLAN.md Sprint 8). There is one owner: the person who holds the app PIN. */
enum class Role { OWNER, MODERATOR, STAFF }

/**
 * Everything a person can do that the permission table decides. [ownerOnly] actions belong to the owner and can never be
 * granted to anyone else, whatever the Settings screen or a stored override says (CLAUDE.md guardrail 8: only the owner
 * turns on auto-approve; only the owner switches a destination live).
 */
enum class Action(val ownerOnly: Boolean = false) {
    VIEW_QUEUE,
    APPROVE,
    REJECT,
    EDIT,
    REQUEST_REDRAFT,
    CONFIRM_PRICE,
    PAUSE,
    VIEW_AUDIT,
    EXPORT_AUDIT,
    MANAGE_DESTINATIONS,
    MANAGE_PRODUCTS,
    SCHEDULE,

    /** Find groups, join them one press at a time, and write to their admins (Sprint 12). Owner only by default. */
    FIND_GROUPS,

    /** Read and answer the inbox (inquiries assigned to them), close inquiries, keep contacts (Sprint 13). */
    HANDLE_INBOX,
    EDIT_SETTINGS(ownerOnly = true),
    MANAGE_TEAM(ownerOnly = true),
    AUTO_APPROVE(ownerOnly = true),
    SWITCH_LIVE(ownerOnly = true),
    MANAGE_ACCOUNTS(ownerOnly = true),
    ;

    companion object {
        /** The actions the Settings screen may grant or take away. */
        val grantable: List<Action> = entries.filterNot { it.ownerOnly }
    }
}

/** What a person may work on. Null means everything; an empty set means nothing. */
data class WorkScope(val languages: Set<String>? = null, val productTypes: Set<ProductType>? = null) {
    fun covers(language: String, productType: ProductType): Boolean =
        (languages == null || language in languages) && (productTypes == null || productType in productTypes)

    /** For a whole product (all its languages): only the product type counts. */
    fun coversProduct(productType: ProductType): Boolean = productTypes == null || productType in productTypes

    companion object {
        val ALL: WorkScope = WorkScope()
    }
}

/**
 * The person using the app now. [id] is what the audit log records: "owner" for the PIN holder, "member:<n>" for a team
 * member, so every action is logged under the person who did it.
 */
data class Person(val id: String, val name: String, val role: Role, val scope: WorkScope = WorkScope.ALL) {
    init {
        require((role == Role.OWNER) == (id == OWNER_ID)) { "only the PIN holder is the owner" }
    }

    companion object {
        const val OWNER_ID: String = "owner"

        fun owner(name: String = "Owner"): Person = Person(OWNER_ID, name, Role.OWNER)

        fun memberId(memberId: Long): String = "member:$memberId"
    }
}

/** Where a person's permission for one action came from, for the Settings screen. */
enum class PermissionSource { OWNER, OWNER_ONLY, PERSON, ROLE, DEFAULT }

/**
 * The owner's changes to the default table. A person's own value beats their role's value, which beats the default.
 * Values for owner-only actions are ignored (and the store refuses to save them).
 */
data class PermissionOverrides(
    val byRole: Map<Role, Map<Action, Boolean>> = emptyMap(),
    val byPerson: Map<String, Map<Action, Boolean>> = emptyMap(),
) {
    companion object {
        val NONE: PermissionOverrides = PermissionOverrides()

        fun roleSubject(role: Role): String = "role:${role.name}"
    }
}

/** Why a press was refused. */
enum class Refusal {
    /** The table does not give this person this action. */
    NOT_ALLOWED,

    /** Only the owner can do this. */
    OWNER_ONLY,

    /** The post's language or product type is outside the person's scope. */
    OUT_OF_SCOPE,

    /** No-self-approval is on and these are the person's own words. */
    OWN_WORDS,
}

/** The one source of truth for who may do what (PLAN.md Sprint 8; reused by the bot, sending and Hermes). */
object TeamPermissions {
    /** The default table: the owner does everything; moderators approve; staff look and ask for a redraft. */
    val DEFAULT: Map<Role, Set<Action>> = mapOf(
        Role.OWNER to Action.entries.toSet(),
        Role.MODERATOR to setOf(
            Action.VIEW_QUEUE,
            Action.APPROVE,
            Action.REJECT,
            Action.EDIT,
            Action.REQUEST_REDRAFT,
            Action.CONFIRM_PRICE,
            Action.PAUSE,
            Action.VIEW_AUDIT,
            Action.EXPORT_AUDIT,
            Action.SCHEDULE,
            Action.HANDLE_INBOX,
        ),
        Role.STAFF to setOf(Action.VIEW_QUEUE, Action.REQUEST_REDRAFT),
    )

    /** Whether [person] may do [action] at all, and where that answer came from. */
    fun lookup(person: Person, action: Action, overrides: PermissionOverrides): Pair<Boolean, PermissionSource> {
        if (person.role == Role.OWNER) return true to PermissionSource.OWNER
        if (action.ownerOnly) return false to PermissionSource.OWNER_ONLY
        overrides.byPerson[person.id]?.get(action)?.let { return it to PermissionSource.PERSON }
        overrides.byRole[person.role]?.get(action)?.let { return it to PermissionSource.ROLE }
        return (action in DEFAULT.getValue(person.role)) to PermissionSource.DEFAULT
    }

    fun allows(person: Person, action: Action, overrides: PermissionOverrides): Boolean = lookup(person, action, overrides).first

    /**
     * The check every button press runs (guardrail 8). [language] and [productType] name the post the press is about, if
     * any; [writer] is who wrote its words ("person:<id>" for typed words), for no-self-approval.
     */
    fun check(
        person: Person,
        action: Action,
        overrides: PermissionOverrides,
        target: Target? = null,
        noSelfApproval: Boolean = false,
    ): Refusal? = when {
        person.role != Role.OWNER && action.ownerOnly -> Refusal.OWNER_ONLY
        !allows(person, action, overrides) -> Refusal.NOT_ALLOWED
        target != null && !person.scope.covers(target.language, target.productType) -> Refusal.OUT_OF_SCOPE
        action == Action.APPROVE && noSelfApproval && target?.writer == writerId(person) -> Refusal.OWN_WORDS
        else -> null
    }

    /** The writer name of words a person typed. */
    fun writerId(person: Person): String = "person:${person.id}"

    /** What a press is about. */
    data class Target(val language: String, val productType: ProductType, val writer: String? = null)
}
