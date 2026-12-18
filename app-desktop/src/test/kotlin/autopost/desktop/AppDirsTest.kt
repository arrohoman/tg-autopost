package autopost.desktop

import autopost.core.domain.BuildProfile
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class AppDirsTest {
    private val home = "/home/someone"

    @Test
    fun `dev and release builds use different folders`() {
        val env = mapOf("LOCALAPPDATA" to "/appdata")
        assertEquals(Path.of("/appdata", "autopost-dev"), AppDirs.baseDir(BuildProfile.DEV, env, null, home))
        assertEquals(Path.of("/appdata", "autopost"), AppDirs.baseDir(BuildProfile.RELEASE, env, null, home))
    }

    @Test
    fun `falls back to the user's home without LOCALAPPDATA`() {
        assertEquals(
            Path.of(home, ".local", "share", "autopost-dev"),
            AppDirs.baseDir(BuildProfile.DEV, emptyMap(), null, home),
        )
    }

    @Test
    fun `override wins`() {
        assertEquals(Path.of("/custom"), AppDirs.baseDir(BuildProfile.RELEASE, emptyMap(), "/custom", home))
    }
}
