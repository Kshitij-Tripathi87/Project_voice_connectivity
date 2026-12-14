package vanessa.app.agent.runtime

import vanessa.app.provider.Capability
import vanessa.app.provider.CancellationToken
import vanessa.app.provider.ChatMessage
import vanessa.app.provider.ChatProvider
import vanessa.app.provider.ChatRequest
import vanessa.app.provider.ProviderException
import vanessa.app.provider.ProviderFailure
import java.util.UUID

/**
 * Agent runtime contracts (Day 3, P5).
 *
 * Every specialist invocation is a strict, versioned envelope with a bounded
 * budget; every response is a discriminated result. Unknown fields, invalid
 * enums, oversized payloads and schema mismatches are rejected before an
 * agent ever sees them. A proposal is not an action: nothing here executes.
 */

const val SCHEMA_VERSION = "1.0"

data class Budget(val maxModelCalls: Int, val maxOutputTokens: Int) {
    init {
        require(maxModelCalls in 1..MAX_MODEL_CALLS) { "maxModelCalls must be 1..$MAX_MODEL_CALLS" }
        require(maxOutputTokens in 1..MAX_OUTPUT_TOKENS) { "maxOutputTokens must be 1..$MAX_OUTPUT_TOKENS" }
    }

    companion object {
        /** Pilot cap: one primary inference plus one clarification/repair. */
        const val MAX_MODEL_CALLS = 2
        const val MAX_OUTPUT_TOKENS = 1_200
    }
}

data class AgentInvocation(
    val invocationId: String,
    val conversationId: String,
    val agentId: String,
    val deadlineEpochMillis: Long,
    val input: String,
    val allowedCapabilities: Set<String>,
    val budget: Budget,
    val parentInvocationId: String? = null,
    val taskId: String? = null,
    val schemaVersion: String = SCHEMA_VERSION,
) {
    init {
        require(schemaVersion == SCHEMA_VERSION) { "unsupported schema version: $schemaVersion" }
        require(invocationId.isNotBlank() && conversationId.isNotBlank() && agentId.isNotBlank())
        require(input.isNotBlank() && input.length <= MAX_INPUT_CHARS) { "input must be 1..$MAX_INPUT_CHARS chars" }
        require(deadlineEpochMillis > 0) { "deadline required" }
        require(allowedCapabilities.size <= MAX_CAPABILITIES) { "too many capabilities" }
        require(parentInvocationId == null || parentInvocationId != invocationId) { "self-parent" }
    }

    companion object {
        const val MAX_INPUT_CHARS = 4_000
        const val MAX_CAPABILITIES = 8
    }
}

enum class AgentStatus {
    COMPLETED, PROPOSAL, CLARIFICATION_REQUIRED, REFUSED, FAILED, TIMED_OUT, CANCELLED, UNAVAILABLE,
}

/** Typed file-search proposal: intent only, never a path, grant or envelope. */
data class FileSearchProposal(
    val operation: String = "search",
    val pattern: String,
    val confidence: Double,
) {
    init {
        require(operation == "search") { "unsupported operation: $operation" }
        require(pattern.isNotBlank() && pattern.length <= MAX_PATTERN_CHARS) { "invalid pattern" }
        require(confidence in 0.0..1.0) { "confidence out of range" }
    }

    companion object {
        const val MAX_PATTERN_CHARS = 200
    }
}

sealed interface AgentPayload {
    data class Answer(val text: String) : AgentPayload
    data class Proposal(val fileSearch: FileSearchProposal) : AgentPayload
    data class Clarification(val question: String) : AgentPayload
    data class Refusal(val reason: String) : AgentPayload
    data object None : AgentPayload
}

data class AgentResult(
    val invocationId: String,
    val status: AgentStatus,
    val payload: AgentPayload,
    val evidenceRefs: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val confidence: Double = 0.0,
    val schemaVersion: String = SCHEMA_VERSION,
) {
    init {
        require(schemaVersion == SCHEMA_VERSION) { "unsupported schema version: $schemaVersion" }
        require(confidence in 0.0..1.0) { "confidence out of range" }
        require(warnings.size <= MAX_WARNINGS && evidenceRefs.size <= MAX_EVIDENCE_REFS) { "too many refs" }
        val payloadValid = when (status) {
            AgentStatus.COMPLETED -> payload is AgentPayload.Answer
            AgentStatus.PROPOSAL -> payload is AgentPayload.Proposal
            AgentStatus.CLARIFICATION_REQUIRED -> payload is AgentPayload.Clarification
            AgentStatus.REFUSED -> payload is AgentPayload.Refusal
            else -> payload is AgentPayload.None
        }
        require(payloadValid) { "payload $payload does not match status $status" }
    }

    companion object {
        const val MAX_WARNINGS = 8
        const val MAX_EVIDENCE_REFS = 8
    }
}

