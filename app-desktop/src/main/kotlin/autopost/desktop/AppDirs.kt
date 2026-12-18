package autopost.desktop

import autopost.core.domain.BuildProfile
import java.nio.file.Path

/** Where the app keeps its files. Dev and release builds never share a folder. */
object AppDirs {
    const val DATA_DIR_PROPERTY: String = "autopost.dataDir"

    fun baseDir(profile: BuildProfile, environment: Map<String, String>, override: String?, userHome: String): Path {
        if (!override.isNullOrBlank()) return Path.of(override)
        val root = environment["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(userHome, ".local", "share")
        return root.resolve(if (profile == BuildProfile.RELEASE) "autopost" else "autopost-dev")
    }
}
