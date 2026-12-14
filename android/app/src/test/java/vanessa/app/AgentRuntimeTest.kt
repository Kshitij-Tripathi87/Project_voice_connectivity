package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import vanessa.app.agent.runtime.AgentInvocation
import vanessa.app.agent.runtime.AgentPayload
import vanessa.app.agent.runtime.AgentResult
import vanessa.app.agent.runtime.AgentRuntime
import vanessa.app.agent.runtime.AgentStatus
import vanessa.app.agent.runtime.Budget
import vanessa.app.agent.runtime.BoundedInference
import vanessa.app.agent.runtime.FileDeviceAgent
import vanessa.app.agent.runtime.FileDeviceOutput
import vanessa.app.agent.runtime.GeneralAssistantAgent
import vanessa.app.agent.runtime.GeneralAssistantOutput
import vanessa.app.provider.CancellationToken
import vanessa.app.provider.Capability
import vanessa.app.provider.ChatMessage
import vanessa.app.provider.ChatProvider
import vanessa.app.provider.ChatRequest
import vanessa.app.provider.ChatResponse
import vanessa.app.provider.ProviderException
import vanessa.app.provider.ProviderFailure
import vanessa.app.provider.ProviderKind
import vanessa.app.provider.ProviderManifest
import vanessa.app.provider.TokenUsage

class AgentRuntimeTest {

    private val now = 1_700_000_000_000L

    private fun manifest() = ProviderManifest(
        providerId = "fake", product = "chat", modelId = "m1", kind = ProviderKind.LOCAL,
        capabilities = setOf(Capability.CHAT), languages = setOf("en-IN"),
    )

    /** Scripted provider: returns queued replies, records requests. */
    private class ScriptedProvider(
        override val manifest: ProviderManifest,
        private val replies: MutableList<() -> String>,
        val requests: MutableList<ChatRequest> = mutableListOf(),
    ) : ChatProvider {
        override fun complete(request: ChatRequest, token: CancellationToken): ChatResponse {
            requests += request
            val next = replies.removeFirstOrNull() ?: throw ProviderException(ProviderFailure.UNAVAILABLE, "no scripted reply")
            return ChatResponse(next(), manifest.providerId, manifest.modelId, TokenUsage(1, 1))
        }
    }

    private fun invocation(
        agentId: String = "general_assistant",
        input: String = "hello",
        maxCalls: Int = 2,
        deadline: Long = now + 30_000,
    ) = AgentInvocation(
        invocationId = "inv-1", conversationId = "conv-1", agentId = agentId,
        deadlineEpochMillis = deadline, input = input,
        allowedCapabilities = emptySet(), budget = Budget(maxCalls, 300),
    )

    private fun runtime(replies: MutableList<() -> String>) = AgentRuntime(
        agents = mapOf("general_assistant" to GeneralAssistantAgent(), "file_device" to FileDeviceAgent()),
        provider = ScriptedProvider(manifest(), replies),
        clockMillis = { now },
    )

    @Test
    fun generalAssistantReturnsGroundedAnswer() {
        val result = runtime(mutableListOf({ "ANSWER: Vanessa can search your paired PC." }))
            .invoke(invocation())
        assertEquals(AgentStatus.COMPLETED, result.status)
        assertEquals("Vanessa can search your paired PC.", (result.payload as AgentPayload.Answer).text)
    }

    @Test
    fun generalAssistantClarifiesWhenModelAsks() {
        val result = runtime(mutableListOf({ "CLARIFY: Which PC folder do you mean?" }))
            .invoke(invocation())
        assertEquals(AgentStatus.CLARIFICATION_REQUIRED, result.status)
        assertTrue(result.payload is AgentPayload.Clarification)
    }

    @Test
    fun malformedModelOutputIsRejectedNotRepaired() {
        for (bad in listOf("Sure! I can help.", "ANSWER:", "CLARIFY:", "x".repeat(5_000))) {
            val result = runtime(mutableListOf({ bad })).invoke(invocation())
            assertEquals("input ${bad.take(20)} should fail", AgentStatus.FAILED, result.status)
        }
    }

