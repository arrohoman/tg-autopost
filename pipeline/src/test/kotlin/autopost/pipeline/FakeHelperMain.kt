package autopost.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.system.exitProcess

/** A stand-in for the Python helper, run as a real child process by the tests. Speaks the same JSON lines. */
fun main() {
    val out = System.out
    fun reply(payload: JsonObject) = synchronized(out) {
        out.println(payload.toString())
        out.flush()
    }
    generateSequence(::readlnOrNull).forEach { line ->
        val request = Json.parseToJsonElement(line).jsonObject
        val id = request.getValue("id").jsonPrimitive.content
        val args = request["args"] as? JsonObject ?: JsonObject(emptyMap())
        when (request.getValue("job").jsonPrimitive.content) {
            "shutdown" -> exitProcess(0)
            "echo" -> reply(
                buildJsonObject {
                    put("id", id)
                    put("ok", true)
                    put("result", args)
                },
            )
            "fail" -> reply(
                buildJsonObject {
                    put("id", id)
                    put("ok", false)
                    put(
                        "error",
                        buildJsonObject {
                            put("code", "load_failed")
                            put("message", "HTTP 503")
                        },
                    )
                },
            )
            "hang" -> Unit
            "exit" -> exitProcess(3)
            "slow" -> Thread {
                Thread.sleep(args.getValue("ms").jsonPrimitive.int.toLong())
                reply(
                    buildJsonObject {
                        put("id", id)
                        put("ok", true)
                        put("result", buildJsonObject { put("slept", true) })
                    },
                )
            }.start()
            "env" -> reply(
                buildJsonObject {
                    put("id", id)
                    put("ok", true)
                    put("result", buildJsonObject { put("keys", JsonArray(System.getenv().keys.map { JsonPrimitive(it.uppercase()) })) })
                },
            )
            else -> reply(
                buildJsonObject {
                    put("id", id)
                    put("ok", true)
                    put("result", JsonObject(emptyMap()))
                },
            )
        }
    }
}
