package vanessa.app.data.room

import vanessa.app.data.crypto.FieldCipher
import vanessa.app.transport.JsonWire
import vanessa.orchestration.IllegalTransitionException
import vanessa.orchestration.OrchestrationState
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalStatus
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.model.FileSearchPlan
import vanessa.orchestration.model.TaskEvent
import vanessa.orchestration.model.TaskRecord
import vanessa.orchestration.ports.RepositoryConflict
import vanessa.orchestration.ports.TaskRepository
import vanessa.orchestration.ports.TaskUpdates
import java.time.Instant

/**
 * Durable [TaskRepository] backed by Room.
 *
 * Semantics mirror the Python SQLite store and [vanessa.orchestration.InMemoryTaskRepository]:
 * compare-and-set transitions, append-only events, one approval row per
 * challenge consumed exactly once, and a recovery sweep that never replays
 * an uncertain transfer. Every mutating method runs in a single transaction;
 * JSON-bearing columns are AES-GCM encrypted with a Keystore-backed key.
 */
class RoomTaskRepository(
    private val db: VanessaDatabase,
    private val cipher: FieldCipher,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : TaskRepository {

    private fun nowIso(): String = Instant.ofEpochMilli(clockMillis()).toString()
    private fun enc(plain: String): String = cipher.encrypt(plain)
    private fun dec(encoded: String): String = cipher.decrypt(encoded)

    override fun createTask(task: TaskRecord, eventType: String, event: Map<String, Any?>) {
        db.runInTransaction {
            db.dao().insertTask(task.toEntity())
            appendEvent(task.taskId, null, task.state, eventType, event, task.updatedAt)
        }
    }

    override fun getTask(taskId: String): TaskRecord {
        val entity = db.dao().getTask(taskId)
            ?: throw IllegalArgumentException("unknown task: $taskId")
        return entity.toRecord()
    }

    /** All tasks in creation order (UI history; not part of the port). */
    fun allTasks(): List<TaskRecord> = db.dao().getAllTasks().map { it.toRecord() }

    override fun transition(
        taskId: String,
        expected: Set<OrchestrationState>,
        newState: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        updates: TaskUpdates,
    ) {
        db.runInTransaction {
            val current = db.dao().getTask(taskId)
                ?: throw IllegalArgumentException("unknown task: $taskId")
            val currentState = OrchestrationState.fromWire(current.state)
            if (currentState !in expected) {
                throw RepositoryConflict(
                    "task $taskId is ${current.state}; expected one of ${expected.map { it.wireName }}",
                )
            }
            if (!OrchestrationState.canTransition(currentState, newState)) {
                throw IllegalTransitionException(currentState, newState)
            }
            val updated = current.copy(
                state = newState.wireName,
                candidatesJsonEnc = updates.candidatesJson?.let { enc(it) } ?: current.candidatesJsonEnc,
                selectedCandidateId = updates.selectedCandidateId ?: current.selectedCandidateId,
                challengeJsonEnc = updates.challengeJson?.let { enc(it) } ?: current.challengeJsonEnc,
                resultJsonEnc = updates.resultJson?.let { enc(it) } ?: current.resultJsonEnc,
                lastErrorEnc = updates.lastError?.let { enc(it) } ?: current.lastErrorEnc,
                updatedAt = nowIso(),
                version = current.version + 1,
            )
            db.dao().updateTask(updated)
            appendEvent(taskId, currentState, newState, eventType, event, updated.updatedAt)
        }
    }

    override fun createChallenge(challenge: ApprovalChallenge) {
        db.runInTransaction {
            val current = db.dao().getTask(challenge.taskId)
                ?: throw IllegalArgumentException("unknown task: ${challenge.taskId}")
            val currentState = OrchestrationState.fromWire(current.state)
            if (!OrchestrationState.canTransition(currentState, OrchestrationState.AWAITING_APPROVAL)) {
                throw IllegalTransitionException(currentState, OrchestrationState.AWAITING_APPROVAL)
            }
            val updated = current.copy(
                state = OrchestrationState.AWAITING_APPROVAL.wireName,
                selectedCandidateId = challenge.candidateId,
                challengeJsonEnc = enc(JsonWire.write(challengeMap(challenge))),
                updatedAt = nowIso(),
                version = current.version + 1,
            )
            db.dao().updateTask(updated)
            db.dao().insertApproval(
                ApprovalEntity(
                    challengeId = challenge.challengeId,
                    taskId = challenge.taskId,
                    transferDigest = challenge.transferDigest,
                    policyDigest = challenge.policyDigest,
                    expiresAt = challenge.expiresAt,
                    status = ApprovalStatus.PENDING.wireName,
                    method = null,
                    assertionEnc = null,
                ),
            )
            appendEvent(
                challenge.taskId,
                currentState,
                OrchestrationState.AWAITING_APPROVAL,
                "approval_challenge_created",
                mapOf("challenge_id" to challenge.challengeId),
                updated.updatedAt,
            )
        }
    }

    override fun approveChallenge(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
        method: String,
        assertionId: String,
    ) {
        db.runInTransaction {
            val row = pendingApprovalLocked(taskId, challengeId, transferDigest, policyDigest)
            db.dao().updateApproval(
                row.copy(
                    status = ApprovalStatus.APPROVED.wireName,
                    method = method,
                    assertionEnc = enc(assertionId),
                ),
            )
            transitionLocked(
                taskId,
                OrchestrationState.APPROVED,
                "approval_granted",
                mapOf("challenge_id" to challengeId, "method" to method, "assertion_id" to assertionId),
            )
        }
    }

    override fun claimTransferDispatch(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
    ): ApprovalChallenge {
        var claimed: ApprovalChallenge? = null
        db.runInTransaction {
            val row = pendingApprovalLocked(taskId, challengeId, transferDigest, policyDigest)
            if (row.status != ApprovalStatus.APPROVED.wireName) {
                throw RepositoryConflict("approval ${row.status} cannot be consumed")
            }
            db.dao().updateApproval(row.copy(status = ApprovalStatus.CONSUMED.wireName))
            val challenge = getTask(taskId).challenge
                ?: throw RepositoryConflict("task $taskId has no challenge")
            claimed = challenge
            transitionLocked(
                taskId,
                OrchestrationState.TRANSFER_DISPATCHING,
                "transfer_dispatch_claimed",
                mapOf("challenge_id" to challengeId),
            )
        }
        return claimed!!
    }

    override fun recordTransferResult(
        taskId: String,
        newState: OrchestrationState,
        result: Map<String, Any?>?,
        error: String?,
    ) {
        db.runInTransaction {
            val current = db.dao().getTask(taskId)
                ?: throw IllegalArgumentException("unknown task: $taskId")
            val updated = current.copy(
                state = newState.wireName,
                resultJsonEnc = result?.let { enc(JsonWire.write(it)) } ?: current.resultJsonEnc,
                lastErrorEnc = error?.let { enc(it) } ?: current.lastErrorEnc,
                updatedAt = nowIso(),
                version = current.version + 1,
            )
            val currentState = OrchestrationState.fromWire(current.state)
            if (!OrchestrationState.canTransition(currentState, newState)) {
                throw IllegalTransitionException(currentState, newState)
            }
            db.dao().updateTask(updated)
            appendEvent(
                taskId, currentState, newState, "transfer_result_recorded",
                mapOf("state" to newState.wireName, "error" to error), updated.updatedAt,
            )
        }
    }

    override fun recoverAfterRestart() {
        db.runInTransaction {
            for (entity in db.dao().getAllTasks()) {
                val record = entity.toRecord()
                when (record.state) {
                    OrchestrationState.SEARCH_DISPATCHING -> transitionLocked(
                        record.taskId,
                        OrchestrationState.PLANNED,
                        "recovery_search_retryable",
                        mapOf("reason" to "process_restart"),
                        lastError = "Search interrupted by restart; safe to retry.",
                    )
                    OrchestrationState.TRANSFER_DISPATCHING -> transitionLocked(
                        record.taskId,
                        OrchestrationState.OUTCOME_UNKNOWN,
                        "recovery_transfer_unknown",
                        mapOf("reason" to "process_restart"),
                        lastError = "Process restarted during transfer; outcome unknown. " +
                            "Reconcile on the PC before any new attempt; never replayed automatically.",
                    )
                    OrchestrationState.AWAITING_APPROVAL, OrchestrationState.APPROVED -> {
                        val challenge = record.challenge
                        if (challenge != null &&
                            Instant.parse(challenge.expiresAt).toEpochMilli() <= clockMillis()
                        ) {
                            db.dao().getApproval(challenge.challengeId)?.let { row ->
                                db.dao().updateApproval(row.copy(status = ApprovalStatus.EXPIRED.wireName))
                            }
                            transitionLocked(
                                record.taskId,
                                OrchestrationState.EXPIRED,
                                "recovery_challenge_expired",
                                mapOf("challenge_id" to challenge.challengeId),
                                lastError = "Approval challenge expired.",
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    override fun events(taskId: String): List<TaskEvent> =
        db.dao().getEvents(taskId).map { entity ->
            TaskEvent(
                eventId = entity.eventId,
                taskId = entity.taskId,
                fromState = entity.fromState?.let { OrchestrationState.fromWire(it) },
                toState = OrchestrationState.fromWire(entity.toState),
                eventType = entity.eventType,
                event = JsonWire.parseObject(dec(entity.eventJsonEnc)),
                occurredAt = entity.occurredAt,
            )
        }

    // ------------------------------------------------------------ internals

    private fun pendingApprovalLocked(
        taskId: String,
        challengeId: String,
        transferDigest: String,
        policyDigest: String,
    ): ApprovalEntity {
        val row = db.dao().getApproval(challengeId)
            ?: throw RepositoryConflict("unknown approval challenge: $challengeId")
        if (row.taskId != taskId) throw RepositoryConflict("challenge does not belong to task $taskId")
        if (row.transferDigest != transferDigest || row.policyDigest != policyDigest) {
            throw RepositoryConflict("approval digests do not match the minted challenge")
        }
        if (Instant.parse(row.expiresAt).toEpochMilli() <= clockMillis()) {
            db.dao().updateApproval(row.copy(status = ApprovalStatus.EXPIRED.wireName))
            throw RepositoryConflict("approval challenge expired")
        }
        return row
    }

    private fun transitionLocked(
        taskId: String,
        newState: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        lastError: String? = null,
    ) {
        val current = db.dao().getTask(taskId)!!
        val currentState = OrchestrationState.fromWire(current.state)
        if (!OrchestrationState.canTransition(currentState, newState)) {
            throw IllegalTransitionException(currentState, newState)
        }
        val updated = current.copy(
            state = newState.wireName,
            lastErrorEnc = lastError?.let { enc(it) } ?: current.lastErrorEnc,
            updatedAt = nowIso(),
            version = current.version + 1,
        )
        db.dao().updateTask(updated)
        appendEvent(taskId, currentState, newState, eventType, event, updated.updatedAt)
    }

    private fun appendEvent(
        taskId: String,
        from: OrchestrationState?,
        to: OrchestrationState,
        eventType: String,
        event: Map<String, Any?>,
        occurredAt: String,
    ) {
        db.dao().insertEvent(
            EventEntity(
                taskId = taskId,
                fromState = from?.wireName,
                toState = to.wireName,
                eventType = eventType,
                eventJsonEnc = enc(JsonWire.write(event)),
                occurredAt = occurredAt,
            ),
        )
    }

    private fun TaskRecord.toEntity(): TaskEntity = TaskEntity(
        taskId = taskId,
        state = state.wireName,
        planJsonEnc = enc(JsonWire.write(planMap(plan))),
        envelopeJsonEnc = enc(JsonWire.write(envelope)),
        candidatesJsonEnc = enc(JsonWire.write(candidates.map { candidateMap(it) })),
        selectedCandidateId = selectedCandidateId,
        challengeJsonEnc = challenge?.let { enc(JsonWire.write(challengeMap(it))) },
        resultJsonEnc = result?.let { enc(JsonWire.write(it)) },
        lastErrorEnc = lastError?.let { enc(it) },
        createdAt = createdAt,
        updatedAt = updatedAt,
        version = version,
    )

    private fun TaskEntity.toRecord(): TaskRecord {
        val planObj = JsonWire.parseObject(dec(planJsonEnc))
        val plan = FileSearchPlan(
            searchPattern = planObj["search_pattern"] as String,
            readRoot = planObj["read_root"] as String,
            writeRoot = planObj["write_root"] as String,
            targetDeviceId = planObj["target_device_id"] as String,
            expiresInSeconds = (planObj["expires_in_seconds"] as Number).toLong(),
            maxRuntimeSeconds = (planObj["max_runtime_seconds"] as Number).toLong(),
            maxOutputBytes = (planObj["max_output_bytes"] as Number).toLong(),
        )
        val candidatesRaw = JsonWire.parse(dec(candidatesJsonEnc)) as List<*>
        val candidates = candidatesRaw.map { item ->
            @Suppress("UNCHECKED_CAST")
            val map = item as Map<String, Any?>
            FileCandidate(
                candidateId = map["candidate_id"] as String,
                path = map["path"] as String,
                name = map["name"] as String,
                size = (map["size"] as Number).toLong(),
                modTime = map["mod_time"] as String,
                sha256 = map["sha256"] as String,
            )
        }
        val challenge = challengeJsonEnc?.let { parseChallenge(JsonWire.parseObject(dec(it))) }
        @Suppress("UNCHECKED_CAST")
        val result = resultJsonEnc?.let { JsonWire.parseObject(dec(it)) as Map<String, Any?> }
        return TaskRecord(
            taskId = taskId,
            state = OrchestrationState.fromWire(state),
            plan = plan,
            envelope = JsonWire.parseObject(dec(envelopeJsonEnc)),
            candidates = candidates,
            selectedCandidateId = selectedCandidateId,
            challenge = challenge,
            result = result,
            lastError = lastErrorEnc?.let { dec(it) },
            createdAt = createdAt,
            updatedAt = updatedAt,
            version = version,
        )
    }

    private fun parseChallenge(map: Map<String, Any?>): ApprovalChallenge = ApprovalChallenge(
        challengeId = map["challenge_id"] as String,
        taskId = map["task_id"] as String,
        candidateId = map["candidate_id"] as String,
        source = map["source"] as String,
        destination = map["destination"] as String,
        size = (map["size"] as Number).toLong(),
        sha256 = map["sha256"] as String,
        expiresAt = map["expires_at"] as String,
        transferDigest = map["transfer_digest"] as String,
        policyDigest = map["policy_digest"] as String,
    )

    private fun planMap(plan: FileSearchPlan): Map<String, Any?> = linkedMapOf(
        "search_pattern" to plan.searchPattern,
        "read_root" to plan.readRoot,
        "write_root" to plan.writeRoot,
        "target_device_id" to plan.targetDeviceId,
        "expires_in_seconds" to plan.expiresInSeconds,
        "max_runtime_seconds" to plan.maxRuntimeSeconds,
        "max_output_bytes" to plan.maxOutputBytes,
    )

    private fun candidateMap(candidate: FileCandidate): Map<String, Any?> = linkedMapOf(
        "candidate_id" to candidate.candidateId,
        "path" to candidate.path,
        "name" to candidate.name,
        "size" to candidate.size,
        "mod_time" to candidate.modTime,
        "sha256" to candidate.sha256,
    )

    private fun challengeMap(challenge: ApprovalChallenge): Map<String, Any?> = linkedMapOf(
        "challenge_id" to challenge.challengeId,
        "task_id" to challenge.taskId,
        "candidate_id" to challenge.candidateId,
        "source" to challenge.source,
        "destination" to challenge.destination,
        "size" to challenge.size,
        "sha256" to challenge.sha256,
        "expires_at" to challenge.expiresAt,
        "transfer_digest" to challenge.transferDigest,
        "policy_digest" to challenge.policyDigest,
    )
}
