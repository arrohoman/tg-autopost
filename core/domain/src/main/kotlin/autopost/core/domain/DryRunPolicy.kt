package autopost.core.domain

/**
 * Decides whether dry run is forced for the whole app (CLAUDE.md guardrail 12).
 *
 * Dev builds are always forced into dry run, whatever the environment says. A release build is
 * forced when `AUTOPOST_DRY_RUN=1`. When dry run is not forced, each install, account and
 * destination still starts in dry run until the owner switches it live (later sprints).
 */
object DryRunPolicy {
    const val ENV_VAR: String = "AUTOPOST_DRY_RUN"

    fun isForced(profile: BuildProfile, environment: Map<String, String>): Boolean = when (profile) {
        BuildProfile.DEV -> true
        BuildProfile.RELEASE -> environment[ENV_VAR]?.trim() == "1"
    }
}
