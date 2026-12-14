package vanessa.app.agent.runtime

import vanessa.app.agent.FileDeviceSpecialist
import vanessa.app.transport.JsonWire

/**
 * Pilot agents (Day 3, P5) backed by the bounded inference runtime.
 *
 * - General Assistant: grounded conversational answer or one clarification.
 * - File & Device: a typed search proposal or clarification. It never emits
 *   paths, roots, grants, envelopes or approval claims; the deterministic
 *   orchestrator resolves the proposal against trusted settings.
 *
 * Model output is untrusted: it is parsed with a strict, versioned shape and
 * anything malformed, oversized or out of enum is rejected, not repaired.
 */

object AgentPromptVersion {
    const val GENERAL_ASSISTANT = "general_assistant/v1"
    const val FILE_DEVICE = "file_device/v1"
}

private const val MAX_ANSWER_CHARS = 2_000

/** Strict parser for the general assistant's `ANSWER:` / `CLARIFY:` shape. */
object GeneralAssistantOutput {
    fun parse(raw: String): AgentPayload {
        val text = raw.trim()
        require(text.length <= MAX_ANSWER_CHARS) { "assistant output too large" }
        return when {
            text.startsWith("ANSWER:") -> {
                val answer = text.removePrefix("ANSWER:").trim()
                require(answer.isNotEmpty()) { "empty answer" }
                AgentPayload.Answer(answer)
            }
            text.startsWith("CLARIFY:") -> {
                val question = text.removePrefix("CLARIFY:").trim()
                require(question.isNotEmpty() && question.length <= 300) { "invalid clarification" }
                AgentPayload.Clarification(question)
            }
            else -> throw IllegalArgumentException("assistant output must start with ANSWER: or CLARIFY:")
        }
    }
}

/** Strict parser for the file specialist's one-line JSON proposal. */
object FileDeviceOutput {
    private val ALLOWED = setOf("operation", "pattern", "confidence")

    fun parse(raw: String): AgentPayload {
        val text = raw.trim()
        require(text.length <= 1_000) { "proposal output too large" }
        val obj = JsonWire.parse(text) as? Map<*, *>
            ?: throw IllegalArgumentException("proposal must be a JSON object")
        val keys = obj.keys.filterIsInstance<String>().toSet()
        require(keys == ALLOWED) { "proposal fields must be exactly $ALLOWED (got $keys)" }
        val operation = obj["operation"] as? String ?: throw IllegalArgumentException("missing operation")
        val pattern = obj["pattern"] as? String ?: throw IllegalArgumentException("missing pattern")
        val confidence = (obj["confidence"] as? Number)?.toDouble()
            ?: throw IllegalArgumentException("missing confidence")
        return AgentPayload.Proposal(FileSearchProposal(operation, pattern, confidence))
    }
}

class GeneralAssistantAgent : Agent {
    override val agentId = "general_assistant"

    override fun handle(invocation: AgentInvocation, llm: BoundedInference): AgentResult {
        val system = """
            You are Vanessa's General Assistant on a paired phone/PC pilot.
            You can explain, summarize and ask for clarification. You cannot
            perform actions, approve anything, or claim something happened.
            Reply with exactly one line starting with ANSWER: for a grounded
            answer, or CLARIFY: followed by one short question when the request
            is ambiguous. Never invent capabilities or results.
            Prompt version: ${AgentPromptVersion.GENERAL_ASSISTANT}.
        """.trimIndent()
        val raw = llm.call(system, invocation.input)
        val payload = GeneralAssistantOutput.parse(raw)
        return AgentResult(
            invocationId = invocation.invocationId,
            status = if (payload is AgentPayload.Answer) AgentStatus.COMPLETED else AgentStatus.CLARIFICATION_REQUIRED,
            payload = payload,
            confidence = if (payload is AgentPayload.Answer) 0.7 else 0.5,
        )
    }
}

class FileDeviceAgent : Agent {
    override val agentId = "file_device"

    override fun handle(invocation: AgentInvocation, llm: BoundedInference): AgentResult {
        // Deterministic pre-check: an obvious file request with no filename
        // asks a question instead of spending a model call.
        val filename = FileDeviceSpecialist.extractFilename(invocation.input)
        if (filename == null && FileDeviceSpecialist.isFileIntent(invocation.input)) {
            return AgentResult(
                invocationId = invocation.invocationId,
                status = AgentStatus.CLARIFICATION_REQUIRED,
                payload = AgentPayload.Clarification("Which file should I search for on your PC? For example: report.pdf"),
                confidence = 0.5,
            )
        }
        val system = """
            You extract ONE file search request. Reply with a single JSON object
            and nothing else: {"operation":"search","pattern":"<filename>","confidence":<0..1>}
            The pattern is a filename, never a path, root, drive letter or command.
            If no filename is clear, reply with exactly: CLARIFY
            Prompt version: ${AgentPromptVersion.FILE_DEVICE}.
        """.trimIndent()
        val raw = llm.call(system, invocation.input, maxOutputTokens = 120)
        if (raw.trim() == "CLARIFY") {
            return AgentResult(
                invocationId = invocation.invocationId,
                status = AgentStatus.CLARIFICATION_REQUIRED,
                payload = AgentPayload.Clarification("Which file should I search for on your PC?"),
                confidence = 0.4,
            )
        }
        val payload = FileDeviceOutput.parse(raw) as AgentPayload.Proposal
        // Belt and braces: reject a pattern that looks like a path or command.
        val pattern = payload.fileSearch.pattern
        require(!pattern.contains('/') && !pattern.contains('\\') && !pattern.contains("..")) {
            "proposal pattern must be a bare filename"
        }
        return AgentResult(
            invocationId = invocation.invocationId,
            status = AgentStatus.PROPOSAL,
            payload = payload,
            confidence = payload.fileSearch.confidence,
        )
    }
}
