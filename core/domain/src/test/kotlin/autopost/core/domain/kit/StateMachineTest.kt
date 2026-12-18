package autopost.core.domain.kit

import autopost.core.domain.AccountStatus
import autopost.core.domain.AccountStatusTransitions
import autopost.core.domain.CommunityStage
import autopost.core.domain.CommunityStages
import autopost.core.domain.Outcome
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
        assertEquals(emptyList(), SignInTransitions.machine.tableProblems(SignInTransitions::isAllowed))

    @Test
    fun `the account status table is sound`(): Unit =
        assertEquals(emptyList(), AccountStatusTransitions.machine.tableProblems(AccountStatusTransitions::isAllowed))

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
    fun `final states are what the plan says`() {
        assertEquals(setOf(SignInStep.CLOSED), SignInTransitions.machine.finalStates)
        assertEquals(setOf(AccountStatus.REMOVED), AccountStatusTransitions.machine.finalStates)
        assertEquals(emptySet(), CommunityStages.machine.finalStates)
    }
}
