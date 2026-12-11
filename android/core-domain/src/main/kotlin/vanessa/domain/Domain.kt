package vanessa.domain

/** Durable task lifecycle states (VAN-DOM-001 section 3.1). */
enum class TaskState {
    DRAFT, PLANNED, AWAITING_APPROVAL, READY, DISPATCHED, ACCEPTED,
    RUNNING, CHECKPOINTED, NEEDS_USER_SESSION, PAUSED, VERIFYING,
    SUCCEEDED, FAILED, CANCELLED, EXPIRED
}

/** Terminal states are immutable; no transition may leave them. */
val TaskState.isTerminal: Boolean
    get() = this == TaskState.SUCCEEDED || this == TaskState.FAILED ||
        this == TaskState.CANCELLED || this == TaskState.EXPIRED

/** Risk classes (VAN-POL-001 section 5). Context may raise, never lower. */
enum class RiskClass(val level: Int) {
    R0(0), R1(1), R2(2), R3(3);
}

enum class Publisher { FIRST_PARTY, VERIFIED_THIRD_PARTY, COMMUNITY }

enum class Platform { ANDROID, WINDOWS, LINUX }

enum class Idempotency { TRUE, FALSE, CONDITIONAL }
