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

/**
 * Risk classes (VAN-POL-001 section 5). Context may raise, never lower.
 * [wireName] is the explicit wire representation (never rely on enum .name).
 */
enum class RiskClass(val level: Int, val wireName: String) {
    R0(0, "R0"),
    R1(1, "R1"),
    R2(2, "R2"),
    R3(3, "R3");

    companion object {
        fun fromWire(value: String): RiskClass =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown RiskClass wire value: $value")
    }
}

/** Publisher trust tiers; [wireName] matches the shared tool-manifest schema. */
enum class Publisher(val wireName: String) {
    FIRST_PARTY("first-party"),
    VERIFIED_THIRD_PARTY("verified-third-party"),
    COMMUNITY("community");

    companion object {
        fun fromWire(value: String): Publisher =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown Publisher wire value: $value")
    }
}

/** Supported platforms; [wireName] matches the shared tool-manifest schema. */
enum class Platform(val wireName: String) {
    ANDROID("android"),
    WINDOWS("windows"),
    LINUX("linux");

    companion object {
        fun fromWire(value: String): Platform =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown Platform wire value: $value")
    }
}

/** Idempotency contract; [wireName] matches the shared tool-manifest schema. */
enum class Idempotency(val wireName: String) {
    TRUE("true"),
    FALSE("false"),
    CONDITIONAL("conditional");

    companion object {
        fun fromWire(value: String): Idempotency =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown Idempotency wire value: $value")
    }
}
