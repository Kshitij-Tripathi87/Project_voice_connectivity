package vanessa.orchestration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OrchestrationStateTest {

    @Test
    fun legalTransitionsMatchM4Store() {
        // The happy path through the whole lifecycle.
        val happyPath = listOf(
            OrchestrationState.PLANNED to OrchestrationState.SEARCH_DISPATCHING,
            OrchestrationState.SEARCH_DISPATCHING to OrchestrationState.CANDIDATES_READY,
            OrchestrationState.CANDIDATES_READY to OrchestrationState.AWAITING_APPROVAL,
            OrchestrationState.AWAITING_APPROVAL to OrchestrationState.APPROVED,
            OrchestrationState.APPROVED to OrchestrationState.TRANSFER_DISPATCHING,
            OrchestrationState.TRANSFER_DISPATCHING to OrchestrationState.SUCCEEDED,
        )
        for ((from, to) in happyPath) {
            assertTrue(OrchestrationState.canTransition(from, to), "$from -> $to should be legal")
        }
        // Retryable search transport failure returns to PLANNED.
        assertTrue(OrchestrationState.canTransition(OrchestrationState.SEARCH_DISPATCHING, OrchestrationState.PLANNED))
        // Approval may expire before dispatch.
        assertTrue(OrchestrationState.canTransition(OrchestrationState.APPROVED, OrchestrationState.EXPIRED))
        assertTrue(OrchestrationState.canTransition(OrchestrationState.AWAITING_APPROVAL, OrchestrationState.EXPIRED))
    }

    @Test
    fun illegalTransitionsAreRejected() {
        assertFalse(OrchestrationState.canTransition(OrchestrationState.PLANNED, OrchestrationState.APPROVED))
        assertFalse(OrchestrationState.canTransition(OrchestrationState.PLANNED, OrchestrationState.SUCCEEDED))
        assertFalse(OrchestrationState.canTransition(OrchestrationState.CANDIDATES_READY, OrchestrationState.APPROVED))
        assertFalse(OrchestrationState.canTransition(OrchestrationState.AWAITING_APPROVAL, OrchestrationState.TRANSFER_DISPATCHING))
        assertFalse(OrchestrationState.canTransition(OrchestrationState.TRANSFER_DISPATCHING, OrchestrationState.PLANNED))
        assertFalse(OrchestrationState.canTransition(OrchestrationState.APPROVED, OrchestrationState.SUCCEEDED))
    }

    @Test
    fun terminalStatesAreImmutable() {
        assertEquals(
            setOf(
                OrchestrationState.SUCCEEDED,
                OrchestrationState.FAILED,
                OrchestrationState.BLOCKED,
                OrchestrationState.EXPIRED,
                OrchestrationState.OUTCOME_UNKNOWN,
            ),
            OrchestrationState.TERMINAL_STATES,
        )
        for (terminal in OrchestrationState.TERMINAL_STATES) {
            assertTrue(terminal.isTerminal)
            for (target in OrchestrationState.entries) {
                assertFalse(
                    OrchestrationState.canTransition(terminal, target),
                    "terminal $terminal must not transition to $target",
                )
            }
        }
    }

    @Test
    fun outcomeUnknownIsTerminalAndDistinct() {
        val unknown = OrchestrationState.OUTCOME_UNKNOWN
        assertTrue(unknown.isTerminal)
        // Must never be collapsed into a neighboring state.
        assertNotEquals(OrchestrationState.FAILED, unknown)
        assertNotEquals(OrchestrationState.EXPIRED, unknown)
        assertNotEquals(OrchestrationState.SUCCEEDED, unknown)
        // Only transfer dispatching may reach it.
        val sources = OrchestrationState.LEGAL_TRANSITIONS.filterValues { unknown in it }.keys
        assertEquals(setOf(OrchestrationState.TRANSFER_DISPATCHING), sources)
        // And it is exactly what an uncertain transfer outcome maps to.
        assertTrue(OrchestrationState.canTransition(OrchestrationState.TRANSFER_DISPATCHING, unknown))
    }

    @Test
    fun wireNamesRoundTrip() {
        for (state in OrchestrationState.entries) {
            assertEquals(state, OrchestrationState.fromWire(state.wireName))
        }
        assertEquals("outcome_unknown", OrchestrationState.OUTCOME_UNKNOWN.wireName)
        assertFailsWith<IllegalArgumentException> { OrchestrationState.fromWire("paused") }
    }
}
