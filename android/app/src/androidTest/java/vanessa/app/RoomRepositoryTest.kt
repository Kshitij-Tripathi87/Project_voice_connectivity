package vanessa.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vanessa.app.data.crypto.AesGcmFieldCipher
import vanessa.app.data.crypto.AndroidKeystoreFieldCipher
import vanessa.app.data.room.RoomTaskRepository
import vanessa.app.data.room.VanessaDatabase
import vanessa.orchestration.OrchestrationState
import vanessa.orchestration.PhoneOrchestrator
import vanessa.orchestration.model.ApprovalMethod
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.model.FileSearchPlan
import vanessa.orchestration.ports.ApprovalVerifier
import vanessa.orchestration.ports.Clock
import vanessa.orchestration.ports.GrantRootProvider
import vanessa.orchestration.ports.IdGenerator
import vanessa.orchestration.ports.PcWorkerGateway
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomRepositoryTest {

    private val sha = "0123456789abcdef".repeat(4)

    private class FakeGateway(private val candidate: Map<String, Any?>) : PcWorkerGateway {
        override fun accept(envelope: Map<String, Any?>) = mapOf("accepted" to true)
        override fun search(taskId: String, pattern: String) = listOf(candidate)
        override fun transfer(request: Map<String, Any?>): Map<String, Any?> = mapOf(
            "task_id" to request["task_id"],
            "state" to "succeeded",
            "exit_class" to "SUCCESS",
            "verification_verdict" to "pass",
            "content_hash" to candidate["sha256"],
        )
    }

    private fun openDb(file: File): VanessaDatabase =
        Room.databaseBuilder(ApplicationProvider.getApplicationContext(), VanessaDatabase::class.java, file.absolutePath)
            .allowMainThreadQueries()
            .build()

    @Test
    fun keystoreCipherRoundTrips() {
        val cipher = AndroidKeystoreFieldCipher("vanessa_test_key")
        val encoded = cipher.encrypt("keystore-backed secret")
        assertFalse(encoded.contains("keystore-backed secret"))
        assertEquals("keystore-backed secret", cipher.decrypt(encoded))
    }

    @Test
    fun taskSurvivesDatabaseReopenWithEncryptedFields() {
        val file = File.createTempFile("vanessa-room-test", ".db")
        file.delete()
        val cipher = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        val candidate = mapOf<String, Any?>(
            "path" to "C:/grantroot/report.pdf",
            "name" to "report.pdf",
            "size" to 123L,
            "mod_time" to "2026-01-01T00:00:00Z",
            "sha256" to sha,
        )
        var db = openDb(file)
        val repo = RoomTaskRepository(db, cipher)
        val orchestrator = PhoneOrchestrator(
            repository = repo,
            pc = FakeGateway(candidate),
            issuerDeviceId = UUID.randomUUID().toString(),
            approvalVerifier = ApprovalVerifier { _, _, proof ->
                proof.method == ApprovalMethod.SECURE_UI && proof.assertionId.startsWith("test-")
            },
            grantedRootsProvider = GrantRootProvider {
                mapOf(
                    "filesystem.read" to listOf("C:/grantroot"),
                    "filesystem.write" to listOf("C:/writeroot"),
                )
            },
            clock = Clock { System.currentTimeMillis() },
            idGenerator = IdGenerator { UUID.randomUUID().toString() },
        )
        val taskId = orchestrator.createFileTask(
            FileSearchPlan(
                searchPattern = "report.pdf",
                readRoot = "C:/grantroot",
                writeRoot = "C:/writeroot",
                targetDeviceId = "11111111-2222-3333-4444-555555555555",
            ),
        )
        val candidates = orchestrator.runSearch(taskId)
        val challenge = orchestrator.prepareTransfer(taskId, candidates[0].candidateId)
        orchestrator.approveTransfer(
            taskId,
            challenge.challengeId,
            challenge.transferDigest,
            ApprovalProof(ApprovalMethod.SECURE_UI, "test-assertion"),
        )

        // At rest: stored plan must not contain the plaintext pattern.
        val raw = db.dao().getTask(taskId)!!
        assertFalse(raw.planJsonEnc.contains("report.pdf"))

        db.close()

        // Reopen the same file with the same cipher: full durable state.
        db = openDb(file)
        val reopened = RoomTaskRepository(db, cipher)
        val restored = reopened.getTask(taskId)
        assertEquals(taskId, restored.taskId)
        assertEquals(OrchestrationState.APPROVED, restored.state)
        assertEquals("report.pdf", restored.plan.searchPattern)
        assertEquals(1, restored.candidates.size)
        assertEquals(challenge.challengeId, restored.challenge?.challengeId)
        assertTrue(reopened.events(taskId).isNotEmpty())
        db.close()
    }
}
