package autopost.core.domain.kit

import autopost.core.domain.Outcome
import java.time.Duration

/** One allowed move of a state machine, and why it is allowed. */
data class Transition<S : Enum<S>>(val from: S, val to: S, val reason: String)

/** A move the table does not have. Callers hold and report it; they never force it. */
data class RefusedMove<S : Enum<S>>(val from: S, val to: S)

/**
 * Every state machine in the app is one of these (CLAUDE.md: every state machine is a table). The table lists every
 * allowed move with its reason; nothing moves except through it. A state may also have a time limit, so nothing waits
 * forever (post states, Sprint 10). Build one with [StateMachine.table].
 */
class StateMachine<S : Enum<S>> private constructor(
    val states: List<S>,
    val transitions: List<Transition<S>>,
    private val timeLimits: Map<S, Duration>,
) {
    /** Every state with the states it may move to (an empty set for a final state). */
    val allowed: Map<S, Set<S>> = states.associateWith { from -> transitions.filter { it.from == from }.map { it.to }.toSet() }

    private val reasons: Map<Pair<S, S>, String> = transitions.associate { (it.from to it.to) to it.reason }

    /** True only for a move in the table. Staying in the same state is not a move. */
    fun canMove(from: S, to: S): Boolean = to in allowed.getValue(from)

    /** True for a move in the table, or for staying where it is. */
    fun canMoveOrStay(from: S, to: S): Boolean = from == to || canMove(from, to)

    fun move(from: S, to: S): Outcome<S, RefusedMove<S>> = if (canMove(from, to)) Outcome.Ok(to) else Outcome.Err(RefusedMove(from, to))

    fun reason(from: S, to: S): String? = reasons[from to to]

    fun timeLimit(state: S): Duration? = timeLimits[state]

    /** States with no way out. */
    val finalStates: Set<S> get() = states.filter { allowed.getValue(it).isEmpty() }.toSet()

    class Builder<S : Enum<S>> internal constructor(private val states: List<S>) {
        private val rows = mutableListOf<Transition<S>>()
        private val limits = mutableMapOf<S, Duration>()

        /** [from] may move to each of [to], for [because]. */
        fun allow(from: S, vararg to: S, because: String) = allow(from, to.toList(), because)

        /** Each of [from] may move to [to], for [because]. */
        fun allow(from: Collection<S>, to: S, because: String) = from.forEach { allow(it, listOf(to), because) }

        /** [from] may move to each of [to], for [because]. */
        fun allow(from: S, to: Collection<S>, because: String) {
            require(because.isNotBlank()) { "every move needs its reason" }
            to.forEach { rows += Transition(from, it, because) }
        }

        /** [state] may last at most [limit] before the owner of the machine moves it on. */
        fun limit(state: S, limit: Duration) {
            require(!limit.isNegative && !limit.isZero) { "a time limit must be positive" }
            limits[state] = limit
        }

        internal fun build(): StateMachine<S> {
            val duplicates = rows.groupBy { it.from to it.to }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "moves listed twice: $duplicates" }
            require(rows.none { it.from == it.to }) { "staying in a state is not a move" }
            val strangers = rows.flatMap { listOf(it.from, it.to) }.toSet() - states.toSet()
            require(strangers.isEmpty()) { "not states of this table: $strangers" }
            return StateMachine(states, rows.toList(), limits.toMap())
        }
    }

    companion object {
        /** Builds the table for all [states] (pass `MyState.entries`). */
        fun <S : Enum<S>> table(states: List<S>, rows: Builder<S>.() -> Unit): StateMachine<S> = Builder(states).apply(rows).build()
    }
}

/**
 * The checks every state machine's tests run: each move has a reason, every state can be reached from [start] (the first
 * state by default), and, when the machine has its own decision function that adds conditions or derives the next state
 * ([decides]: a permission check, a check result), that function never allows a move the table does not have. Pass the
 * real decision function, not the table's own `canMove`, or the last check proves nothing. Returns the problems found;
 * an empty list means the table is sound.
 */
fun <S : Enum<S>> StateMachine<S>.tableProblems(decides: ((S, S) -> Boolean)? = null, start: S = states.first()): List<String> = buildList {
    val listed = transitions.flatMap { listOf(it.from, it.to) }.toSet()
    (listed - states.toSet()).forEach { add("$it is used in the table but is not a state") }
    transitions.filter { it.reason.isBlank() }.forEach { add("${it.from} to ${it.to} has no reason") }
    if (decides != null) {
        for (from in states) {
            for (to in states) {
                if (from != to && decides(from, to) && !canMove(from, to)) add("$from to $to is allowed outside the table")
            }
        }
    }
    val reachable = mutableSetOf<S>()
    val queue = ArrayDeque(listOf(start))
    while (queue.isNotEmpty()) {
        val s = queue.removeFirst()
        if (reachable.add(s)) queue.addAll(allowed.getValue(s))
    }
    (states.toSet() - reachable).forEach { add("$it can never be reached") }
}
