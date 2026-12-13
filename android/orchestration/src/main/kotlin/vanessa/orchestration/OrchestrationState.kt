package vanessa.orchestration

/**
 * M4 file-transfer orchestration lifecycle.
 *
 * Distinct from the broad `vanessa.domain.TaskState`: the M4 state machine is
 * specific to one bounded task and carries the `OUTCOME_UNKNOWN` terminal
 * state, which must never be collapsed into paused/failed/succeeded.
 *
 * Wire values are the exact Python `TaskState` values.
 */
enum class OrchestrationState(val wireName: String) {
    PLANNED("planned"),
    SEARCH_DISPATCHING("search_dispatching"),
    CANDIDATES_READY("candidates_ready"),
    AWAITING_APPROVAL("awaiting_approval"),
    APPROVED("approved"),
    TRANSFER_DISPATCHING("transfer_dispatching"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    BLOCKED("blocked"),
    EXPIRED("expired"),
    OUTCOME_UNKNOWN("outcome_unknown");

    /** Immutable terminal states; no legal transition leaves them. */
    val isTerminal: Boolean
        get() = this in TERMINAL_STATES

    companion object {
        val TERMINAL_STATES: Set<OrchestrationState> = setOf(
            SUCCEEDED, FAILED, BLOCKED, EXPIRED, OUTCOME_UNKNOWN,
        )

        /**
         * Legal transitions, mirroring Python `TaskStore._transition_allowed`.
         * Terminal states map to the empty set.
         */
        val LEGAL_TRANSITIONS: Map<OrchestrationState, Set<OrchestrationState>> = mapOf(
            PLANNED to setOf(SEARCH_DISPATCHING, BLOCKED, FAILED),
            SEARCH_DISPATCHING to setOf(CANDIDATES_READY, PLANNED, FAILED),
            CANDIDATES_READY to setOf(AWAITING_APPROVAL, BLOCKED, FAILED),
            AWAITING_APPROVAL to setOf(APPROVED, EXPIRED, BLOCKED),
            APPROVED to setOf(TRANSFER_DISPATCHING, EXPIRED),
            TRANSFER_DISPATCHING to setOf(SUCCEEDED, FAILED, OUTCOME_UNKNOWN),
            SUCCEEDED to emptySet(),
            FAILED to emptySet(),
            BLOCKED to emptySet(),
            EXPIRED to emptySet(),
            OUTCOME_UNKNOWN to emptySet(),
        )

        /** Pure reducer: is [from] -> [to] a legal transition? */
        fun canTransition(from: OrchestrationState, to: OrchestrationState): Boolean =
            to in LEGAL_TRANSITIONS[from].orEmpty()

        fun fromWire(value: String): OrchestrationState =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown OrchestrationState wire value: $value")
    }
}

/** Raised when an illegal state transition is attempted. */
class IllegalTransitionException(
    val from: OrchestrationState,
    val to: OrchestrationState,
) : IllegalStateException("illegal orchestration transition ${from.wireName} → ${to.wireName}")
