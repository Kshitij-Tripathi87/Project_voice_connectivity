package vanessa.orchestration.model

import vanessa.orchestration.OrchestrationState

/**
 * Strict models for the phone-side orchestration boundary (M5.1).
 *
 * Mirrors the Python reference (`shared/python/vanessa/orchestration/models.py`):
 * a model may propose a plan, but it cannot mint grants, approve an action,
 * or dispatch a tool. Constructors validate and reject malformed input;
 * unknown wire fields are rejected by the protocol mapping, not silently ignored.
 *
 * All types are immutable value objects.
 */

/** A bounded search-and-transfer plan, never an executable command. */
data class FileSearchPlan(
    val searchPattern: String,
    val readRoot: String,
    val writeRoot: String,
    val targetDeviceId: String,
    val expiresInSeconds: Long = 3600,
    val maxRuntimeSeconds: Long = 300,
    val maxOutputBytes: Long = 1_048_576,
) {
    init {
        require(searchPattern.length in 1..255) { "search_pattern length must be 1..255" }
        require(searchPattern != "." && searchPattern != "..") { "search_pattern must be a filename glob, not a path" }
        require('/' !in searchPattern && '\\' !in searchPattern && '\u0000' !in searchPattern) {
            "search_pattern must be a filename glob, not a path"
        }
        require(readRoot.length in 1..4096) { "read_root length must be 1..4096" }
        require(writeRoot.length in 1..4096) { "write_root length must be 1..4096" }
        require(isAbsolute(readRoot)) { "file roots must be absolute paths" }
        require(isAbsolute(writeRoot)) { "file roots must be absolute paths" }
        require(expiresInSeconds in 60..86400) { "expires_in_seconds out of range" }
        require(maxRuntimeSeconds in 1..3600) { "max_runtime_seconds out of range" }
        require(maxOutputBytes in 1024..16_777_216) { "max_output_bytes out of range" }
        require(isUuid(targetDeviceId)) { "target_device_id must be a UUID" }
    }

    companion object {
        /** Absolute in the platform sense, or POSIX-style ("/" or "C:/..."). */
        fun isAbsolute(path: String): Boolean =
            path.startsWith("/") || path.startsWith("\\\\") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(path)

        fun isUuid(value: String): Boolean =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
                .matches(value)
    }
}

/** Candidate metadata returned by the PC worker and retained for selection. */
data class FileCandidate(
    val candidateId: String,
    val path: String,
    val name: String,
    val size: Long,
    val modTime: String,
    val sha256: String,
) {
    init {
        require(size >= 0) { "candidate size must be >= 0" }
        require(SHA256_HEX.matches(sha256)) { "candidate sha256 must be 64 lowercase hex chars" }
    }

    companion object {
        val SHA256_HEX = Regex("^[a-f0-9]{64}$")
        private val WORKER_FIELDS = setOf("path", "name", "size", "mod_time", "sha256")

        /**
         * Build from a worker response, computing the identity digest exactly
         * as Python: SHA-256 of canonical JSON (sorted keys, compact, UTF-8,
         * ensure_ascii=False) over {path, size, mod_time, sha256}.
         *
         * Any missing or unknown field fails closed.
         */
        fun fromWorker(raw: Map<String, Any?>): FileCandidate {
            require(raw.keys == WORKER_FIELDS) { "worker candidate has missing or unknown fields" }
            val identity = mapOf(
                "path" to raw["path"],
                "size" to raw["size"],
                "mod_time" to raw["mod_time"],
                "sha256" to raw["sha256"],
            )
            val encoded = vanessa.policy.CanonicalJson.serialize(identity, asciiOnly = false)
            val id = sha256Hex(encoded)
            return FileCandidate(
                candidateId = id,
                path = raw["path"] as String,
                name = raw["name"] as String,
                size = (raw["size"] as Number).toLong(),
                modTime = raw["mod_time"] as String,
                sha256 = raw["sha256"] as String,
            )
        }

        private fun sha256Hex(s: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/** How the human approval was produced. Never parsed from model or voice output. */
enum class ApprovalMethod(val wireName: String) {
    SECURE_UI("secure_ui"),
    SYSTEM_BIOMETRIC("system_biometric");

    companion object {
        fun fromWire(value: String): ApprovalMethod =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("unknown ApprovalMethod: $value")
    }
}

/**
 * Opaque evidence from a trusted UI/OS approval adapter.
 *
 * Never construct from model output or a voice transcript. The production
 * Android adapter must verify the platform assertion before calling the
 * orchestrator; tests inject a test-only verifier.
 */
data class ApprovalProof(
    val method: ApprovalMethod,
    val assertionId: String,
) {
    init {
        require(assertionId.length in 1..256) { "assertion_id length must be 1..256" }
    }
}

/** Exact action shown to the user and bound by digests. Any change mints a new challenge. */
data class ApprovalChallenge(
    val challengeId: String,
    val taskId: String,
    val candidateId: String,
    val source: String,
    val destination: String,
    val size: Long,
    val sha256: String,
    val expiresAt: String,
    val transferDigest: String,
    val policyDigest: String,
) {
    init {
        require(size >= 0) { "challenge size must be >= 0" }
        require(FileCandidate.SHA256_HEX.matches(sha256)) { "challenge sha256 invalid" }
        require(FileCandidate.SHA256_HEX.matches(transferDigest)) { "transfer_digest invalid" }
        require(FileCandidate.SHA256_HEX.matches(policyDigest)) { "policy_digest invalid" }
    }
}

/**
 * One durable task aggregate: the journal's current view of a task.
 * Mutable fields change only through repository transactions.
 */
data class TaskRecord(
    val taskId: String,
    val state: OrchestrationState,
    val plan: FileSearchPlan,
    val envelope: Map<String, Any?>,
    val candidates: List<FileCandidate>,
    val selectedCandidateId: String?,
    val challenge: ApprovalChallenge?,
    val result: Map<String, Any?>?,
    val lastError: String?,
    val createdAt: String,
    val updatedAt: String,
    val version: Long,
)

/** One append-only journal entry. */
data class TaskEvent(
    val eventId: Long,
    val taskId: String,
    val fromState: OrchestrationState?,
    val toState: OrchestrationState,
    val eventType: String,
    val event: Map<String, Any?>,
    val occurredAt: String,
)

/** Approval row status, mirroring the Python store's CHECK constraint. */
enum class ApprovalStatus(val wireName: String) {
    PENDING("pending"),
    APPROVED("approved"),
    CONSUMED("consumed"),
    EXPIRED("expired"),
    REVOKED("revoked"),
}

/**
 * Accept exactly one filename; never a relative or absolute path.
 * Mirrors Python `safe_destination_name`.
 */
fun requireSafeDestinationName(value: String): String {
    require(value.isNotEmpty() && value != "." && value != "..") { "destination name is invalid" }
    require('\u0000' !in value) { "destination name is invalid" }
    require('/' !in value && '\\' !in value) { "destination must be a filename, not a path" }
    require(!Regex("^[A-Za-z]:").containsMatchIn(value)) { "destination must be a filename, not a path" }
    return value
}
