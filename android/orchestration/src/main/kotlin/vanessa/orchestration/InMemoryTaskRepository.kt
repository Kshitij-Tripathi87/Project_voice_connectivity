package vanessa.orchestration

import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalStatus
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.model.TaskEvent
import vanessa.orchestration.model.TaskRecord
import vanessa.orchestration.ports.RepositoryConflict
import vanessa.orchestration.ports.TaskRepository
import vanessa.orchestration.ports.TaskUpdates
import java.time.Instant

/**
 * Reference in-memory [TaskRepository] with the same transaction semantics
 * (compare-and-set transitions, one-time approval consumption, recovery
 * sweep) as the Python SQLite store.
 *
 * NOT durable: it exists for JVM tests and the Day-1 pilot shell. Production
 * Android persistence replaces it with an encrypted Room database using the
 * identical [TaskRepository] contract (Day 2); no orchestrator code changes.
 */
class InMemoryTaskRepository(
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : TaskRepository {

    private val tasks = LinkedHashMap<String, TaskRecord>()
    private val eventsByTask = LinkedHashMap<String, MutableList<TaskEvent>>()
    private val approvals = LinkedHashMap<String, ApprovalRow>()
    private var nextEventId = 1L

    private data class ApprovalRow(
        val taskId: String,
        val challengeId: String,
        val transferDigest: String,
        val policyDigest: String,
        val expiresAt: String,
        var status: ApprovalStatus,
    )

    private fun nowIso(): String = Instant.ofEpochMilli(clockMillis()).toString()

    @Synchronized
    override fun createTask(task: TaskRecord, eventType: String, event: Map<String, Any?>) {
        require(task.taskId !in tasks) { "task already exists: ${task.taskId}" }
        tasks[task.taskId] = task
        appendEvent(task.taskId, null, task.state, eventType, event, task.updatedAt)
    }

    @Synchronized
    override fun getTask(taskId: String): TaskRecord =
        tasks[taskId] ?: throw IllegalArgumentException("unknown task: $taskId")

    /** All tasks in creation order (reference/test helper; not part of the port). */
    @Synchronized
    fun allTasks(): List<TaskRecord> = tasks.values.toList()

    @Synchronized
    override fun transition(
        taskId: String,
        expected: Set<OrchestrationState>,
        newState: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        updates: TaskUpdates,
    ) {
        val current = getTask(taskId)
        if (current.state !in expected) {
            throw RepositoryConflict(
                "task $taskId is ${current.state.wireName}; expected one of ${expected.map { it.wireName }}",
            )
        }
        if (!OrchestrationState.canTransition(current.state, newState)) {
            throw IllegalTransitionException(current.state, newState)
        }
        val updated = current.copy(
            state = newState,
            candidates = updates.candidatesJson?.let { parseCandidates(it) } ?: current.candidates,
            selectedCandidateId = updates.selectedCandidateId ?: current.selectedCandidateId,
            challenge = updates.challengeJson?.let { parseChallenge(it) } ?: current.challenge,
            result = updates.resultJson?.let { parseResult(it) } ?: current.result,
            lastError = updates.lastError ?: current.lastError,
            updatedAt = nowIso(),
            version = current.version + 1,
        )
        tasks[taskId] = updated
        appendEvent(taskId, current.state, newState, eventType, event, updated.updatedAt)
    }

    @Synchronized
    override fun createChallenge(challenge: ApprovalChallenge) {
        val current = getTask(challenge.taskId)
        transitionInternal(
            current,
            OrchestrationState.AWAITING_APPROVAL,
            "approval_challenge_created",
            mapOf("challenge_id" to challenge.challengeId),
            challenge = challenge,
        )
        approvals[challenge.challengeId] = ApprovalRow(
            taskId = challenge.taskId,
            challengeId = challenge.challengeId,
            transferDigest = challenge.transferDigest,
            policyDigest = challenge.policyDigest,
            expiresAt = challenge.expiresAt,
            status = ApprovalStatus.PENDING,
        )
    }

    @Synchronized
    override fun approveChallenge(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
        method: String,
        assertionId: String,
    ) {
        val row = pendingApproval(taskId, challengeId, transferDigest, policyDigest)
        row.status = ApprovalStatus.APPROVED
        transitionInternal(
            getTask(taskId),
            OrchestrationState.APPROVED,
            "approval_granted",
            mapOf("challenge_id" to challengeId, "method" to method, "assertion_id" to assertionId),
        )
    }

    @Synchronized
    override fun claimTransferDispatch(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
    ): ApprovalChallenge {
        val row = pendingApproval(taskId, challengeId, transferDigest, policyDigest, allowApproved = true)
        if (row.status != ApprovalStatus.APPROVED) {
            throw RepositoryConflict("approval ${row.status.wireName} cannot be consumed")
        }
        // Consume before any external call; the orchestrator dispatches only
        // after this method returns.
        row.status = ApprovalStatus.CONSUMED
        val challenge = getTask(taskId).challenge
            ?: throw RepositoryConflict("task $taskId has no challenge")
        transitionInternal(
            getTask(taskId),
            OrchestrationState.TRANSFER_DISPATCHING,
            "transfer_dispatch_claimed",
            mapOf("challenge_id" to challengeId),
        )
        return challenge
    }

    @Synchronized
    override fun recordTransferResult(
        taskId: String,
        newState: OrchestrationState,
        result: Map<String, Any?>?,
        error: String?,
    ) {
        val current = getTask(taskId)
        val resultJson = result?.let { vanessa.policy.CanonicalJson.serialize(it, asciiOnly = false) }
        transitionInternal(
            current,
            newState,
            "transfer_result_recorded",
            mapOf("state" to newState.wireName, "error" to error),
            result = resultJson?.let { parseResult(it) },
            resultRecorded = resultJson != null,
            lastError = error,
        )
    }

    @Synchronized
    override fun recoverAfterRestart() {
        for (task in tasks.values.toList()) {
            when (task.state) {
                OrchestrationState.SEARCH_DISPATCHING -> transitionInternal(
                    task, OrchestrationState.PLANNED, "recovery_search_retryable",
                    mapOf("reason" to "process_restart"),
                    lastError = "Search interrupted by restart; safe to retry.",
                )
                OrchestrationState.TRANSFER_DISPATCHING -> transitionInternal(
                    task, OrchestrationState.OUTCOME_UNKNOWN, "recovery_transfer_unknown",
                    mapOf("reason" to "process_restart"),
                    lastError = "Process restarted during transfer; outcome unknown. " +
                        "Reconcile on the PC before any new attempt; never replayed automatically.",
                )
                OrchestrationState.AWAITING_APPROVAL, OrchestrationState.APPROVED -> {
                    val challenge = task.challenge
                    if (challenge != null && Instant.parse(challenge.expiresAt).toEpochMilli() <= clockMillis()) {
                        approvals[challenge.challengeId]?.status = ApprovalStatus.EXPIRED
                        transitionInternal(
                            task, OrchestrationState.EXPIRED, "recovery_challenge_expired",
                            mapOf("challenge_id" to challenge.challengeId),
                            lastError = "Approval challenge expired.",
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    @Synchronized
    override fun events(taskId: String): List<TaskEvent> =
        eventsByTask[taskId]?.toList() ?: emptyList()

    @Synchronized
    private fun transitionInternal(
        current: TaskRecord,
        newState: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        challenge: ApprovalChallenge? = null,
        result: Map<String, Any?>? = null,
        resultRecorded: Boolean = false,
        lastError: String? = null,
    ) {
        if (!OrchestrationState.canTransition(current.state, newState)) {
            throw IllegalTransitionException(current.state, newState)
        }
        val updated = current.copy(
            state = newState,
            selectedCandidateId = challenge?.candidateId ?: current.selectedCandidateId,
            challenge = challenge ?: current.challenge,
            result = if (resultRecorded) result else current.result,
            lastError = lastError ?: current.lastError,
            updatedAt = nowIso(),
            version = current.version + 1,
        )
        tasks[current.taskId] = updated
        appendEvent(current.taskId, current.state, newState, eventType, event, updated.updatedAt)
    }

    private fun pendingApproval(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
        allowApproved: Boolean = false,
    ): ApprovalRow {
        val row = approvals[challengeId]
            ?: throw RepositoryConflict("unknown approval challenge: $challengeId")
        if (row.taskId != taskId) throw RepositoryConflict("challenge does not belong to task $taskId")
        if (row.transferDigest != transferDigest || row.policyDigest != policyDigest) {
            throw RepositoryConflict("approval digests do not match the minted challenge")
        }
        if (Instant.parse(row.expiresAt).toEpochMilli() <= clockMillis()) {
            row.status = ApprovalStatus.EXPIRED
            throw RepositoryConflict("approval challenge expired")
        }
        val allowed = if (allowApproved) {
            row.status == ApprovalStatus.APPROVED || row.status == ApprovalStatus.PENDING
        } else {
            row.status == ApprovalStatus.PENDING
        }
        if (!allowed && row.status != ApprovalStatus.APPROVED) {
            throw RepositoryConflict("approval is ${row.status.wireName}")
        }
        if (!allowApproved && row.status != ApprovalStatus.PENDING) {
            throw RepositoryConflict("approval is ${row.status.wireName}")
        }
        return row
    }

    private fun appendEvent(
        taskId: String,
        from: OrchestrationState?,
        to: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        occurredAt: String,
    ) {
        val list = eventsByTask.getOrPut(taskId) { ArrayList() }
        list.add(
            TaskEvent(
                eventId = nextEventId++,
                taskId = taskId,
                fromState = from,
                toState = to,
                eventType = eventType,
                event = event,
                occurredAt = occurredAt,
            ),
        )
    }

    private fun parseCandidates(json: String): List<FileCandidate> {
        val raw = MiniJson.parse(json) as List<*>
        return raw.map { item ->
            item as Map<*, *>
            FileCandidate(
                candidateId = item["candidate_id"] as String,
                path = item["path"] as String,
                name = item["name"] as String,
                size = (item["size"] as Number).toLong(),
                modTime = item["mod_time"] as String,
                sha256 = item["sha256"] as String,
            )
        }
    }

    private fun parseChallenge(json: String): ApprovalChallenge {
        val item = MiniJson.parse(json) as Map<*, *>
        return ApprovalChallenge(
            challengeId = item["challenge_id"] as String,
            taskId = item["task_id"] as String,
            candidateId = item["candidate_id"] as String,
            source = item["source"] as String,
            destination = item["destination"] as String,
            size = (item["size"] as Number).toLong(),
            sha256 = item["sha256"] as String,
            expiresAt = item["expires_at"] as String,
            transferDigest = item["transfer_digest"] as String,
            policyDigest = item["policy_digest"] as String,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseResult(json: String): Map<String, Any?> =
        MiniJson.parse(json) as Map<String, Any?>
}
