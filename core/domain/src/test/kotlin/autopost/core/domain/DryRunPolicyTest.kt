package autopost.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DryRunPolicyTest {
    @Test
    fun `only the exact word release selects the release profile`() {
        assertEquals(BuildProfile.RELEASE, BuildProfile.parse("release"))
        assertEquals(BuildProfile.RELEASE, BuildProfile.parse(" release "))
        assertEquals(BuildProfile.DEV, BuildProfile.parse(null))
        assertEquals(BuildProfile.DEV, BuildProfile.parse(""))
        assertEquals(BuildProfile.DEV, BuildProfile.parse("dev"))
        assertEquals(BuildProfile.DEV, BuildProfile.parse("RELEASE"))
        assertEquals(BuildProfile.DEV, BuildProfile.parse("prod"))
    }

    @Test
    fun `dev profile is always forced into dry run`() {
        assertTrue(DryRunPolicy.isForced(BuildProfile.DEV, emptyMap()))
        assertTrue(DryRunPolicy.isForced(BuildProfile.DEV, mapOf(DryRunPolicy.ENV_VAR to "0")))
        assertTrue(DryRunPolicy.isForced(BuildProfile.DEV, mapOf(DryRunPolicy.ENV_VAR to "false")))
        assertTrue(DryRunPolicy.isForced(BuildProfile.DEV, mapOf(DryRunPolicy.ENV_VAR to "1")))
    }

    @Test
    fun `release profile is forced only by the environment variable`() {
        assertTrue(DryRunPolicy.isForced(BuildProfile.RELEASE, mapOf(DryRunPolicy.ENV_VAR to "1")))
        assertFalse(DryRunPolicy.isForced(BuildProfile.RELEASE, emptyMap()))
        assertFalse(DryRunPolicy.isForced(BuildProfile.RELEASE, mapOf(DryRunPolicy.ENV_VAR to "0")))
    }
}
