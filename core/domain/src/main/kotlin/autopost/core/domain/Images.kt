package autopost.core.domain

import java.security.MessageDigest

/** Which template version an image is drawn from. */
data class TemplateRef(val id: String, val version: Int, val layoutHash: String)

/** A launch language (PLAN.md, Starting values): English first, then the owner's 10. */
data class LaunchLanguage(val code: String, val name: String, val rightToLeft: Boolean = false)

object LaunchLanguages {
    val ALL: List<LaunchLanguage> = listOf(
        LaunchLanguage("en", "English"),
        LaunchLanguage("es", "Spanish"),
        LaunchLanguage("pt", "Portuguese"),
        LaunchLanguage("vi", "Vietnamese"),
        LaunchLanguage("fil", "Filipino"),
        LaunchLanguage("zh", "Chinese (Simplified)"),
        LaunchLanguage("ar", "Arabic", rightToLeft = true),
        LaunchLanguage("ru", "Russian"),
        LaunchLanguage("fr", "French"),
        LaunchLanguage("zu", "Zulu"),
        LaunchLanguage("sw", "Swahili"),
    )

    fun byCode(code: String): LaunchLanguage? = ALL.firstOrNull { it.code == code }
}

/**
 * Image keys (PLAN.md Sprint 6). An image is named by its key, so the same data reuses the same file. The key covers the
 * template (id, version and the hash of its layout), the language and the data hash, and the data hash covers only the
 * values the template draws: a template that does not show the price never re-renders when the price changes, and one
 * that does re-renders exactly when it changes.
 */
object ImageKeys {
    private val placeholder = Regex("""\{([a-z_]+)\}""")

    /** The values a layout draws, read from its text boxes (the same rule as the Python renderer). */
    fun placeholders(texts: Collection<String>): Set<String> =
        texts.flatMap { t -> placeholder.findAll(t).map { it.groupValues[1] } }.toSet()

    /** A hash of only the values the template draws. A value the template does not use changes nothing. */
    fun dataHash(used: Set<String>, values: Map<String, String>): String =
        sha256(used.sorted().flatMap { listOf(it, values[it].orEmpty()) })

    /** [renderer] names what draws the image (helper, Pillow, fonts): an update draws images again instead of reusing them. */
    fun key(template: TemplateRef, language: String, dataHash: String, renderer: String): String =
        sha256(listOf("image-v2", template.id, template.version.toString(), template.layoutHash, language, dataHash, renderer))

    /** Each part is length-prefixed, so ("ab", "c") and ("a", "bc") never collide. */
    fun sha256(parts: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { part ->
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
