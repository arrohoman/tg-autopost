package autopost.desktop

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingleInstanceTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `first copy takes the lock`() {
        val role = SingleInstance.acquire(dir) {}
        assertIs<InstanceRole.Primary>(role)
        role.close()
    }

    @Test
    fun `second copy is refused and brings the first forward`() {
        val activated = CountDownLatch(1)
        val first = assertIs<InstanceRole.Primary>(SingleInstance.acquire(dir) { activated.countDown() })
        first.use {
            val second = SingleInstance.acquire(dir) { error("second copy must never be activated") }
            assertEquals(InstanceRole.Secondary(signalled = true), second)
            assertTrue(activated.await(WAIT_SECONDS, TimeUnit.SECONDS), "first copy was not asked to come forward")
            assertSignalsConsumed()
        }
    }

    @Test
    fun `every later launch brings the first copy forward again`() {
        val activated = CountDownLatch(3)
        assertIs<InstanceRole.Primary>(SingleInstance.acquire(dir) { activated.countDown() }).use {
            repeat(3) {
                assertIs<InstanceRole.Secondary>(SingleInstance.acquire(dir) {})
                // Give the watcher time to deliver each signal on its own.
                Thread.sleep(SIGNAL_GAP_MS)
            }
            assertTrue(activated.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `lock is free again after the first copy closes`() {
        SingleInstance.acquire(dir) {}.also { assertIs<InstanceRole.Primary>(it).close() }
        val again = SingleInstance.acquire(dir) {}
        assertIs<InstanceRole.Primary>(again)
        again.close()
    }

    @Test
    fun `signal left before the first copy listened is still delivered`() {
        Files.createDirectories(dir.resolve("signals"))
        Files.createFile(dir.resolve("signals").resolve("activate-early.signal"))
        val activated = CountDownLatch(1)
        assertIs<InstanceRole.Primary>(SingleInstance.acquire(dir) { activated.countDown() }).use {
            assertTrue(activated.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `a second process is refused and brings the first forward`() {
        val activated = CountDownLatch(1)
        assertIs<InstanceRole.Primary>(SingleInstance.acquire(dir) { activated.countDown() }).use {
            assertEquals(PROBE_SECONDARY_SIGNALLED, runProbe())
            assertTrue(activated.await(WAIT_SECONDS, TimeUnit.SECONDS), "second process did not bring the first forward")
        }
        // Lock released: a new process now gets it.
        assertEquals(PROBE_PRIMARY, runProbe())
    }

    private fun runProbe(): Int {
        val java = ProcessHandle.current().info().command().orElse("java")
        val classpath = System.getProperty("autopost.test.classpath") ?: System.getProperty("java.class.path")
        val process = ProcessBuilder(java, "-cp", classpath, SingleInstanceProbe::class.java.name, dir.toString())
            .redirectErrorStream(true)
            .start()
        assertTrue(process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS), "probe process timed out")
        return process.exitValue()
    }

    private fun assertSignalsConsumed() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (dir.resolve("signals").listDirectoryEntries().isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MS)
        }
        assertTrue(dir.resolve("signals").listDirectoryEntries().isEmpty(), "signal files were left behind")
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val PROBE_TIMEOUT_SECONDS = 60L
        const val SIGNAL_GAP_MS = 300L
        const val POLL_MS = 50L
        const val PROBE_PRIMARY = 10
        const val PROBE_SECONDARY_SIGNALLED = 20
    }
}
