package vanessa.orchestration

import vanessa.orchestration.model.ApprovalMethod
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.model.FileCandidate
import vanessa.orchestration.model.FileSearchPlan
import vanessa.orchestration.model.requireSafeDestinationName
import vanessa.orchestration.ports.Clock
import vanessa.orchestration.ports.GrantRootProvider
import vanessa.orchestration.ports.IdGenerator
import vanessa.orchestration.ports.PcWorkerGateway
import vanessa.orchestration.ports.RejectAllApprovalVerifier
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PhoneOrchestratorTest {

    private val sha = "0123456789abcdef".repeat(4)
    private val deviceId = "11111111-2222-3333-4444-555555555555"
    private val readRoot = "C:/grantroot"
    private val writeRoot = "C:/writeroot"

    private val nowMillis = AtomicLong(1_767_225_600_000L) // 2026-01-01T00:00:00Z
    private val idCounter = AtomicLong(0)

    private val clock = Clock { nowMillis.get() }
    private val ids = IdGenerator { "00000000-0000-4000-8000-%012d".format(idCounter.incrementAndGet()) }
    private val grants = GrantRootProvider {
        mapOf(
            "filesystem.read" to listOf(readRoot),
            "filesystem.write" to listOf(writeRoot),
        )
    }

    private class FakeGateway : PcWorkerGateway {
        var accepted = true
        var searchHandler: () -> List<Map<String, Any?>> = { emptyList() }
        var transferHandler: (Map<String, Any?>) -> Map<String, Any?> = { emptyMap() }
        var transferCalls = 0
        var acceptCalls = 0

        override fun accept(envelope: Map<String, Any?>): Map<String, Any?> {
            acceptCalls++
            return if (accepted) mapOf("accepted" to true) else mapOf("error" to "rejected")
        }

        override fun search(taskId: String, pattern: String): List<Map<String, Any?>> = searchHandler()

        override fun transfer(request: Map<String, Any?>): Map<String, Any?> {
            transferCalls++
            return transferHandler(request)
        }
    }

    private class AcceptingVerifier : vanessa.orchestration.ports.ApprovalVerifier {
        override fun verify(
            taskId: String,
            challenge: vanessa.orchestration.model.ApprovalChallenge,
            proof: ApprovalProof,
        ): Boolean = proof.assertionId == "trusted-ui-assertion"
    }

    private lateinit var gateway: FakeGateway
    private lateinit var repo: InMemoryTaskRepository
    private lateinit var orchestrator: PhoneOrchestrator

    private fun workerCandidate(
        path: String = "$readRoot/report.pdf",
        name: String = "report.pdf",
        size: Long = 123L,
        modTime: String = "2026-01-01T00:00:00Z",
    ): Map<String, Any?> = mapOf(
        "path" to path,
        "name" to name,
        "size" to size,
        "mod_time" to modTime,
        "sha256" to sha,
    )

    private fun plan(read: String = readRoot) = FileSearchPlan(
        searchPattern = "report.pdf",
        readRoot = read,
        writeRoot = writeRoot,
        targetDeviceId = deviceId,
    )

    private fun succeededResult(taskId: String): Map<String, Any?> = mapOf(
        "task_id" to taskId,
        "state" to "succeeded",
        "exit_class" to "SUCCESS",
        "verification_verdict" to "pass",
        "content_hash" to sha,
    )

    @BeforeTest
    fun setUp() {
        gateway = FakeGateway()
        repo = InMemoryTaskRepository { nowMillis.get() }
        orchestrator = PhoneOrchestrator(
            repository = repo,
            pc = gateway,
            issuerDeviceId = UUID.randomUUID().toString(),
            approvalVerifier = AcceptingVerifier(),
            grantedRootsProvider = grants,
            clock = clock,
            idGenerator = ids,
        )
    }

    @AfterTest
    fun tearDown() = Unit

    private fun proof() = ApprovalProof(ApprovalMethod.SECURE_UI, "trusted-ui-assertion")

    @Test
    fun happyPathReachesSucceededOnlyAfterVerifiedResult() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        var dispatchedTaskId = ""
        gateway.transferHandler = { request ->
            dispatchedTaskId = request["task_id"] as String
            succeededResult(dispatchedTaskId)
        }

        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        assertEquals(1, candidates.size)

        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        assertEquals("$writeRoot/report.pdf", challenge.destination)
        assertEquals(OrchestrationState.AWAITING_APPROVAL, repo.getTask(taskId).state)

        orchestrator.approveTransfer(taskId, challenge.challengeId, challenge.transferDigest, proof())
        assertEquals(OrchestrationState.APPROVED, repo.getTask(taskId).state)

        orchestrator.dispatchTransfer(taskId)
        val finished = repo.getTask(taskId)
        assertEquals(OrchestrationState.SUCCEEDED, finished.state)
        assertEquals(sha, challenge.sha256)
        assertEquals(1, gateway.transferCalls)
    }

    @Test
    fun searchTransportLossReturnsToPlannedForSafeRetry() {
        gateway.searchHandler = { throw IOException("connection reset") }
        val taskId = orchestrator.createFileTask(plan())
        assertFailsWith<OrchestrationError> { orchestrator.runSearch(taskId) }
        assertEquals(OrchestrationState.PLANNED, repo.getTask(taskId).state)
        assertTrue(repo.getTask(taskId).candidates.isEmpty())
    }

    @Test
    fun lostTransferResponseBecomesOutcomeUnknownAndIsNeverReplayed() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        gateway.transferHandler = { throw IOException("response lost") }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        orchestrator.approveTransfer(taskId, challenge.challengeId, challenge.transferDigest, proof())

        assertFailsWith<OrchestrationError> { orchestrator.dispatchTransfer(taskId) }
        assertEquals(OrchestrationState.OUTCOME_UNKNOWN, repo.getTask(taskId).state)
        assertEquals(1, gateway.transferCalls)

        // A second dispatch must not reach the PC again.
        assertFailsWith<OrchestrationError> { orchestrator.dispatchTransfer(taskId) }
        assertEquals(1, gateway.transferCalls)
        assertEquals(OrchestrationState.OUTCOME_UNKNOWN, repo.getTask(taskId).state)
    }

    @Test
    fun wrongDigestAndUntrustedProofAreRejected() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)

        assertFailsWith<ApprovalRejected> {
            orchestrator.approveTransfer(taskId, challenge.challengeId, "0".repeat(64), proof())
        }
        assertFailsWith<ApprovalRejected> {
            orchestrator.approveTransfer(
                taskId, challenge.challengeId, challenge.transferDigest,
                ApprovalProof(ApprovalMethod.SECURE_UI, "voice-transcript"),
            )
        }
        assertEquals(OrchestrationState.AWAITING_APPROVAL, repo.getTask(taskId).state)
    }

    @Test
    fun rejectAllVerifierBlocksEvenExactDigestApproval() {
        val strict = PhoneOrchestrator(
            repository = repo,
            pc = gateway,
            issuerDeviceId = UUID.randomUUID().toString(),
            approvalVerifier = RejectAllApprovalVerifier,
            grantedRootsProvider = grants,
            clock = clock,
            idGenerator = ids,
        )
        gateway.searchHandler = { listOf(workerCandidate()) }
        val taskId = strict.createFileTask(plan())
        val candidates = strict.runSearch(taskId)
        val challenge = strict.prepareTransfer(taskId, candidates[0].candidateId)
        assertFailsWith<ApprovalRejected> {
            strict.approveTransfer(taskId, challenge.challengeId, challenge.transferDigest, proof())
        }
    }

    @Test
    fun rejectBlocksTaskWithoutDispatch() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        orchestrator.rejectTransfer(taskId)
        assertEquals(OrchestrationState.BLOCKED, repo.getTask(taskId).state)
        assertEquals(0, gateway.transferCalls)
    }

    @Test
    fun expiredChallengeCannotDispatch() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        gateway.transferHandler = { request -> succeededResult(request["task_id"] as String) }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        orchestrator.approveTransfer(taskId, challenge.challengeId, challenge.transferDigest, proof())

        nowMillis.addAndGet(10 * 60 * 1000L) // past the 5-minute approval TTL
        assertFailsWith<OrchestrationError> { orchestrator.dispatchTransfer(taskId) }
        assertEquals(0, gateway.transferCalls)
    }

    @Test
    fun planOutsideTrustedGrantsIsRejectedBeforePersistence() {
        assertFailsWith<OrchestrationError> {
            orchestrator.createFileTask(plan(read = "C:/elsewhere"))
        }
        assertTrue(repo.allTasks().isEmpty())
    }

    @Test
    fun hashMismatchResultFailsClosed() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        gateway.transferHandler = { request ->
            succeededResult(request["task_id"] as String) + ("content_hash" to "f".repeat(64))
        }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        orchestrator.approveTransfer(taskId, challenge.challengeId, challenge.transferDigest, proof())

        assertFailsWith<OrchestrationError> { orchestrator.dispatchTransfer(taskId) }
        assertEquals(OrchestrationState.FAILED, repo.getTask(taskId).state)
        assertTrue(repo.getTask(taskId).lastError!!.contains("verification failed"))
    }

    @Test
    fun changedCandidateBeforeApprovalIsRejected() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        val taskId = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(taskId)
        gateway.searchHandler = { listOf(workerCandidate(modTime = "2026-02-01T00:00:00Z")) }
        assertFailsWith<OrchestrationError> {
            orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        }
        assertEquals(OrchestrationState.CANDIDATES_READY, repo.getTask(taskId).state)
    }

    @Test
    fun recoverySweepMarksInterruptedTransferUnknownAndSearchRetryable() {
        gateway.searchHandler = { listOf(workerCandidate()) }
        val searchTask = orchestrator.createFileTask(plan())
        repo.transition(
            searchTask,
            setOf(OrchestrationState.PLANNED),
            OrchestrationState.SEARCH_DISPATCHING,
            "search_dispatch_started",
        )

        val transferTask = orchestrator.createFileTask(plan())
        val candidates = orchestrator.runSearch(transferTask)
        val challenge = orchestrator.prepareTransfer(transferTask, candidates[0].candidateId)
        orchestrator.approveTransfer(transferTask, challenge.challengeId, challenge.transferDigest, proof())
        repo.transition(
            transferTask,
            setOf(OrchestrationState.APPROVED),
            OrchestrationState.TRANSFER_DISPATCHING,
            "transfer_dispatch_claimed",
        )

        repo.recoverAfterRestart()
        assertEquals(OrchestrationState.PLANNED, repo.getTask(searchTask).state)
        assertEquals(OrchestrationState.OUTCOME_UNKNOWN, repo.getTask(transferTask).state)
    }

    @Test
    fun candidateIdentityMatchesPythonGolden() {
        val raw = mapOf<String, Any?>(
            "path" to "C:/grant/report.pdf",
            "name" to "report.pdf",
            "size" to 123L,
            "mod_time" to "2026-01-01T00:00:00Z",
            "sha256" to sha,
        )
        val candidate = FileCandidate.fromWorker(raw)
        assertEquals("51bc89569ba52386779c7929477ebd452e108ca02bd700dd973b1d4890f1f31a", candidate.candidateId)
    }

    @Test
    fun destinationNameRejectsPaths() {
        assertEquals("report.pdf", requireSafeDestinationName("report.pdf"))
        assertFailsWith<IllegalArgumentException> { requireSafeDestinationName("../report.pdf") }
        assertFailsWith<IllegalArgumentException> { requireSafeDestinationName("a/b.pdf") }
        assertFailsWith<IllegalArgumentException> { requireSafeDestinationName("C:report.pdf") }
        assertFailsWith<IllegalArgumentException> { requireSafeDestinationName("..") }
    }
}
