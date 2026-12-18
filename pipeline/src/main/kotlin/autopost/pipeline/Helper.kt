package autopost.pipeline

import autopost.core.domain.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

sealed interface HelperError {
    /** The job ran past its limit. The helper was killed and the next call starts a new one. */
    data object Timeout : HelperError

    /** The helper process died or could not be written to. Every job waiting on it gets this. */
    data class Crashed(val detail: String) : HelperError

    /** The helper answered, but said the job failed ([code] is its own word, such as "load_failed" or "not_listed"). */
    data class Failed(val code: String, val message: String) : HelperError

    data class StartFailed(val detail: String) : HelperError

    data object Closed : HelperError
}

/** The Python helper as the rest of the app sees it: one job in, one answer or one typed error out. */
interface Helper {
    suspend fun call(job: String, args: JsonObject, timeout: Duration): Outcome<JsonObject, HelperError>
}

/**
 * The environment the helper gets: only what Python needs to run on Windows. No Telegram secret, no API key and no
 * proxy setting ever reaches it (CLAUDE.md guardrails 4, 7 and 11).
 */
fun helperEnvironment(parent: Map<String, String>, extra: Map<String, String> = emptyMap()): Map<String, String> =
    parent.filterKeys { it.uppercase() in PASSED_ENV } + extra + mapOf("PYTHONUTF8" to "1", "PYTHONIOENCODING" to "utf-8")

private val PASSED_ENV = setOf("SYSTEMROOT", "TEMP", "TMP")

/**
 * Runs the helper as a child process and talks to it in JSON lines on stdin/stdout. Jobs may overlap; each has its own
 * time limit. A job that runs over, or a helper that dies, ends that process, fails everything waiting on it with a typed
 * error, and the next call starts a fresh one. Nothing is retried here: the caller decides.
 */
class ProcessHelper(
    private val command: List<String>,
    private val workDir: File? = null,
    private val parentEnvironment: Map<String, String> = System.getenv(),
    private val extraEnvironment: Map<String, String> = emptyMap(),
    private val log: (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : Helper,
    AutoCloseable {
    private val ids = AtomicInteger()
    private val startLock = Any()
    private val started = AtomicInteger()

    @Volatile private var current: Session? = null

    @Volatile private var closed = false

    /** How many helper processes have been started, restarts included. */
    val startCount: Int get() = started.get()

    private class Session(val process: Process) {
        val pending = ConcurrentHashMap<String, CompletableDeferred<Outcome<JsonObject, HelperError>>>()
        private val writer: BufferedWriter = process.outputStream.bufferedWriter(Charsets.UTF_8)

        @Volatile var alive = true

        fun write(line: String): Boolean = try {
            synchronized(writer) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
            true
        } catch (_: IOException) {
            false
        }

        fun fail(reason: String) {
            alive = false
            process.destroyForcibly()
            pending.values.forEach { it.complete(Outcome.Err(HelperError.Crashed(reason))) }
        }
    }

    override suspend fun call(job: String, args: JsonObject, timeout: Duration): Outcome<JsonObject, HelperError> {
        if (closed) return Outcome.Err(HelperError.Closed)
        val session = try {
            session() ?: return Outcome.Err(HelperError.Closed)
        } catch (e: IOException) {
            return Outcome.Err(HelperError.StartFailed(e.message.orEmpty()))
        }
        val id = ids.incrementAndGet().toString()
        val waiter = CompletableDeferred<Outcome<JsonObject, HelperError>>()
        session.pending[id] = waiter
        try {
            // The helper may have died between being picked and the waiter being registered; nobody would complete it then.
            if (!session.alive) return Outcome.Err(HelperError.Crashed("the helper stopped"))
            val request = buildJsonObject {
                put("id", id)
                put("job", job)
                put("timeout_s", timeout.seconds)
                put("args", args)
            }
            if (!withContext(io) { session.write(request.toString()) }) {
                session.fail("could not write to the helper")
                return Outcome.Err(HelperError.Crashed("could not write to the helper"))
            }
            val reply = withTimeoutOrNull(timeout.toMillis()) { waiter.await() }
            if (reply == null) {
                log("helper job $job ran over ${timeout.seconds}s; restarting the helper")
                session.fail("a job ran over its time limit")
                return Outcome.Err(HelperError.Timeout)
            }
            return reply
        } finally {
            session.pending.remove(id)
        }
    }

    /** The running helper, a new one if it died, or null once the app is closing (checked under the same lock as close). */
    private fun session(): Session? = synchronized(startLock) {
        if (closed) null else current?.takeIf { it.alive } ?: start().also { current = it }
    }

    private fun start(): Session {
        val builder = ProcessBuilder(command).directory(workDir)
        builder.environment().clear()
        builder.environment().putAll(helperEnvironment(parentEnvironment, extraEnvironment))
        val session = Session(builder.start())
        started.incrementAndGet()
        thread(isDaemon = true, name = "helper-stdout") { readReplies(session) }
        thread(isDaemon = true, name = "helper-stderr") {
            runCatching {
                session.process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { log("helper: ${it.take(MAX_LOG_LINE)}") }
            }
        }
        return session
    }

    private fun readReplies(session: Session) {
        try {
            session.process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line -> handle(session, line) }
        } catch (_: IOException) {
            // The process ended; the failure is reported below.
        }
        session.fail("the helper stopped")
    }

    private fun handle(session: Session, line: String) {
        val reply = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return log("helper sent something unreadable")
        val id = (reply["id"] as? JsonPrimitive)?.contentOrNull ?: return
        val waiter = session.pending[id] ?: return
        val ok = runCatching { reply["ok"]?.jsonPrimitive?.boolean }.getOrNull() == true
        val outcome: Outcome<JsonObject, HelperError> = if (ok) {
            Outcome.Ok(reply["result"] as? JsonObject ?: JsonObject(emptyMap()))
        } else {
            val error = reply["error"] as? JsonObject
            Outcome.Err(
                HelperError.Failed(
                    error?.get("code")?.jsonPrimitive?.content ?: "unknown",
                    error?.get("message")?.jsonPrimitive?.content.orEmpty(),
                ),
            )
        }
        waiter.complete(outcome)
    }

    override fun close() {
        val running = synchronized(startLock) {
            closed = true
            current
        }
        running?.let {
            it.write("""{"id":"bye","job":"shutdown"}""")
            it.fail("the app is closing")
        }
    }

    private companion object {
        const val MAX_LOG_LINE = 300
    }
}
