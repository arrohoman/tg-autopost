package autopost.core.domain

/**
 * Which kind of build is running. Anything that is not explicitly a release build is [DEV],
 * so a missing or mistyped value can never unlock live sending (CLAUDE.md guardrail 12).
 */
enum class BuildProfile {
    DEV,
    RELEASE,
    ;

    companion object {
        const val SYSTEM_PROPERTY: String = "autopost.profile"

        fun parse(value: String?): BuildProfile = if (value?.trim() == "release") RELEASE else DEV
    }
}
