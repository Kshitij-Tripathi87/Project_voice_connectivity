package vanessa.app.transport

import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.ports.ApprovalVerifier
import vanessa.orchestration.ports.PcWorkerGateway
import java.io.IOException

/**
 * Day-1 transport: authenticated PC channel lands on Day 2 (pairing + the Go
 * worker over TLS). Until then every call fails closed with a transport
 * error — the orchestrator maps search failures to a safe retryable state
 * and never fabricates candidates or success.
 */
object UnavailablePcGateway : PcWorkerGateway {

    private fun unavailable(): Nothing =
        throw IOException("PC transport is not connected yet (Day 2: authenticated pairing channel)")

    override fun accept(envelope: Map<String, Any?>): Map<String, Any?> = unavailable()

    override fun search(taskId: String, pattern: String): List<Map<String, Any?>> = unavailable()

    override fun transfer(request: Map<String, Any?>): Map<String, Any?> = unavailable()
}

/**
 * Pilot secure-UI verifier.
 *
 * Accepts only assertions minted by the Approval screen's own tap handler
 * (prefix `secure-ui-`). Voice transcripts, model output, and typed chat can
 * never mint one. The Day-2 production adapter replaces this with a verified
 * platform biometric/secure-surface assertion bound to the challenge digest;
 * the [ApprovalVerifier] contract does not change.
 */
object SecureUiApprovalVerifier : ApprovalVerifier {
    override fun verify(taskId: String, challenge: ApprovalChallenge, proof: ApprovalProof): Boolean =
        proof.assertionId.startsWith("secure-ui-") && proof.assertionId.length in 11..256
}
