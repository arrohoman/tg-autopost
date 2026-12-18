package autopost.core.domain.kit

import autopost.core.domain.AccountStatus
import autopost.core.domain.AccountStatusTransitions
import autopost.core.domain.CheckCounters
import autopost.core.domain.CheckResult
import autopost.core.domain.CommunityStage
import autopost.core.domain.CommunityStages
import autopost.core.domain.Outcome
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductState
import autopost.core.domain.ProductTrack
import autopost.core.domain.ProductTransitions
import autopost.core.domain.SignInStep
import autopost.core.domain.SignInTransitions
import autopost.core.domain.StageMove
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StateMachineTest {
    private enum class Light { RED, GREEN, AMBER, BROKEN }

    private val light = StateMachine.table(Light.entries) {
        allow(Light.RED, Light.GREEN, because = "time to go")
        allow(Light.GREEN, Light.AMBER, because = "time to slow down")
        allow(Light.AMBER, Light.RED, because = "time to stop")
        limit(Light.AMBER, Duration.ofSeconds(3))
    }

    @Test
    fun `only moves in the table are allowed, and staying is not a move`() {
        assertTrue(light.canMove(Light.RED, Light.GREEN))
        assertFalse(light.canMove(Light.GREEN, Light.RED))
        assertFalse(light.canMove(Light.RED, Light.RED))
        assertTrue(light.canMoveOrStay(Light.RED, Light.RED))
        assertEquals(Outcome.Ok(Light.GREEN), light.move(Light.RED, Light.GREEN))
        assertEquals(Outcome.Err(RefusedMove(Light.GREEN, Light.RED)), light.move(Light.GREEN, Light.RED))
    }

    @Test
    fun `every move carries its reason, and states can have a time limit`() {
        assertEquals("time to slow down", light.reason(Light.GREEN, Light.AMBER))
        assertNull(light.reason(Light.GREEN, Light.RED))
        assertEquals(Duration.ofSeconds(3), light.timeLimit(Light.AMBER))
        assertNull(light.timeLimit(Light.RED))
        assertEquals(setOf(Light.BROKEN), light.finalStates)
        assertEquals(emptySet(), light.allowed.getValue(Light.BROKEN))
    }

    @Test
    fun `a table with a move twice, a move to itself, a blank reason or a bad limit is refused`() {
        assertFailsWith<IllegalArgumentException> { StateMachine.table(listOf(Light.RED)) { allow(Light.RED, Light.GREEN, because = "a") } }
        assertFailsWith<IllegalArgumentException> {
            StateMachine.table(Light.entries) {
                allow(Light.RED, Light.GREEN, because = "a")
                allow(Light.RED, Light.GREEN, because = "b")
            }
        }
        assertFailsWith<IllegalArgumentException> { StateMachine.table(Light.entries) { allow(Light.RED, Light.RED, because = "a") } }
        assertFailsWith<IllegalArgumentException> { StateMachine.table(Light.entries) { allow(Light.RED, Light.GREEN, because = " ") } }
        assertFailsWith<IllegalArgumentException> { StateMachine.table(Light.entries) { limit(Light.RED, Duration.ZERO) } }
    }

    @Test
    fun `the table check finds a state that can never be reached`() {
        assertEquals(listOf("BROKEN can never be reached").sorted(), light.tableProblems().filter { "BROKEN" in it })
    }

    @Test
    fun `the table check finds a decision function that allows a move the table does not have`() {
        val problems = light.tableProblems(decides = { from, to -> from == Light.GREEN && to == Light.RED || light.canMove(from, to) })
        assertTrue("GREEN to RED is allowed outside the table" in problems, "$problems")
    }

    // ---- the app's own machines pass the table check

    @Test
    fun `the sign-in table is sound`(): Unit =
        assertEquals(emptyList(), SignInTransitions.machine.tableProblems()) // TDLib drives the steps; the table is the only decider

    @Test
    fun `the account status table is sound`(): Unit =
        assertEquals(emptyList(), AccountStatusTransitions.machine.tableProblems()) // the table is the only decider

    @Test
    fun `the community stage table is sound, and the permission check only ever narrows it`() {
        val withRecord = { from: CommunityStage, to: CommunityStage ->
            CommunityStages.move(from, to, hasValidPermission = true) ==
                StageMove.Allowed
        }
        val problems = CommunityStages.machine.tableProblems(decides = withRecord)
        assertEquals(emptyList(), problems)
        CommunityStage.entries.forEach { from ->
            CommunityStage.entries.forEach { to ->
                if (CommunityStages.move(from, to, hasValidPermission = false) ==
                    StageMove.Allowed
                ) {
                    assertTrue(CommunityStages.machine.canMove(from, to))
                }
            }
        }
    }

    @Test
    fun `the product table is sound, and every check result and person's action stays inside it`() {
        val results = listOf(
            CheckResult.Loaded(ProductListing("p", "t", "", "", "", null, true)),
            CheckResult.Loaded(ProductListing("p", "t", "", "", "", null, false)),
            CheckResult.LoadFailed("down"),
            CheckResult.NotFound,
        )
        val counters = listOf(CheckCounters(), CheckCounters(failedLoads = 2), CheckCounters(notFoundLoads = 2))
        val reached = mutableSetOf<Pair<ProductState, ProductState>>()
        ProductState.entries.forEach { from ->
            counters.forEach { c ->
                results.forEach { r -> reached += from to ProductTransitions.next(ProductTrack(from, c), r).state }
            }
            reached += from to ProductTransitions.archive().state
            reached += from to ProductTransitions.unarchive(ProductTrack(from)).state
        }
        val decides = { from: ProductState, to: ProductState -> (from to to) in reached && !(from == to) }
        // Archiving is a person's action on any state but ARCHIVED itself; the table has every one of them.
        assertEquals(
            emptyList(),
            ProductTransitions.machine.tableProblems(decides = { f, t ->
                decides(f, t) &&
                    !(f == ProductState.ARCHIVED && t == ProductState.ARCHIVED)
            }),
        )
        // And every row of the table is actually used by a check or an action.
        assertEquals(ProductTransitions.allowed, reached.filter { it.first != it.second }.toSet())
    }

    @Test
    fun `final states are what the plan says`() {
        assertEquals(setOf(SignInStep.CLOSED), SignInTransitions.machine.finalStates)
        assertEquals(setOf(AccountStatus.REMOVED), AccountStatusTransitions.machine.finalStates)
        assertEquals(emptySet(), CommunityStages.machine.finalStates)
    }
}