    @Test
    fun fileDeviceProducesTypedProposalOnly() {
        val result = runtime(mutableListOf({ """{"operation":"search","pattern":"report.pdf","confidence":0.9}""" }))
            .invoke(invocation(agentId = "file_device", input = "find report.pdf"))
        assertEquals(AgentStatus.PROPOSAL, result.status)
        val proposal = (result.payload as AgentPayload.Proposal).fileSearch
        assertEquals("report.pdf", proposal.pattern)
        assertEquals("search", proposal.operation)
    }

    @Test
    fun fileDeviceRejectsPathOrUnknownFields() {
        val pathLike = runtime(mutableListOf({ """{"operation":"search","pattern":"C:\\Users\\x\\report.pdf","confidence":0.9}""" }))
            .invoke(invocation(agentId = "file_device", input = "find report.pdf"))
        assertEquals(AgentStatus.FAILED, pathLike.status)

        val extraField = runtime(mutableListOf({ """{"operation":"search","pattern":"a.pdf","confidence":0.9,"path":"/etc"}""" }))
            .invoke(invocation(agentId = "file_device", input = "find a.pdf"))
        assertEquals(AgentStatus.FAILED, extraField.status)
    }

    @Test
    fun fileDeviceAsksInsteadOfCallingWithoutFilename() {
        val provider = ScriptedProvider(manifest(), mutableListOf())
        val rt = AgentRuntime(mapOf("file_device" to FileDeviceAgent()), provider) { now }
        val result = rt.invoke(invocation(agentId = "file_device", input = "please search my pc"))
        assertEquals(AgentStatus.CLARIFICATION_REQUIRED, result.status)
        assertTrue("no model call should be spent", provider.requests.isEmpty())
    }

    @Test
    fun budgetCapsModelCalls() {
        val provider = ScriptedProvider(manifest(), mutableListOf({ "ANSWER: one" }, { "ANSWER: two" }))
        val rt = AgentRuntime(mapOf("general_assistant" to object : vanessa.app.agent.runtime.Agent {
            override val agentId = "general_assistant"
            override fun handle(invocation: AgentInvocation, llm: BoundedInference): AgentResult {
                llm.call("s", "first")
                llm.call("s", "second") // must throw: budget 1
                throw IllegalStateException("unreachable")
            }
        }), provider) { now }
        val result = rt.invoke(invocation(maxCalls = 1))
        assertEquals(AgentStatus.FAILED, result.status)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun deadlineAndCancellationAreHonored() {
        val expired = runtime(mutableListOf()).invoke(invocation(deadline = now - 1))
        assertEquals(AgentStatus.TIMED_OUT, expired.status)

        val cancelled = runtime(mutableListOf()).invoke(
            invocation(), CancellationToken().also { it.cancel() },
        )
        assertEquals(AgentStatus.CANCELLED, cancelled.status)
    }

    @Test
    fun unknownAgentIsUnavailable() {
        val result = runtime(mutableListOf()).invoke(invocation(agentId = "research"))
        assertEquals(AgentStatus.UNAVAILABLE, result.status)
    }

    @Test
    fun providerFailuresMapToTypedStatuses() {
        val result = runtime(mutableListOf({ throw ProviderException(ProviderFailure.TIMEOUT, "slow") }))
            .invoke(invocation())
        assertEquals(AgentStatus.TIMED_OUT, result.status)
    }

    @Test
    fun payloadMustMatchStatus() {
        try {
            AgentResult("inv-1", AgentStatus.COMPLETED, AgentPayload.None)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun parsersRejectOversizedAndWrongShapes() {
        try {
            GeneralAssistantOutput.parse("ANSWER: " + "x".repeat(3_000))
            fail("expected rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            FileDeviceOutput.parse("""{"pattern":"a.pdf"}""")
            fail("expected rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
