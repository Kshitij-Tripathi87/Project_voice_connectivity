package vanessa.orchestration.ports

import vanessa.orchestration.OrchestrationState
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.model.TaskEvent
import vanessa.orchestration.model.TaskRecord
import vanessa.policy.ActionContext
import vanessa.policy.PolicyDecision
import vanessa.policy.ScopeSet

/**
 * Ports (M5.1): the orchestration core depends only on these interfaces.
 *
 * Platform implementations (Android Room/Keystore, real transport, system
 * clock) are injected later. Every security-relevant default is fail-closed.
 */

/** Trusted user-granted scopes. Never derived from a plan or model output. */
fun interface TrustedScopeProvider {
    fun currentScopes(): ScopeSet
}

/** Deterministic policy evaluation; one authority for every action. */
fun interface PolicyEvaluator {
    fun evaluate(action: ActionContext): PolicyDecision
}

/** Compare-and-set conflict from the durable journal. */
class RepositoryConflict(message: String) : RuntimeException(message)

/**
 * Durable task journal with transaction semantics, not just CRUD.
 *
 * Every method corresponds to one atomic database transaction in the
 * implementation. Compare-and-set failures raise [RepositoryConflict].
 */
interface TaskRepository {
    fun createTask(task: TaskRecord, eventType: String, event: Map<String, Any?>)

    fun getTask(taskId: String): TaskRecord

    /** CAS transition: expected states must contain the current state. */
    fun transition(
        taskId: String,
        expected: Set<OrchestrationState>,
        newState: OrchestrationState,
        eventType: String,
        event: Map<String, Any?> = emptyMap(),
        updates: TaskUpdates = TaskUpdates(),
    )

    /** Persist challenge + pending approval row and move to AWAITING_APPROVAL, atomically. */
    fun createChallenge(challenge: ApprovalChallenge)

    /** Approve the pending challenge if digests match and it is unexpired. */
    fun approveChallenge(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
        method: String,
        assertionId: String,
    )

    /** Atomically consume the approval and claim the single dispatch attempt. */
    fun claimTransferDispatch(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
    ): ApprovalChallenge

    /** Record the verified terminal result. */
    fun recordTransferResult(
        taskId: String,
        newState: OrchestrationState,
        result: Map<String, Any?>?,
        error: String?,
    )

    /** Recovery sweep at startup; never replays a possibly-delivered transfer. */
    fun recoverAfterRestart()

    fun events(taskId: String): List<TaskEvent>
}

/** Optional per-transition column updates, mirroring the Python store's allowlist. */
data class TaskUpdates(
    val candidatesJson: String? = null,
    val selectedCandidateId: String? = null,
    val challengeJson: String? = null,
    val resultJson: String? = null,
    val lastError: String? = null,
)

/**
 * Verify a trusted user/OS assertion bound to one exact challenge.
 * Default implementations reject everything. Implementations must never
 * accept model output, voice transcripts, or a bare boolean.
 */
fun interface ApprovalVerifier {
    fun verify(taskId: String, challenge: ApprovalChallenge, proof: ApprovalProof): Boolean
}

/** Fail-closed default until a native approval adapter is installed. */
object RejectAllApprovalVerifier : ApprovalVerifier {
    override fun verify(taskId: String, challenge: ApprovalChallenge, proof: ApprovalProof): Boolean = false
}

/**
 * Transport to the PC worker (accept/search/transfer).
 *
 * Production transport is authenticated; tests use the Go worker's
 * line-delimited JSON protocol. Implementations must surface lost responses
 * as exceptions, never as success.
 */
interface PcWorkerGateway {
    fun accept(envelope: Map<String, Any?>): Map<String, Any?>
    fun search(taskId: String, pattern: String): List<Map<String, Any?>>
    fun transfer(request: Map<String, Any?>): Map<String, Any?>
}

/** Validate a worker result envelope against the approved action. */
fun interface ResultVerifier {
    fun verify(taskId: String, challenge: ApprovalChallenge, result: Map<String, Any?>): ResultVerification
}

/** Outcome of independent result verification. */
sealed interface ResultVerification {
    data class Verified(val state: OrchestrationState, val error: String?) : ResultVerification
    data class Rejected(val reason: String) : ResultVerification
}

/** Time source; injected so expiry and recovery are deterministic in tests. */
fun interface Clock {
    /** Current instant, epoch milliseconds UTC. */
    fun nowEpochMillis(): Long
}

/** Identifier source; production uses secure UUIDs, tests use deterministic fakes. */
fun interface IdGenerator {
    fun newId(): String
}

/** Supplies currently granted scope roots per permission ("filesystem.read", ...). */
fun interface GrantRootProvider {
    fun grantedRoots(): Map<String, List<String>>
}

/** The candidates fetched again immediately before minting a challenge. */
fun interface CandidateRefresher {
    fun refresh(taskId: String, pattern: String): List<FileCandidate>
}
