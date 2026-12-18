package autopost.core.domain.kit

/**
 * How to tell which of two values is stricter, for one kind of field. The stricter value always wins (CLAUDE.md
 * guardrail 2: Rules tabs and limits can only make posting stricter).
 */
fun interface Strictness<T> {
    fun stricter(a: T, b: T): T

    companion object {
        /** A maximum (posts a day): the smaller is stricter. */
        val atMost: Strictness<Int> = Strictness { a, b -> minOf(a, b) }

        /** A minimum (hours between posts): the larger is stricter. */
        val atLeast: Strictness<Int> = Strictness { a, b -> maxOf(a, b) }

        /** A permission ("links allowed"): it holds only if both allow it. */
        val onlyIfBoth: Strictness<Boolean> = Strictness { a, b -> a && b }

        /** A set of allowed things (post types, days): only what both allow. */
        fun <E> allowedByBoth(): Strictness<Set<E>> = Strictness { a, b -> a intersect b }

        /** An ordered choice: the value nearer the front of [strictestFirst] wins. */
        fun <E> ranked(vararg strictestFirst: E): Strictness<E> =
            Strictness { a, b -> if (strictestFirst.indexOf(a) <= strictestFirst.indexOf(b)) a else b }
    }
}

/** Strictest-wins merging and ceilings: the one copy of this logic (CLAUDE.md, core/domain/kit). */
object Ceiling {
    /** The stricter of two values; a value only one side sets is taken from that side, and null means "says nothing". */
    fun <T> merge(a: T?, b: T?, strictness: Strictness<T>): T? = when {
        a == null -> b
        b == null -> a
        else -> strictness.stricter(a, b)
    }

    /** A value checked against its ceiling. [clamped] is true when the value was above the ceiling and was cut to it. */
    data class Checked<T>(val value: T, val clamped: Boolean)

    /** A value above the ceiling is saved as the ceiling (guardrail 2). No ceiling means the value stands. */
    fun <T> clamp(value: T, ceiling: T?, strictness: Strictness<T>): Checked<T> {
        val kept = merge(value, ceiling, strictness) ?: value
        return Checked(kept, kept != value)
    }

    /** The fields the admin's word covers are locked: a person cannot change them, only a new permission record can. */
    fun <F> locked(adminFields: Set<F>, requested: Set<F>): Set<F> = adminFields intersect requested
}
