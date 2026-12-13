package vanessa.orchestration

import vanessa.domain.Idempotency
import vanessa.domain.Platform
import vanessa.domain.Publisher
import vanessa.domain.RiskClass
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.model.FileSearchPlan
import vanessa.orchestration.model.TaskRecord
import vanessa.orchestration.model.requireSafeDestinationName
import vanessa.orchestration.ports.ApprovalVerifier
import vanessa.orchestration.ports.CandidateRefresher
import vanessa.orchestration.ports.Clock
import vanessa.orchestration.ports.GrantRootProvider
import vanessa.orchestration.ports.IdGenerator
import vanessa.orchestration.ports.PcWorkerGateway
import vanessa.orchestration.ports.RejectAllApprovalVerifier
import vanessa.orchestration.ports.RepositoryConflict
import vanessa.orchestration.ports.ResultVerification
import vanessa.orchestration.ports.ResultVerifier
import vanessa.orchestration.ports.TaskRepository
import vanessa.orchestration.ports.TaskUpdates
import vanessa.orchestration.protocol.TransferDigest
import vanessa.policy.ActionContext
import vanessa.policy.CanonicalJson
import vanessa.policy.Decision
import vanessa.policy.PolicyEngine
import vanessa.policy.ScopeSet
import vanessa.policy.ToolManifest
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Safe orchestration failure; no unapproved action was dispatched. */
open class OrchestrationError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Approval proof was absent, invalid, or not bound to this exact action. */
class ApprovalRejected(message: String) : OrchestrationError(message)

/**
 * Fail-closed result verification (Python `dispatch_transfer` contract):
 * SUCCEEDED requires matching task id, state `succeeded`, exit class
 * SUCCESS, verification verdict `pass`, and the exact approved SHA-256.
 */
object DefaultResultVerifier : ResultVerifier {
    override fun verify(
        taskId: String,
        challenge: ApprovalChallenge,
        result: Map<String, Any?>,
    ): ResultVerification {
        if (result["task_id"] != taskId) {
            return ResultVerification.Rejected("result task_id does not match dispatched task")
        }
        return if (result["state"] == "succeeded") {
            when {
                result["exit_class"] != "SUCCESS" ->
                    ResultVerification.Rejected("success state requires SUCCESS exit_class")
                result["verification_verdict"] != "pass" ->
                    ResultVerification.Rejected("success result lacks a passing verification verdict")
                result["content_hash"] != challenge.sha256 ->
                    ResultVerification.Rejected("success result hash does not match the approved file")
                else -> ResultVerification.Verified(OrchestrationState.SUCCEEDED, null)
            }
        } else {
            val known = setOf("failed", "cancelled", "paused", "needs_user_session", "accepted", "running")
            if (result["state"] !in known) {
                ResultVerification.Rejected("unexpected result state: ${result["state"]}")
            } else {
                ResultVerification.Verified(
                    OrchestrationState.FAILED,
                    (result["error"] as? String) ?: (result["exit_class"] as? String) ?: "worker reported failure",
                )
            }
        }
    }
}

/**
 * Authoritative phone-side state machine for one bounded PC file task.
 *
 * Kotlin port of the Python reference (`shared/python/vanessa/orchestration/
 * orchestrator.py`): validates against trusted user grants, evaluates every
 * action through the deterministic policy engine, mints digest-bound exact
 * approval challenges, consumes approval once before dispatch, verifies the
 * PC result independently, and never replays an uncertain transfer.
 */