/** One specialist role. Implementations get a bounded call function, no tools. */
interface Agent {
    val agentId: String
    fun handle(invocation: AgentInvocation, llm: BoundedInference): AgentResult
}

/**
 * The only way an agent reaches a model: one bounded call per request, hard
 * capped by the invocation budget, honoring deadline and cancellation.
 */
class BoundedInference(
    private val provider: ChatProvider,
    private val invocation: AgentInvocation,
    private val token: CancellationToken,
    private val clockMillis: () -> Long,
) {
    private var calls = 0

    fun call(system: String, user: String, maxOutputTokens: Int = invocation.budget.maxOutputTokens): String {
        if (token.isCancelled) throw ProviderException(ProviderFailure.CANCELLED, "turn cancelled")
        if (clockMillis() > invocation.deadlineEpochMillis) {
            throw ProviderException(ProviderFailure.TIMEOUT, "deadline exceeded")
        }
        if (calls >= invocation.budget.maxModelCalls) {
            throw ProviderException(ProviderFailure.REJECTED, "model call budget exhausted")
        }
        if (maxOutputTokens > invocation.budget.maxOutputTokens) {
            throw ProviderException(ProviderFailure.REJECTED, "requested output exceeds budget")
        }
        calls++
        val request = ChatRequest(
            requestId = UUID.randomUUID().toString(),
            turnId = invocation.conversationId,
            traceId = invocation.invocationId,
            capability = Capability.CHAT,
            messages = listOf(ChatMessage("system", system), ChatMessage("user", user)),
            maxOutputTokens = maxOutputTokens,
            deadlineEpochMillis = invocation.deadlineEpochMillis,
            cloudTextConsent = true,
            agentId = invocation.agentId,
        )
        return provider.complete(request, token).content
    }

    fun callsUsed(): Int = calls
}

/**
 * Deterministic runtime supervisor: validates the invocation, runs exactly
 * one specialist, and maps provider failures to typed statuses. It never mints
 * approvals, grants or success.
 */
class AgentRuntime(
    private val agents: Map<String, Agent>,
    private val provider: ChatProvider,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    fun invoke(invocation: AgentInvocation, token: CancellationToken = CancellationToken()): AgentResult {
        val agent = agents[invocation.agentId]
            ?: return failure(invocation, AgentStatus.UNAVAILABLE, "agent ${invocation.agentId} is not available")
        if (token.isCancelled) return failure(invocation, AgentStatus.CANCELLED, "cancelled")
        if (clockMillis() > invocation.deadlineEpochMillis) return failure(invocation, AgentStatus.TIMED_OUT, "deadline")
        val llm = BoundedInference(provider, invocation, token, clockMillis)
        return try {
            val result = agent.handle(invocation, llm)
            require(result.invocationId == invocation.invocationId) { "agent returned a foreign invocation id" }
            result
        } catch (e: ProviderException) {
            when (e.failure) {
                ProviderFailure.CANCELLED -> failure(invocation, AgentStatus.CANCELLED, "cancelled")
                ProviderFailure.TIMEOUT -> failure(invocation, AgentStatus.TIMED_OUT, "deadline exceeded")
                else -> failure(invocation, AgentStatus.FAILED, e.message ?: "inference failed")
            }
        } catch (e: IllegalArgumentException) {
            failure(invocation, AgentStatus.FAILED, e.message ?: "invalid agent output")
        } catch (e: Exception) {
            failure(invocation, AgentStatus.FAILED, e.javaClass.simpleName)
        }
    }

    private fun failure(invocation: AgentInvocation, status: AgentStatus, reason: String) = AgentResult(
        invocationId = invocation.invocationId,
        status = status,
        payload = AgentPayload.None,
        warnings = listOf(reason.take(200)),
    )
}
