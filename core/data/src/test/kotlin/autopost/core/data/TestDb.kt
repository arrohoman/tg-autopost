package autopost.core.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.core.secrets.randomKeySecret
import java.nio.file.Path
import java.time.Clock
import kotlin.test.fail

internal val testRegistry = SecretRegistry()

internal fun newKey(): Secret = randomKeySecret(registry = testRegistry)

internal fun files(dir: Path) = DatabaseFiles(dir.resolve("data").resolve("autopost.db"), dir.resolve("backups"))

internal fun openOk(files: DatabaseFiles, key: Secret, clock: Clock): OpenDatabase =
    when (val r = EncryptedDatabase.open(files, key, clock)) {
        is Outcome.Ok -> r.value
        is Outcome.Err -> fail("open failed: ${r.error}")
    }

internal fun SqlDriver.queryStrings(sql: String): List<String> = executeQuery(null, sql, { c ->
    val out = mutableListOf<String>()
    while (c.next().value) out += c.getString(0).orEmpty()
    QueryResult.Value(out)
}, 0).value

/** Runs a script of statements ending in `;` at a line end. Trigger bodies stay whole. */
internal fun SqlDriver.runScript(script: String) {
    script.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
        .split(Regex(""";\s*\n(?=\s*(CREATE|INSERT|PRAGMA|ALTER|DROP|$))"""))
        .map { it.trim().removeSuffix(";") }
        .filter { it.isNotBlank() }
        .forEach { execute(null, it, 0) }
}

internal fun resource(name: String): String = checkNotNull(object {}.javaClass.classLoader.getResource(name)) { "missing $name" }.readText()
