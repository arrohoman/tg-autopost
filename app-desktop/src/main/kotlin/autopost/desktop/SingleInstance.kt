package autopost.desktop

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.UUID
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries

/** What this process is, after trying to take the single-instance lock. */
sealed interface InstanceRole {
    /** This process holds the lock. Close it on shutdown to release the lock and stop listening. */
    class Primary internal constructor(
        private val channel: FileChannel,
        private val lock: FileLock,
        private val watcher: WatchService,
        private val thread: Thread,
    ) : InstanceRole,
        AutoCloseable {
        override fun close() {
            runCatching { watcher.close() }
            thread.join(JOIN_TIMEOUT_MS)
            runCatching { lock.release() }
            runCatching { channel.close() }
        }
    }

    /** Another copy is running. [signalled] says whether it was asked to come forward. */
    data class Secondary(val signalled: Boolean) : InstanceRole

    private companion object {
        const val JOIN_TIMEOUT_MS = 2_000L
    }
}

/**
 * Single-instance lock using an OS file lock and a signal folder, with no network port.
 *
 * The first copy locks `instance.lock` and watches `signals/`. A second copy finds the lock taken,
 * drops a signal file into `signals/` and should exit; the first copy then calls `onActivate`.
 * The OS frees the lock when the holding process ends, so a crash never leaves a stale lock.
 */
object SingleInstance {
    private const val LOCK_FILE = "instance.lock"
    private const val SIGNAL_DIR = "signals"
    private const val SIGNAL_SUFFIX = ".signal"

    fun acquire(dir: Path, onActivate: () -> Unit): InstanceRole {
        val signalDir = Files.createDirectories(dir.resolve(SIGNAL_DIR))
        val channel = FileChannel.open(dir.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = tryLock(channel)
        if (lock == null) {
            channel.close()
            return InstanceRole.Secondary(signalled = sendSignal(signalDir))
        }
        val watcher = FileSystems.getDefault().newWatchService()
        signalDir.register(watcher, StandardWatchEventKinds.ENTRY_CREATE)
        // A copy that started between taking the lock and registering the watcher left a signal already.
        drainSignals(signalDir, onActivate)
        val thread = Thread({ watchLoop(watcher, signalDir, onActivate) }, "autopost-single-instance").apply {
            isDaemon = true
            start()
        }
        return InstanceRole.Primary(channel, lock, watcher, thread)
    }

    private fun tryLock(channel: FileChannel): FileLock? = try {
        channel.tryLock()
    } catch (_: OverlappingFileLockException) {
        // Held by this same JVM: treat it like another copy.
        null
    }

    private fun sendSignal(signalDir: Path): Boolean = try {
        Files.createFile(signalDir.resolve("activate-${UUID.randomUUID()}$SIGNAL_SUFFIX"))
        true
    } catch (_: IOException) {
        false
    }

    private fun watchLoop(watcher: WatchService, signalDir: Path, onActivate: () -> Unit) {
        try {
            while (true) {
                val key = watcher.take()
                key.pollEvents()
                drainSignals(signalDir, onActivate)
                if (!key.reset()) return
            }
        } catch (_: ClosedWatchServiceException) {
            return
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun drainSignals(signalDir: Path, onActivate: () -> Unit) {
        val signals = try {
            signalDir.listDirectoryEntries("*$SIGNAL_SUFFIX")
        } catch (_: IOException) {
            emptyList()
        }
        var any = false
        for (signal in signals) {
            val removed = try {
                signal.deleteIfExists()
            } catch (_: IOException) {
                false
            }
            any = any || removed
        }
        if (any) onActivate()
    }
}