class PhoneOrchestrator(
    private val repository: TaskRepository,
    private val pc: PcWorkerGateway,
    private val issuerDeviceId: String,
    private val approvalVerifier: ApprovalVerifier = RejectAllApprovalVerifier,
    private val resultVerifier: ResultVerifier = DefaultResultVerifier,
    private val approvalTtlMillis: Long = 5 * 60 * 1000L,
    private val grantedRootsProvider: GrantRootProvider,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val candidateRefresher: CandidateRefresher? = null,
) {

    /** Validate the plan, evaluate search policy, then persist before dispatch. */
    fun createFileTask(plan: FileSearchPlan): String {
        val readGrant = matchingGrantRoot("filesystem.read", plan.readRoot)
        matchingGrantRoot("filesystem.write", plan.writeRoot)

        val nowMillis = clock.nowEpochMillis()
        val nowIso = isoUtc(nowMillis)
        val expiresIso = isoUtc(nowMillis + plan.expiresInSeconds * 1000L)
        val planMap = linkedMapOf<String, Any?>(
            "search_pattern" to plan.searchPattern,
            "read_root" to plan.readRoot,
            "write_root" to plan.writeRoot,
            "target_device_id" to plan.targetDeviceId,
            "expires_in_seconds" to plan.expiresInSeconds,
            "max_runtime_seconds" to plan.maxRuntimeSeconds,
            "max_output_bytes" to plan.maxOutputBytes,
        )
        val payloadRef = sha256Hex(CanonicalJson.serialize(planMap, asciiOnly = false))
        val taskId = idGenerator.newId()
        val envelope = linkedMapOf<String, Any?>(
            "protocol_version" to "1.0.0",
            "message_id" to idGenerator.newId(),
            "task_id" to taskId,
            "task_revision" to 1L,
            "idempotency_key" to idGenerator.newId(),
            "issued_at" to nowIso,
            "expires_at" to expiresIso,
            "issuer_device_id" to issuerDeviceId,
            "target_device_id" to plan.targetDeviceId,
            "allowed_tools" to listOf("filesystem.search", TransferDigest.TRANSFER_TOOL_ID),
            "scopes" to linkedMapOf(
                "filesystem.read" to listOf(plan.readRoot),
                "filesystem.write" to listOf(plan.writeRoot),
            ),
            "limits" to linkedMapOf(
                "max_runtime_seconds" to plan.maxRuntimeSeconds,
                "max_output_bytes" to plan.maxOutputBytes,
            ),
            "disconnect_policy" to "continue_pre_authorized_bounded_steps",
            "approval_refs" to emptyList<String>(),
            "verification_plan_ref" to "flagship.file-transfer.sha256.v1",
            "payload_ref" to payloadRef,
        )

        val searchManifest = manifest("filesystem.search", RiskClass.R0, listOf("filesystem.read"))
        val searchPolicy = PolicyEngine(
            ScopeSet(toolScopes = mapOf("filesystem.search" to listOf("filesystem.read:$readGrant"))),
        )
        val decision = searchPolicy.evaluate(
            searchManifest,
            ActionContext(
                tool_id = searchManifest.tool_id,
                tool_version = searchManifest.version,
                arguments = mapOf("pattern" to plan.searchPattern),
                target_resource = plan.readRoot,
            ),
        )
        val allowed = decision.decision == Decision.ALLOW
        val state = if (allowed) OrchestrationState.PLANNED else OrchestrationState.BLOCKED
        val reason = if (allowed) null else (decision.denialReason ?: "search policy did not allow execution")
        val record = TaskRecord(
            taskId = taskId,
            state = state,
            plan = plan,
            envelope = envelope,
            candidates = emptyList(),
            selectedCandidateId = null,
            challenge = null,
            result = null,
            lastError = reason,
            createdAt = nowIso,
            updatedAt = nowIso,
            version = 1L,
        )
        repository.createTask(
            record,
            "task_created",
            mapOf("state" to state.wireName, "reason" to reason),
        )
        if (!allowed) throw OrchestrationError("search blocked by policy: $reason")
        return taskId
    }

    /**
     * Persist intent, durably accept on the PC, then fetch candidates.
     * Search is read-only: a lost response returns the task to PLANNED so it
     * is safe to retry after reconnect/restart.
     */
    fun runSearch(taskId: String): List<FileCandidate> {
        val task = repository.getTask(taskId)
        if (task.state != OrchestrationState.PLANNED) {
            throw OrchestrationError("task is ${task.state.wireName}; search requires planned")
        }
        repository.transition(
            taskId,
            setOf(OrchestrationState.PLANNED),
            OrchestrationState.SEARCH_DISPATCHING,
            "search_dispatch_started",
        )
        try {
            pcAcceptChecked(task.envelope)
            val candidates = pc.search(taskId, task.plan.searchPattern).map { FileCandidate.fromWorker(it) }
            repository.transition(
                taskId,
                setOf(OrchestrationState.SEARCH_DISPATCHING),
                OrchestrationState.CANDIDATES_READY,
                "search_candidates_received",
                mapOf("candidate_count" to candidates.size.toLong()),
                updates = TaskUpdates(
                    candidatesJson = CanonicalJson.serialize(
                        candidates.map { candidateMap(it) },
                        asciiOnly = false,
                    ),
                    lastError = null,
                ),
            )
            return candidates
        } catch (e: OrchestrationError) {
            repository.transition(
                taskId,
                setOf(OrchestrationState.SEARCH_DISPATCHING),
                OrchestrationState.FAILED,
                "search_failed",
                mapOf("reason" to e.message),
                updates = TaskUpdates(lastError = e.message),
            )
            throw e
        } catch (e: Exception) {
            repository.transition(
                taskId,
                setOf(OrchestrationState.SEARCH_DISPATCHING),
                OrchestrationState.PLANNED,
                "search_transport_uncertain_retryable",
                mapOf("reason" to e.javaClass.simpleName),
                updates = TaskUpdates(lastError = "Search response unavailable; safe to retry."),
            )
            throw OrchestrationError("search transport failed; task is safe to retry", e)
        }
    }

    /** Revalidate candidate identity, evaluate policy, and mint the exact challenge. */
    fun prepareTransfer(
        taskId: String,
        candidateId: String,
        destinationName: String? = null,
    ): ApprovalChallenge {
        val task = repository.getTask(taskId)
        if (task.state != OrchestrationState.CANDIDATES_READY) {
            throw OrchestrationError("transfer preparation requires candidates_ready")
        }
        val selected = task.candidates.firstOrNull { it.candidateId == candidateId }
            ?: throw OrchestrationError("candidate is not part of this task's persisted search result")
        val plan = task.plan

        // Re-accept the identical envelope (idempotent) to rehydrate the PC
        // worker after a restart, then re-search immediately before approval.
        pcAcceptChecked(task.envelope)
        val fresh = (candidateRefresher?.refresh(taskId, plan.searchPattern)
            ?: pc.search(taskId, plan.searchPattern).map { FileCandidate.fromWorker(it) })
        if (fresh.none { it.candidateId == candidateId }) {
            throw OrchestrationError("candidate changed since search; run search again and reselect")
        }

        val name = requireSafeDestinationName(destinationName ?: selected.name)
        val destination = joinPath(plan.writeRoot, name)
        val source = selected.path

        val sourceGrant = matchingGrantRoot("filesystem.read", source)
        val destinationGrant = matchingGrantRoot("filesystem.write", destination)
        val readDecision = PolicyEngine(
            ScopeSet(toolScopes = mapOf("filesystem.read" to listOf("filesystem.read:$sourceGrant"))),
        ).evaluate(
            manifest("filesystem.read", RiskClass.R0, listOf("filesystem.read")),
            ActionContext(
                tool_id = "filesystem.read",
                tool_version = "1.0.0",
                arguments = mapOf("candidate_sha256" to selected.sha256),
                target_resource = source,
            ),
        )
        val writeDecision = PolicyEngine(
            ScopeSet(toolScopes = mapOf("filesystem.write" to listOf("filesystem.write:$destinationGrant"))),
        ).evaluate(
            manifest("filesystem.write", RiskClass.R0, listOf("filesystem.write")),
            ActionContext(
                tool_id = "filesystem.write",
                tool_version = "1.0.0",
                arguments = mapOf("destination_name" to name),
                target_resource = destination,
            ),
        )

        val envelopeExpiryMillis = Instant.parse(task.envelope["expires_at"] as String).toEpochMilli()
        val expiryMillis = minOf(envelopeExpiryMillis, clock.nowEpochMillis() + approvalTtlMillis)
        val expiresAt = isoUtc(expiryMillis)

        val transferManifest = manifest(
            TransferDigest.TRANSFER_TOOL_ID,
            RiskClass.R2,
            listOf("filesystem.read", "filesystem.write"),
        )
        val transferAction = ActionContext(
            tool_id = TransferDigest.TRANSFER_TOOL_ID,
            tool_version = TransferDigest.TRANSFER_TOOL_VERSION,
            arguments = mapOf(
                "source" to source,
                "destination" to destination,
                "size" to selected.size,
                "sha256" to selected.sha256,
                "expires_at" to expiresAt,
                "candidate_id" to selected.candidateId,
            ),
            external_effect = true,
        )
        val transferDecision = PolicyEngine(
            ScopeSet(
                toolScopes = mapOf(
                    TransferDigest.TRANSFER_TOOL_ID to listOf("filesystem.read", "filesystem.write"),
                ),
            ),
        ).evaluate(transferManifest, transferAction)

        val denied = listOf(readDecision, writeDecision, transferDecision)
            .firstOrNull { it.decision == Decision.DENY }
        if (denied != null) {
            repository.transition(
                taskId,
                setOf(OrchestrationState.CANDIDATES_READY),
                OrchestrationState.BLOCKED,
                "transfer_blocked_by_policy",
                mapOf("reason" to denied.denialReason),
                updates = TaskUpdates(lastError = denied.denialReason),
            )
            throw OrchestrationError("transfer blocked by policy: ${denied.denialReason}")
        }
        if (transferDecision.decision != Decision.APPROVAL_REQUIRED || transferDecision.approvalDigest == null) {
            throw OrchestrationError("transfer policy failed closed: exact approval was not required")
        }

        val challenge = ApprovalChallenge(
            challengeId = idGenerator.newId(),
            taskId = taskId,
            candidateId = selected.candidateId,
            source = source,
            destination = destination,
            size = selected.size,
            sha256 = selected.sha256,
            expiresAt = expiresAt,
            transferDigest = TransferDigest.compute(source, destination, selected.size, selected.sha256, expiresAt),
            policyDigest = transferDecision.approvalDigest!!,
        )
        // The challenge row records the selection atomically on creation.
        repository.createChallenge(challenge)
        return challenge
    }

    /** Approve only an exact, unexpired challenge presented through a trusted verifier. */
    fun approveTransfer(
        taskId: String,
        challengeId: String,
        confirmedTransferDigest: String,
        proof: ApprovalProof,
    ) {
        val challenge = loadChallenge(taskId)
        if (challenge.challengeId != challengeId) {
            throw ApprovalRejected("challenge does not belong to this task")
        }
        if (confirmedTransferDigest != challenge.transferDigest) {
            throw ApprovalRejected("the confirmed digest does not match the displayed action")
        }
        if (!approvalVerifier.verify(taskId, challenge, proof)) {
            throw ApprovalRejected("trusted UI/OS approval assertion was not verified")
        }
        try {
            repository.approveChallenge(
                taskId, challengeId, challenge.transferDigest, challenge.policyDigest,
                proof.method.wireName, proof.assertionId,
            )
        } catch (e: RepositoryConflict) {
            throw ApprovalRejected(e.message ?: "approval rejected by store")
        }
    }

    /**
     * Consume the approval once, dispatch to the PC, and verify the result.
     * A lost response after dispatch yields OUTCOME_UNKNOWN — never a replay.
     */
    fun dispatchTransfer(taskId: String): Map<String, Any?> {
        val task = repository.getTask(taskId)
        val challenge = loadChallenge(taskId)

        // Re-accept before consuming approval (idempotent, transfers nothing).
        // If the PC is unavailable the approval remains usable.
        try {
            pcAcceptChecked(task.envelope)
        } catch (e: Exception) {
            throw OrchestrationError(
                "PC did not accept the persisted task; no transfer was sent and approval remains available",
                e,
            )
        }

        try {
            repository.claimTransferDispatch(
                taskId, challenge.challengeId, challenge.transferDigest, challenge.policyDigest,
            )
        } catch (e: RepositoryConflict) {
            throw OrchestrationError(e.message ?: "approval could not be consumed", e)
        }

        val request = linkedMapOf<String, Any?>(
            "task_id" to taskId,
            "source" to challenge.source,
            "destination" to challenge.destination,
            "size" to challenge.size,
            "sha256" to challenge.sha256,
            "approval_digest" to challenge.transferDigest,
            "expires_at" to challenge.expiresAt,
        )
        val result = try {
            pc.transfer(request)
        } catch (e: Exception) {
            // The PC may have committed before the response was lost.
            repository.recordTransferResult(
                taskId,
                OrchestrationState.OUTCOME_UNKNOWN,
                null,
                "PC response lost after dispatch; reconcile on the PC before any new attempt.",
            )
            throw OrchestrationError(
                "transfer outcome is unknown; approval was consumed and will not be replayed",
                e,
            )
        }

        return when (val verification = resultVerifier.verify(taskId, challenge, result)) {
            is ResultVerification.Rejected -> {
                repository.recordTransferResult(
                    taskId,
                    OrchestrationState.FAILED,
                    result,
                    "result verification failed: ${verification.reason}",
                )
                throw OrchestrationError("PC result rejected: ${verification.reason}")
            }
            is ResultVerification.Verified -> {
                repository.recordTransferResult(taskId, verification.state, result, verification.error)
                result
            }
        }
    }

    /** User pressed Reject on the exact approval surface; nothing is dispatched. */
    fun rejectTransfer(taskId: String, reason: String = "Rejected by user on the approval screen") {
        val task = repository.getTask(taskId)
        if (task.state != OrchestrationState.AWAITING_APPROVAL) {
            throw OrchestrationError("task is ${task.state.wireName}; only an awaiting-approval task can be rejected")
        }
        repository.transition(
            taskId,
            setOf(OrchestrationState.AWAITING_APPROVAL),
            OrchestrationState.BLOCKED,
            "approval_rejected_by_user",
            mapOf("reason" to reason),
            updates = TaskUpdates(lastError = reason),
        )
    }

    fun getTask(taskId: String): TaskRecord = repository.getTask(taskId)

    fun loadChallenge(taskId: String): ApprovalChallenge =
        repository.getTask(taskId).challenge
            ?: throw OrchestrationError("task has no approval challenge")

    private fun pcAcceptChecked(envelope: Map<String, Any?>) {
        val response = pc.accept(envelope)
        if (response["accepted"] != true) {
            throw OrchestrationError("PC rejected task envelope: ${response["error"] ?: "unknown error"}")
        }
    }

    private fun matchingGrantRoot(permission: String, path: String): String {
        val roots = grantedRootsProvider.grantedRoots()[permission].orEmpty()
        return roots.firstOrNull { PolicyEngine.pathWithin(path, it) }
            ?: throw OrchestrationError(
                "requested path is outside the trusted user-granted roots for $permission",
            )
    }

    companion object {
        private val ISO_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

        fun isoUtc(epochMillis: Long): String = ISO_FORMAT.format(Instant.ofEpochMilli(epochMillis))

        private fun manifest(toolId: String, risk: RiskClass, scopes: List<String>): ToolManifest =
            ToolManifest(
                tool_id = toolId,
                version = "1.0.0",
                publisher = Publisher.FIRST_PARTY,
                platforms = listOf(Platform.WINDOWS, Platform.LINUX),
                input_schema = mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
                risk_class = risk,
                required_scopes = scopes,
                data_classes = listOf("personal"),
                idempotency = Idempotency.CONDITIONAL,
                timeout = 300,
                verification = "sha256",
            )

        private fun candidateMap(candidate: FileCandidate): Map<String, Any?> = linkedMapOf(
            "candidate_id" to candidate.candidateId,
            "path" to candidate.path,
            "name" to candidate.name,
            "size" to candidate.size,
            "mod_time" to candidate.modTime,
            "sha256" to candidate.sha256,
        )

        private fun joinPath(root: String, name: String): String =
            if (root.endsWith("/") || root.endsWith("\\")) root + name else "$root/$name"

        private fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
