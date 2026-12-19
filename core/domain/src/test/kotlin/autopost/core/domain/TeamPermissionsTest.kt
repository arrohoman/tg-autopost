package autopost.core.domain

import autopost.core.domain.kit.tableProblems
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TeamPermissionsTest {
    private val owner = Person.owner()
    private val moderator = Person("member:1", "Mo", Role.MODERATOR)
    private val staff = Person("member:2", "Sam", Role.STAFF)

    /** The default table, written out cell by cell, so any change to it is a deliberate change to this test. */
    private val expected: Map<Role, Map<Action, Boolean>> = mapOf(
        Role.OWNER to Action.entries.associateWith { true },
        Role.MODERATOR to Action.entries.associateWith {
            it in setOf(
                Action.VIEW_QUEUE, Action.APPROVE, Action.REJECT, Action.EDIT, Action.REQUEST_REDRAFT,
                Action.CONFIRM_PRICE, Action.PAUSE, Action.VIEW_AUDIT, Action.EXPORT_AUDIT, Action.SCHEDULE, Action.HANDLE_INBOX,
            )
        },
        Role.STAFF to Action.entries.associateWith { it == Action.VIEW_QUEUE || it == Action.REQUEST_REDRAFT },
    )

    private fun personFor(role: Role) = when (role) {
        Role.OWNER -> owner
        Role.MODERATOR -> moderator
        Role.STAFF -> staff
    }

    @Test
    fun `every role and every action has the default answer`() {
        for (role in Role.entries) {
            for (action in Action.entries) {
                assertEquals(
                    expected.getValue(role).getValue(action),
                    TeamPermissions.allows(personFor(role), action, PermissionOverrides.NONE),
                    "$role $action",
                )
            }
        }
    }

    @Test
    fun `by default staff cannot approve or edit, and moderators can`() {
        assertEquals(Refusal.NOT_ALLOWED, TeamPermissions.check(staff, Action.APPROVE, PermissionOverrides.NONE))
        assertEquals(Refusal.NOT_ALLOWED, TeamPermissions.check(staff, Action.EDIT, PermissionOverrides.NONE))
        assertNull(TeamPermissions.check(moderator, Action.APPROVE, PermissionOverrides.NONE))
        assertNull(TeamPermissions.check(moderator, Action.EDIT, PermissionOverrides.NONE))
    }

    @Test
    fun `a person's own value beats the role's, which beats the default`() {
        val roleGrants = PermissionOverrides(byRole = mapOf(Role.STAFF to mapOf(Action.APPROVE to true)))
        assertTrue(TeamPermissions.allows(staff, Action.APPROVE, roleGrants))
        assertEquals(PermissionSource.ROLE, TeamPermissions.lookup(staff, Action.APPROVE, roleGrants).second)
        val personDenies = roleGrants.copy(byPerson = mapOf(staff.id to mapOf(Action.APPROVE to false)))
        assertFalse(TeamPermissions.allows(staff, Action.APPROVE, personDenies))
        assertEquals(PermissionSource.PERSON, TeamPermissions.lookup(staff, Action.APPROVE, personDenies).second)
        val other = Person("member:9", "Other", Role.STAFF)
        assertTrue(TeamPermissions.allows(other, Action.APPROVE, personDenies), "only that person is denied")
        val moderatorDenied = PermissionOverrides(byRole = mapOf(Role.MODERATOR to mapOf(Action.EDIT to false)))
        assertEquals(Refusal.NOT_ALLOWED, TeamPermissions.check(moderator, Action.EDIT, moderatorDenied))
    }

    @Test
    fun `owner-only actions can never be granted, and the owner can never be denied`() {
        val everything = Action.entries.associateWith { true }
        val nothing = Action.entries.associateWith { false }
        val grants = PermissionOverrides(
            byRole = mapOf(Role.MODERATOR to everything, Role.STAFF to everything, Role.OWNER to nothing),
            byPerson = mapOf(moderator.id to everything, owner.id to nothing),
        )
        for (action in Action.entries.filter { it.ownerOnly }) {
            assertEquals(Refusal.OWNER_ONLY, TeamPermissions.check(moderator, action, grants), "$action")
            assertEquals(Refusal.OWNER_ONLY, TeamPermissions.check(staff, action, grants), "$action")
        }
        for (action in Action.entries) assertNull(TeamPermissions.check(owner, action, grants), "$action")
        assertEquals(
            setOf(Action.EDIT_SETTINGS, Action.MANAGE_TEAM, Action.AUTO_APPROVE, Action.SWITCH_LIVE, Action.MANAGE_ACCOUNTS),
            Action.entries.filter { it.ownerOnly }.toSet(),
        )
        assertTrue(Action.grantable.none { it.ownerOnly })
    }

    @Test
    fun `scope limits a person to their languages and product types`() {
        val spanishCoins = moderator.copy(scope = WorkScope(setOf("es"), setOf(ProductType.GAME_COINS)))
        val es = TeamPermissions.Target("es", ProductType.GAME_COINS)
        assertNull(TeamPermissions.check(spanishCoins, Action.APPROVE, PermissionOverrides.NONE, es))
        assertEquals(
            Refusal.OUT_OF_SCOPE,
            TeamPermissions.check(spanishCoins, Action.APPROVE, PermissionOverrides.NONE, es.copy(language = "ar")),
        )
        assertEquals(
            Refusal.OUT_OF_SCOPE,
            TeamPermissions.check(spanishCoins, Action.APPROVE, PermissionOverrides.NONE, es.copy(productType = ProductType.GIFT_CARDS)),
        )
        val nothing = moderator.copy(scope = WorkScope(emptySet(), null))
        assertEquals(Refusal.OUT_OF_SCOPE, TeamPermissions.check(nothing, Action.APPROVE, PermissionOverrides.NONE, es))
    }

    @Test
    fun `no-self-approval stops a person approving the words they typed, and only when it is on`() {
        val own = TeamPermissions.Target("es", ProductType.GAME_COINS, writer = TeamPermissions.writerId(moderator))
        assertNull(TeamPermissions.check(moderator, Action.APPROVE, PermissionOverrides.NONE, own, noSelfApproval = false))
        assertEquals(
            Refusal.OWN_WORDS,
            TeamPermissions.check(moderator, Action.APPROVE, PermissionOverrides.NONE, own, noSelfApproval = true),
        )
        assertEquals(
            Refusal.OWN_WORDS,
            TeamPermissions.check(owner, Action.APPROVE, PermissionOverrides.NONE, own.copy(writer = "person:owner"), true),
        )
        val other = own.copy(writer = "person:member:7")
        assertNull(TeamPermissions.check(moderator, Action.APPROVE, PermissionOverrides.NONE, other, noSelfApproval = true))
        assertNull(
            TeamPermissions.check(moderator, Action.REJECT, PermissionOverrides.NONE, own, noSelfApproval = true),
            "rejecting own words is fine",
        )
    }

    @Test
    fun `only the PIN holder is the owner`() {
        assertFailsWith<IllegalArgumentException> { Person("member:1", "X", Role.OWNER) }
        assertFailsWith<IllegalArgumentException> { Person(Person.OWNER_ID, "X", Role.MODERATOR) }
        assertEquals("member:12", Person.memberId(12))
    }

    @Test
    fun `the ready post table lets the first decision win`() {
        val m = ReadyPostStates.machine
        assertEquals(emptyList(), m.tableProblems())
        assertTrue(m.canMove(ReadyPostState.WAITING, ReadyPostState.APPROVED))
        assertTrue(m.canMove(ReadyPostState.WAITING, ReadyPostState.REJECTED))
        assertFalse(m.canMove(ReadyPostState.REJECTED, ReadyPostState.APPROVED), "an approval after a rejection is refused")
        assertFalse(m.canMove(ReadyPostState.APPROVED, ReadyPostState.REJECTED))
        for (s in listOf(ReadyPostState.WAITING, ReadyPostState.APPROVED, ReadyPostState.REJECTED)) {
            assertTrue(m.canMove(s, ReadyPostState.STALE), "$s")
        }
        assertEquals(setOf(ReadyPostState.STALE), m.finalStates)
    }

    @Test
    fun `the ready post hash changes with the words, the template and the product`() {
        val t = TemplateRef("main", 1, "L1")
        val base = ReadyPostStates.contentHash(1, "Hola {price}", "es", t, "P1")
        assertEquals(base, ReadyPostStates.contentHash(1, "Hola {price}", "es", t, "P1"))
        val changed = listOf(
            ReadyPostStates.contentHash(2, "Hola {price}", "es", t, "P1"),
            ReadyPostStates.contentHash(1, "Hola! {price}", "es", t, "P1"),
            ReadyPostStates.contentHash(1, "Hola {price}", "pt", t, "P1"),
            ReadyPostStates.contentHash(1, "Hola {price}", "es", t.copy(version = 2), "P1"),
            ReadyPostStates.contentHash(1, "Hola {price}", "es", t.copy(layoutHash = "L2"), "P1"),
            ReadyPostStates.contentHash(1, "Hola {price}", "es", null, "P1"),
            ReadyPostStates.contentHash(1, "Hola {price}", "es", t, "P2"),
        )
        assertTrue(changed.none { it == base })
        assertEquals(changed.size, changed.toSet().size)
    }
}
