package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vanessa.app.approval.ApprovalCanonical
import vanessa.app.approval.ApprovalSignatureVerifier
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalMethod
import vanessa.orchestration.model.ApprovalProof
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class BiometricApprovalTest {

    private val challenge = ApprovalChallenge(
        challengeId = "challenge-1",
        taskId = "task-1",
        candidateId = "cand-1",
        source = "C:/grantroot/report.pdf",
        destination = "C:/writeroot/report.pdf",
        size = 123L,
        sha256 = "0123456789abcdef".repeat(4),
        expiresAt = "2026-01-01T00:05:00Z",
        transferDigest = "a".repeat(64),
        policyDigest = "b".repeat(64),
    )

    private fun ecKeyPair(): java.security.KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun sign(keyPair: java.security.KeyPair, taskId: String, challenge: ApprovalChallenge): ApprovalProof {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(ApprovalCanonical.bytes(taskId, challenge))
        return ApprovalProof(
            ApprovalMethod.SYSTEM_BIOMETRIC,
            ApprovalSignatureVerifier.newAssertion(signer.sign()),
        )
    }

    @Test
    fun canonicalBytesAreBoundToEveryChallengeField() {
        val expected = listOf(
            "vanessa.approval.v1",
            "task-1",
            "challenge-1",
            "a".repeat(64),
            "b".repeat(64),
            "C:/grantroot/report.pdf",
            "C:/writeroot/report.pdf",
            "123",
            "0123456789abcdef".repeat(4),
            "2026-01-01T00:05:00Z",
        ).joinToString("\n")
        assertEquals(expected, String(ApprovalCanonical.bytes("task-1", challenge), Charsets.UTF_8))
    }

    @Test
    fun validSignatureOverExactChallengeVerifies() {
        val keyPair = ecKeyPair()
        val proof = sign(keyPair, "task-1", challenge)
        assertTrue(
            ApprovalSignatureVerifier.verify(keyPair.public, "task-1", challenge, proof),
        )
    }

    @Test
    fun signatureForOtherTaskOrChangedChallengeFails() {
        val keyPair = ecKeyPair()
        val proof = sign(keyPair, "task-1", challenge)
        assertFalse(ApprovalSignatureVerifier.verify(keyPair.public, "task-2", challenge, proof))

        val changed = challenge.copy(destination = "C:/writeroot/evil.pdf")
        assertFalse(ApprovalSignatureVerifier.verify(keyPair.public, "task-1", changed, proof))

        val otherKey = ecKeyPair()
        assertFalse(ApprovalSignatureVerifier.verify(otherKey.public, "task-1", challenge, proof))
    }

    @Test
    fun stringAndVoiceProofsNeverVerify() {
        val keyPair = ecKeyPair()
        val proof = sign(keyPair, "task-1", challenge)
        val asSecureUi = ApprovalProof(ApprovalMethod.SECURE_UI, proof.assertionId)
        assertFalse(ApprovalSignatureVerifier.verify(keyPair.public, "task-1", challenge, asSecureUi))

        val forged = ApprovalProof(ApprovalMethod.SYSTEM_BIOMETRIC, "biometric-sig:AAAA")
        assertFalse(ApprovalSignatureVerifier.verify(keyPair.public, "task-1", challenge, forged))
        assertFalse(ApprovalSignatureVerifier.verify(null, "task-1", challenge, proof))
    }
}
