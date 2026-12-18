package autopost.core.domain

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommunityStagesTest {
    @Test
    fun `every stage has an entry`() {
        assertEquals(CommunityStage.entries.toSet(), CommunityStages.allowed.keys)
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("allowedPairs")
    fun `each allowed move is allowed, and posting needs a valid permission record`(from: CommunityStage, to: CommunityStage) {
        assertEquals(StageMove.Allowed, CommunityStages.move(from, to, hasValidPermission = true))
        val withoutPermission = if (to == CommunityStage.POSTING) StageMove.NeedsPermission else StageMove.Allowed
        assertEquals(withoutPermission, CommunityStages.move(from, to, hasValidPermission = false))
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("refusedPairs")
    fun `each move not in the table is refused, with or without permission`(from: CommunityStage, to: CommunityStage) {
        assertEquals(StageMove.NotInTable, CommunityStages.move(from, to, hasValidPermission = true))
        assertEquals(StageMove.NotInTable, CommunityStages.move(from, to, hasValidPermission = false))
    }

    @Test
    fun `after a no the app never asks again, and joining never leads straight to posting without permission`() {
        assertEquals(setOf(CommunityStage.POSTING), CommunityStages.allowed.getValue(CommunityStage.NOT_ALLOWED))
        assertEquals(StageMove.NeedsPermission, CommunityStages.move(CommunityStage.JOINED, CommunityStage.POSTING, false))
        // Nothing goes from a "no" back to asking.
        assertTrue(CommunityStage.PERMISSION_ASKED !in CommunityStages.allowed.getValue(CommunityStage.NOT_ALLOWED))
    }

    companion object {
        @JvmStatic
        fun allowedPairs(): List<Arguments> = CommunityStages.allowed.flatMap { (from, tos) -> tos.map { Arguments.of(from, it) } }

        @JvmStatic
        fun refusedPairs(): List<Arguments> = CommunityStage.entries.flatMap { from ->
            CommunityStage.entries.filter { it !in CommunityStages.allowed.getValue(from) }.map { Arguments.of(from, it) }
        }
    }
}
