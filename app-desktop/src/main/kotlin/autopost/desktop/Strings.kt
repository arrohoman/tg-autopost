package autopost.desktop

import java.util.ResourceBundle

/** User-facing text, read from `strings.properties`. */
object Strings {
    private val bundle: ResourceBundle = ResourceBundle.getBundle("strings")

    operator fun get(key: String): String = bundle.getString(key)

    fun format(key: String, vararg args: Any): String = get(key).format(*args)
}
