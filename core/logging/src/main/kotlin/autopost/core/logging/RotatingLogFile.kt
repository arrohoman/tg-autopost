package autopost.core.logging

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize

/**
 * A size-capped log: `<name>.log` plus older `<name>.1.log` … `<name>.<maxFiles-1>.log`.
 * When the current file would pass [maxBytes] it becomes `.1`, the others move down, and the oldest
 * is deleted, so the total never passes about [maxBytes] × [maxFiles].
 */
class RotatingLogFile(
    private val dir: Path,
    private val name: String,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    private val lock = ReentrantLock()

    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(maxFiles >= 1) { "maxFiles must be at least 1" }
    }

    val current: Path get() = dir.resolve("$name.log")

    /** Appends [line] and a newline. Returns false if the disk refused; logging never throws. */
    fun append(line: String): Boolean = lock.withLock {
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        try {
            Files.createDirectories(dir)
            if (current.exists() && current.fileSize() > 0 && current.fileSize() + bytes.size > maxBytes) rotate()
            Files.write(current, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun rotate() {
        if (maxFiles == 1) {
            current.deleteIfExists()
            return
        }
        dir.resolve("$name.${maxFiles - 1}.log").deleteIfExists()
        for (i in maxFiles - 2 downTo 1) {
            val from = dir.resolve("$name.$i.log")
            if (from.exists()) Files.move(from, dir.resolve("$name.${i + 1}.log"), StandardCopyOption.REPLACE_EXISTING)
        }
        Files.move(current, dir.resolve("$name.1.log"), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 10L * 1024 * 1024
        const val DEFAULT_MAX_FILES: Int = 5
    }
}
