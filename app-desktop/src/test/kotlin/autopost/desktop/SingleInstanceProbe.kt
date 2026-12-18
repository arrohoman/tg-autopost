package autopost.desktop

import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Started as a separate JVM by [SingleInstanceTest]. Exit codes: 10 = got the lock,
 * 20 = another copy holds it and was signalled, 21 = another copy holds it, signal failed.
 */
object SingleInstanceProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val code = when (val role = SingleInstance.acquire(Path.of(args.single())) {}) {
            is InstanceRole.Primary -> {
                role.close()
                10
            }
            is InstanceRole.Secondary -> if (role.signalled) 20 else 21
        }
        exitProcess(code)
    }
}
