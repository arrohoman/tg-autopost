package autopost.core.logging

import autopost.core.secrets.Redactor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Path
import java.time.Clock

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/** The three log files the app keeps (PLAN.md Sprint 1). */
enum class LogChannel(val fileName: String) {
    APP("app"),
    HELPER("helper"),
    TDLIB("tdlib"),
}

/** Writes one component's lines. Every line is redacted before it reaches the disk. */
class Logger internal constructor(
    private val file: RotatingLogFile,
    private val redactor: Redactor,
    private val clock: Clock,
    private val component: String,
) {
    fun debug(message: String) = write(LogLevel.DEBUG, message, null)

    fun info(message: String) = write(LogLevel.INFO, message, null)

    fun warn(message: String, error: Throwable? = null) = write(LogLevel.WARN, message, error)

    fun error(message: String, error: Throwable? = null) = write(LogLevel.ERROR, message, error)

    fun write(level: LogLevel, message: String, error: Throwable?) {
        val text = buildString {
            append(clock.instant()).append(' ').append(level.name).append(" [").append(component).append("] ")
            append(message.replace('\n', ' ').replace('\r', ' '))
            if (error != null) append('\n').append(stackTraceOf(error).trimEnd())
        }
        file.append(redactor.redact(text))
    }

    private fun stackTraceOf(error: Throwable): String = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
}

/**
 * The app's logs in [dir]: `app.log`, `helper.log` and `tdlib.log`, each rotating at
 * [maxBytes] with [maxFiles] files kept. Times are UTC from the injected [clock].
 */
class Logs(
    dir: Path,
    private val redactor: Redactor,
    private val clock: Clock,
    maxBytes: Long = RotatingLogFile.DEFAULT_MAX_BYTES,
    maxFiles: Int = RotatingLogFile.DEFAULT_MAX_FILES,
) {
    private val files: Map<LogChannel, RotatingLogFile> =
        LogChannel.entries.associateWith { RotatingLogFile(dir, it.fileName, maxBytes, maxFiles) }

    fun logger(channel: LogChannel, component: String): Logger = Logger(files.getValue(channel), redactor, clock, component)

    fun file(channel: LogChannel): Path = files.getValue(channel).current
}
