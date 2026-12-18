package autopost.telegram

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native

/** The four calls of TDLib's JSON interface (td_json_client.h). Implemented natively and by test fakes. */
interface TdJsonEngine {
    fun createClientId(): Int

    fun send(clientId: Int, request: String)

    /** Waits up to [timeoutSeconds] for the next response or update of any client; null if none. */
    fun receive(timeoutSeconds: Double): String?

    /** Runs a synchronous request that needs no client, such as setting the log level. */
    fun execute(request: String): String?

    /** Routes TDLib's own log messages up to [maxVerbosity] to [sink]. */
    fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit)
}

/** JNA mapping of tdjson.dll. */
@Suppress("FunctionName", "FunctionNaming")
internal interface TdJsonLibrary : Library {
    fun td_create_client_id(): Int

    fun td_send(clientId: Int, request: String)

    fun td_receive(timeout: Double): String?

    fun td_execute(request: String): String?

    fun td_set_log_message_callback(maxVerbosityLevel: Int, callback: LogMessageCallback?)

    fun interface LogMessageCallback : Callback {
        fun invoke(verbosityLevel: Int, message: String)
    }
}

/** Why TDLib could not be loaded. */
data class TdLoadError(val reason: String)

/** tdjson.dll loaded through JNA from `jna.library.path`. */
class NativeTdJson private constructor(private val lib: TdJsonLibrary) : TdJsonEngine {
    // JNA callbacks must stay referenced, or the garbage collector frees them while TDLib still calls them.
    @Volatile private var logCallback: TdJsonLibrary.LogMessageCallback? = null

    override fun createClientId(): Int = lib.td_create_client_id()

    override fun send(clientId: Int, request: String) = lib.td_send(clientId, request)

    override fun receive(timeoutSeconds: Double): String? = lib.td_receive(timeoutSeconds)

    override fun execute(request: String): String? = lib.td_execute(request)

    override fun setLogSink(maxVerbosity: Int, sink: (verbosity: Int, message: String) -> Unit) {
        val callback = TdJsonLibrary.LogMessageCallback { level, message -> sink(level, message) }
        logCallback = callback
        lib.td_set_log_message_callback(maxVerbosity, callback)
    }

    companion object {
        const val LIBRARY_NAME: String = "tdjson"

        fun load(): autopost.core.domain.Outcome<NativeTdJson, TdLoadError> = try {
            autopost.core.domain.Outcome.Ok(NativeTdJson(Native.load(LIBRARY_NAME, TdJsonLibrary::class.java)))
        } catch (e: UnsatisfiedLinkError) {
            autopost.core.domain.Outcome.Err(TdLoadError(e.message.orEmpty().lineSequence().firstOrNull().orEmpty()))
        }
    }
}
